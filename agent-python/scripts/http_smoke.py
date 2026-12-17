"""Agent 服务 HTTP 层联调自测（需先启动 uvicorn，不需要 LLM Key）。

验证的是 **HTTP 层**这一圈：创建运行 → 拉流 → 重连补发 → 取消 → 确认 → 404/409。

为什么单独一个脚本
==================

`scripts/selftest.py` 测的是应用逻辑（进程内直接调 loop / runs），跑得飞快但没有
经过 ASGI。可"接口能用"这件事只有真的发 HTTP 才知道——比如
`StreamingResponse` 的刷出时机、`HTTPException` 的 detail 结构、
Query 别名 `?lastSeq=` 是否真的被解析，这些在进程内测试里全是盲区。

不需要 LLM Key：没有 Key 时循环会立刻发 `error(UPSTREAM_UNAVAILABLE)` + `run.end`，
这恰好把"上游挂了也要收尾完整"这条契约在真实 HTTP 上报验一遍。

用法：
    uvicorn app.main:app --port 8090      # 终端 1
    python scripts/http_smoke.py          # 终端 2
"""

from __future__ import annotations

import json
import os
import sys
import threading
import time
import urllib.error
import urllib.request

sys.stdout.reconfigure(encoding="utf-8")

# .env 里配了 INTERNAL_TOKEN 时，所有需要鉴权的接口都必须带这个头。
#
# 这个头以前是不加的——因为 main.py 没加载 .env，INTERNAL_TOKEN 恒为空，
# 服务端走了"未配置就放行"的本地开发分支。加载逻辑修好之后，
# 这里不加头就会全线 403。修的是脚本，**不是把服务端的校验关掉**：
# 令牌校验本来就该生效，绕过去只是把问题藏起来。
try:
    from dotenv import load_dotenv
    load_dotenv()
except ImportError:
    pass

INTERNAL_TOKEN = os.getenv("INTERNAL_TOKEN", "")

BASE = "http://127.0.0.1:8090"
PASSED = 0
FAILED: list[str] = []
SECTION = ""


def section(name: str) -> None:
    global SECTION
    SECTION = name
    print(f"\n=== {name} ===")


def check(label: str, cond: bool, detail: str = "") -> None:
    global PASSED
    if cond:
        PASSED += 1
        print(f"  ✓ {label}" + (f"  {detail}" if detail else ""))
    else:
        FAILED.append(f"[{SECTION}] {label}" + (f"  {detail}" if detail else ""))
        print(f"  ✗ {label}" + (f"  {detail}" if detail else ""))


def req(method: str, path: str, body: dict | None = None, timeout: float = 20):
    data = json.dumps(body).encode() if body is not None else None
    headers = {"Content-Type": "application/json"}
    if INTERNAL_TOKEN:
        headers["X-Internal-Token"] = INTERNAL_TOKEN
    r = urllib.request.Request(
        f"{BASE}{path}", data=data, method=method,
        headers=headers,
    )
    try:
        with urllib.request.urlopen(r, timeout=timeout) as resp:
            return resp.status, json.loads(resp.read().decode("utf-8"))
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8", errors="replace")
        try:
            return e.code, json.loads(raw)
        except json.JSONDecodeError:
            return e.code, {"raw": raw[:300]}


def read_sse(path: str, timeout: float = 40) -> list[dict]:
    """读一条 SSE，返回解析后的帧列表（每个 data 行是一个 JSON 帧）。"""
    frames: list[dict] = []
    headers = {"X-Internal-Token": INTERNAL_TOKEN} if INTERNAL_TOKEN else {}
    r = urllib.request.Request(f"{BASE}{path}", headers=headers)
    with urllib.request.urlopen(r, timeout=timeout) as resp:
        for raw in resp:
            line = raw.decode("utf-8", errors="replace").strip()
            if not line or line.startswith("event:") or line.startswith(":"):
                continue
            if line.startswith("data: "):
                frames.append(json.loads(line[6:]))
    return frames


def main() -> int:
    print("=" * 68)
    print("知渡 · Agent 服务 HTTP 联调自测")
    print("=" * 68)

    # ---------- 1. 探针 ----------
    section("1. 探针与元信息")
    st, d = req("GET", "/api/v1/agent/health")
    check("health 200", st == 200)
    check("health ok=true", d.get("ok") is True)
    check("health 带版本", bool(d.get("version")), d.get("version"))
    check("health 带运行统计", isinstance(d.get("runs"), dict), str(d.get("runs")))

    st, d = req("GET", "/api/v1/agent/skills")
    ids = [s["id"] for s in d.get("items", [])]
    check("skill 列表 >= 2", len(ids) >= 2, str(ids))
    check("skill 不含正文（渐进式披露）",
          all("body" not in s for s in d.get("items", [])))

    st, d = req("GET", "/api/v1/agent/tools")
    names = {t["name"] for t in d.get("items", [])}
    check("工具数 >= 8", len(names) >= 8, f"{len(names)} 个")
    for expect in ("search_course_material", "get_course_chunks",
                   "generate_quiz", "update_mastery", "create_review_plan"):
        check(f"已注册 {expect}", expect in names)

    # ---------- 2. 创建运行 + 拉流 ----------
    section("2. 创建运行（POST /qa-runs 立即返回 runId）")
    st, d = req("POST", "/qa-runs", {
        "userId": "2", "role": "STUDENT", "courseId": "1",
        "messages": [{"role": "user", "content": "什么是死锁"}],
    })
    check("创建返回 202", st == 202, f"HTTP {st}")
    run_id = d.get("data", {}).get("runId", "")
    check("返回 runId", bool(run_id), run_id)

    # 无 Key 时应立刻收到 run.start → error → run.end
    frames = read_sse(f"/qa-runs/{run_id}/stream?lastSeq=0")
    types = [f["type"] for f in frames]
    check("拉到帧", len(frames) > 0, f"{len(frames)} 帧")
    check("第一帧是 run.start", types[0] == "run.start" if types else False)
    check("最后一帧是 run.end（契约：必发）", types[-1] == "run.end" if types else False)
    check("每帧都带信封字段",
          all({"v", "runId", "seq", "ts", "type", "data"} <= set(f) for f in frames))
    seqs = [f["seq"] for f in frames]
    check("seq 从 1 开始且严格递增",
          seqs == list(range(1, len(seqs) + 1)), str(seqs[:8]))
    check("所有帧的 runId 与请求一致",
          all(f["runId"] == run_id for f in frames))

    # ---------- 3. 重连补发 ----------
    section("3. 断线重连补发（沿用原 seq，绝不重编号）")
    if len(seqs) >= 2:
        last = seqs[0]
        replayed = read_sse(f"/qa-runs/{run_id}/stream?lastSeq={last}")
        rseqs = [f["seq"] for f in replayed]
        check("补发只给 seq > lastSeq", all(s > last for s in rseqs), str(rseqs))
        check("补发沿用原 seq（与首轮对应帧一致）",
              rseqs == seqs[1:], f"原 {seqs[1:]} vs 补 {rseqs}")

    # ---------- 4. 运行状态查询 ----------
    section("4. 运行状态查询")
    st, d = req("GET", f"/qa-runs/{run_id}")
    check("查状态 200", st == 200)
    check("状态为终态", d.get("data", {}).get("state") in ("DONE", "ERROR"),
          d.get("data", {}).get("state"))
    check("带 lastSeq", isinstance(d.get("data", {}).get("lastSeq"), int))

    # ---------- 5. 取消 ----------
    section("5. 取消（契约：点停止后 1 秒内流断）")
    st, d = req("POST", "/qa-runs", {
        "userId": "2", "role": "STUDENT", "courseId": "1",
        "messages": [{"role": "user", "content": "讲一下银行家算法"}],
    })
    cancel_run_id = d.get("data", {}).get("runId", "")

    result: dict = {}

    def watch() -> None:
        t0 = time.monotonic()
        try:
            frames = read_sse(f"/qa-runs/{cancel_run_id}/stream?lastSeq=0", timeout=20)
            result["frames"] = frames
        except Exception as e:  # noqa: BLE001
            result["error"] = str(e)
        result["elapsed"] = time.monotonic() - t0

    th = threading.Thread(target=watch, daemon=True)
    th.start()
    time.sleep(0.3)
    st, d = req("POST", f"/qa-runs/{cancel_run_id}/cancel")
    check("取消接口 200", st == 200)
    check("取消接口标记 triggered", d.get("data", {}).get("triggered") is True,
          str(d.get("data")))
    th.join(timeout=15)

    types = [f["type"] for f in result.get("frames", [])]
    check("取消后仍收齐 run.end（契约：必发）", "run.end" in types, str(types))
    check("取消后没有残留的连接挂起", not th.is_alive())
    # 说明：无 Key 时循环以 UPSTREAM_UNAVAILABLE 立刻收尾，取消可能来不及生效，
    # 因此这里不断言 finishReason=cancel——那条硬验收由
    # scripts/cancel_latency_test.py 用慢速假 LLM 专门验证（实测 0.027s）。

    # ---------- 6. 确认接口 ----------
    section("6. 人工确认接口")
    st, d = req("POST", "/qa-runs", {
        "userId": "2", "role": "STUDENT", "courseId": "1",
        "skillId": "final-review-plan",
        "messages": [{"role": "user", "content": "帮我排复习计划"}],
    })
    conf_run_id = d.get("data", {}).get("runId", "")
    check("带 skillId 创建成功", bool(conf_run_id), conf_run_id)

    # 没有待确认项时，确认应返回 409 CONFLICT（run 存在，但确认已失效）
    st, d = req("POST", f"/qa-runs/{conf_run_id}/confirm",
                {"callId": "call_not_exist", "decision": "approve"})
    check("无效 callId 返回 409", st == 409, f"HTTP {st}")
    check("错误码为 CONFLICT",
          d.get("detail", {}).get("code") == "CONFLICT", str(d.get("detail"))[:80])

    # ---------- 7. 错误处理 ----------
    section("7. 错误处理")
    st, d = req("GET", "/qa-runs/r_not_exist/stream?lastSeq=0")
    check("不存在的 run 拉流返回 404", st == 404, f"HTTP {st}")
    st, d = req("POST", "/qa-runs/r_not_exist/cancel")
    check("取消不存在的 run 返回 404", st == 404, f"HTTP {st}")
    st, d = req("POST", "/qa-runs", {
        "userId": "2", "skillId": "no_such_skill",
        "messages": [{"role": "user", "content": "x"}],
    })
    check("非法 skill 返回 400", st == 400, f"HTTP {st}")
    st, d = req("POST", "/qa-runs", {"role": "STUDENT", "messages": []})
    check("缺 userId 返回 422", st == 422, f"HTTP {st}")

    # ---------- 8. 建流合一 ----------
    section("8. 建流合一接口（给 curl 联调用）")
    frames = read_sse("/internal/v1/agent/stream") if False else None
    body = json.dumps({
        "userId": "2", "role": "STUDENT", "courseId": "1",
        "messages": [{"role": "user", "content": "你好"}],
    }).encode()
    stream_headers = {"Content-Type": "application/json"}
    if INTERNAL_TOKEN:
        stream_headers["X-Internal-Token"] = INTERNAL_TOKEN
    r = urllib.request.Request(f"{BASE}/internal/v1/agent/stream", data=body,
                               headers=stream_headers, method="POST")
    got: list[str] = []
    with urllib.request.urlopen(r, timeout=40) as resp:
        for raw in resp:
            line = raw.decode("utf-8", errors="replace").strip()
            if line.startswith("event: "):
                got.append(line[7:])
    check("建流合一返回事件", len(got) > 0, str(got[:4]))
    check("建流合一有 run.start", "run.start" in got)
    check("建流合一有 run.end", "run.end" in got)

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
