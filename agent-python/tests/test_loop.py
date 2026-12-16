"""Agent 循环的单元测试（不依赖真实 LLM 与 Java）。

用假的 AsyncOpenAI 客户端模拟模型返回，验证：
  1. 无工具调用时正确收尾
  2. **连续两轮**工具调用后能继续生成回答（D1 硬验收）
  3. 白名单外的工具被拒绝
  4. 达到最大轮数时强制收尾
  5. 工具失败不打断循环
  6. 上下文裁剪后仍保持 tool_call / tool 消息配对
"""

from __future__ import annotations

import asyncio
import json
from types import SimpleNamespace
from typing import Any

import pytest

from app import context as ctxmod
from app.loop import AgentLoop
from app.skills.loader import Skill
from app.tools.registry import Tool, ToolContext, ToolRegistry, ToolResult


# ---------- 假 LLM ----------


class FakeStream:
    """模拟 chat.completions.create(stream=True) 返回的异步迭代器。"""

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
    tc = SimpleNamespace(
        index=index,
        id=call_id,
        function=SimpleNamespace(name=name, arguments=args),
    )
    return make_chunk(tool_calls=[tc])


class FakeClient:
    """按顺序返回预设的 chunk 序列。"""

    def __init__(self, rounds: list[list[Any]]) -> None:
        self._rounds = rounds
        self._i = 0
        self.calls: list[dict[str, Any]] = []
        self.chat = SimpleNamespace(completions=SimpleNamespace(create=self._create))

    async def _create(self, **kwargs):
        self.calls.append(kwargs)
        chunks = self._rounds[min(self._i, len(self._rounds) - 1)]
        self._i += 1
        return FakeStream(chunks)


# ---------- 测试用工具 ----------


def build_registry() -> ToolRegistry:
    reg = ToolRegistry()

    async def echo_handler(args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        return ToolResult(ok=True, data={"echo": args.get("text", "")}, summary="echo 完成")

    reg.register(
        Tool(
            name="echo",
            description="回显文本",
            parameters={
                "type": "object",
                "properties": {"text": {"type": "string"}},
                "required": ["text"],
            },
            handler=echo_handler,
        )
    )

    async def write_handler(args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        return ToolResult(ok=True, data={"written": True}, summary="写入完成")

    reg.register(
        Tool(
            name="write_thing",
            description="写操作",
            parameters={"type": "object", "properties": {}},
            handler=write_handler,
        )
    )

    async def boom_handler(args: dict[str, Any], ctx: ToolContext) -> ToolResult:
        raise RuntimeError("工具内部炸了")

    reg.register(
        Tool(
            name="boom",
            description="必炸的工具",
            parameters={"type": "object", "properties": {}},
            handler=boom_handler,
        )
    )
    return reg


def make_skill(tools: list[str], confirm: list[str] | None = None, max_turns: int = 3) -> Skill:
    return Skill(
        id="test-skill",
        name="测试技能",
        description="用于测试",
        tools=tools,
        confirm=confirm or [],
        max_turns=max_turns,
        body="这是测试技能正文。",
    )


async def collect(loop: AgentLoop, **kwargs) -> list:
    events = []
    async for ev in loop.run(**kwargs):
        events.append(ev)
    return events


# ---------- 测试 ----------


@pytest.mark.asyncio
async def test_plain_answer_without_tools():
    client = FakeClient([[make_chunk("死锁需要满足四个必要条件。")]])
    loop = AgentLoop(client=client, registry=build_registry())
    ctx = ToolContext(user_id="u1", role="STUDENT")

    events = await collect(loop, messages=[{"role": "user", "content": "什么是死锁"}], ctx=ctx)

    types = [e.type for e in events]
    assert types[0] == "run.start"
    assert "token" in types
    assert types[-1] == "run.end"
    assert events[-1].data["finishReason"] == "stop"


@pytest.mark.asyncio
async def test_two_consecutive_tool_call_rounds():
    """D1 硬验收：假 LLM 能连续两轮 tool_call。"""
    rounds = [
        [make_tool_call_chunk(0, "call_1", "echo", json.dumps({"text": "第一轮"}))],
        [make_tool_call_chunk(0, "call_2", "echo", json.dumps({"text": "第二轮"}))],
        [make_chunk("两轮都调完了。")],
    ]
    client = FakeClient(rounds)
    loop = AgentLoop(client=client, registry=build_registry())
    ctx = ToolContext(user_id="u1", role="STUDENT")
    skill = make_skill(["echo"], max_turns=5)

    events = await collect(
        loop, messages=[{"role": "user", "content": "连调两轮"}], ctx=ctx, skill=skill
    )

    types = [e.type for e in events]
    calls = [e for e in events if e.type == "tool.call"]
    results = [e for e in events if e.type == "tool.result"]
    assert len(calls) == 2, f"应有两轮工具调用，实际 {len(calls)}"
    assert len(results) == 2
    assert {c.data["callId"] for c in calls} == {r.data["callId"] for r in results}
    assert len(client.calls) == 3
    assert events[-1].data["finishReason"] == "stop"


@pytest.mark.asyncio
async def test_tool_call_precedes_tool_result():
    rounds = [
        [make_tool_call_chunk(0, "call_1", "echo", json.dumps({"text": "hi"}))],
        [make_chunk("完成。")],
    ]
    loop = AgentLoop(client=FakeClient(rounds), registry=build_registry())
    ctx = ToolContext(user_id="u1", role="STUDENT")

    events = await collect(
        loop, messages=[{"role": "user", "content": "测试"}],
        ctx=ctx, skill=make_skill(["echo"])
    )
    types = [e.type for e in events]
    assert types.index("tool.call") < types.index("tool.result")


@pytest.mark.asyncio
async def test_tool_not_in_whitelist_rejected():
    rounds = [
        [make_tool_call_chunk(0, "call_1", "write_thing", "{}")],
        [make_chunk("好的，我无法执行该操作。")],
    ]
    client = FakeClient(rounds)
    loop = AgentLoop(client=client, registry=build_registry())
    ctx = ToolContext(user_id="u1", role="STUDENT")
    # 白名单里只有 echo，没有 write_thing
    skill = make_skill(["echo"])

    events = await collect(
        loop, messages=[{"role": "user", "content": "写点东西"}], ctx=ctx, skill=skill
    )

    tool_result = next((e for e in events if e.type == "tool.result"), None)
    assert tool_result is not None
    assert tool_result.data["ok"] is False, "白名单外工具应被拒绝"


@pytest.mark.asyncio
async def test_confirm_required_for_write_tool():
    rounds = [
        [make_tool_call_chunk(0, "call_1", "write_thing", "{}")],
        [make_chunk("已取消。")],
    ]
    client = FakeClient(rounds)
    loop = AgentLoop(client=client, registry=build_registry())
    ctx = ToolContext(user_id="u1", role="STUDENT")
    skill = make_skill(["write_thing"], confirm=["write_thing"])

    events = await collect(
        loop, messages=[{"role": "user", "content": "写"}], ctx=ctx, skill=skill, auto_confirm=False
    )

    types = [e.type for e in events]
    assert "confirm.required" in types, f"写操作应触发确认，实际 {types}"
    confirm = next(e for e in events if e.type == "confirm.required")
    assert {"callId", "expiresAt", "risk"} <= set(confirm.data)


@pytest.mark.asyncio
async def test_auto_confirm_skips_confirm_frame():
    """auto_confirm=True（演示/测试）时不应弹确认框。"""
    rounds = [
        [make_tool_call_chunk(0, "call_1", "write_thing", "{}")],
        [make_chunk("已保存。")],
    ]
    loop = AgentLoop(client=FakeClient(rounds), registry=build_registry())
    ctx = ToolContext(user_id="u1", role="STUDENT")
    skill = make_skill(["write_thing"], confirm=["write_thing"], max_turns=4)

    events = await collect(
        loop, messages=[{"role": "user", "content": "写"}], ctx=ctx, skill=skill, auto_confirm=True
    )
    types = [e.type for e in events]
    assert "confirm.required" not in types
    assert "tool.call" in types


@pytest.mark.asyncio
async def test_max_turns_forces_stop():
    # 每轮都调工具，永不收尾
    one_round = [make_tool_call_chunk(0, "call_x", "echo", json.dumps({"text": "loop"}))]
    client = FakeClient([one_round] * 10)
    loop = AgentLoop(client=client, registry=build_registry())
    ctx = ToolContext(user_id="u1", role="STUDENT")
    skill = make_skill(["echo"])
    assert skill.max_turns == 3

    events = await collect(loop, messages=[{"role": "user", "content": "死循环"}], ctx=ctx, skill=skill)

    assert events[-1].data["finishReason"] == "max_turns"
    errors = [e for e in events if e.type == "error"]
    assert any(e.data.get("code") == "MAX_TURNS" for e in errors)


@pytest.mark.asyncio
async def test_llm_failure_returns_error_event():
    class BoomClient:
        def __init__(self):
            self.chat = SimpleNamespace(completions=SimpleNamespace(create=self._create))

        async def _create(self, **kwargs):
            # 参数类错误不重试，立刻失败，测试跑得快
            raise ValueError("invalid argument: bad request")

    loop = AgentLoop(client=BoomClient(), registry=build_registry())
    ctx = ToolContext(user_id="u1", role="STUDENT")
    events = await collect(loop, messages=[{"role": "user", "content": "x"}], ctx=ctx)

    types = [e.type for e in events]
    assert "error" in types
    assert events[-1].type == "run.end"
    assert events[-1].data["finishReason"] == "error"


@pytest.mark.asyncio
async def test_tool_exception_does_not_break_loop():
    rounds = [
        [make_tool_call_chunk(0, "call_1", "boom", "{}")],
        [make_chunk("工具挂了，我直接回答。")],
    ]
    loop = AgentLoop(client=FakeClient(rounds), registry=build_registry())
    ctx = ToolContext(user_id="u1", role="STUDENT")

    events = await collect(
        loop, messages=[{"role": "user", "content": "x"}],
        ctx=ctx, skill=make_skill(["boom"], max_turns=4)
    )
    tool_result = next((e for e in events if e.type == "tool.result"), None)
    assert tool_result is not None and tool_result.data["ok"] is False
    assert events[-1].data["finishReason"] == "stop"


@pytest.mark.asyncio
async def test_bad_tool_args_json_handled():
    rounds = [
        [make_tool_call_chunk(0, "call_1", "echo", "{不是合法JSON")],
        [make_chunk("参数有问题，我再试一次。")],
    ]
    client = FakeClient(rounds)
    loop = AgentLoop(client=client, registry=build_registry())
    ctx = ToolContext(user_id="u1", role="STUDENT")
    skill = make_skill(["echo"])

    events = await collect(loop, messages=[{"role": "user", "content": "x"}], ctx=ctx, skill=skill)

    # 不应抛异常，应产生一个失败的 tool.result
    results = [e for e in events if e.type == "tool.result"]
    assert len(results) >= 1
    assert results[0].data["ok"] is False
    assert events[-1].type == "run.end"


# ---------- 上下文裁剪 ----------


def test_context_trim_keeps_tool_pairing():
    """裁剪后 assistant.tool_calls 必须有配对的 tool 消息，否则上游 400。"""
    messages: list[dict[str, Any]] = [{"role": "system", "content": "你是助教"}]
    for i in range(20):
        messages.append({"role": "user", "content": f"第 {i} 问：死锁是什么？"})
        messages.append({
            "role": "assistant", "content": None,
            "tool_calls": [{"id": f"call_{i}", "type": "function",
                            "function": {"name": "echo", "arguments": "{}"}}],
        })
        messages.append({"role": "tool", "tool_call_id": f"call_{i}",
                         "content": "死锁的四个必要条件" * 60})
        messages.append({"role": "assistant", "content": "死锁需要四个条件" * 20})

    trimmed, report = ctxmod.trim_messages(messages, budget_tokens=8000)

    assert ctxmod.estimate_messages_tokens(trimmed) <= 8000
    assert trimmed[0]["role"] == "system"

    call_ids = {tc["id"] for m in trimmed for tc in (m.get("tool_calls") or [])}
    tool_ids = {m["tool_call_id"] for m in trimmed if m.get("role") == "tool"}
    assert tool_ids <= call_ids, f"出现孤儿 tool 消息: {tool_ids - call_ids}"


def test_context_trim_noop_when_under_budget():
    messages = [{"role": "system", "content": "sys"}, {"role": "user", "content": "你好"}]
    trimmed, report = ctxmod.trim_messages(messages, budget_tokens=8000)
    assert trimmed == messages
    assert report.stages_applied == ["L0:noop"]


def test_retryable_classification():
    assert ctxmod.is_retryable(RuntimeError("429 rate limit"))
    assert ctxmod.is_retryable(RuntimeError("connection reset by peer"))
    assert not ctxmod.is_retryable(ValueError("invalid argument: query 不能为空"))


@pytest.mark.asyncio
async def test_cancel_stops_loop_quickly():
    """取消后循环应立即结束，且 finishReason=cancel。"""
    from app.runs import RunRegistry

    reg = RunRegistry()
    run = reg.create("r_stop", user_id="u1", role="STUDENT")
    run.cancel()

    loop = AgentLoop(
        client=FakeClient([[make_chunk("不该被吐出来")]]), registry=build_registry()
    )
    t0 = asyncio.get_event_loop().time()
    events = await collect(
        loop, messages=[{"role": "user", "content": "x"}],
        ctx=ToolContext(user_id="u1", role="STUDENT"), run=run
    )
    elapsed = asyncio.get_event_loop().time() - t0

    assert elapsed < 1.0
    assert not any(e.type == "token" for e in events)
    assert events[-1].data["finishReason"] == "cancel"
