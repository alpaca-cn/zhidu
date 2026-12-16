"""帧构造：把 Agent 循环的事件变成契约里的下行帧。

为什么要单独一层
================

契约（docs/08 §六）规定每帧都带信封：`{v, runId, seq, ts, type, data}`。
如果让 loop.py 自己拼 seq，那么"seq 该在哪加"就会散落在每次 `yield` 上，
迟早出现漏加或者重复加——而 seq 一旦回退，前端会开始丢帧，且**只在断线重连时复现**。

所以这里把两件事分开：
  - `Appender`：只管 seq 单调递增，加信封。**不认识任何业务字段**。
  - `to_frame()`：只管事件类型 → 帧类型、data 字段映射。

`app/runs.py` 的 RunRegistry 负责跨请求保存 seq，断线重连时沿用原 seq（绝不回退）。
"""

from __future__ import annotations

import time
from typing import Any

PROTOCOL_VERSION = 1

# 事件类型 → 下行帧类型。两边的名字基本一致，但 token 与 error 的处理有差异，
# 集中在这里是为了**契约变更时只改一处**。
EVENT_TO_FRAME: dict[str, str] = {
    "run.start": "run.start",
    "token": "token",
    "reasoning": "reasoning",
    "citation": "citation",
    "tool.call": "tool.call",
    "tool.result": "tool.result",
    "confirm.required": "confirm.required",
    "error": "error",
    "run.end": "run.end",
}


def now_ms() -> int:
    """毫秒时间戳，与 Java 侧 `System.currentTimeMillis()` 同口径。"""
    return int(time.time() * 1000)


def to_frame(event_type: str, data: dict[str, Any]) -> tuple[str, dict[str, Any]]:
    """把循环事件映射成 (帧类型, 帧 data)。

    未知事件类型原样透传，避免新加事件时静默丢帧——
    宁可前端不认识这个类型，也不要让一次工具的调用凭空消失。

    Args:
        event_type: 循环产出的事件类型。
        data: 事件数据。

    Returns:
        (帧类型, 帧数据)
    """
    frame_type = EVENT_TO_FRAME.get(event_type, event_type)
    return frame_type, data


class SeqAllocator:
    """一次运行的 seq 分配器。

    seq 从 1 开始单调递增，**永不回退**。每次 `next_frame()` 分配一个。
    该类不持有历史帧，补发交给 `runs.RunState`，因为补发需要缓存，
    而缓存的生命周期比循环本身长（循环结束后用户还可能重连看结果）。
    """

    __slots__ = ("_seq", "_run_id")

    def __init__(self, run_id: str) -> None:
        self._run_id = run_id
        self._seq = 0

    @property
    def last_seq(self) -> int:
        return self._seq

    def next_frame(self, event_type: str, data: dict[str, Any]) -> dict[str, Any]:
        """构造带信封的完整帧。"""
        self._seq += 1
        frame_type, frame_data = to_frame(event_type, data)
        return {
            "v": PROTOCOL_VERSION,
            "runId": self._run_id,
            "seq": self._seq,
            "ts": now_ms(),
            "type": frame_type,
            "data": frame_data,
        }


def error_frame_data(code: str, message: str, *, retriable: bool = False, where: str = "agent") -> dict[str, Any]:
    """构造 error 帧的 data，字段与契约第七节一致。"""
    return {"code": code, "message": message, "retriable": retriable, "where": where}
