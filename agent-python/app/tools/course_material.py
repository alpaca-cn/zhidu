"""工具：检索课程资料。

调用 Java 的 /internal/v1/tools/course-material。
"""

from __future__ import annotations

import logging
from typing import Any

from app import upstream
from app.tools.registry import Tool, ToolContext, ToolResult, registry

logger = logging.getLogger("zhidu.tools.material")


async def search_course_material(args: dict[str, Any], ctx: ToolContext) -> ToolResult:
    """检索课程资料，返回带页码的引用片段。"""
    query = (args.get("query") or "").strip()
    if not query:
        return ToolResult(ok=False, error="INVALID_ARGUMENT: query 不能为空", summary="检索参数缺失")

    course_id = args.get("courseId") or ctx.course_id
    top_k = int(args.get("topK") or 6)
    top_k = max(1, min(top_k, 10))

    try:
        data = await upstream.get(
            "/internal/v1/tools/course-material",
            params={"q": query, "courseId": course_id or "", "topK": top_k},
        )
    except upstream.UpstreamError as e:
        return ToolResult(ok=False, error=str(e), summary="检索服务不可用")

    citations = data.get("citations", [])
    degraded = data.get("degraded")

    if not citations:
        return ToolResult(
            ok=True,
            data={"citations": [], "total": 0},
            summary=f"检索「{query}」未命中",
            degraded=degraded,
        )

    return ToolResult(
        ok=True,
        data={"citations": citations, "total": data.get("total", len(citations))},
        summary=f"检索「{query}」命中 {len(citations)} 条",
        degraded=degraded,
    )


registry.register(
    Tool(
        name="search_course_material",
        description=(
            "检索当前课程的资料库，返回带文件名和页码的原文片段。"
            "回答任何关于课程内容的问题前都应先调用它，确保答案有出处。"
        ),
        parameters={
            "type": "object",
            "properties": {
                "query": {
                    "type": "string",
                    "description": "检索关键词或问题，用课程术语表达效果更好",
                },
                "courseId": {"type": "string", "description": "课程 ID，省略则用当前上下文"},
                "topK": {
                    "type": "integer",
                    "description": "返回条数，默认 6，最大 10",
                    "minimum": 1,
                    "maximum": 10,
                },
            },
            "required": ["query"],
        },
        handler=search_course_material,
    )
)
