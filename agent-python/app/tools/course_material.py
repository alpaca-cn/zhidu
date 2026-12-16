"""工具：检索课程资料。

RESTful 接口：GET /internal/v1/courses/{courseId}/materials?q=&limit=
"""

from __future__ import annotations

import logging
from typing import Any

from app import upstream
from app.tools.registry import Tool, ToolContext, ToolResult, registry

logger = logging.getLogger("zhidu.tools.material")


async def search_course_material(args: dict[str, Any], ctx: ToolContext) -> ToolResult:
    query = (args.get("query") or "").strip()
    if not query:
        return ToolResult(ok=False, error="INVALID_ARGUMENT: query 不能为空", summary="检索参数缺失")

    course_id = args.get("courseId") or ctx.course_id
    if not course_id:
        return ToolResult(ok=False, error="INVALID_ARGUMENT: 缺少 courseId", summary="缺少课程信息")

    limit = int(args.get("topK") or 6)
    limit = max(1, min(limit, 10))

    # ⚠️ userId 必须传！
    #
    # Java 侧的 /materials 从 D2 起按 AuthzService 算可见范围：
    #   传 userId → 该用户可访问的课程资料 + 公开资料
    #   不传     → 视为未登录，**只能看 PUBLIC 资料**（课程资料一律不可见）
    #
    # 踩过的坑：这里漏传 userId，Java 返回 0 条，
    # 模型误以为"资料库里没有"，换着关键词反复重试，最后撞上 MAX_TURNS。
    # 从链路外看像是"检索坏了"，其实是权限没带上。
    params: dict[str, Any] = {
        "q": query,
        "limit": limit,
        "folderId": args.get("folderId"),
        "userId": ctx.user_id,
    }

    try:
        data = await upstream.get(
            f"/internal/v1/courses/{course_id}/materials",
            params=params,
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
                "folderId": {"type": "string", "description": "限定在某个文件夹内检索，可选"},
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
