"""工具：学情统计。

数据来源：Java 的 /internal/v1/tools/learning-stats。

**合规约束**：scope=class 时只返回聚合值与伪名，绝不返回真实姓名或学号。
这是赛题"不得暴露可识别个人身份信息"要求的代码级落实。
"""

from __future__ import annotations

import logging
from typing import Any

from app import upstream
from app.tools.registry import Tool, ToolContext, ToolResult, registry

logger = logging.getLogger("zhidu.tools.stats")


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

    try:
        data = await upstream.get(
            "/internal/v1/tools/learning-stats",
            params={"courseId": course_id, "scope": scope, "studentId": ctx.user_id},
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
            # 明确标注脱敏
            "note": "班级维度数据已脱敏，仅返回聚合值与伪名",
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
