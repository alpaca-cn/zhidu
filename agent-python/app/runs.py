"""运行注册表：seq 分配、帧缓冲（断线补发）、取消、人工确认挂起。

为什么需要它
============

Agent 循环是**异步生成器**，它不知道外面是谁在听、听到第几帧了。但契约要求：

  1. `seq` per-run 从 1 单调递增，**跨重连不变**——所以 seq 必须比单次连接活得久。
  2. 断线重连发 `run.resume{lastSeq}` 要能补齐——所以帧要缓存，且补发**沿用原 seq**。
  3. `run.cancel` 要能中断循环——所以循环每轮必须查一次取消标志。
  4. `confirm.required` 之后要**挂起等待**——循环 await 一个 future，
     由另一个 HTTP 请求（`/runs/{id}/confirm`）来 set。

这四件事都不能塞进 loop.py：循环应当是无状态的（单测可以直接 new 出来跑，
不用起 HTTP 服务），注册表才有状态。

**为什么不用 asyncio.Queue 做每个连接的通道**：TS 前端断线重连时，旧连接可能还挂着，
两个连接同时从队列里 `get()` 会**互相偷帧**（一人拿到 seq=7，另一人就永远丢了 7）。
改成"所有连接都从同一个帧列表按 seq 游标扫描 + 一个 Event 通知"，天然支持多标签页
扇出，也不会丢帧。

状态机
======

    PENDING ──start──► RUNNING ──┬──► DONE
                                 ├──► CANCELLED   （收到 run.cancel）
                                 └──► ERROR

    RUNNING ──confirm.required──► WAITING_CONFIRM ──confirm──► RUNNING
                                                 └──超时──► RUNNING（按拒绝处理）
"""

from __future__ import annotations

import asyncio
import logging
import time
from dataclasses import dataclass, field
from enum import Enum
from typing import Any, AsyncIterator

from app.frames import SeqAllocator, now_ms

logger = logging.getLogger("zhidu.runs")

# 帧缓冲上限：一次 run 正常不超过几百帧。
# 设上限是防止某次把 topK 调到 100 造成内存泄漏；超限后丢弃最老的，
# 代价是极老的历史补不回来——但这比 OOM 好，且会在日志里留痕。
MAX_BUFFERED_FRAMES = 500

# confirm 等待上限，与契约 `confirm.required.data.expiresAt` 对应
CONFIRM_TIMEOUT_SECONDS = float(120)

# 读取帧时等待新帧的轮询间隔：同时充当心跳节拍
READ_WAIT_SECONDS = 15.0


class RunState(str, Enum):
    PENDING = "PENDING"
    RUNNING = "RUNNING"
    WAITING_CONFIRM = "WAITING_CONFIRM"
    DONE = "DONE"
    CANCELLED = "CANCELLED"
    ERROR = "ERROR"


class ConfirmDecision(str, Enum):
    APPROVE = "approve"
    REJECT = "reject"


@dataclass
class Run:
    """一次问答运行的运行时状态。"""

    run_id: str
    user_id: str
    role: str
    course_id: str | None = None
    skill_id: str | None = None
    state: RunState = RunState.PENDING
    created_at: int = field(default_factory=now_ms)
    finished_at: int | None = None

    # seq 分配与帧缓冲
    _seq: SeqAllocator = field(init=False)
    frames: list[dict[str, Any]] = field(default_factory=list)

    # 帧更新的通知信号（自动清空，读方自行 clear → scan）
    _dirty: asyncio.Event = field(init=False)

    # 取消
    cancel_event: asyncio.Event = field(init=False)

    # 人工确认：callId -> future
    pending_confirms: dict[str, asyncio.Future] = field(default_factory=dict)
    confirm_timeouts: dict[str, float] = field(default_factory=dict)

    # 驱动任务
    task: asyncio.Task | None = None
    ended: bool = False

    # 统计（供 /health）
    usage: dict[str, int] = field(default_factory=dict)
    finish_reason: str | None = None

    def __post_init__(self) -> None:
        self._seq = SeqAllocator(self.run_id)
        self._dirty = asyncio.Event()
        self.cancel_event = asyncio.Event()

    # ---------- 帧 ----------

    @property
    def last_seq(self) -> int:
        return self._seq.last_seq

    def push(self, event_type: str, data: dict[str, Any]) -> dict[str, Any]:
        """分配 seq、构造帧、写入缓冲区，并唤醒所有正在读的连接。

        Returns:
            完整帧（含信封），调用方直接序列化下发。
        """
        frame = self._seq.next_frame(event_type, data)
        self.frames.append(frame)
        if len(self.frames) > MAX_BUFFERED_FRAMES:
            self.frames.pop(0)
            logger.warning("run %s 帧缓冲超上限 %d，丢弃最老帧", self.run_id, MAX_BUFFERED_FRAMES)
        self._dirty.set()
        return frame

    def replay_from(self, last_seq: int) -> list[dict[str, Any]]:
        """断线补发：返回 seq > last_seq 的所有帧，沿用原 seq。"""
        return [f for f in self.frames if f["seq"] > last_seq]

    async def frames_after(self, last_seq: int) -> AsyncIterator[dict[str, Any]]:
        """按 seq 游标持续读取帧，直到运行结束且已读完。

        多标签页可以同时调用：每个连接有自己的游标，互不抢帧。

        Args:
            last_seq: 客户端已经收到的最大 seq，从它之后开始给。
        """
        cursor = last_seq
        while True:
            # 先清信号再扫描：避免"扫描完到 wait 之间来了新帧"的丢唤醒
            self._dirty.clear()
            for frame in list(self.frames):
                if frame["seq"] > cursor:
                    cursor = frame["seq"]
                    yield frame

            if self.ended:
                # 结束前可能又 push 了收尾帧，再扫一遍确认没有遗漏
                if not any(f["seq"] > cursor for f in self.frames):
                    return
                continue

            try:
                await asyncio.wait_for(self._dirty.wait(), timeout=READ_WAIT_SECONDS)
            except (asyncio.TimeoutError, TimeoutError):
                self.expire_confirms()
                continue

    # ---------- 驱动 ----------

    async def drive(self, events: AsyncIterator[Any]) -> None:
        """消费 Agent 循环的事件，逐帧入缓冲。

        所有异常都在这里收口：无论循环怎么挂，`run.end` 一定发出
        （契约要求 run.end 必发），`ended` 一定置位（否则读方永远等下去）。
        """
        self.state = RunState.RUNNING
        try:
            async for ev in events:
                frame = self.push(ev.type, ev.data)
                if ev.type == "run.end":
                    self.finish_reason = ev.data.get("finishReason")
                    self.usage = ev.data.get("usage") or {}
        except asyncio.CancelledError:
            logger.info("run %s 驱动任务被取消", self.run_id)
            self.push("error", {"code": "TIMEOUT", "message": "运行被中断", "retriable": False})
            self.push("run.end", {"finishReason": "cancel", "usage": self.usage})
            self.finish(RunState.CANCELLED)
            raise
        except Exception as e:  # noqa: BLE001 - 必须收口，保证 run.end 必发
            logger.exception("run %s 执行异常", self.run_id)
            self.push("error", {"code": "INTERNAL", "message": str(e), "retriable": False})
            self.push("run.end", {"finishReason": "error", "usage": self.usage})
            self.finish(RunState.ERROR)
        else:
            if self.state not in (RunState.CANCELLED, RunState.ERROR):
                self.finish(RunState.CANCELLED if self.cancelled else RunState.DONE)
        finally:
            self.ended = True
            self._dirty.set()

    # ---------- 取消 ----------

    @property
    def cancelled(self) -> bool:
        return self.cancel_event.is_set()

    def cancel(self, reason: str = "user_cancel") -> bool:
        """标记取消。循环在下一次检查点退出。

        Returns:
            True 表示本次调用真正触发了取消；False 表示已经取消过（幂等）。
        """
        if self.cancel_event.is_set():
            return False
        logger.info("run %s 收到取消请求（%s）", self.run_id, reason)
        self.cancel_event.set()
        # 唤醒所有等待中的确认（按拒绝处理），否则循环会卡在 await 上
        for call_id, fut in list(self.pending_confirms.items()):
            if not fut.done():
                fut.set_result((ConfirmDecision.REJECT, None))
            self.pending_confirms.pop(call_id, None)
            self.confirm_timeouts.pop(call_id, None)
        return True

    # ---------- 人工确认 ----------

    def wait_confirm(self, call_id: str, *, timeout: float = CONFIRM_TIMEOUT_SECONDS) -> asyncio.Future:
        """注册一个等待确认的 future，交给循环 await。"""
        loop = asyncio.get_event_loop()
        fut: asyncio.Future = loop.create_future()
        self.pending_confirms[call_id] = fut
        self.confirm_timeouts[call_id] = time.monotonic() + timeout
        self.state = RunState.WAITING_CONFIRM
        return fut

    def resolve_confirm(self, call_id: str, decision: str, args: dict[str, Any] | None) -> bool:
        """外部 HTTP 请求回填确认结果。

        Returns:
            True 成功唤醒；False 没有这个待确认项（已超时 / callId 写错 / 已处理过）。
        """
        fut = self.pending_confirms.get(call_id)
        if fut is None:
            logger.warning("run %s 收到未知 callId 的确认: %s", self.run_id, call_id)
            return False
        if fut.done():
            return False
        try:
            dec = ConfirmDecision(decision)
        except ValueError:
            logger.warning("非法 decision=%s，按拒绝处理", decision)
            dec = ConfirmDecision.REJECT
        fut.set_result((dec, args))
        self.pending_confirms.pop(call_id, None)
        self.confirm_timeouts.pop(call_id, None)
        self.state = RunState.RUNNING
        return True

    def expire_confirms(self) -> list[str]:
        """把已超时的确认按拒绝处理，返回超时的 callId 列表。"""
        expired: list[str] = []
        now = time.monotonic()
        for call_id, deadline in list(self.confirm_timeouts.items()):
            if now < deadline:
                continue
            fut = self.pending_confirms.pop(call_id, None)
            self.confirm_timeouts.pop(call_id, None)
            if fut is not None and not fut.done():
                fut.set_result((ConfirmDecision.REJECT, None))
            expired.append(call_id)
            logger.info("run %s 的确认 %s 超时，按拒绝处理", self.run_id, call_id)
        return expired

    # ---------- 收尾 ----------

    def finish(self, state: RunState) -> None:
        if self.state in (RunState.DONE, RunState.ERROR, RunState.CANCELLED):
            return
        self.state = state
        self.finished_at = now_ms()

    @property
    def busy(self) -> bool:
        """是否已有驱动任务在跑（防止同一 runId 被重复驱动）。"""
        return self.task is not None and not self.task.done()


class RunRegistry:
    """全局运行表。

    Notes:
        进程内字典即可：线上是 uvicorn **单 worker**（docs/04 §7.1 的内存预算里
        Python 只有 150–250MB，多 worker 会翻倍）。将来要扩多 worker，
        把这里换成 Redis 就行，对外接口不用变。
    """

    def __init__(self, max_runs: int = 200) -> None:
        self._runs: dict[str, Run] = {}
        self._order: list[str] = []
        self._max = max_runs

    def create(
        self,
        run_id: str,
        *,
        user_id: str,
        role: str,
        course_id: str | None = None,
        skill_id: str | None = None,
    ) -> Run:
        """登记一次运行。同 runId 重复提交（含重连）复用旧对象，保留 seq 与缓冲。"""
        existing = self._runs.get(run_id)
        if existing is not None:
            logger.info("run %s 已存在，复用（lastSeq=%d state=%s）",
                        run_id, existing.last_seq, existing.state.value)
            return existing

        run = Run(run_id=run_id, user_id=user_id, role=role,
                  course_id=course_id, skill_id=skill_id)
        self._runs[run_id] = run
        self._order.append(run_id)
        self._evict()
        return run

    def get(self, run_id: str) -> Run | None:
        return self._runs.get(run_id)

    def remove(self, run_id: str) -> None:
        self._runs.pop(run_id, None)
        if run_id in self._order:
            self._order.remove(run_id)

    def _evict(self) -> None:
        """超出上限时淘汰最老的**已结束**运行，不动正在跑的。"""
        while len(self._order) > self._max:
            for rid in list(self._order):
                run = self._runs.get(rid)
                if run is None or run.state in (RunState.DONE, RunState.ERROR, RunState.CANCELLED):
                    self.remove(rid)
                    break
            else:
                logger.warning("运行数超过 %d 且全部在运行中，暂不淘汰", self._max)
                return

    def stats(self) -> dict[str, int]:
        """给 /health 用，便于排障时一眼看出有没有 run 泄漏。"""
        counts: dict[str, int] = {}
        for run in self._runs.values():
            counts[run.state.value] = counts.get(run.state.value, 0) + 1
        counts["total"] = len(self._runs)
        return counts


# 全局实例
run_registry = RunRegistry()
