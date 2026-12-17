"""异步考点抽取 job 的行为。

为什么单独测这一组
==================
`exam.extract_exam_points` 已经被 selftest 覆盖了 100+ 项，但它测的是**单批**。
job 层新增的风险全在"批与批之间"和"生命周期"上：

  1. 进度必须真实（batchesDone 真的要动），否则前端轮询毫无意义
  2. 跨批去重（同一考点在两批里都被抽到，不能落两份）
  3. 空语料 ≠ 失败（没资料和抽取出错，对用户的含义完全不同）
  4. 异常必须收口（job 卡在 RUNNING 会永久占住并发槽，两次之后全站不可用）
  5. 没有 Key 时明确报错而不是假装在跑

这些分支在正常路径上都不会触发，不写测试就永远测不到。
"""

from __future__ import annotations

import asyncio
from typing import Any

import pytest

from app import exam, upstream
from app import exam_job as ej


# ---------------------------------------------------------------- 假件


class FakeUpstream:
    def __init__(self, chunks: Any = None) -> None:
        self.chunks = chunks if chunks is not None else [
            {"id": "c1", "text": "互斥条件是死锁的必要条件之一", "fileName": "第3章.pptx", "page": 93},
            {"id": "c2", "text": "请求和保持条件指进程已持有资源又请求新资源", "fileName": "第3章.pptx", "page": 94},
            {"id": "c3", "text": "不剥夺条件的含义", "fileName": "第3章.pptx", "page": 95},
        ]
        self.calls: list[tuple[str, dict]] = []

    async def get(self, path: str, params: dict | None = None) -> dict:
        self.calls.append((path, params or {}))
        if isinstance(self.chunks, Exception):
            raise self.chunks
        return {"chunks": self.chunks, "truncated": False, "total": len(self.chunks)}


class FakePoint:
    def __init__(self, point: str) -> None:
        self.point = point

    def to_dict(self) -> dict[str, Any]:
        return {"point": self.point}


class FakeResult:
    def __init__(self, points: list[FakePoint], failed: list[int] | None = None) -> None:
        self.points = points
        self.failed_batches = failed or []
        self.dropped_by_evidence = 0
        self.dropped_by_schema = 0


def _patch_exam(monkeypatch, *, batches_per_call: int = 1, points: list[str] | None = None,
                failed: list[int] | None = None):
    """把 exam.make_batches / create_llm_client / extract_exam_points 换成假件。"""
    points = points or ["死锁的四个必要条件"]

    def fake_make_batches(chunks):
        # 每个 chunk 一批，便于验证进度从 1 走到 N
        return [{"chunks": [c]} for c in chunks]

    def fake_client():
        return (object(), "fake-model")

    async def fake_extract(batches, *, course_name, llm, model):
        return FakeResult([FakePoint(p) for p in points], failed)

    monkeypatch.setattr(exam, "make_batches", fake_make_batches)
    monkeypatch.setattr(exam, "create_llm_client", fake_client)
    monkeypatch.setattr(exam, "extract_exam_points", fake_extract)


@pytest.fixture(autouse=True)
def _reset_registry():
    ej.exam_jobs._jobs.clear()
    ej.exam_jobs._order.clear()
    yield


# ---------------------------------------------------------------- 用例


def test_progress_reaches_total(monkeypatch):
    """batchesDone 必须真的从 1 走到 N——这是进度有意义的前提。"""
    fu = FakeUpstream()
    monkeypatch.setattr(ej.upstream, "get", fu.get)
    _patch_exam(monkeypatch)

    job = ej.exam_jobs.create("1", "操作系统")
    seen: list[tuple[int, int]] = []

    # 直接观察 job 上的进度字段，而不是去 wrap 内部函数——
    # 早先试过替换 _extract_with_progress 再回调原函数，
    # 结果 lambda 捕获了自己（闭包指向被替换后的名字），无限递归。
    # 从被测对象的外部属性观察，既不侵入实现也不会自我指向。
    orig_run = ej.run_extract_job

    async def watching_run(j, **kw):
        task = asyncio.create_task(orig_run(j, **kw))
        while not task.done():
            if j.batches_done:
                seen.append((j.batches_done, j.batches_total))
            await asyncio.sleep(0)
        await task
        seen.append((j.batches_done, j.batches_total))
        return None

    asyncio.run(watching_run(job, limit=300))

    assert job.state == ej.JobState.DONE
    assert job.batches_total == 3
    assert job.batches_done == 3
    # 进度单调不减，且最后停在总数
    done_values = [d for d, _ in seen]
    assert done_values == sorted(done_values), done_values
    assert done_values[-1] == 3


def test_dedupes_points_across_batches(monkeypatch):
    """同一考点在两批里都被抽到，只能留一份。"""
    fu = FakeUpstream()
    monkeypatch.setattr(ej.upstream, "get", fu.get)
    # 每次调用都返回同一个考点 → 3 批共 9 个，去重后应为 1
    _patch_exam(monkeypatch, points=["死锁的四个必要条件"])

    job = ej.exam_jobs.create("1", "操作系统")
    asyncio.run(ej.run_extract_job(job, limit=300))

    assert job.state == ej.JobState.DONE
    assert len(job.points) == 1, job.points


def test_empty_chunks_is_not_error(monkeypatch):
    """空语料是"这门课还没有资料"，不是"抽取失败"。"""
    fu = FakeUpstream(chunks=[])
    monkeypatch.setattr(ej.upstream, "get", fu.get)
    _patch_exam(monkeypatch)

    job = ej.exam_jobs.create("9", "")
    asyncio.run(ej.run_extract_job(job, limit=300))

    assert job.state == ej.JobState.DONE
    assert job.error is None
    assert job.points == []


def test_upstream_failure_is_contained(monkeypatch):
    """上游挂了要落到 ERROR，且 job 一定结束（不能卡在 RUNNING）。"""
    fu = FakeUpstream(chunks=upstream.UpstreamError("HTTP 503"))
    monkeypatch.setattr(ej.upstream, "get", fu.get)
    _patch_exam(monkeypatch)

    job = ej.exam_jobs.create("1", "")
    asyncio.run(ej.run_extract_job(job, limit=300))

    assert job.state == ej.JobState.ERROR
    assert "取课程原文失败" in (job.error or "")
    assert job.finished_at is not None


def test_unexpected_exception_is_contained(monkeypatch):
    """任何异常都要收口——job 卡在 RUNNING 会永久占住并发槽。"""
    fu = FakeUpstream()
    monkeypatch.setattr(ej.upstream, "get", fu.get)

    def boom(_chunks):
        raise RuntimeError("批次构造炸了")

    monkeypatch.setattr(exam, "make_batches", boom)

    job = ej.exam_jobs.create("1", "")
    asyncio.run(ej.run_extract_job(job, limit=300))

    assert job.state == ej.JobState.ERROR
    assert "批次构造炸了" in (job.error or "")
    assert job.finished_at is not None


def test_no_llm_key_reports_error(monkeypatch):
    """没配 Key 要明确报错，而不是"跑完了但 0 个考点"。"""
    fu = FakeUpstream()
    monkeypatch.setattr(ej.upstream, "get", fu.get)
    monkeypatch.setattr(exam, "make_batches", lambda chunks: [{"chunks": chunks}])
    monkeypatch.setattr(exam, "create_llm_client", lambda: (None, ""))

    job = ej.exam_jobs.create("1", "")
    asyncio.run(ej.run_extract_job(job, limit=300))

    assert job.state == ej.JobState.ERROR
    assert "LLM_API_KEY" in (job.error or "")


def test_failed_batch_recorded(monkeypatch):
    """单批失败要记进 failedBatches，但整体仍算 DONE。"""
    fu = FakeUpstream()
    monkeypatch.setattr(ej.upstream, "get", fu.get)
    _patch_exam(monkeypatch, failed=[1])

    job = ej.exam_jobs.create("1", "")
    asyncio.run(ej.run_extract_job(job, limit=300))

    assert job.state == ej.JobState.DONE
    assert len(job.failed_batches) == 3
    assert job.batches_total == 3


def test_to_dict_includes_progress_fields():
    """对外字段名要和前端/Java 约定一致。"""
    job = ej.exam_jobs.create("1", "操作系统")
    job.batches_total = 5
    job.batches_done = 2
    d = job.to_dict()

    assert d["jobId"].startswith("ex_")
    assert d["batchesTotal"] == 5
    assert d["batchesDone"] == 2
    assert d["state"] == "PENDING"
    assert "points" in d


def test_include_points_false_omits_body():
    """轮询阶段不该回上百个考点的正文。"""
    job = ej.exam_jobs.create("1", "")
    job.points = [{"point": "x"}]
    d = job.to_dict(include_points=False)
    assert "points" not in d
    assert d["pointCount"] == 1


def test_eviction_prefers_finished_jobs():
    """超出上限时先淘汰已结束的，不动正在跑的。"""
    reg = ej.ExamJobRegistry(max_jobs=2)
    a = reg.create("1", "")
    a.state = ej.JobState.DONE
    b = reg.create("2", "")
    reg.create("3", "")  # 触发淘汰

    assert reg.get(a.job_id) is None, "已结束的应先被淘汰"
    assert reg.get(b.job_id) is not None
