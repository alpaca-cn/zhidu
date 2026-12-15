"""工具：读课程大纲。

RESTful 接口：GET /internal/v1/courses/{courseId}/outline
"""

from __future__ import annotations

import logging
from typing import Any

from app import upstream
from app.tools.registry import Tool, ToolContext, ToolResult, registry

logger = logging.getLogger("zhidu.tools.outline")


async def get_course_outline(args: dict[str, Any], ctx: ToolContext) -> ToolResult:
    course_id = args.get("courseId") or ctx.course_id
    if not course_id:
        return ToolResult(ok=False, error="INVALID_ARGUMENT: 缺少 courseId", summary="缺少课程信息")

    try:
        data = await upstream.get(f"/internal/v1/courses/{course_id}/outline")
    except upstream.UpstreamError as e:
        return ToolResult(ok=False, error=str(e), summary="课程大纲接口暂不可用")

    chapters = data.get("chapters", [])
    return ToolResult(
        ok=True,
        data={"courseName": data.get("courseName"), "chapters": chapters},
        summary=f"读取到 {len(chapters)} 个章节",
    )


registry.register(
    Tool(
        name="get_course_outline",
        description="获取课程章节结构与知识点列表。生成复习计划前应先调用它了解课程范围。",
        parameters={
            "type": "object",
            "properties": {
                "courseId": {"type": "string", "description": "课程 ID，省略则用当前上下文"},
            },
            "required": [],
        },
        handler=get_course_outline,
    )
)
