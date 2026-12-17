"""工具：学情统计。

两个数据源，**优先真实数据**：

  GET /internal/v1/courses/{courseId}/mastery
      真实数据（review_items 表）。逐知识点的掌握度，是"抓薄弱点"的正解。

  GET /internal/v1/courses/{courseId}/stats?scope=&studentId=
      D1 遗留的静态 mock（ToolMockController 里写死 avg=76.5）。
      scope=class 的班级聚合只有它有，所以**保留为兜底**。

**合规约束**：scope=class 时学生无权查询，且服务端只返回聚合值与伪名。
"""

from __future__ import annotations

import logging
from typing import Any

from app import upstream
from app.tools.registry import Tool, ToolContext, ToolResult, registry

logger = logging.getLogger("zhidu.tools.stats")

# mastery <= 1 视为薄弱点，与 update_mastery 工具、错题本页面的口径一致
WEAK_THRESHOLD = 1


async def _weak_points_from_mastery(course_id: str) -> list[dict[str, Any]]:
    """从真实掌握度数据里挑出薄弱知识点。

    返回结构与 mock 的 `weakPoints` 对齐（knowledgePoint / masteryScore），
    这样上层（prompt、页面）不用区分数据来源。

    mastery 是 0-3 的整数，`masteryScore` 归一成 0-1 便于和学情页混用。
    """
    data = await upstream.get(
        f"/internal/v1/courses/{course_id}/mastery",
        params={"weakOnly": "true"},
    )
    items = data.get("items") or []
    out: list[dict[str, Any]] = []
    for it in items:
        m = it.get("mastery")
        m = 0 if m is None else int(m)
        if m > WEAK_THRESHOLD:
            continue
        out.append(
            {
                "knowledgePoint": it.get("knowledgePoint"),
                "masteryScore": round(m / 3, 3),
                # 下面两个字段给"排复习计划"直接复用，省一次查询
                "reviewItemId": it.get("itemId"),
                "mastery": m,
            }
        )
    # 掌握度低的排前面：模型据此决定先练哪个
    out.sort(key=lambda x: x["mastery"])
    return out


async def get_learning_stats(args: dict[str, Any], ctx: ToolContext) -> ToolResult:
    course_id = args.get("courseId") or ctx.course_id
    if not course_id:
        return ToolResult(ok=False, error="INVALID_ARGUMENT: 缺少 courseId", summary="缺少课程信息")

    scope = args.get("scope") or "self"

    # 学生不能查班级维度
    if scope == "class" and ctx.role != "TEACHER":
        logger.warning("学生 %s 试图查询班级学情，已拒绝", ctx.user_id)
        return ToolResult(
            ok=False,
            error="FORBIDDEN: 学生只能查询自己的学情（scope=self）",
            summary="无权查看班级学情",
        )

    # 1) 优先真实掌握度（仅 self 维度有）。失败就静默降级到 mock，
    #    不让"学情拿不到"把整轮问答打断。
    if scope == "self":
        try:
            weak = await _weak_points_from_mastery(course_id)
            return ToolResult(
                ok=True,
                data={"weakPoints": weak, "source": "review_items", "note": "来自复习条目的真实掌握度"},
                summary=(
                    f"识别到 {len(weak)} 个薄弱知识点" if weak else "暂无薄弱知识点（掌握度都 ≥2）"
                ),
            )
        except upstream.UpstreamError as e:
            logger.info("真实掌握度不可用，降级到 /stats：%s", e)

    # 2) 兜底：D1 的静态学情（含班级聚合）
    try:
        data = await upstream.get(
            f"/internal/v1/courses/{course_id}/stats",
            params={"scope": scope, "studentId": ctx.user_id if scope == "self" else None},
        )
    except upstream.UpstreamError as e:
        return ToolResult(ok=False, error=str(e), summary="学情接口暂不可用")

    weak = data.get("weakPoints", [])
    return ToolResult(
        ok=True,
        data={
            "avg": data.get("avg"),
            "weakPoints": weak,
            "trend": data.get("trend", []),
            "note": data.get("note"),
            "source": "stats_mock" if scope == "self" else "stats_class",
        },
        summary=f"识别到 {len(weak)} 个薄弱知识点",
    )


registry.register(
    Tool(
        name="get_learning_stats",
        description=(
            "获取学习统计与薄弱知识点。scope=self 查自己的，scope=class 查班级（仅教师）。"
            "生成复习计划前用它确定重点。"
        ),
        parameters={
            "type": "object",
            "properties": {
                "courseId": {"type": "string", "description": "课程 ID"},
                "scope": {
                    "type": "string",
                    "enum": ["self", "class"],
                    "description": "self=个人学情，class=班级学情（仅教师可用）",
                },
            },
            "required": [],
        },
        handler=get_learning_stats,
    )
)
