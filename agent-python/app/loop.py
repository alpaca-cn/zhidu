"""手敲的 OpenAI function-calling 循环。

**为什么不套框架**（见 docs/01 §3.3）：
演示卖点是"工具调用过程可见"。任何框架都先有自己的事件模型，你还要写一层
翻译器把它变成 WS 帧——翻译层才是真正的成本和 bug 源。手敲则相反：
帧是第一等产物，循环直接 yield 帧。

**为什么循环里要 yield 而不是 return**：
上层（SSE / WS）需要边生成边推送，不能等整个 run 结束。

设计约束（逐条对应 docs/04 §6 的 D1/D2/D3 任务）：
  - MAX_TURNS 轮上限，防止模型死循环调工具
  - 工具白名单校验在 ToolRegistry.dispatch 里做
  - 工具失败不打断循环，把失败信息作为 tool 消息喂回去
  - allow_parallel_tool_calls = False，避免乱序
  - **历史裁剪**：每轮进模型前把 messages 压到 token 预算内（app/context.py）
  - **超时重试**：LLM 首包超时/限流指数退避重试；流式读空闲超时判定 TIMEOUT
  - **取消**：每次检查点看 Run.cancelled，1 秒内断开
  - **人工确认挂起**：写操作发 confirm.required 后 await future，由外部 HTTP 唤醒

本模块**不依赖 FastAPI**，单测可以直接 new 出来用假 LLM 跑完整个循环。
"""

from __future__ import annotations

import asyncio
import json
import logging
import os
import time
import uuid
from dataclasses import dataclass
from typing import Any, AsyncIterator

from openai import AsyncOpenAI

from app import context as ctxmod
from app.runs import CONFIRM_TIMEOUT_SECONDS, ConfirmDecision, Run, RunState
from app.skills.loader import Skill
from app.tools.registry import ToolContext, ToolRegistry
from app.tools.registry import registry as default_registry

logger = logging.getLogger("zhidu.loop")

LLM_BASE_URL = os.getenv("LLM_BASE_URL", "https://aistore.hztele.com.cn/v1")
LLM_API_KEY = os.getenv("LLM_API_KEY", "")
LLM_MODEL = os.getenv("LLM_MODEL", "Qwen3.8-flash")
MAX_TURNS = int(os.getenv("LLM_MAX_TURNS", "6"))

# 单次 LLM 请求的连接/首包超时（秒）
LLM_REQUEST_TIMEOUT = float(os.getenv("LLM_REQUEST_TIMEOUT", "60"))
# 流式读取有空闲多久判定超时（秒）。流到一半卡住是真实发生过的，
# 只设连接超时看不出来。
LLM_STREAM_IDLE_TIMEOUT = float(os.getenv("LLM_STREAM_IDLE_TIMEOUT", "45"))
# 单次工具执行超时（秒）
TOOL_TIMEOUT = float(os.getenv("TOOL_TIMEOUT", "20"))
# 上下文 token 预算
CONTEXT_BUDGET = int(os.getenv("CONTEXT_BUDGET_TOKENS", "8000"))


@dataclass
class Event:
    """循环产生的事件，上层转成 WS/SSE 帧。

    type 取值：
      - run.start        开始
      - token            正文增量
      - reasoning        思考增量
      - tool.call        工具发起
      - tool.result      工具返回
      - confirm.required 需要人工确认
      - citation         引用来源
      - error            错误（不终止）
      - run.end          结束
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
            timeout=LLM_REQUEST_TIMEOUT,
            max_retries=0,  # 重试由本模块自己控制，避免套娃等待
        )
        self.registry = registry or default_registry
        self.model = model or LLM_MODEL

    # ------------------------------------------------------------------
    # 主循环
    # ------------------------------------------------------------------

    async def run(
        self,
        messages: list[dict[str, Any]],
        ctx: ToolContext,
        skill: Skill | None = None,
        *,
        auto_confirm: bool = False,
        run: Run | None = None,
    ) -> AsyncIterator[Event]:
        """执行一次多轮工具调用直到模型给出最终回答。

        Args:
            messages: 历史消息（含本轮用户输入）。
            ctx: 工具执行上下文。
            skill: 选定的技能；None 表示无 skill 的纯问答。
            auto_confirm: 写操作是否自动确认（演示/测试用，生产必须 False）。
            run: 运行状态对象，提供取消标志与确认通道；None 时退化为单测模式。

        Yields:
            Event
        """
        run_id = run.run_id if run else f"r_{uuid.uuid4().hex[:16]}"
        allowed_tools = skill.tools if skill else []
        max_turns = skill.max_turns if skill else MAX_TURNS

        sys_prompt = self._build_system_prompt(skill, ctx)
        full_messages: list[dict[str, Any]] = [{"role": "system", "content": sys_prompt}, *messages]

        # ---- 无 skill 时的默认工具集 ----
        # 早先的实现是：没有 skill → allowed_tools 为空 → 一个工具都不暴露。
        # 用真模型一测就暴露了问题：问"死锁的四个必要条件是什么"，
        # 模型什么工具都没有，只能回答"资料库中没找到相关内容"，然后哑火。
        #
        # 这违背了最基础的产品预期——**纯问答也该能查资料**。
        # skill 的本意是"限定某个场景下允许用哪些工具"，
        # 不是"不用 skill 就什么都不能做"。
        #
        # 所以：无 skill 时放行**只读工具**，写操作仍然必须由 skill 显式授权。
        # 这样白名单的安全语义没变（写操作永远需要 skill 明确列出 +
        # confirm 二次确认），同时基础问答能正常工作。
        if allowed_tools:
            tool_schemas = self.registry.schemas_for(allowed_tools)
        else:
            tool_schemas = self.registry.readonly_schemas()
            allowed_tools = [
                t["function"]["name"] for t in tool_schemas
            ]
            logger.debug("无 skill，放行只读工具 %d 个: %s",
                         len(allowed_tools), allowed_tools)

        yield Event(
            "run.start",
            {
                "runId": run_id,
                "skillId": skill.id if skill else None,
                "model": self.model,
                "toolsAvailable": [t["function"]["name"] for t in tool_schemas],
            },
        )

        # 每轮都把 messages 裁一次，而不是只在开头裁一次：
        # 本轮的工具结果会继续往 messages 里塞，只裁一次后面又会超。
        trim_report = ctxmod.TrimReport()

        total_tool_calls = 0
        usage_in = 0
        usage_out = 0

        for turn in range(1, max_turns + 1):
            # ---- 取消检查点 1：进模型之前 ----
            if run is not None and run.cancelled:
                yield Event("run.end", {"runId": run_id, "finishReason": "cancel",
                                        "usage": {"in": usage_in, "out": usage_out}})
                return

            # 最后一轮：**把工具拿走**，逼模型基于已有工具结果出正文。
            #
            # 为什么需要这个：原来跑到第 max_turns 轮时，模型仍然看到完整工具列表，
            # 于是它又发起一次工具调用；循环在轮末直接判"达到最大轮数"退出，
            # 结果是 **error 帧 + 0 字正文**。
            #
            # 实测复现过：检索已经拿到 23 条引用（3 个页码都全），
            # 用户看到的却是"工具调用超过 6 轮，已停止"，一个字的答案都没有。
            # 这不是模型的错——是我们没给它收尾的机会。
            #
            # 去掉工具后模型只能输出文本，这是 OpenAI 协议下的标准收尾做法。
            last_turn = turn == max_turns
            turn_schemas = [] if last_turn else tool_schemas
            if last_turn and total_tool_calls > 0:
                logger.info("第 %d 轮（末轮）收起工具，让模型基于已有结果收尾", turn)

            work_messages, step_report = ctxmod.trim_messages(
                full_messages, budget_tokens=CONTEXT_BUDGET, report=trim_report
            )
            if "L0:noop" not in step_report.stages_applied:
                logger.info("第 %d 轮上下文裁剪: %s", turn, step_report.as_dict())

            logger.debug("第 %d 轮，messages=%d", turn, len(work_messages))

            # ---- 调模型（带重试） ----
            stream, err = await self._open_stream(work_messages, turn_schemas)
            if stream is None:
                yield Event("error", {"code": "UPSTREAM_UNAVAILABLE", "message": err, "retriable": True})
                yield Event("run.end", {"runId": run_id, "finishReason": "error",
                                        "usage": {"in": usage_in, "out": usage_out}})
                return

            content_parts: list[str] = []
            reasoning_parts: list[str] = []
            tool_acc: dict[int, dict[str, Any]] = {}
            stream_error: str | None = None

            # ---- 逐块读流（空闲超时 + 取消竞速） ----
            # 关键：读下一块时不能只 await 上游。
            # 上游可能正在思考（首包 3-5 秒很正常），这段时间里取消标志永远不会被检查，
            # 实测"点停止后 1.03 秒才断"——刚好卡在验收线上。
            # 所以把「读下一块」和「取消信号」放进同一个 race：
            # 取消赢就立刻收尾，不必等上游把那一块吐出来。
            aiter = stream.__aiter__()
            while True:
                chunk, stop_reason = await self._next_chunk_or_cancel(run, aiter)
                if stop_reason == "cancel":
                    logger.info("run %s 在流式输出中被取消", run_id)
                    yield Event("run.end", {"runId": run_id, "finishReason": "cancel",
                                            "usage": {"in": usage_in, "out": usage_out}})
                    return
                if stop_reason == "end":
                    break
                if stop_reason == "idle":
                    stream_error = f"流式输出 {LLM_STREAM_IDLE_TIMEOUT:.0f}s 无新数据"
                    break
                if stop_reason is not None:
                    stream_error = stop_reason
                    break

                if not chunk.choices:
                    continue
                delta = chunk.choices[0].delta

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
                        slot = tool_acc.setdefault(idx, {"id": "", "name": "", "arguments": ""})
                        if tc.id:
                            slot["id"] = tc.id
                        if tc.function:
                            if tc.function.name:
                                slot["name"] += tc.function.name
                            if tc.function.arguments:
                                slot["arguments"] += tc.function.arguments

                if getattr(chunk, "usage", None):
                    usage_in += chunk.usage.prompt_tokens or 0
                    usage_out += chunk.usage.completion_tokens or 0

            if stream_error is not None:
                yield Event("error", {"code": "TIMEOUT", "message": stream_error, "retriable": True})
                # 已经吐出去的那部分正文不撤回，但整轮按失败收尾
                yield Event("run.end", {"runId": run_id, "finishReason": "error",
                                        "usage": {"in": usage_in, "out": usage_out}})
                return

            assistant_text = "".join(content_parts)

            # ---- 没有工具调用 → 这就是最终回答 ----
            if not tool_acc:
                yield Event(
                    "run.end",
                    {
                        "runId": run_id,
                        "finishReason": "stop",
                        "usage": {"in": usage_in, "out": usage_out},
                        "turns": turn,
                        "toolCalls": total_tool_calls,
                        "context": trim_report.as_dict(),
                    },
                )
                return

            # ---- 末轮模型仍在要工具 ----
            #
            # 正常情况下末轮我们已经把工具列表清空，模型不该再发 tool_call。
            # 但**有些模型的 function-calling 不理解空工具列表**，仍会照着
            # 上下文里的历史格式再发一个。这时：
            #   - 不能执行工具（会超出轮数预算，且下一轮已经没有机会出正文）
            #   - 不能静默丢弃（前端收到了 tool.call 却永远等不到 tool.result）
            # 所以补一条配对的失败 result，然后带着已有的正文收尾。
            # 宁可给一个说明性的收尾，也不要出现"23 条引用 + 0 字正文"。
            if last_turn:
                for idx, slot in sorted(tool_acc.items()):
                    call_id = slot["id"] or f"call_{idx}"
                    # 注意 slot 里存的是 `arguments`（原始 JSON 串），不是 `args`（已解析）。
                    # 这里没走解析，所以要自己兜一下，避免把未解析的字符串当 dict 传出去。
                    try:
                        shown_args = json.loads(slot["arguments"]) if slot["arguments"] else {}
                    except json.JSONDecodeError:
                        shown_args = {"_raw": slot["arguments"]}
                    # 契约要求 tool.call 与 tool.result **必须成对**。
                    # 模型这一轮发了 tool_call，但我们已经决定不执行，
                    # 前面就没推 tool.call——所以这里必须把 call 补上，
                    # 否则前端会收到一个没有发起的 result，配对逻辑对不上。
                    yield Event(
                        "tool.call",
                        {"callId": call_id, "name": slot["name"],
                         "args": shown_args, "display": self._display_name(slot["name"])},
                    )
                    yield Event(
                        "tool.result",
                        {"callId": call_id, "ok": False,
                         "summary": "已达轮数上限，本次调用未执行"},
                    )
                logger.warning("末轮模型仍请求工具（%d 个），已跳过并收尾",
                               len(tool_acc))
                if not assistant_text:
                    # 模型一句正文都没给，至少告诉用户发生了什么
                    msg = "工具调用轮数已达上限，未能给出完整回答。请把问题拆小一些再问。"
                    for ch in msg:
                        yield Event("token", {"t": ch})
                yield Event(
                    "error",
                    {"code": "MAX_TURNS",
                     "message": f"工具调用超过 {max_turns} 轮，已停止",
                     "retriable": False},
                )
                yield Event(
                    "run.end",
                    {"runId": run_id, "finishReason": "max_turns",
                     "usage": {"in": usage_in, "out": usage_out},
                     "turns": turn, "toolCalls": total_tool_calls},
                )
                return

            # ---- 有工具调用 → 先把 assistant 消息（含 tool_calls）加入历史 ----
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
            full_messages.append(assistant_msg)

            # ---- 顺序执行工具（不开并行，避免乱序） ----
            for idx, slot in sorted(tool_acc.items()):
                # ---- 取消检查点 2：每个工具之前 ----
                if run is not None and run.cancelled:
                    yield Event("run.end", {"runId": run_id, "finishReason": "cancel",
                                            "usage": {"in": usage_in, "out": usage_out}})
                    return

                name = slot["name"]
                call_id = slot["id"] or f"call_{idx}"

                try:
                    args = json.loads(slot["arguments"]) if slot["arguments"] else {}
                except json.JSONDecodeError as e:
                    logger.warning("工具参数 JSON 解析失败: %s", slot["arguments"])
                    full_messages.append({
                        "role": "tool",
                        "tool_call_id": call_id,
                        "content": json.dumps(
                            {"ok": False, "error": f"参数不是合法 JSON: {e}"}, ensure_ascii=False
                        ),
                    })
                    yield Event("tool.result",
                                {"callId": call_id, "ok": False, "summary": "参数解析失败"})
                    continue

                # ---- 写操作：发 confirm.required 并挂起等待 ----
                if skill and skill.needs_confirm(name) and not auto_confirm:
                    # **先注册 future 再 yield**。顺序反了就是真 bug：
                    # 前端可能在我们 yield 出去、还没来得及注册 future 的时候
                    # 就把确认打回来了，那次确认会被当成"未知 callId"丢掉，
                    # 然后循环一直等到超时——现象是"点了确认没反应"。
                    fut = run.wait_confirm(call_id) if run is not None else None
                    expires_at = int((time.time() + CONFIRM_TIMEOUT_SECONDS) * 1000)
                    yield Event(
                        "confirm.required",
                        {
                            "callId": call_id,
                            "name": name,
                            "args": args,
                            "risk": "write",
                            "display": self._display_name(name),
                            "expiresAt": expires_at,
                        },
                    )
                    decision, merged_args = await self._settle_confirm(run, fut, call_id)
                    if decision is ConfirmDecision.APPROVE:
                        args = merged_args or args
                        logger.info("run %s 的工具 %s 已确认，继续执行", run_id, name)
                    else:
                        logger.info("run %s 的工具 %s 被拒绝或超时", run_id, name)
                        full_messages.append({
                            "role": "tool",
                            "tool_call_id": call_id,
                            "content": json.dumps(
                                {"ok": False,
                                 "error": "用户未确认该写操作，已取消。不要重复尝试，改为说明计划内容请用户自行确认。"},
                                ensure_ascii=False,
                            ),
                        })
                        yield Event(
                            "tool.result",
                            {"callId": call_id, "ok": False,
                             "summary": f"{name} 未获确认，已取消"},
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
                result = await self._dispatch_with_timeout(name, args, ctx, allowed_tools)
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

                payload = {"ok": result.ok, "data": result.data, "degraded": result.degraded}
                if result.error:
                    payload["error"] = result.error
                full_messages.append({
                    "role": "tool",
                    "tool_call_id": call_id,
                    "content": json.dumps(payload, ensure_ascii=False)[:8000],
                })

        # ---- 轮数用尽 ----
        logger.warning("达到最大轮数 %d，强制收尾", max_turns)
        yield Event("error", {
            "code": "MAX_TURNS",
            "message": f"工具调用超过 {max_turns} 轮，已停止",
            "retriable": False,
        })
        yield Event("run.end", {
            "runId": run_id,
            "finishReason": "max_turns",
            "usage": {"in": usage_in, "out": usage_out},
        })

    # ------------------------------------------------------------------
    # 内部：读流与取消竞速
    # ------------------------------------------------------------------

    async def _next_chunk_or_cancel(
        self, run: Run | None, aiter: Any
    ) -> tuple[Any, Any]:
        """读下一块，同时监听取消信号与空闲超时。

        Returns:
            `(chunk, None)`         正常读到一块
            `(None, "end")`         流正常结束
            `(None, "cancel")`      被取消
            `(None, "idle")`        空闲超时
            `(None, "<错误说明>")`  上游异常
        """
        if run is None:
            # 无 run（单测场景）退化为单纯的空闲超时保护
            try:
                return await asyncio.wait_for(
                    aiter.__anext__(), timeout=LLM_STREAM_IDLE_TIMEOUT
                ), None
            except StopAsyncIteration:
                return None, "end"
            except (asyncio.TimeoutError, TimeoutError):
                return None, "idle"
            except Exception as e:  # noqa: BLE001
                return None, str(e)

        if run.cancelled:
            return None, "cancel"

        next_task = asyncio.ensure_future(aiter.__anext__())
        cancel_task = asyncio.ensure_future(run.cancel_event.wait())

        try:
            done, _pending = await asyncio.wait(
                {next_task, cancel_task},
                timeout=LLM_STREAM_IDLE_TIMEOUT,
                return_when=asyncio.FIRST_COMPLETED,
            )
        except asyncio.CancelledError:
            next_task.cancel()
            cancel_task.cancel()
            raise

        if not done:
            # 空闲超时
            next_task.cancel()
            cancel_task.cancel()
            return None, "idle"

        if cancel_task in done:
            # 取消赢了：立刻放掉上游那一块，不再等它
            next_task.cancel()
            # 吞掉 cancel 引发的异常，避免 "Task exception was never retrieved"
            next_task.add_done_callback(lambda t: t.exception() if not t.cancelled() else None)
            return None, "cancel"

        cancel_task.cancel()
        try:
            return next_task.result(), None
        except StopAsyncIteration:
            return None, "end"
        except Exception as e:  # noqa: BLE001
            return None, str(e)

    # ------------------------------------------------------------------
    # 内部：调模型 + 重试
    # ------------------------------------------------------------------

    async def _open_stream(
        self, messages: list[dict[str, Any]], tool_schemas: list[dict[str, Any]]
    ) -> tuple[Any | None, str | None]:
        """建流并带指数退避重试。

        Returns:
            (stream, None) 成功；(None, 错误说明) 失败。
        """
        policy = ctxmod.RetryPolicy()
        last_error = ""

        for attempt in range(1, policy.max_attempts + 1):
            try:
                stream = await asyncio.wait_for(
                    self.client.chat.completions.create(
                        model=self.model,
                        messages=messages,
                        tools=tool_schemas or None,
                        tool_choice="auto" if tool_schemas else None,
                        stream=True,
                        temperature=0.3,
                    ),
                    timeout=LLM_REQUEST_TIMEOUT,
                )
                return stream, None
            except (asyncio.TimeoutError, TimeoutError):
                last_error = f"模型请求超时（{LLM_REQUEST_TIMEOUT:.0f}s）"
            except Exception as e:  # noqa: BLE001
                last_error = str(e)
                if not ctxmod.is_retryable(e):
                    logger.error("LLM 调用失败且不可重试: %s", e)
                    return None, last_error

            if attempt < policy.max_attempts:
                delay = policy.backoff(attempt)
                logger.warning("LLM 第 %d 次调用失败（%s），%.1fs 后重试",
                               attempt, last_error, delay)
                await asyncio.sleep(delay)

        logger.error("LLM 重试 %d 次后仍失败: %s", policy.max_attempts, last_error)
        return None, last_error

    # ------------------------------------------------------------------
    # 内部：工具执行超时
    # ------------------------------------------------------------------

    async def _dispatch_with_timeout(
        self, name: str, args: dict[str, Any], ctx: ToolContext, allowed: list[str]
    ):
        """带超时的工具执行。超时按工具失败处理，不打断循环。"""
        from app.tools.registry import ToolResult

        try:
            return await asyncio.wait_for(
                self.registry.dispatch(name, args, ctx, allowed), timeout=TOOL_TIMEOUT
            )
        except (asyncio.TimeoutError, TimeoutError):
            logger.warning("工具 %s 执行超时（%.0fs）", name, TOOL_TIMEOUT)
            return ToolResult(
                ok=False,
                error=f"TIMEOUT: {name} 执行超过 {TOOL_TIMEOUT:.0f}s",
                summary=f"{name} 超时",
            )

    # ------------------------------------------------------------------
    # 内部：人工确认挂起
    # ------------------------------------------------------------------

    async def _settle_confirm(
        self, run: Run | None, fut: asyncio.Future | None, call_id: str
    ) -> tuple[ConfirmDecision, dict[str, Any] | None]:
        """等待已注册的确认 future 给出结果。

        没有 run / 没有 future 时（单测、无状态调用）直接按拒绝处理，绝不阻塞。
        """
        if run is None or fut is None:
            return ConfirmDecision.REJECT, None

        try:
            decision, merged = await asyncio.wait_for(fut, timeout=CONFIRM_TIMEOUT_SECONDS)
            return decision, merged
        except (asyncio.TimeoutError, TimeoutError):
            logger.info("run %s 的确认 %s 等待超时", run.run_id, call_id)
            run.pending_confirms.pop(call_id, None)
            run.confirm_timeouts.pop(call_id, None)
            run.state = RunState.RUNNING
            return ConfirmDecision.REJECT, None

    # ------------------------------------------------------------------
    # 内部：提示词
    # ------------------------------------------------------------------

    @staticmethod
    def _build_system_prompt(skill: Skill | None, ctx: ToolContext | None = None) -> str:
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

        body = skill.body
        # skill.md 里的 {{course_name}} 之类的占位符要替换，
        # 否则模型会看到裸的花括号，照着抄进回答里。
        course_name = (ctx.extra.get("course_name") if ctx else None) or "本课程"
        body = body.replace("{{course_name}}", str(course_name))
        return f"{base}\n\n===== 当前技能：{skill.name} =====\n{body}"

    @staticmethod
    def _display_name(tool_name: str) -> str:
        return {
            "search_course_material": "正在检索课程资料",
            "get_course_chunks": "正在读取课程原文",
            "get_course_outline": "正在读取课程大纲",
            "list_assignments": "正在查看作业",
            "get_learning_stats": "正在分析学情",
            "create_review_plan": "正在生成复习计划",
            "generate_quiz": "正在出题",
            "update_mastery": "正在记录掌握度",
            "list_assignment_submissions": "正在读取待批改作业",
            "write_draft_score": "正在写参考评分",
        }.get(tool_name, f"正在执行 {tool_name}")
