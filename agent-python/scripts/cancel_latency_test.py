"""验证「点停止后 1 秒内流断」（D2 硬验收）——真实 HTTP，闭网可跑。

为什么不能只在进程内测
======================

`selftest.py` 里用假 LLM 直接调 loop，取消确实是即时的（0.000s）。但那只证明了
**循环本身**响应取消。真实链路上还有几层可能拖慢它：

  1. 循环正卡在 `await stream.__anext__()` 上——上游一直不吐数据，
     取消标志根本轮不到被检查；
  2. 帧已经写进缓冲，但 SSE 那条连接还在等下一次 `yield`；
  3. `StreamingResponse` 的刷出时机。

这三层任意一层有问题，现象都是"点了停止，界面还在转圈"，而进程内测试全绿。

做法
====

起一个**故意慢**的假 LLM（每 2 秒才吐一个 token，永远不结束），把 Agent 指向它，
然后：建运行 → 拉流 → 1 秒后 POST cancel → 量到 `run.end` 的耗时。

预期：`run.end` 在 cancel 后 1 秒内到达，且 `finishReason=cancel`。

用法（不需要任何 Key）：
    python scripts/cancel_latency_test.py
"""

from __future__ import annotations

import json
import os
import socket
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

sys.stdout.reconfigure(encoding="utf-8")

MOCK_LLM_PORT = 18099
AGENT_PORT = 18090
AGENT_BASE = f"http://127.0.0.1:{AGENT_PORT}"
TOKEN_GAP_SECONDS = 2.0

PASSED = 0
FAILED: list[str] = []


def check(label: str, cond: bool, detail: str = "") -> None:
    global PASSED
    if cond:
        PASSED += 1
        print(f"  ✓ {label}" + (f"  {detail}" if detail else ""))
    else:
        FAILED.append(label + (f"  {detail}" if detail else ""))
        print(f"  ✗ {label}" + (f"  {detail}" if detail else ""))


# ======================================================================
# 假 LLM：慢速流式，永远不结束
# ======================================================================


class SlowLLMHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):  # noqa: A003 - 静音
        pass

    def do_POST(self):  # noqa: N802 - BaseHTTPRequestHandler 约定
        length = int(self.headers.get("Content-Length") or 0)
        self.rfile.read(length)

        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.send_header("Cache-Control", "no-cache")
        self.send_header("Transfer-Encoding", "chunked")
        self.end_headers()

        try:
            # 一直吐 token，直到客户端断开。这样 Agent 会稳定停在
            # "正在读流" 的状态上——正是我们要测的那个状态。
            for i in range(600):
                chunk = {
                    "id": "chatcmpl-slow",
                    "object": "chat.completion.chunk",
                    "model": "slow-model",
                    "choices": [{"index": 0, "delta": {"content": f"第{i}个字"},
                                 "finish_reason": None}],
                }
                payload = f"data: {json.dumps(chunk, ensure_ascii=False)}\n\n".encode()
                self.wfile.write(f"{len(payload):X}\r\n".encode() + payload + b"\r\n")
                self.wfile.flush()
                time.sleep(TOKEN_GAP_SECONDS)
        except (BrokenPipeError, ConnectionResetError):
            pass

    def do_GET(self):  # noqa: N802
        body = b'{"ok":true}'
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)


def start_mock_llm() -> ThreadingHTTPServer:
    server = ThreadingHTTPServer(("127.0.0.1", MOCK_LLM_PORT), SlowLLMHandler)
    server.daemon_threads = True
    threading.Thread(target=server.serve_forever, daemon=True).start()
    return server


# ======================================================================
# 起一个指向假 LLM 的 Agent 实例（独立端口，不干扰 8090 上的那个）
# ======================================================================


def wait_port(port: int, timeout: float = 25.0) -> bool:
    deadline = time.time() + timeout
    while time.time() < deadline:
        try:
            with socket.create_connection(("127.0.0.1", port), timeout=1):
                return True
        except OSError:
            time.sleep(0.2)
    return False


def start_agent() -> subprocess.Popen:
    env = {
        **os.environ,
        "LLM_BASE_URL": f"http://127.0.0.1:{MOCK_LLM_PORT}/v1",
        "LLM_API_KEY": "dummy-key-for-test",
        "LLM_MODEL": "slow-model",
        "LLM_REQUEST_TIMEOUT": "30",
        "LLM_STREAM_IDLE_TIMEOUT": "60",
        "INTERNAL_TOKEN": "",
        "AGENT_PORT": str(AGENT_PORT),
    }
    return subprocess.Popen(
        [sys.executable, "-m", "uvicorn", "app.main:app",
         "--host", "127.0.0.1", "--port", str(AGENT_PORT), "--log-level", "warning"],
        cwd=os.path.dirname(os.path.dirname(os.path.abspath(__file__))),
        env=env,
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
    )


# ======================================================================
# HTTP 小工具
# ======================================================================


def post(path: str, body: dict) -> dict:
    r = urllib.request.Request(
        f"{AGENT_BASE}{path}", data=json.dumps(body).encode(), method="POST",
        headers={"Content-Type": "application/json"},
    )
    with urllib.request.urlopen(r, timeout=20) as resp:
        return json.loads(resp.read().decode())


def stream_and_cancel(run_id: str, cancel_after: float) -> dict:
    """拉流，在 cancel_after 秒后发 cancel，量到 run.end 的耗时。"""
    result: dict = {"frames": [], "cancel_at": None, "end_at": None, "end_data": None}

    def canceller() -> None:
        time.sleep(cancel_after)
        result["cancel_at"] = time.monotonic()
        try:
            post(f"/qa-runs/{run_id}/cancel", {})
        except Exception as e:  # noqa: BLE001
            result["cancel_error"] = str(e)

    th = threading.Thread(target=canceller, daemon=True)
    th.start()

    r = urllib.request.Request(f"{AGENT_BASE}/qa-runs/{run_id}/stream?lastSeq=0")
    with urllib.request.urlopen(r, timeout=40) as resp:
        for raw in resp:
            line = raw.decode("utf-8", errors="replace").strip()
            if not line.startswith("data: "):
                continue
            frame = json.loads(line[6:])
            result["frames"].append(frame["type"])
            if frame["type"] == "run.end":
                result["end_at"] = time.monotonic()
                result["end_data"] = frame["data"]
                break
    return result


def main() -> int:
    print("=" * 68)
    print("知渡 · 取消延迟验证（D2 验收：点停止后 1 秒内流断）")
    print("=" * 68)

    mock = start_mock_llm()
    check("假 LLM 已启动", wait_port(MOCK_LLM_PORT, 10), f":{MOCK_LLM_PORT}")

    agent = start_agent()
    try:
        if not wait_port(AGENT_PORT, 25):
            check("Agent 实例已启动", False, f":{AGENT_PORT} 未监听")
            return 1
        check("Agent 实例已启动", True, f":{AGENT_PORT}")

        print("\n=== 1. 运行确实进入了「正在输出」状态 ===")
        run = post("/qa-runs", {
            "userId": "2", "role": "STUDENT", "courseId": "1",
            "messages": [{"role": "user", "content": "讲一下死锁"}],
        })
        run_id = run["data"]["runId"]

        # 先观察 3 秒不做任何操作，确认它在真的吐 token（而不是秒挂）
        frames_3s = stream_and_cancel.__wrapped__ if False else None  # 占位，见下
        result = stream_and_cancel(run_id, cancel_after=3.0)

        token_count = result["frames"].count("token")
        check("取消前已收到多个 token（运行确实在进行中）",
              token_count >= 1, f"{token_count} 个 token")
        check("第一帧是 run.start", result["frames"][0] == "run.start")

        print("\n=== 2. 取消到 run.end 的延迟 ===")
        if result["end_at"] is None:
            check("收到 run.end", False, "没等到 run.end")
        else:
            latency = result["end_at"] - result["cancel_at"]
            check("收到 run.end（契约：必发）", True)
            check("finishReason=cancel",
                  result["end_data"].get("finishReason") == "cancel",
                  str(result["end_data"].get("finishReason")))
            check("取消到断流 < 1 秒（硬验收）", latency < 1.0, f"{latency:.3f}s")

        print("\n=== 3. 取消是幂等的 ===")
        d1 = post(f"/qa-runs/{run_id}/cancel", {})
        check("重复取消返回 200 且不报错", d1.get("ok") is True)
        check("重复取消 triggered=false", d1["data"]["triggered"] is False,
              str(d1["data"]))

        print("\n=== 4. 取消后不会再产出新帧 ===")
        with urllib.request.urlopen(
            f"{AGENT_BASE}/qa-runs/{run_id}/stream?lastSeq=0", timeout=20
        ) as resp:
            replay = [
                json.loads(line.decode().strip()[6:])["type"]
                for line in resp
                if line.decode().strip().startswith("data: ")
            ]
        check("重连只能读到已发生的帧（无新 token）",
              replay.count("token") == token_count,
              f"重放 {replay.count('token')} vs 原 {token_count}")

    finally:
        agent.terminate()
        try:
            agent.wait(timeout=10)
        except subprocess.TimeoutExpired:
            agent.kill()
        mock.shutdown()

    print("\n" + "=" * 68)
    if FAILED:
        print(f"失败 {len(FAILED)} 项，通过 {PASSED} 项")
        for f in FAILED:
            print(f"  ✗ {f}")
        print("=" * 68)
        return 1
    print(f"全部通过（{PASSED} 项）")
    print("=" * 68)
    return 0


if __name__ == "__main__":
    sys.exit(main())
