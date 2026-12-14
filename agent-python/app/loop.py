"""手敲的 OpenAI function-calling 循环。

**为什么不套框架**（见 docs/01 §3.3）：
演示卖点是"工具调用过程可见"。任何框架都先有自己的事件模型，你还要写一层
翻译器把它变成 WS 帧——翻译层才是真正的成本和 bug 源。手敲则相反：
帧是第一等产物，循环直接 yield 帧。

**为什么循环里要 yield 而不是 return**：
上层（SSE / WS）需要边生成边推送，不能等整个 run 结束。

设计约束：
  - MAX_TURNS 轮上限，防止模型死循环调工具
  - 工具白名单校验在 ToolRegistry.dispatch 里做
  - 工具失败不打断循环，把失败信息作为 tool 消息喂回去
  - allow_parallel_tool_calls = False，避免乱序
"""

from __future__ import annotations

import json
import logging
import os
import time
import uuid
from dataclasses import dataclass
from typing import Any, AsyncIterator

from openai import AsyncOpenAI

from app.skills.loader import Skill
from app.tools.registry import ToolContext, ToolRegistry
from app.tools.registry import registry as default_registry

logger = logging.getLogger("zhidu.loop")

LLM_BASE_URL = os.getenv("LLM_BASE_URL", "https://aistore.hztele.com.cn/v1")
LLM_API_KEY = os.getenv("LLM_API_KEY", "")
LLM_MODEL = os.getenv("LLM_MODEL", "Qwen3.8-flash")
MAX_TURNS = int(os.getenv("LLM_MAX_TURNS", "6"))


@dataclass
class Event:
    """循环产生的事件，上层转成 WS/SSE 帧。

    type 取值：
      - run.start      开始
      - token          正文增量
      - reasoning      思考增量
      - tool.call      工具发起
      - tool.result    工具返回
      - confirm.required 需要人工确认
      - citation       引用来源
      - error          错误（不终止）
      - run.end        结束
    """

    type: str
    data: dict[str, Any]


class AgentLoop:
    """一次 Agent 运行的执行器。"""

    def __init__(
        self,
        client: AsyncOpenAI | None = None,
        registry: ToolRegistry | None = None,
        model: str | None = None,
    ) -> None:
        self.client = client or AsyncOpenAI(
            base_url=LLM_BASE_URL,
            api_key=LLM_API_KEY or "not-configured",
        )
        self.registry = registry or default_registry
        self.model = model or LLM_MODEL

    async def run(
        self,
        messages: list[dict[str, Any]],
        ctx: ToolContext,
        skill: Skill | None = None,
        *,
        auto_confirm: bool = False,
    ) -> AsyncIterator[Event]:
        """执行一次多轮工具调用直到模型给出最终回答。

        Args:
            messages: 历史消息（含本轮用户输入）
            ctx: 工具执行上下文
            skill: 选定的技能；None 表示无 skill 的纯问答
            auto_confirm: 写操作是否自动确认（演示/测试用，生产必须 False）

        Yields:
            Event
        """
        run_id = f"r_{uuid.uuid4().hex[:16]}"
        allowed_tools = skill.tools if skill else []
        max_turns = skill.max_turns if skill else MAX_TURNS

        # 拼系统提示：skill 正文（渐进式披露的第二层）
        sys_prompt = self._build_system_prompt(skill)
        work_messages: list[dict[str, Any]] = [{"role": "system", "content": sys_prompt}, *messages]

        tool_schemas = self.registry.schemas_for(allowed_tools) if allowed_tools else []

        yield Event(
            "run.start",
            {
                "runId": run_id,
                "skillId": skill.id if skill else None,
                "model": self.model,
                "toolsAvailable": [t["function"]["name"] for t in tool_schemas],
            },
        )

        total_tool_calls = 0
        usage_in = 0
        usage_out = 0

        for turn in range(1, max_turns + 1):
            logger.debug("第 %d 轮，messages=%d", turn, len(work_messages))

            try:
                stream = await self.client.chat.completions.create(
                    model=self.model,
                    messages=work_messages,
                    tools=tool_schemas or None,
                    tool_choice="auto" if tool_schemas else None,
                    stream=True,
                    temperature=0.3,
                )
            except Exception as e:  # noqa: BLE001
                logger.exception("LLM 调用失败")
                yield Event("error", {"code": "UPSTREAM_UNAVAILABLE", "message": str(e), "retriable": True})
                yield Event("run.end", {"runId": run_id, "finishReason": "error"})
                return

            # 累积本轮内容
            content_parts: list[str] = []
            reasoning_parts: list[str] = []
            # index -> {id, name, arguments}
            tool_acc: dict[int, dict[str, Any]] = {}

            async for chunk in stream:
                if not chunk.choices:
                    continue
                delta = chunk.choices[0].delta

                # 思考内容（部分模型支持）
                rc = getattr(delta, "reasoning_content", None)
                if rc:
                    reasoning_parts.append(rc)
                    yield Event("reasoning", {"t": rc})

                if delta.content:
                    content_parts.append(delta.content)
                    yield Event("token", {"t": delta.content})

                if delta.tool_calls:
                    for tc in delta.tool_calls:
                        idx = tc.index
                        slot = tool_acc.setdefault(
                            idx, {"id": "", "name": "", "arguments": ""}
                        )
                        if tc.id:
                            slot["id"] = tc.id
                        if tc.function:
                            if tc.function.name:
                                slot["name"] += tc.function.name
                            if tc.function.arguments:
                                slot["arguments"] += tc.function.arguments

                if chunk.usage:
                    usage_in += chunk.usage.prompt_tokens or 0
                    usage_out += chunk.usage.completion_tokens or 0

            assistant_text = "".join(content_parts)

            # 没有工具调用 → 这就是最终回答
            if not tool_acc:
                yield Event(
                    "run.end",
                    {
                        "runId": run_id,
                        "finishReason": "stop",
                        "usage": {"in": usage_in, "out": usage_out},
                        "turns": turn,
                        "toolCalls": total_tool_calls,
                    },
                )
                return

            # 有工具调用 → 先把 assistant 消息（含 tool_calls）加入历史
            assistant_msg: dict[str, Any] = {"role": "assistant", "content": assistant_text or None}
            if reasoning_parts:
                assistant_msg["reasoning_content"] = "".join(reasoning_parts)
            assistant_msg["tool_calls"] = [
                {
                    "id": slot["id"] or f"call_{idx}",
                    "type": "function",
                    "function": {"name": slot["name"], "arguments": slot["arguments"] or "{}"},
                }
                for idx, slot in sorted(tool_acc.items())
            ]
            work_messages.append(assistant_msg)

            # 顺序执行（不开并行，避免乱序）
            for idx, slot in sorted(tool_acc.items()):
                name = slot["name"]
                call_id = slot["id"] or f"call_{idx}"

                try:
                    args = json.loads(slot["arguments"]) if slot["arguments"] else {}
                except json.JSONDecodeError as e:
                    logger.warning("工具参数 JSON 解析失败: %s", slot["arguments"])
                    work_messages.append(
                        {
                            "role": "tool",
                            "tool_call_id": call_id,
                            "content": json.dumps(
                                {"ok": False, "error": f"参数不是合法 JSON: {e}"}, ensure_ascii=False
                            ),
                        }
                    )
                    yield Event(
                        "tool.result",
                        {"callId": call_id, "ok": False, "summary": "参数解析失败"},
                    )
                    continue

                # 写操作需要人工确认
                if skill and skill.needs_confirm(name) and not auto_confirm:
                    yield Event(
                        "confirm.required",
                        {"callId": call_id, "name": name, "args": args, "risk": "write"},
                    )
                    # D0 骨架：此处应挂起等待前端 confirm 帧。
                    # D2 由江正雨接入挂起/恢复机制。
                    yield Event(
                        "tool.result",
                        {"callId": call_id, "ok": False, "summary": f"{name} 等待确认（骨架未实现挂起）"},
                    )
                    work_messages.append(
                        {
                            "role": "tool",
                            "tool_call_id": call_id,
                            "content": json.dumps(
                                {"ok": False, "error": "用户尚未确认该写操作"}, ensure_ascii=False
                            ),
                        }
                    )
                    continue

                yield Event(
                    "tool.call",
                    {
                        "callId": call_id,
                        "name": name,
                        "args": args,
                        "display": self._display_name(name),
                    },
                )

                t0 = time.monotonic()
                result = await self.registry.dispatch(name, args, ctx, allowed_tools)
                total_tool_calls += 1

                yield Event(
                    "tool.result",
                    {
                        "callId": call_id,
                        "ok": result.ok,
                        "latencyMs": int((time.monotonic() - t0) * 1000),
                        "summary": result.summary,
                        "degraded": result.degraded,
                    },
                )

                # 检索类工具的结果里若含 citations，单独推一帧，让前端先渲染来源卡片
                if name == "search_course_material" and result.ok and result.data:
                    citations = result.data.get("citations") or []
                    if citations:
                        yield Event("citation", {"citations": citations})

                payload = {
                    "ok": result.ok,
                    "data": result.data,
                    "degraded": result.degraded,
                }
                if result.error:
                    payload["error"] = result.error
                work_messages.append(
                    {
                        "role": "tool",
                        "tool_call_id": call_id,
                        "content": json.dumps(payload, ensure_ascii=False)[:8000],
                    }
                )

        # 轮数用尽
        logger.warning("达到最大轮数 %d，强制收尾", max_turns)
        yield Event(
            "error",
            {
                "code": "MAX_TURNS",
                "message": f"工具调用超过 {max_turns} 轮，已停止",
                "retriable": False,
            },
        )
        yield Event(
            "run.end",
            {
                "runId": run_id,
                "finishReason": "max_turns",
                "usage": {"in": usage_in, "out": usage_out},
            },
        )

    @staticmethod
    def _build_system_prompt(skill: Skill | None) -> str:
        base = (
            "你是知渡教学助手，服务大学课程。\n"
            "硬性要求：\n"
            "1. 回答课程内容问题时，必须先调用检索工具，答案必须基于检索到的原文。\n"
            "2. 引用必须标注 [来源:文件名·第N页]，不得编造页码。\n"
            "3. 检索未命中时如实说『资料库中没有找到相关内容』，不要用通用知识臆测。\n"
            "4. 若工具返回 degraded 字段，说明当前为降级检索模式，需如实告知用户。\n"
        )
        if skill is None:
            return base
        return f"{base}\n\n===== 当前技能：{skill.name} =====\n{skill.body}"

    @staticmethod
    def _display_name(tool_name: str) -> str:
        return {
            "search_course_material": "正在检索课程资料",
            "get_course_outline": "正在读取课程大纲",
            "list_assignments": "正在查看作业",
            "get_learning_stats": "正在分析学情",
            "create_review_plan": "正在生成复习计划",
            "generate_quiz": "正在出题",
        }.get(tool_name, f"正在执行 {tool_name}")
