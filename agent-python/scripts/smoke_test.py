"""端到端验证：不依赖真实 LLM，检查服务装配是否正确。

检查项：
  1. 所有 HTTP 端点可用
  2. skill 白名单与工具注册一致
  3. SSE 端点能正常建流（无 LLM Key 时应返回 error 帧而不是 500）

用法：先启动 uvicorn，再跑本脚本。
"""

from __future__ import annotations

import json
import sys
import urllib.request

sys.stdout.reconfigure(encoding="utf-8")

BASE = "http://127.0.0.1:8090"
ok = True


def get(path: str):
    with urllib.request.urlopen(f"{BASE}{path}", timeout=10) as r:
        return json.loads(r.read().decode("utf-8"))


def check(label: str, cond: bool, detail: str = "") -> None:
    global ok
    mark = "✓" if cond else "✗"
    print(f"  {mark} {label}" + (f"  {detail}" if detail else ""))
    if not cond:
        ok = False


print("=== 1. 探针 ===")
p = get("/api/v1/agent/ping")
check("ping 返回 ok", p.get("ok") is True)
check("service 名称正确", p.get("service") == "agent-python")

print("\n=== 2. 工具注册 ===")
tools = get("/api/v1/agent/tools")["items"]
names = {t["name"] for t in tools}
check("工具数量 >= 5", len(tools) >= 5, f"实际 {len(tools)}")
for expect in [
    "search_course_material",
    "get_course_outline",
    "list_assignments",
    "get_learning_stats",
    "create_review_plan",
]:
    check(f"已注册 {expect}", expect in names)

print("\n=== 3. skill 与白名单一致性 ===")
skills = get("/api/v1/agent/skills")["items"]
check("至少 1 个 skill", len(skills) >= 1)
for s in skills:
    missing = set(s["tools"]) - names
    check(f"{s['id']} 的工具全部有实现", not missing, f"缺失 {missing}" if missing else "")

print("\n=== 4. SSE 端点（无 LLM Key，应返回 error 帧而非 500）===")


def sse_check():
    body = json.dumps(
        {
            "userId": "u_test",
            "role": "STUDENT",
            "courseId": "1",
            "skillId": None,
            "messages": [{"role": "user", "content": "你好"}],
        }
    ).encode("utf-8")
    req = urllib.request.Request(
        f"{BASE}/internal/v1/agent/stream",
        data=body,
        headers={"Content-Type": "application/json"},
        method="POST",
    )
    with urllib.request.urlopen(req, timeout=30) as r:
        raw = r.read().decode("utf-8", errors="replace")
    events = [ln[7:] for ln in raw.splitlines() if ln.startswith("event: ")]
    return events, raw


try:
    events, raw = sse_check()
    check("SSE 返回了事件", len(events) > 0, f"事件: {events[:5]}")
    check("有 run.start 帧", "run.start" in events)
    check("有 run.end 帧（收尾完整）", "run.end" in events)
    if "error" in events:
        print("    （无 Key 环境下出现 error 帧属预期）")
except Exception as e:  # noqa: BLE001
    check("SSE 端点可用", False, str(e))

print("\n=== 5. 非法 skill ===")
try:
    body = json.dumps(
        {"userId": "u", "role": "STUDENT", "skillId": "no_such_skill", "messages": []}
    ).encode()
    req = urllib.request.Request(
        f"{BASE}/internal/v1/agent/stream",
        data=body,
        headers={"Content-Type": "application/json"},
        method="POST",
    )
    urllib.request.urlopen(req, timeout=10)
    check("非法 skill 被拒绝", False, "居然返回 200")
except urllib.error.HTTPError as e:
    check("非法 skill 返回 4xx", 400 <= e.code < 500, f"HTTP {e.code}")
except Exception as e:  # noqa: BLE001
    check("非法 skill 被拒绝", False, str(e))

print("\n" + ("=== 全部通过 ===" if ok else "=== 存在失败项 ==="))
sys.exit(0 if ok else 1)
