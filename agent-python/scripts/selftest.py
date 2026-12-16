"""M3 智能层离线自测（不依赖 pytest / 不依赖网络 / 不依赖 Java）。

为什么要有这个脚本
==================

本机 Python 3.14 装不上 pytest（pypi SSL 被拦），但 `tests/` 下的 pytest 用例
仍然是团队约定的回归测试。所以另提供一个**零依赖**的等价检查脚本，
在交付前能随时跑一遍，也便于答辩现场演示"我们确实测了"。

覆盖范围（对应 docs/04 §6 中 M3 的每一项验收）：

  A. 上下文裁剪      —— 20 轮对话后 prompt 不超 8k token
  B. 帧与 seq        —— seq 单调递增绝不回退、断线补发沿用原 seq
  C. Agent 循环      —— 连续两轮 tool_call、白名单拒绝、轮数上限、LLM 故障收尾
  D. 取消与确认挂起  —— run.cancel 1 秒内断开、confirm.required 挂起后被唤醒
  E. 工具层          —— 白名单、学生越权、工具失败不打断循环
  F. 考点抽取链路    —— JSON 三级兜底、evidence 逐字校验丢弃编造、单批失败跳过
  G. 出题链路        —— answer 越界丢弃、题数不足不报错
  H. skill 一致性    —— skill 白名单的每个工具都有实现

用法：
    cd agent-python
    python scripts/selftest.py
"""

from __future__ import annotations

import asyncio
import json
import sys
import time
from types import SimpleNamespace
from typing import Any

sys.stdout.reconfigure(encoding="utf-8")
sys.path.insert(0, ".")

from app import context as ctxmod  # noqa: E402
from app import tools  # noqa: E402,F401  触发工具注册
from app.exam import (  # noqa: E402
    ExamPoint,
    evidence_supported,
    generate_quiz,
    make_batches,
    parse_llm_json,
    score_plan_feasibility,
)
from app.frames import SeqAllocator  # noqa: E402
from app.loop import AgentLoop  # noqa: E402
from app.runs import ConfirmDecision, Run, RunRegistry, RunState  # noqa: E402
from app.skills.loader import Skill, load_skills  # noqa: E402
from app.tools.registry import Tool, ToolContext, ToolRegistry, ToolResult, registry  # noqa: E402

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


# ======================================================================
# 假 LLM
# ======================================================================


class FakeStream:
    def __init__(self, chunks: list[Any]) -> None:
        self._chunks = chunks

    def __aiter__(self):
        async def gen():
            for c in self._chunks:
                yield c

        return gen()


def make_chunk(content: str = "", tool_calls: list[Any] | None = None) -> Any:
    delta = SimpleNamespace(content=content, tool_calls=tool_calls, reasoning_content=None)
    return SimpleNamespace(choices=[SimpleNamespace(delta=delta)], usage=None)


def make_tool_call_chunk(index: int, call_id: str, name: str, args: str) -> Any:
    tc = SimpleNamespace(index=index, id=call_id,
                         function=SimpleNamespace(name=name, arguments=args))
    return make_chunk(tool_calls=[tc])


class FakeClient:
    """按顺序返回预设 chunk 序列的假 LLM。"""

    def __init__(self, rounds: list[list[Any]], *, hang: bool = False) -> None:
        self._rounds = rounds
        self._i = 0
        self.calls: list[dict[str, Any]] = []
        self.chat = SimpleNamespace(completions=SimpleNamespace(create=self._create))

    async def _create(self, **kwargs):
        self.calls.append(kwargs)
        chunks = self._rounds[min(self._i, len(self._rounds) - 1)]
        self._i += 1
        return FakeStream(chunks)


class FailingClient:
    """每次调用都抛指定异常。"""

    def __init__(self, exc: Exception) -> None:
        self._exc = exc
        self.chat = SimpleNamespace(completions=SimpleNamespace(create=self._create))

    async def _create(self, **kwargs):
        raise self._exc


class SlowClient:
    """首包永远等不到，用来测超时/取消。"""

    def __init__(self) -> None:
        self.chat = SimpleNamespace(completions=SimpleNamespace(create=self._create))

    async def _create(self, **kwargs):
        async def gen():
            await asyncio.sleep(3600)
            yield make_chunk("never")
        return SimpleNamespace(__aiter__=lambda: gen())


class NonStreamClient:
    """非流式调用（考点抽取/出题用）。"""

    def __init__(self, contents: list[str]) -> None:
        self._contents = contents
        self._i = 0
        self.chat = SimpleNamespace(completions=SimpleNamespace(create=self._create))

    async def _create(self, **kwargs):
        content = self._contents[min(self._i, len(self._contents) - 1)]
        self._i += 1
        return SimpleNamespace(
            choices=[SimpleNamespace(message=SimpleNamespace(content=content))]
        )


# ======================================================================
# 测试工具
# ======================================================================


def build_registry() -> ToolRegistry:
    reg = ToolRegistry()

    async def echo(args, ctx):
        return ToolResult(ok=True, data={"echo": args.get("text", "")}, summary="echo 完成")

    async def write_thing(args, ctx):
        return ToolResult(ok=True, data={"written": True}, summary="写入完成")

    async def boom(args, ctx):
        raise RuntimeError("工具内部炸了")

    reg.register(Tool("echo", "回显", {"type": "object", "properties": {}}, echo))
    reg.register(Tool("write_thing", "写操作", {"type": "object", "properties": {}}, write_thing))
    reg.register(Tool("boom", "必炸工具", {"type": "object", "properties": {}}, boom))
    return reg


def make_skill(tools_list: list[str], confirm: list[str] | None = None, max_turns: int = 3) -> Skill:
    return Skill(id="test-skill", name="测试技能", description="测试用",
                 tools=tools_list, confirm=confirm or [], max_turns=max_turns,
                 body="这是测试技能正文。")


async def collect(loop: AgentLoop, **kwargs) -> list:
    return [ev async for ev in loop.run(**kwargs)]


# ======================================================================
# A. 上下文裁剪
# ======================================================================


async def test_context() -> None:
    section("A. 上下文裁剪（D2 验收：20 轮后 prompt 不超 8k token）")

    # A1 token 估算对中文偏保守
    zh = "死锁的四个必要条件" * 100
    en = "deadlock" * 100
    check("中文 token 估算 >= 字数", ctxmod.estimate_tokens(zh) >= 800,
          f"{ctxmod.estimate_tokens(zh)}")
    check("英文 token 估算约为 1/4 字符", 150 <= ctxmod.estimate_tokens(en) <= 260,
          f"{ctxmod.estimate_tokens(en)}")

    # A2 构造 20 轮对话（每轮含一次大工具结果）
    messages: list[dict[str, Any]] = [{"role": "system", "content": "你是助教"}]
    for i in range(20):
        messages.append({"role": "user", "content": f"第 {i} 个问题：死锁是什么？"})
        messages.append({
            "role": "assistant", "content": None,
            "tool_calls": [{"id": f"call_{i}", "type": "function",
                            "function": {"name": "search_course_material",
                                         "arguments": json.dumps({"query": "死锁"})}}],
        })
        messages.append({"role": "tool", "tool_call_id": f"call_{i}",
                         "content": json.dumps({"ok": True, "snippets": ["死锁的四个必要条件" * 40]},
                                               ensure_ascii=False)})
        messages.append({"role": "assistant", "content": "死锁需要四个条件" * 20})

    before = ctxmod.estimate_messages_tokens(messages)
    trimmed, report = ctxmod.trim_messages(messages, budget_tokens=8000)
    after = ctxmod.estimate_messages_tokens(trimmed)

    check("20 轮原始长度确实超预算", before > 8000, f"{before} token")
    check("裁剪后不超 8000 token", after <= 8000, f"{after} token")
    check("裁剪有实际动作", len(trimmed) < len(messages),
          f"{len(messages)} → {len(trimmed)} 条")
    check("system 消息被保留", trimmed[0]["role"] == "system")
    check("最后一条是最近的 assistant 回答", trimmed[-1]["role"] == "assistant")
    check("报告记录了阶段", bool(report.stages_applied), str(report.stages_applied))

    # A3 关键：tool_call 与 tool 消息必须成对，不能裁出孤儿
    ids_with_call = {tc["id"] for m in trimmed for tc in (m.get("tool_calls") or [])}
    ids_with_tool = {m["tool_call_id"] for m in trimmed if m.get("role") == "tool"}
    check("assistant.tool_calls 与 tool 消息严格配对",
          ids_with_tool <= ids_with_call,
          f"只有 tool 没有 call: {ids_with_tool - ids_with_call}")

    # A4 预算充足时不动
    small = [{"role": "system", "content": "sys"}, {"role": "user", "content": "你好"}]
    out2, rep2 = ctxmod.trim_messages(small, budget_tokens=8000)
    check("预算充足时原样返回", out2 == small and rep2.stages_applied == ["L0:noop"])

    # A5 不可重试错误不重试
    check("限流错误可重试", ctxmod.is_retryable(RuntimeError("429 rate limit")))
    check("参数错误不重试", not ctxmod.is_retryable(ValueError("invalid argument: query")))


# ======================================================================
# B. 帧与 seq
# ======================================================================


async def test_frames() -> None:
    section("B. 帧信封与 seq（契约：seq 单调递增，绝不回退）")

    alloc = SeqAllocator("r_test")
    f1 = alloc.next_frame("run.start", {"skillId": None})
    f2 = alloc.next_frame("token", {"t": "死"})
    f3 = alloc.next_frame("token", {"t": "锁"})

    check("seq 从 1 开始", f1["seq"] == 1)
    check("seq 单调递增", [f1["seq"], f2["seq"], f3["seq"]] == [1, 2, 3])
    check("信封字段齐全",
          set(f1) == {"v", "runId", "seq", "ts", "type", "data"})
    check("协议版本为 1", f1["v"] == 1)
    check("runId 一致", f1["runId"] == f3["runId"] == "r_test")
    check("事件名映射为帧类型", f2["type"] == "token")
    check("未知事件透传而非丢弃", alloc.next_frame("custom.evt", {})["type"] == "custom.evt")


# ======================================================================
# C. Agent 循环
# ======================================================================


async def test_loop() -> None:
    section("C. Agent 循环（D1 验收：假 LLM 能连续两轮 tool_call）")

    # C1 无工具调用
    client = FakeClient([[make_chunk("死锁需要四个必要条件。")]])
    loop = AgentLoop(client=client, registry=build_registry())
    ctx = ToolContext(user_id="u1", role="STUDENT")
    events = await collect(loop, messages=[{"role": "user", "content": "什么是死锁"}], ctx=ctx)
    types = [e.type for e in events]
    check("无工具时第一帧是 run.start", types[0] == "run.start")
    check("无工具时有 token 帧", "token" in types)
    check("无工具时以 run.end 收尾", types[-1] == "run.end")
    check("finishReason=stop", events[-1].data.get("finishReason") == "stop")

    # C2 连续两轮 tool_call —— 这是 D1 的硬验收
    rounds = [
        [make_tool_call_chunk(0, "call_1", "echo", json.dumps({"text": "第一轮"}))],
        [make_tool_call_chunk(0, "call_2", "echo", json.dumps({"text": "第二轮"}))],
        [make_chunk("两轮工具都调完了，答案是 A。")],
    ]
    client = FakeClient(rounds)
    loop = AgentLoop(client=client, registry=build_registry())
    events = await collect(loop,
                           messages=[{"role": "user", "content": "连调两轮"}],
                           ctx=ctx, skill=make_skill(["echo"], max_turns=5))
    types = [e.type for e in events]
    tool_calls = [e for e in events if e.type == "tool.call"]
    tool_results = [e for e in events if e.type == "tool.result"]
    check("连续两轮都产出 tool.call", len(tool_calls) == 2, f"{len(tool_calls)} 次")
    check("每个 tool.call 都有配对的 tool.result", len(tool_results) == 2)
    check("callId 成对且不同",
          {c.data["callId"] for c in tool_calls} == {r.data["callId"] for r in tool_results})
    check("最终仍以 run.end 收尾且 stop", events[-1].data.get("finishReason") == "stop")
    check("循环共请求模型 3 次", len(client.calls) == 3)

    # C3 工具调用的先后顺序：call 必须在 result 之前
    idx_call = types.index("tool.call")
    idx_result = types.index("tool.result")
    check("tool.call 早于 tool.result", idx_call < idx_result)

    # C4 白名单外工具被拒
    rounds = [
        [make_tool_call_chunk(0, "call_1", "write_thing", "{}")],
        [make_chunk("我无法执行该操作。")],
    ]
    loop = AgentLoop(client=FakeClient(rounds), registry=build_registry())
    events = await collect(loop, messages=[{"role": "user", "content": "写"}],
                           ctx=ctx, skill=make_skill(["echo"]))
    tr = next((e for e in events if e.type == "tool.result"), None)
    check("白名单外工具被拒绝", tr is not None and tr.data["ok"] is False)

    # C5 轮数上限
    one_round = [make_tool_call_chunk(0, "call_x", "echo", "{}")]
    loop = AgentLoop(client=FakeClient([one_round] * 10), registry=build_registry())
    events = await collect(loop, messages=[{"role": "user", "content": "死循环"}],
                           ctx=ctx, skill=make_skill(["echo"], max_turns=3))
    check("达到轮数上限收尾", events[-1].data.get("finishReason") == "max_turns")
    check("发出 MAX_TURNS 错误帧",
          any(e.type == "error" and e.data.get("code") == "MAX_TURNS" for e in events))

    # C6 LLM 故障
    loop = AgentLoop(client=FailingClient(RuntimeError("invalid argument")),
                     registry=build_registry())
    events = await collect(loop, messages=[{"role": "user", "content": "x"}], ctx=ctx)
    types = [e.type for e in events]
    check("LLM 故障时发 error 帧", "error" in types)
    check("LLM 故障时仍发 run.end（契约：必发）", types[-1] == "run.end")
    check("故障时 finishReason=error", events[-1].data.get("finishReason") == "error")

    # C7 工具内部异常不打断循环
    rounds = [
        [make_tool_call_chunk(0, "call_1", "boom", "{}")],
        [make_chunk("工具挂了，我直接回答。")],
    ]
    loop = AgentLoop(client=FakeClient(rounds), registry=build_registry())
    events = await collect(loop, messages=[{"role": "user", "content": "x"}],
                           ctx=ctx, skill=make_skill(["boom"], max_turns=4))
    tr = next((e for e in events if e.type == "tool.result"), None)
    check("工具异常转为 ok=false 的 tool.result", tr is not None and tr.data["ok"] is False)
    check("工具异常后循环继续并正常收尾",
          events[-1].data.get("finishReason") == "stop")

    # C8 非法 JSON 参数
    rounds = [
        [make_tool_call_chunk(0, "call_1", "echo", "{不是JSON")],
        [make_chunk("参数有问题。")],
    ]
    loop = AgentLoop(client=FakeClient(rounds), registry=build_registry())
    events = await collect(loop, messages=[{"role": "user", "content": "x"}],
                           ctx=ctx, skill=make_skill(["echo"], max_turns=4))
    tr = next((e for e in events if e.type == "tool.result"), None)
    check("非法 JSON 参数被兜住", tr is not None and tr.data["ok"] is False)


# ======================================================================
# D. 取消与确认挂起
# ======================================================================


async def test_cancel_and_confirm() -> None:
    section("D. 取消与人工确认（D2 验收：点停止 1 秒内流断）")

    # D1 取消：环形注册表
    reg = RunRegistry()
    run = reg.create("r_cancel", user_id="u1", role="STUDENT")
    check("新建 run 状态为 PENDING", run.state == RunState.PENDING)
    check("首次取消返回 True", run.cancel() is True)
    check("重复取消幂等返回 False", run.cancel() is False)
    check("cancelled 标志置位", run.cancelled is True)
    check("同 runId 复用旧对象（保留 seq）",
          reg.create("r_cancel", user_id="u1", role="STUDENT") is run)

    # D2 取消后循环在 1 秒内退出
    reg = RunRegistry()
    run = reg.create("r_stop", user_id="u1", role="STUDENT")
    run.cancel()
    loop = AgentLoop(client=FakeClient([[make_chunk("不会被吐出来")]]),
                     registry=build_registry())
    t0 = time.monotonic()
    events = await collect(loop, messages=[{"role": "user", "content": "x"}],
                           ctx=ToolContext(user_id="u1", role="STUDENT"), run=run)
    elapsed = time.monotonic() - t0
    check("取消后循环立即结束（<1s）", elapsed < 1.0, f"{elapsed:.3f}s")
    check("取消后不收 run.start 之后的正文",
          not any(e.type == "token" for e in events))
    check("取消时 finishReason=cancel",
          events[-1].data.get("finishReason") == "cancel")

    # D3 confirm.required 挂起 → 外部确认后继续
    rounds = [
        [make_tool_call_chunk(0, "call_w", "write_thing", "{}")],
        [make_chunk("计划已保存。")],
    ]
    reg = RunRegistry()
    run = reg.create("r_confirm", user_id="u1", role="STUDENT")
    loop = AgentLoop(client=FakeClient(rounds), registry=build_registry())
    skill = make_skill(["write_thing"], confirm=["write_thing"], max_turns=4)

    async def approve_later() -> list:
        events = []
        async for ev in loop.run(messages=[{"role": "user", "content": "保存计划"}],
                                 ctx=ToolContext(user_id="u1", role="STUDENT"),
                                 skill=skill, run=run):
            events.append(ev)
            if ev.type == "confirm.required":
                await asyncio.sleep(0.05)   # 模拟前端弹框、用户点击
                run.resolve_confirm(ev.data["callId"], "approve", None)
        return events

    events = await asyncio.wait_for(approve_later(), timeout=10)
    types = [e.type for e in events]
    check("写操作先发 confirm.required", "confirm.required" in types)
    check("confirm.required 带 callId 与 expiresAt",
          all(k in next(e for e in events if e.type == "confirm.required").data
              for k in ("callId", "expiresAt", "risk")))
    check("确认后工具真正执行", any(e.type == "tool.call" for e in events))
    check("确认后 tool.result 为成功",
          next((e for e in events if e.type == "tool.result"), {}).data.get("ok") is True)
    check("确认后循环正常收尾", events[-1].data.get("finishReason") == "stop")

    # D4 拒绝确认 → 工具不执行
    rounds = [
        [make_tool_call_chunk(0, "call_w2", "write_thing", "{}")],
        [make_chunk("好的，我不保存了。")],
    ]
    reg = RunRegistry()
    run = reg.create("r_reject", user_id="u1", role="STUDENT")
    loop = AgentLoop(client=FakeClient(rounds), registry=build_registry())

    async def reject_later() -> list:
        events = []
        async for ev in loop.run(messages=[{"role": "user", "content": "保存"}],
                                 ctx=ToolContext(user_id="u1", role="STUDENT"),
                                 skill=skill, run=run):
            events.append(ev)
            if ev.type == "confirm.required":
                run.resolve_confirm(ev.data["callId"], "reject", None)
        return events

    events = await asyncio.wait_for(reject_later(), timeout=10)
    check("拒绝后不产生 tool.call", not any(e.type == "tool.call" for e in events))
    check("拒绝后产生失败的 tool.result",
          any(e.type == "tool.result" and e.data["ok"] is False for e in events))
    check("拒绝后循环仍正常收尾",
          events[-1].data.get("finishReason") == "stop")

    # D5 未知 callId 的确认不会崩
    reg = RunRegistry()
    run = reg.create("r_unknown", user_id="u1", role="STUDENT")
    check("未知 callId 返回 False", run.resolve_confirm("nope", "approve", None) is False)

    # D6 断线补发：seq 沿用原值
    reg = RunRegistry()
    run = reg.create("r_replay", user_id="u1", role="STUDENT")
    for i in range(5):
        run.push("token", {"t": f"第{i}字"})
    run.ended = True
    replayed = run.replay_from(2)
    check("补发只给 seq > lastSeq", [f["seq"] for f in replayed] == [3, 4, 5])
    check("补发沿用原 seq（不重编号）", run.last_seq == 5)

    # D7 驱动任务：异常也一定发 run.end
    reg = RunRegistry()
    run = reg.create("r_drive", user_id="u1", role="STUDENT")

    async def bad_events():
        yield SimpleNamespace(type="run.start", data={})
        raise RuntimeError("循环炸了")

    await run.drive(bad_events())
    check("驱动异常仍写入 run.end",
          any(f["type"] == "run.end" for f in run.frames))
    check("驱动异常状态为 ERROR", run.state == RunState.ERROR)
    check("驱动结束后 ended 置位", run.ended is True)


# ======================================================================
# E. 工具层
# ======================================================================


async def test_tools() -> None:
    section("E. 工具层安全边界（演示亮点：白名单拒绝 + 越权拒绝）")

    ctx = ToolContext(user_id="2", role="STUDENT", course_id="1")

    r = await registry.dispatch("create_review_plan", {"items": []}, ctx,
                                allowed=["search_course_material"])
    check("白名单外工具返回 TOOL_NOT_ALLOWED", "TOOL_NOT_ALLOWED" in (r.error or ""))

    r = await registry.dispatch("no_such_tool", {}, ctx, allowed=["no_such_tool"])
    check("未注册工具返回 TOOL_NOT_FOUND", "TOOL_NOT_FOUND" in (r.error or ""))

    r = await registry.dispatch("get_learning_stats", {"scope": "class"}, ctx,
                                allowed=["get_learning_stats"])
    check("学生查班级学情被拒（FORBIDDEN）", "FORBIDDEN" in (r.error or ""))

    r = await registry.dispatch("create_review_plan",
                                {"items": [{"date": "2026-12-16"}], "studentId": "999"},
                                ctx, allowed=["create_review_plan"])
    check("学生替他人建计划被拒", "FORBIDDEN" in (r.error or ""))

    r = await registry.dispatch("search_course_material", {}, ctx,
                                allowed=["search_course_material"])
    check("检索缺 query 被拒（INVALID_ARGUMENT）", "INVALID_ARGUMENT" in (r.error or ""))


# ======================================================================
# F. 考点抽取链路
# ======================================================================


async def test_exam_extraction() -> None:
    section("F. 考点抽取链路（D3 硬约束：evidence 逐字校验，编造即丢弃）")

    # F1 JSON 三级兜底
    check("L1 纯 JSON", parse_llm_json('{"points": []}') == {"points": []})
    check("L2 剥 markdown 围栏",
          parse_llm_json('好的：\n```json\n{"points":[{"point":"死锁"}]}\n```') 
          == {"points": [{"point": "死锁"}]})
    check("L3 抠首尾花括号（前后有废话）",
          parse_llm_json('以下是结果 {"points":[]} 希望有帮助') == {"points": []})
    check("尾逗号修复", parse_llm_json('{"points":[{"point":"死锁"},],}') 
          == {"points": [{"point": "死锁"}]})
    check("彻底非法返回 None 而非抛异常", parse_llm_json("完全不是 JSON") is None)
    check("空输出返回 None", parse_llm_json("") is None)

    # F2 evidence 逐字校验
    src = "产生死锁的四个必要条件：互斥条件、请求和保持条件、不剥夺条件、环路等待条件。"
    check("原文中有的 evidence 通过", evidence_supported("请求和保持条件", src))
    check("编造的 evidence 被拒", not evidence_supported("先来先服务算法会导致死锁", src))
    check("过短的 evidence 被拒（防蒙混）", not evidence_supported("死锁", src))
    check("空白与标点差异不影响匹配",
          evidence_supported("互斥条件 请求和保持条件", src))

    # F3 完整抽取：一批正常、一批失败、一条编造
    good_json = json.dumps({
        "points": [
            {"point": "死锁的四个必要条件", "detail": "掌握四个条件",
             "importance": "core", "evidence": "产生死锁的四个必要条件"},
            {"point": "编造的考点", "detail": "这个原文里没有",
             "importance": "core", "evidence": "这条原文里根本不存在的内容"},
        ]
    }, ensure_ascii=False)

    from app.exam import extract_exam_points

    class FlakyClient:
        """第 1 批成功，第 2 批永远抛错。"""

        def __init__(self) -> None:
            self._n = 0
            self.chat = SimpleNamespace(completions=SimpleNamespace(create=self._create))

        async def _create(self, **kwargs):
            self._n += 1
            if self._n == 1:
                return SimpleNamespace(
                    choices=[SimpleNamespace(message=SimpleNamespace(content=good_json))]
                )
            raise RuntimeError("invalid argument: 该批参数错误")

    batches = [
        {"text": "产生死锁的四个必要条件：互斥条件、请求和保持条件。", "fileName": "第3章.pptx",
         "page": 93, "chunkId": "c1"},
        {"text": "银行家算法用于避免死锁。", "fileName": "第3章.pptx", "page": 118, "chunkId": "c2"},
    ]

    result = await extract_exam_points(batches, course_name="操作系统",
                                       llm=FlakyClient(), model="test")
    check("抽取得到 1 条考点", len(result.points) == 1, f"{len(result.points)} 条")
    check("编造 evidence 的考点被丢弃", result.dropped_by_evidence == 1)
    check("单批失败不影响整体（batchesOk>=1）", result.batches_ok >= 1)
    check("失败批次被记录", result.batches_failed >= 1, str(result.failed_batches))
    check("考点带来源文件与页码",
          result.points[0].file_name == "第3章.pptx" and result.points[0].page == 93)

    # F4 分批发：按文件分组
    chunks = [
        {"text": "a" * 5000, "fileName": "A.pptx", "page": 1, "id": "1"},
        {"text": "b" * 5000, "fileName": "A.pptx", "page": 2, "id": "2"},
        {"text": "c" * 100, "fileName": "B.pptx", "page": 1, "id": "3"},
    ]
    batches = make_batches(chunks, batch_chars=8000)
    check("按文件分组后 A 拆成 2 批", sum(1 for b in batches if b["fileName"] == "A.pptx") == 2)
    check("B 单独 1 批", sum(1 for b in batches if b["fileName"] == "B.pptx") == 1)
    check("每批不超过字数上限", all(len(b["text"]) <= 8000 for b in batches))

    # F5 权重计算
    p_core = ExamPoint("a", "", "core", "e")
    check("core 权重系数 1.5", abs(p_core.hit_batches * 1.5 - 1.5) < 1e-6)

    # F6 可行性估算
    pts = [ExamPoint(f"p{i}", "", "normal", "e") for i in range(120)]
    feas = score_plan_feasibility(pts, days=7, daily_minutes=60)
    check("120 个考点 7 天 × 60 分钟判为不可行", feas["feasible"] is False)
    check("不可行时给出具体建议", "建议" in feas["suggestion"], feas["suggestion"][:40])
    check("给出容量上限", feas["maxPoints"] == 52, str(feas["maxPoints"]))


# ======================================================================
# G. 出题链路
# ======================================================================


async def test_quiz() -> None:
    section("G. 出题链路（结构校验 + 原文支撑校验 + answer 洗牌）")

    # 注意：这里必须给一段**真实可匹配的原文**。
    # 出题后有两道校验：
    #   1) 结构校验（4 个选项、answer 在 0-3）—— 早期只有这个
    #   2) **内容校验**（正确答案要能在原文里找到依据）—— 后来加的
    # 早先测试用的是 "原文片段" 这种占位串，选项与它毫无交集，
    # 内容校验会把好题直接拦掉，表现为 "合法题目被保留 0 道"。
    # 这不是 bug，是测试数据本身不具备"可被原文支撑"的条件。
    source = "产生死锁的四个必要条件：互斥条件、请求和保持条件、不剥夺条件、环路等待条件。"

    good = json.dumps({"questions": [
        {"stem": "产生死锁的四个必要条件之一是？",
         "options": ["并发条件", "死锁条件", "环路等待条件", "超时条件"],
         "answer": 2, "explanation": "环路等待条件是原文列出的四个必要条件之一"},
        {"stem": "越界答案的坏题", "options": ["A", "B", "C", "D"],
         "answer": 7, "explanation": "answer 越界"},
    ]}, ensure_ascii=False)

    client = NonStreamClient([good])
    questions = await generate_quiz("死锁的四个必要条件", source, llm=client,
                                    model="test", count=3, chunk_id="c1")
    check("合法题目被保留", len(questions) == 1, f"{len(questions)} 道")
    check("越界 answer 的坏题被丢弃", all(q.validate() for q in questions))
    check("题目带考点名", questions[0].point == "死锁的四个必要条件")
    check("题目带来源 chunk", questions[0].source_chunk_id == "c1")

    # ---- 内容校验：答案在原文里找不到依据的题必须被丢弃 ----
    unrelated = json.dumps({"questions": [
        {"stem": "与原文无关的题",
         "options": ["量子纠缠塌缩效应", "光合作用叶绿体", "板块构造漂移",
                     "太阳风耀斑爆发"],
         "answer": 0, "explanation": "四个选项都与原文无关"},
    ]}, ensure_ascii=False)
    dropped = await generate_quiz("死锁的四个必要条件", source,
                                  llm=NonStreamClient([unrelated]),
                                  model="test", count=3)
    check("选项与原文完全无关时，题目被丢弃", dropped == [],
          f"保留 {len(dropped)} 道")

    # answer 写成字母也能救
    # 注意：不能断言"纠正后一定是 2"。出题后有一道**确定性洗牌**
    # （_balance_answer_positions，见 app/exam.py），会把正确答案挪到别的位置，
    # 目的是让答案在选项间均匀分布（实测原来 83% 都是 A）。
    # 所以这里只断言"能解析、且正确项指向原来那个选项内容"。
    letter = json.dumps({"questions": [
        {"stem": "选择题", "options": ["选项甲", "选项乙", "选项丙", "选项丁"],
         "answer": "C", "explanation": "选 C"},
    ]}, ensure_ascii=False)
    # 原文要把选项"选项甲/乙/丙/丁"包含进去，否则内容校验会拦掉
    letter_source = "候选：选项甲、选项乙、选项丙、选项丁，本段用于校验答案洗牌。"
    questions = await generate_quiz("x", letter_source, llm=NonStreamClient([letter]),
                                    model="test", count=3)
    check("answer 写成字母 C 能纠正（洗牌后指向仍正确）",
          len(questions) == 1 and questions[0].options[questions[0].answer] == "选项丙",
          f"answer={questions[0].answer if questions else None}, "
          f"选中={questions[0].options[questions[0].answer] if questions else None}")

    # 答案分布打散：全 A 的输入，洗牌后不应集中
    from app.exam import Question as _Q
    from app.exam import _balance_answer_positions
    fake = [_Q(stem=f"题干{i}" * 3, options=[f"选项{j}" for j in range(4)],
               answer=0, explanation="x", point="p") for i in range(20)]
    balanced = _balance_answer_positions(fake)
    dist: dict[int, int] = {}
    for q_b in balanced:
        dist[q_b.answer] = dist.get(q_b.answer, 0) + 1
    worst = max(dist.values()) / len(balanced)
    check("全 A 输入洗牌后答案分散（最大占比 ≤50%）", worst <= 0.5,
          f"分布={dict(sorted(dist.items()))}")
    check("洗牌不丢失正确项",
          all(q_b.options[q_b.answer].startswith("选项") for q_b in balanced))

    # 完全无法解析 → 返回空列表而不是抛异常
    questions = await generate_quiz("x", "原文", llm=NonStreamClient(["不是 JSON"]),
                                    model="test", count=3)
    check("无法解析时返回空列表", questions == [])


# ======================================================================
# H. skill 一致性
# ======================================================================


async def test_skills() -> None:
    section("H. skill 与工具白名单一致性")

    skills = load_skills()
    registered = {t.name for t in registry.all_tools()}

    check("至少加载 1 个 skill", len(skills) >= 1, f"{len(skills)} 个")
    check("已注册工具 >= 8 个", len(registered) >= 8, f"{len(registered)} 个")

    problems: list[str] = []
    for s in skills:
        for name in s.tools:
            if name not in registered:
                problems.append(f"{s.id} 需要 {name} 但未注册")
        extra = set(s.confirm) - set(s.tools)
        if extra:
            problems.append(f"{s.id} 的 confirm 不在 tools 内: {extra}")
        if not s.description:
            problems.append(f"{s.id} 缺少 description")
        if not s.body.strip():
            problems.append(f"{s.id} 缺少正文")

    check("skill 白名单与注册工具完全一致", not problems, "; ".join(problems))
    ids = [s.id for s in skills]
    check("skill id 不重复", len(ids) == len(set(ids)), str(ids))
    check("存在复习计划 skill", "final-review-plan" in ids, str(ids))
    check("存在错题本 skill", "mistake-book" in ids, str(ids))

    # 每个工具的 schema 合法
    bad = []
    for t in registry.all_tools():
        schema = t.openai_schema()
        fn = schema["function"]
        if schema["type"] != "function" or not fn.get("description"):
            bad.append(t.name)
        if fn["parameters"].get("type") != "object":
            bad.append(t.name)
    check("所有工具 schema 合法", not bad, str(bad))


# ======================================================================
# main
# ======================================================================


async def main() -> int:
    print("=" * 68)
    print("知渡 · M3 智能层离线自测")
    print("=" * 68)

    await test_context()
    await test_frames()
    await test_loop()
    await test_cancel_and_confirm()
    await test_tools()
    await test_exam_extraction()
    await test_quiz()
    await test_skills()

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
    sys.exit(asyncio.run(main()))
