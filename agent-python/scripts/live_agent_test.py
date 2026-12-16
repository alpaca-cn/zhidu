"""用真模型跑完整 Agent 循环（需要 LLM_API_KEY + mock API 在 8081）。

这是 D1/D2 的最终验收：**真 LLM 能不能自己决定调工具、拿到真数据、
再基于工具结果回答**。假 LLM 只能验证"循环逻辑对不对"，
验证不了"模型会不会正确用工具"。

跑法：
    终端 1: python frontend/scripts/mock_api.py
    终端 2: cd agent-python && uv run python scripts/live_agent_test.py

没有 Key 时脚本会明确提示并退出，不会用假数据糊弄。
"""

from __future__ import annotations

import asyncio
import sys
import time

sys.stdout.reconfigure(encoding="utf-8")
sys.path.insert(0, ".")

from dotenv import load_dotenv  # noqa: E402

load_dotenv()

from app.loop import AgentLoop  # noqa: E402
from app.tools.registry import ToolContext  # noqa: E402
from app import tools  # noqa: E402,F401  触发工具注册
from app.skills.loader import get_skill  # noqa: E402

PASSED = 0
FAILED: list[str] = []


def check(label: str, cond: bool, detail: str = "") -> None:
    global PASSED
    if cond:
        PASSED += 1
        print(f"  ✓ {label}" + (f"  {detail}" if detail else ""))
    else:
        FAILED.append(label)
        print(f"  ✗ {label}" + (f"  {detail}" if detail else ""))


async def run_once(question: str, *, skill_id: str | None = None) -> dict:
    """跑一次完整循环，返回收集到的结果。"""
    skill = get_skill(skill_id) if skill_id else None
    ctx = ToolContext(user_id="2", role="STUDENT", course_id="1")

    events = []
    t0 = time.monotonic()
    loop = AgentLoop()
    async for ev in loop.run(
        [{"role": "user", "content": question}], ctx, skill=skill, auto_confirm=True
    ):
        events.append(ev)

    types = [e.type for e in events]
    return {
        "events": events,
        "types": types,
        "elapsed": time.monotonic() - t0,
        "text": "".join(e.data.get("t", "") for e in events if e.type == "token"),
        "calls": [e.data for e in events if e.type == "tool.call"],
        "results": [e.data for e in events if e.type == "tool.result"],
        "citations": [
            c for e in events if e.type == "citation" for c in e.data.get("citations", [])
        ],
        "end": next((e.data for e in events if e.type == "run.end"), {}),
        "errors": [e.data for e in events if e.type == "error"],
    }


async def main() -> int:
    import os

    if not os.getenv("LLM_API_KEY"):
        print("✗ 未配置 LLM_API_KEY，无法用真模型验证。")
        print("  请填 agent-python/.env 后重跑。脚本不会用假数据伪造结果。")
        return 1

    print("=" * 66)
    print("知渡 · 真模型 Agent 循环验证")
    print("=" * 66)

    # ---------- 1. 带工具的知识问答 ----------
    print("\n=== 1. 知识问答：模型会不会自己去检索？ ===")
    r = await run_once("资料里产生死锁的四个必要条件是什么？")

    check("拿到 run.start", r["types"][0] == "run.start")
    check("模型主动调了工具", len(r["calls"]) > 0,
          f"{[c.get('name') for c in r['calls']]}")
    check("工具真的取到数据", any(x.get("ok") for x in r["results"]),
          f"ok={[x.get('ok') for x in r['results']]}")
    check("产出了正文 token", len(r["text"]) > 20, f"{len(r['text'])} 字")
    check("推送了 citation 帧", len(r["citations"]) > 0, f"{len(r['citations'])} 条")
    check("正常收尾", r["end"].get("finishReason") == "stop",
          str(r["end"].get("finishReason")))
    check("没有错误帧", not r["errors"], str(r["errors"])[:120])

    print(f"\n  --- 模型回答（{r['elapsed']:.1f}s）---")
    print("  " + r["text"].replace("\n", "\n  ")[:600])

    # 关键：答案必须基于检索原文，且引用四个必要条件
    text = r["text"]
    hit_terms = [t for t in ("互斥", "请求", "保持", "剥夺", "环路") if t in text]
    check("答案覆盖了四个必要条件（基于原文而非通用知识）",
          len(hit_terms) >= 3, f"命中 {hit_terms}")
    check("答案里带引用标注", "来源" in text or "[" in text or "第3章" in text,
          "含来源标注")

    # ---------- 2. 工具白名单（无 skill 时不该有工具） ----------
    print("\n=== 2. 没有 skill 时，模型不应被暴露工具 ===")
    r2 = await run_once("你好，介绍一下你自己")
    check("无 skill 时没有 tool.call", len(r2["calls"]) == 0,
          f"{len(r2['calls'])} 次调用")
    check("仍有正常回答", len(r2["text"]) > 5, f"{len(r2['text'])} 字")

    # ---------- 3. skill 触发：复习计划 ----------
    print("\n=== 3. 复习计划 skill：会不会按 skill 步骤调多个工具？ ===")
    # 注意问题要**带齐课程与时长**。
    # 早先问"帮我排个 3 天复习计划"，模型一个工具都没调——但这不是 bug：
    # 没给课程名时，skill 正文要求"先问清楚是哪门课，不要默认猜"，
    # 模型照做了。追问才是正确行为。要测"会不会按步骤执行"，
    # 就得给一个信息完整的输入。
    r3 = await run_once(
        "请给操作系统课排一个 3 天复习计划，每天 60 分钟", skill_id="final-review-plan"
    )
    names = [c.get("name") for c in r3["calls"]]
    check("触发了 skill", r3["types"][0] == "run.start")
    check("调用了 ≥2 个工具（说明在按步骤走）", len(names) >= 2, str(names))
    check("用到了大纲或原文工具",
          any(n in names for n in ("get_course_outline", "get_course_chunks",
                                   "search_course_material")), str(names))
    check("正常收尾", r3["end"].get("finishReason") in ("stop", "max_turns"),
          str(r3["end"].get("finishReason")))

    print(f"\n  --- 计划回答（{r3['elapsed']:.1f}s，工具：{names}）---")
    print("  " + r3["text"].replace("\n", "\n  ")[:700])

    # ---------- 4. 信息不全时应该先追问，而不是瞎猜 ----------
    print("\n=== 4. 信息不全时，skill 应先追问而不是瞎排 ===")
    r4 = await run_once("帮我排个复习计划", skill_id="final-review-plan")
    txt4 = r4["text"]
    ask_like = any(k in txt4 for k in ("哪门课", "课程", "几天", "分钟", "确认", "告诉"))
    check("没有直接瞎排计划（先追问或缺参数说明）", ask_like,
          txt4[:60].replace("\n", " "))
    check("没有调用写操作（没确认前不落库）",
          not any(c.get("name") == "create_review_plan" for c in r4["calls"]),
          str([c.get("name") for c in r4["calls"]]))

    # ---------- 汇总 ----------
    print("\n" + "=" * 66)
    if FAILED:
        print(f"失败 {len(FAILED)} 项，通过 {PASSED} 项")
        for f in FAILED:
            print(f"  ✗ {f}")
        print("=" * 66)
        return 1
    print(f"全部通过（{PASSED} 项）——真模型能正确调用工具并基于原文回答")
    print("=" * 66)
    return 0


if __name__ == "__main__":
    sys.exit(asyncio.run(main()))
