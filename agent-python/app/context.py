"""上下文管理：历史裁剪 + token 预算 + 超时重试。

对应 docs/04 §6 D2 的任务：**20 轮对话后 prompt 不超 8k token**。

三个必须解决的问题
==================

1. **历史无上限增长**
   每轮问答都往 messages 里追加 user / assistant / tool 消息。20 轮之后，
   光历史就能吃掉上万 token，直接顶到模型的上下文窗口，表现为
   `400 invalid_request_error: maximum context length exceeded`，
   而且是在演示现场才发生的——因为前 3 轮永远是好的。

2. **tool 消息体积极大**
   `search_course_material` 一次返回 6 条引用，每条 300 字，一条 tool 消息
   就 2000 字。这类消息对"接下去怎么回答"有用，但对"再往后 15 轮"没用。

3. **不能把 user 消息裁掉**
   用户看得到的提问必须留着。裁错了会让模型答非所问，比 token 超限更难查。

裁剪策略（从便宜到贵，逐级执行）
================================

    L0  原样返回（估算 token 在预算内）
    L1  截断过长的 tool 结果（保留头部 + 尾部，中间省略）
    L2  丢弃最老的**整轮**（assistant tool_calls + 其 tool 结果 + 该轮 user）
    L3  仍然超预算 → 硬截断最老消息，只保留 system + 最近 N 条

为什么会话轮次要按"整轮"丢：OpenAI 协议要求
`assistant(tool_calls)` 后面必须紧跟对应 `tool_call_id` 的 tool 消息，
**成对被打断就是 400**。这是这个模块存在的核心理由，也是最容易写错的地方。

token 估算
==========

不引入 tiktoken（多一个依赖、多一次下载失败的风险，而且它对 Qwen 的分词本来
也不准）。这里用"中日韩字符按 1 token、其余按 4 字符 1 token"的保守估算，
它比真实分词**偏大**，宁可多裁一点也不要线上 400。
"""

from __future__ import annotations

import logging
import os
import re
from dataclasses import dataclass, field
from typing import Any

logger = logging.getLogger("zhidu.context")

# 单次请求喂给模型的 token 预算，默认 8000。
# 留出余量：模型输出 + 工具 schema 也要占 token，不能被历史吃满。
DEFAULT_BUDGET_TOKENS = int(os.getenv("CONTEXT_BUDGET_TOKENS", "8000"))

# 单条 tool 结果最多保留多少字符（约 600 token）
MAX_TOOL_CONTENT_CHARS = int(os.getenv("CONTEXT_TOOL_MAX_CHARS", "2400"))

# 单条 assistant 正文最多保留多少字符
MAX_ASSISTANT_CONTENT_CHARS = int(os.getenv("CONTEXT_ASSISTANT_MAX_CHARS", "2000"))

# 裁剪后至少保留最近多少条消息（不按轮，纯兜底）
MIN_KEEP_MESSAGES = 4

_CJK = re.compile(r"[\u4e00-\u9fff\u3040-\u30ff\uac00-\ud7af\uff00-\uffef]")


def estimate_tokens(text: str) -> int:
    """保守估算文本的 token 数。

    Args:
        text: 待估算文本。

    Returns:
        估算 token 数。CJK 字符按 1 计，其余按 4 字符 1 计。

    Notes:
        Claude / Qwen 的中文分词大约是 1 字 1 token，英文约 4 字符 1 token。
        这里取两者之和，且**不做除法取整的乐观处理**，保证偏大。
    """
    if not text:
        return 0
    cjk = len(_CJK.findall(text))
    other = len(text) - cjk
    return cjk + (other + 3) // 4


def estimate_messages_tokens(messages: list[dict[str, Any]]) -> int:
    """估算整个 messages 数组的 token 数（含协议开销）。"""
    total = 0
    for m in messages:
        total += 4  # 每条消息的 role / 分隔符开销
        total += estimate_tokens(str(m.get("content") or ""))
        for tc in m.get("tool_calls") or []:
            fn = tc.get("function") or {}
            total += estimate_tokens(str(fn.get("name") or ""))
            total += estimate_tokens(str(fn.get("arguments") or ""))
    return total


@dataclass
class TrimReport:
    """裁剪结果报告，用于日志与测试断言。"""

    tokens_before: int = 0
    tokens_after: int = 0
    dropped_messages: int = 0
    truncated_tool_results: int = 0
    stages_applied: list[str] = field(default_factory=list)

    def as_dict(self) -> dict[str, Any]:
        return {
            "tokensBefore": self.tokens_before,
            "tokensAfter": self.tokens_after,
            "droppedMessages": self.dropped_messages,
            "truncatedToolResults": self.truncated_tool_results,
            "stages": self.stages_applied,
        }


def _clip(text: str, limit: int) -> str:
    """截断超长文本，保留头尾各半，中间用省略标记。

    保留尾部很重要：检索结果的最后一条常常是分数最高的那条，
    只留头部会把它裁掉。
    """
    if len(text) <= limit:
        return text
    half = max(1, limit // 2)
    removed = len(text) - limit
    return f"{text[:half]}\n……（此处省略 {removed} 字）……\n{text[-half:]}"


def _truncate_tool_messages(messages: list[dict[str, Any]], report: TrimReport) -> list[dict[str, Any]]:
    """L1：截断过长的 tool 结果与 assistant 正文，保留结构与配对关系。"""
    out: list[dict[str, Any]] = []
    changed = False

    for m in messages:
        role = m.get("role")
        content = m.get("content")

        if role == "tool" and isinstance(content, str) and len(content) > MAX_TOOL_CONTENT_CHARS:
            m = {**m, "content": _clip(content, MAX_TOOL_CONTENT_CHARS)}
            changed = True
        elif (
            role == "assistant"
            and isinstance(content, str)
            and len(content) > MAX_ASSISTANT_CONTENT_CHARS
        ):
            m = {**m, "content": _clip(content, MAX_ASSISTANT_CONTENT_CHARS)}
            changed = True

        out.append(m)

    if changed:
        report.stages_applied.append("L1:truncate_tool")
        report.truncated_tool_results = sum(
            1 for a, b in zip(messages, out) if a.get("content") != b.get("content")
        )
    return out


def _split_turns(messages: list[dict[str, Any]]) -> tuple[dict[str, Any] | None, list[list[dict[str, Any]]]]:
    """把消息切成「system 头 + 若干完整轮」。

    一轮的边界是**新的 user 消息**。一轮内的消息（assistant tool_calls、tool 结果、
    assistant 正文）必须整体保留或整体丢弃，否则 OpenAI 会因为
    `tool_call_id` 找不到配对的 assistant 而返回 400。

    Returns:
        (system 消息或 None, 轮列表)
    """
    system: dict[str, Any] | None = None
    turns: list[list[dict[str, Any]]] = []
    current: list[dict[str, Any]] = []

    for m in messages:
        role = m.get("role")
        if role == "system" and system is None and not turns and not current:
            system = m
            continue
        if role == "user":
            if current:
                turns.append(current)
            current = [m]
        else:
            current.append(m)

    if current:
        turns.append(current)
    return system, turns


def trim_messages(
    messages: list[dict[str, Any]],
    *,
    budget_tokens: int = DEFAULT_BUDGET_TOKENS,
    report: TrimReport | None = None,
) -> tuple[list[dict[str, Any]], TrimReport]:
    """把 messages 裁剪到 token 预算内。

    Args:
        messages: 原始消息列表（可含 system）。
        budget_tokens: token 预算。
        report: 可选的报告对象，便于调用方合并统计。

    Returns:
        (裁剪后的消息列表, 裁剪报告)

    Notes:
        本函数**永远返回可用的列表**，绝不因为裁剪抛异常——
        宁可给模型少一点上下文，也不能让整次回答失败。
    """
    rep = report or TrimReport()
    if not messages:
        return messages, rep

    rep.tokens_before = estimate_messages_tokens(messages)
    if rep.tokens_before <= budget_tokens:
        rep.tokens_after = rep.tokens_before
        rep.stages_applied.append("L0:noop")
        return messages, rep

    # ---- L1：截断超长的 tool / assistant 消息 ----
    work = _truncate_tool_messages(messages, rep)
    if estimate_messages_tokens(work) <= budget_tokens:
        rep.tokens_after = estimate_messages_tokens(work)
        return work, rep

    # ---- L2：按整轮丢弃最老的历史 ----
    system, turns = _split_turns(work)
    kept_turns = list(turns)
    dropped = 0

    while kept_turns:
        candidate = ([system] if system else []) + [m for t in kept_turns for m in t]
        if estimate_messages_tokens(candidate) <= budget_tokens:
            break
        # 只保留最近一轮时不再丢，否则模型看不到本次提问
        if len(kept_turns) <= 1:
            break
        kept_turns.pop(0)
        dropped += 1

    if dropped:
        rep.stages_applied.append(f"L2:drop_turns({dropped})")
        rep.dropped_messages = dropped

    work = ([system] if system else []) + [m for t in kept_turns for m in t]
    if estimate_messages_tokens(work) <= budget_tokens:
        rep.tokens_after = estimate_messages_tokens(work)
        return work, rep

    # ---- L3：仍然超预算（最后一轮本身就很长）→ 硬截断，保留首尾 ----
    rep.stages_applied.append("L3:hard_cut")
    if len(work) > MIN_KEEP_MESSAGES:
        head = work[:1] if system else []
        tail = work[-MIN_KEEP_MESSAGES:]
        work = head + tail
        rep.dropped_messages += len(work) - len(head) - len(tail)

    # 再截一次 tool 内容，把字符上限减半
    halved = MAX_TOOL_CONTENT_CHARS // 2
    work = [
        {**m, "content": _clip(m["content"], halved)}
        if isinstance(m.get("content"), str) and len(m["content"]) > halved
        else m
        for m in work
    ]

    rep.tokens_after = estimate_messages_tokens(work)
    if rep.tokens_after > budget_tokens:
        logger.warning(
            "裁剪后仍超预算：%d > %d token（单轮内容过长，交给上游截断）",
            rep.tokens_after,
            budget_tokens,
        )
    return work, rep


@dataclass
class RetryPolicy:
    """上游调用重试策略。

    只在**可重试的错误**上重试：超时、连接错误、429、5xx。
    4xx 参数错误重试一万次也还是错，重试只会让用户多等。
    """

    max_attempts: int = int(os.getenv("LLM_MAX_ATTEMPTS", "3"))
    base_delay: float = float(os.getenv("LLM_RETRY_BASE_DELAY", "0.8"))
    max_delay: float = float(os.getenv("LLM_RETRY_MAX_DELAY", "6.0"))

    def backoff(self, attempt: int) -> float:
        """指数退避，且封顶。attempt 从 1 开始。"""
        return min(self.base_delay * (2 ** (attempt - 1)), self.max_delay)


RETRYABLE_MARKERS = (
    "timeout",
    "timed out",
    "connection",
    "connect",
    "429",
    "rate limit",
    "502",
    "503",
    "504",
    "overloaded",
    "temporarily",
    "reset by peer",
)


def is_retryable(exc: BaseException) -> bool:
    """判断异常是否值得重试。

    Notes:
        不 import openai 的错误类型：这个模块要能被独立单测，
        且 openai 版本间类名改过（`APIStatusError` → `APIError` 子类调整），
        按消息关键字判断更稳。
    """
    name = type(exc).__name__.lower()
    if "timeout" in name or "connection" in name:
        return True
    msg = str(exc).lower()
    return any(marker in msg for marker in RETRYABLE_MARKERS)
