"""工具：列作业。

RESTful 接口：GET /internal/v1/courses/{courseId}/assignments?status=
"""

from __future__ import annotations

import logging
from typing import Any

from app import upstream
from app.tools.registry import Tool, ToolContext, ToolResult, registry

logger = logging.getLogger("zhidu.tools.assignments")


async def list_assignments(args: dict[str, Any], ctx: ToolContext) -> ToolResult:
    course_id = args.get("courseId") or ctx.course_id
    if not course_id:
        return ToolResult(ok=False, error="INVALID_ARGUMENT: 缺少 courseId", summary="缺少课程信息")

    status = args.get("status") or "open"

    try:
        data = await upstream.get(
            f"/internal/v1/courses/{course_id}/assignments", params={"status": status}
        )
    except upstream.UpstreamError as e:
        return ToolResult(ok=False, error=str(e), summary="作业接口暂不可用")

    items = data.get("items", [])
    return ToolResult(
        ok=True,
        data={"items": items},
        summary=f"共 {len(items)} 项作业",
    )


registry.register(
    Tool(
        name="list_assignments",
        description="列出课程的作业与截止日期。排复习计划时用它确认时间冲突。",
        parameters={
            "type": "object",
            "properties": {
                "courseId": {"type": "string", "description": "课程 ID"},
                "status": {
                    "type": "string",
                    "enum": ["open", "all"],
                    "description": "open=仅未截止，all=全部。默认 open",
                },
            },
            "required": [],
        },
        handler=list_assignments,
    )
)
