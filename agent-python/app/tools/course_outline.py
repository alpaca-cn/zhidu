"""工具：读课程大纲。

数据来源：Java 的 /internal/v1/tools/course-outline。
D0 为骨架实现——Java 侧接口未就绪时返回 ok=False，不打断循环。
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
        data = await upstream.get(
            "/internal/v1/tools/course-outline", params={"courseId": course_id}
        )
    except upstream.UpstreamError as e:
        # D1 前 Java 侧可能还没实现，如实返回而不是抛异常
        return ToolResult(
            ok=False,
            error=str(e),
            summary="课程大纲接口暂不可用",
        )

    chapters = data.get("chapters", [])
    return ToolResult(
        ok=True,
        data={"chapters": chapters},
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
