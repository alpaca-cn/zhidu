"""学情工具的数据源优先级与降级行为。

为什么单独写这一组
==================
`get_learning_stats` 现在有两条路：

  1. `/courses/{id}/mastery`  —— 真实 review_items 数据（优先）
  2. `/courses/{id}/stats`    —— D1 静态 mock（兜底，且只有它有班级聚合）

这两种路径的行为差异**不会在真实环境里同时出现**：生产上第 1 条永远成功，
第 2 条的降级分支就永远跑不到，然后某天 Java 那边 `/mastery` 挂掉，
才发现降级写错了。所以这里用假 upstream 把两条路都钉住。

另外验证一个容易写错的点：`mastery` 是 0-3 的整数，
对外暴露的 `masteryScore` 必须归一成 0-1，否则和学情页混用时会差 3 倍。
"""

from __future__ import annotations

import asyncio
from typing import Any

import pytest

from app import upstream
from app.tools import learning_stats as ls
from app.tools.registry import ToolContext


class FakeUpstream:
    """记录调用、按路径返回预设响应。"""

    def __init__(self, mastery: Any = None, stats: Any = None) -> None:
        self.mastery = mastery
        self.stats = stats
        self.calls: list[tuple[str, dict]] = []

    async def get(self, path: str, params: dict | None = None) -> dict:
        self.calls.append((path, params or {}))
        if path.endswith("/mastery"):
            if isinstance(self.mastery, Exception):
                raise self.mastery
            if self.mastery is None:
                raise upstream.UpstreamError("HTTP 404: no mastery")
            return self.mastery
        if path.endswith("/stats"):
            if isinstance(self.stats, Exception):
                raise self.stats
            return self.stats or {}
        raise AssertionError(f"未预期的路径: {path}")

    @property
    def paths(self) -> list[str]:
        return [c[0] for c in self.calls]


@pytest.fixture()
def ctx() -> ToolContext:
    return ToolContext(user_id="2", role="STUDENT", course_id="1")


def run(handler, args, ctx):
    return asyncio.run(handler(args, ctx))


def test_prefers_real_mastery(monkeypatch, ctx):
    """有真实掌握度时，不应该再打 mock 的 /stats。"""
    fake = FakeUpstream(
        mastery={
            "courseId": "1",
            "items": [
                {"itemId": "ri_1", "knowledgePoint": "死锁的四个必要条件", "mastery": 0},
                {"itemId": "ri_2", "knowledgePoint": "银行家算法", "mastery": 1},
                {"itemId": "ri_3", "knowledgePoint": "进程状态转换", "mastery": 3},
            ],
        }
    )
    monkeypatch.setattr(ls.upstream, "get", fake.get)

    res = run(ls.get_learning_stats, {}, ctx)

    assert res.ok is True
    assert res.data["source"] == "review_items"
    # mastery=3 的应该被 weakOnly 过滤掉
    points = [w["knowledgePoint"] for w in res.data["weakPoints"]]
    assert points == ["死锁的四个必要条件", "银行家算法"]
    # 掌握度低的排前面
    assert res.data["weakPoints"][0]["mastery"] == 0
    # 只打了 /mastery，没打 /stats
    assert all("/mastery" in p for p in fake.paths), fake.paths


def test_mastery_score_is_normalised(monkeypatch, ctx):
    """0-3 的 mastery 要归一成 0-1 的 masteryScore。"""
    fake = FakeUpstream(
        mastery={"items": [{"itemId": "ri_1", "knowledgePoint": "x", "mastery": 0}]}
    )
    monkeypatch.setattr(ls.upstream, "get", fake.get)

    res = run(ls.get_learning_stats, {}, ctx)
    assert res.data["weakPoints"][0]["masteryScore"] == 0.0

    fake2 = FakeUpstream(
        mastery={"items": [{"itemId": "ri_2", "knowledgePoint": "y", "mastery": 1}]}
    )
    monkeypatch.setattr(ls.upstream, "get", fake2.get)
    res2 = run(ls.get_learning_stats, {}, ctx)
    # 1/3 = 0.333（不是 1）
    assert res2.data["weakPoints"][0]["masteryScore"] == 0.333


def test_falls_back_to_stats_when_mastery_unavailable(monkeypatch, ctx):
    """真实数据挂了要降级，而不是整轮报错。"""
    fake = FakeUpstream(
        mastery=upstream.UpstreamError("HTTP 500"),
        stats={
            "avg": 76.5,
            "weakPoints": [{"knowledgePoint": "页面置换算法", "masteryScore": 0.61}],
            "trend": [{"week": "2026-W50", "score": 76.5}],
            "note": "个人学情数据",
        },
    )
    monkeypatch.setattr(ls.upstream, "get", fake.get)

    res = run(ls.get_learning_stats, {}, ctx)

    assert res.ok is True
    assert res.data["source"] == "stats_mock"
    assert res.data["avg"] == 76.5
    assert res.data["weakPoints"][0]["knowledgePoint"] == "页面置换算法"
    # 确实先试了 /mastery，再退到 /stats
    assert "/mastery" in fake.paths[0]
    assert "/stats" in fake.paths[-1]


def test_class_scope_skips_mastery(monkeypatch, ctx):
    """班级维度只有 /stats 有，不该先打 /mastery 白跑一趟。"""
    teacher = ToolContext(user_id="1", role="TEACHER", course_id="1")
    fake = FakeUpstream(stats={"avg": 80.0, "weakPoints": [], "note": "班级维度数据已脱敏"})
    monkeypatch.setattr(ls.upstream, "get", fake.get)

    res = run(ls.get_learning_stats, {"scope": "class"}, teacher)

    assert res.ok is True
    assert fake.paths == ["/internal/v1/courses/1/stats"], fake.paths
    assert res.data["source"] == "stats_class"


def test_student_cannot_query_class(monkeypatch, ctx):
    """学生查班级直接拒，且不该发出任何请求。"""
    fake = FakeUpstream()
    monkeypatch.setattr(ls.upstream, "get", fake.get)

    res = run(ls.get_learning_stats, {"scope": "class"}, ctx)

    assert res.ok is False
    assert "FORBIDDEN" in (res.error or "")
    assert fake.calls == []


def test_both_sources_down_reports_unavailable(monkeypatch, ctx):
    """两条路都挂时给明确的不可用，不要抛异常打断循环。"""
    fake = FakeUpstream(
        mastery=upstream.UpstreamError("HTTP 500"),
        stats=upstream.UpstreamError("HTTP 503"),
    )
    monkeypatch.setattr(ls.upstream, "get", fake.get)

    res = run(ls.get_learning_stats, {}, ctx)

    assert res.ok is False
    assert res.summary == "学情接口暂不可用"


def test_real_mastery_empty_is_not_failure(monkeypatch, ctx):
    """真实数据返回空列表是"还没有复习条目"，不是故障。

    这是最容易写错的一处：空列表若当成失败，就会去降级打 mock，
    于是学生明明没有复习记录，却看到一份编造的学情。
    """
    fake = FakeUpstream(mastery={"items": []})
    monkeypatch.setattr(ls.upstream, "get", fake.get)

    res = run(ls.get_learning_stats, {}, ctx)

    assert res.ok is True
    assert res.data["source"] == "review_items"
    assert res.data["weakPoints"] == []
    assert "/stats" not in fake.paths
