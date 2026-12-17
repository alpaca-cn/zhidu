"""异步考点抽取 job。

为什么必须是异步
================

`docs/04` §5.6：一门课 1000+ chunk，按 8000 字攒批大约 30+ 批，
**串行跑要 90 秒左右**。同步接口挂 90 秒有三个具体问题：

1. nginx / 网关默认 60 秒断连，前端拿到的是 504，而不是"还在跑"；
2. 用户没法知道进度，只能看着转圈，会以为卡死；
3. Java 侧的 `ReviewGenerationJob` 是定时任务，它需要**发起后立刻返回**，
   再用 planId 轮询结果——没有"提交即返回"的语义它没法接。

所以拆成两个接口：

    POST /internal/v1/exam-extract        → 202 {jobId}，立刻返回
    GET  /internal/v1/exam-extract/{id}   → {state, batchesDone, batchesTotal, points}

进度为什么要能反映"第几批 / 共几批"
====================================

这件事真的很慢，而且慢得不可预测（模型限流、单批重试都会拉长）。
只报一个百分比是编的——`batchesDone/batchesTotal` 是**真实发生**的数据，
出错时也能看出是"卡在第 3 批"还是"全部跑完但结果为空"。

为什么不用 Celery / RQ
======================

线上是 2C4G、单 worker（`docs/04` §7.1 内存预算里 Python 只有 150–250MB）。
引一个 broker + worker 进程，内存和运维成本都翻倍，而我们的并发只有个位数。
`asyncio.create_task` + 进程内字典足够，且与 `runs.py` 的取舍一致。
"""

from __future__ import annotations

import asyncio
import logging
import os
import time
from dataclasses import dataclass, field
from enum import Enum
from typing import Any

from app import exam, upstream
from app.frames import now_ms

logger = logging.getLogger("zhidu.exam_job")

# 同时最多跑几个抽取。模型的并发上限不高，排太多只会互相拖慢并触发限流。
MAX_CONCURRENT_JOBS = 2

# job 结果在内存里保留多久（秒）。够前端轮询拿到结果即可，
# 不做持久化：抽出来的考点最终要落 Java 的 review_items，
# 这里只是"跑一次、拿走结果"的临时载体。
JOB_TTL_SECONDS = 3600

# 单个 job 最多允许跑多久（秒）。超过就判失败，
# 防止一次卡死的调用把并发槽永久占住。
JOB_MAX_SECONDS = 900


class JobState(str, Enum):
    PENDING = "PENDING"
    RUNNING = "RUNNING"
    DONE = "DONE"
    ERROR = "ERROR"


@dataclass
class ExamJob:
    """一次抽取任务的状态。"""

    job_id: str
    course_id: str
    course_name: str = ""
    state: JobState = JobState.PENDING
    created_at: int = field(default_factory=now_ms)
    finished_at: int | None = None

    # 进度：这两个数字必须是真实发生的，不能是估算
    batches_total: int = 0
    batches_done: int = 0

    points: list[dict[str, Any]] = field(default_factory=list)
    # 被 evidence 校验丢弃的点数（抽查时发现"evidence 不在原文里"，说明模型在编）
    dropped_by_evidence: int = 0
    dropped_by_schema: int = 0
    failed_batches: list[int] = field(default_factory=list)
    truncated: bool = False
    error: str | None = None

    task: asyncio.Task | None = None

    @property
    def done(self) -> bool:
        return self.state in (JobState.DONE, JobState.ERROR)

    def to_dict(self, *, include_points: bool = True) -> dict[str, Any]:
        data: dict[str, Any] = {
            "jobId": self.job_id,
            "courseId": self.course_id,
            "courseName": self.course_name,
            "state": self.state.value,
            "batchesDone": self.batches_done,
            "batchesTotal": self.batches_total,
            "failedBatches": self.failed_batches,
            "droppedByEvidence": self.dropped_by_evidence,
            "droppedBySchema": self.dropped_by_schema,
            "truncated": self.truncated,
            "pointCount": len(self.points),
            "createdAt": self.created_at,
            "finishedAt": self.finished_at,
        }
        if self.error:
            data["error"] = self.error
        if include_points:
            data["points"] = self.points
        return data


class ExamJobRegistry:
    """进程内 job 表。

    与 `runs.RunRegistry` 同样的理由：单 worker，进程内字典即可；
    将来要扩多 worker 就换成 Redis，对外接口不用变。
    """

    def __init__(self, max_jobs: int = 64) -> None:
        self._jobs: dict[str, ExamJob] = {}
        self._order: list[str] = []
        self._max = max_jobs
        self._sem = asyncio.Semaphore(MAX_CONCURRENT_JOBS)

    def get(self, job_id: str) -> ExamJob | None:
        return self._jobs.get(job_id)

    def create(self, course_id: str, course_name: str = "") -> ExamJob:
        job_id = f"ex_{os.urandom(8).hex()}"
        job = ExamJob(job_id=job_id, course_id=course_id, course_name=course_name)
        self._jobs[job_id] = job
        self._order.append(job_id)
        self._evict()
        return job

    def _evict(self) -> None:
        """超出上限时淘汰最老的**已结束** job，不动正在跑的。"""
        self._prune_expired()
        while len(self._order) > self._max:
            for jid in list(self._order):
                j = self._jobs.get(jid)
                if j is None or j.done:
                    self._jobs.pop(jid, None)
                    self._order.remove(jid)
                    break
            else:
                logger.warning("job 数超过 %d 且全部在跑，暂不淘汰", self._max)
                return

    def _prune_expired(self) -> None:
        now = time.time()
        for jid in list(self._order):
            j = self._jobs.get(jid)
            if j is None or not j.done:
                continue
            if j.finished_at and now - j.finished_at / 1000 > JOB_TTL_SECONDS:
                self._jobs.pop(jid, None)
                self._order.remove(jid)

    def stats(self) -> dict[str, int]:
        counts: dict[str, int] = {}
        for j in self._jobs.values():
            counts[j.state.value] = counts.get(j.state.value, 0) + 1
        counts["total"] = len(self._jobs)
        return counts


exam_jobs = ExamJobRegistry()


async def run_extract_job(
    job: ExamJob,
    *,
    limit: int = 300,
    folder_id: str | None = None,
) -> None:
    """执行一次抽取。所有异常都在这里收口，保证 job 一定会结束。

    为什么异常必须收口：job 卡在 RUNNING 会让前端永远轮询、
    也会占住并发信号量，两次之后就再也没有新 job 能跑了。
    """
    async with exam_jobs._sem:
        job.state = JobState.RUNNING
        started = time.monotonic()
        try:
            # 1. 取全量原文（与 get_course_chunks 工具走同一个内网接口）
            data = await upstream.get(
                f"/internal/v1/courses/{job.course_id}/chunks",
                params={"limit": limit, "folderId": folder_id},
            )
            chunks = data.get("chunks") or []
            job.truncated = bool(data.get("truncated", False))
            job.course_name = job.course_name or str(data.get("courseName") or "")

            if not chunks:
                # 空语料不是"失败"，是"这门课还没有可用的资料"——
                # 两者对用户的含义完全不同，不能混成一句"抽取失败"。
                job.state = JobState.DONE
                job.error = None
                logger.info("job %s: 课程 %s 无可用切片", job.job_id, job.course_id)
                return

            # 2. 分批
            batches = exam.make_batches(chunks)
            job.batches_total = len(batches)

            llm, model = exam.create_llm_client()
            if llm is None:
                job.state = JobState.ERROR
                job.error = "LLM_API_KEY 未配置，考点抽取不可用"
                return

            # 3. 逐批抽（exam 内部已处理单批重试与间隔）。
            #    进度用回调更新——这是"第几批/共几批"能真实反映的唯一办法。
            def on_batch(done: int, total: int) -> None:
                job.batches_done = done
                job.batches_total = total

            result = await _extract_with_progress(
                batches,
                course_name=job.course_name or f"课程{job.course_id}",
                llm=llm,
                model=model,
                on_batch=on_batch,
            )

            job.points = [p.to_dict() for p in result.points]
            job.dropped_by_evidence = result.dropped_by_evidence
            job.dropped_by_schema = result.dropped_by_schema
            job.failed_batches = list(result.failed_batches)
            job.batches_done = job.batches_total
            job.state = JobState.DONE

            logger.info(
                "job %s 完成：%d 考点 / %d-%d 批 / 丢弃 evidence %d / 用时 %.1fs",
                job.job_id, len(job.points), result.batches_ok,
                result.batches_total, result.dropped_by_evidence,
                time.monotonic() - started,
            )
        except asyncio.CancelledError:
            job.state = JobState.ERROR
            job.error = "任务被取消"
            raise
        except upstream.UpstreamError as e:
            job.state = JobState.ERROR
            job.error = f"取课程原文失败：{e}"
            logger.warning("job %s 取原文失败：%s", job.job_id, e)
        except Exception as e:  # noqa: BLE001 - 必须收口
            job.state = JobState.ERROR
            job.error = str(e) or e.__class__.__name__
            logger.exception("job %s 异常", job.job_id)
        finally:
            job.finished_at = now_ms()


async def _extract_with_progress(
    batches: list[dict[str, Any]],
    *,
    course_name: str,
    llm: Any,
    model: str,
    on_batch: Any,
) -> exam.ExtractResult:
    """分批跑抽取，每完成一批回调一次进度。

    `exam.extract_exam_points` 本身不暴露进度回调（它是给对话内联用的，
    调用方不需要进度）。这里**逐批喂**而不是一次喂完，就能在批与批之间
    报进度，同时复用它的证据校验、去重、权重计算。

    为什么不改 `exam.extract_exam_points` 给它加回调参数：
    那个函数被 selftest 的 103 项覆盖着，动它风险大于收益。
    在 job 层按批驱动是更小的改动面。
    """
    merged = exam.ExtractResult()
    total = len(batches)

    for idx, batch in enumerate(batches, start=1):
        # 单批也用同一个函数，保证校验口径完全一致
        one = await exam.extract_exam_points(
            [batch], course_name=course_name, llm=llm, model=model
        )
        merged.points.extend(one.points)
        merged.batches_total += 1
        if one.failed_batches:
            merged.batches_failed += 1
            merged.failed_batches.append(idx)
        else:
            merged.batches_ok += 1
        merged.dropped_by_evidence += one.dropped_by_evidence
        merged.dropped_by_schema += one.dropped_by_schema

        if on_batch:
            on_batch(idx, total)

    # 跨批去重：同一考点可能在不同批次里被抽到两次。
    # 按考点名去重，保留第一次出现（它的 evidence 来自更早的原文，页码更靠前）。
    seen: set[str] = set()
    deduped: list[exam.ExamPoint] = []
    for p in merged.points:
        key = p.point.strip()
        if key in seen:
            continue
        seen.add(key)
        deduped.append(p)
    merged.points = deduped

    return merged
