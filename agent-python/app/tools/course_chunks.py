"""工具：按课程批量取原文 chunk（供考点抽取用）。

RESTful 接口：GET /internal/v1/courses/{courseId}/chunks?limit=&folderId=

为什么需要这个工具
==================

`search_course_material` 是**检索**（给关键词，返回相关片段）。
考点抽取要的是**全量语料**（这个课程有哪些内容），两者不是一回事：

  - 检索：query="死锁" → 5 条最相关的片段
  - 取原文：courseId=1 → 该课程前 N 个 chunk，按文件页码顺序

抽取时先拿全量原文、在本地分批、再逐批喂 LLM。如果把这件事塞进检索工具，
模型会以为"多调几次检索就等于覆盖全课"，反而漏掉大量考点。

**limit 必须设上限**：一门课 1000+ chunk，全捞进内存会直接把
2C4G 的机器打满。默认 300，上限 800。
"""

from __future__ import annotations

import logging
from typing import Any

from app import upstream
from app.tools.registry import Tool, ToolContext, ToolResult, registry

logger = logging.getLogger("zhidu.tools.chunks")

DEFAULT_LIMIT = 300
MAX_LIMIT = 800


async def get_course_chunks(args: dict[str, Any], ctx: ToolContext) -> ToolResult:
    course_id = args.get("courseId") or ctx.course_id
    if not course_id:
        return ToolResult(ok=False, error="INVALID_ARGUMENT: 缺少 courseId", summary="缺少课程信息")

    limit = int(args.get("limit") or DEFAULT_LIMIT)
    limit = max(1, min(limit, MAX_LIMIT))

    try:
        data = await upstream.get(
            f"/internal/v1/courses/{course_id}/chunks",
            params={"limit": limit, "folderId": args.get("folderId")},
        )
    except upstream.UpstreamError as e:
        return ToolResult(ok=False, error=str(e), summary="课程原文接口暂不可用")

    # 字段名以 Java 实际返回为准：`items`。
    #
    # 坑（2026-12-19 发现）：这里原本读的是 `data.get("chunks")`，而 Java 侧
    # `InternalLearningController.chunks` 返回的键是 `items`。两边都"看起来合理"，
    # 没有任何报错——工具照常返回 ok=True，只是 summary 写着「取到 0 段原文」。
    #
    # 后果不是报错而是**静默降级**：模型拿不到任何原文，于是只能凭检索到的
    # 两三个片段硬答，或者干脆说"资料里没有"。这类 bug 比抛异常难查得多，
    # 因为链路上每一层都返回了 200。
    #
    # 所以这里同时兼容两个键：真出问题时至少不会又变成 0 条。
    chunks = data.get("items")
    if chunks is None:
        chunks = data.get("chunks", [])
    truncated = data.get("truncated", len(chunks) >= limit)

    return ToolResult(
        ok=True,
        data={
            "chunks": chunks,
            "total": data.get("total", len(chunks)),
            "truncated": truncated,
        },
        summary=f"取到 {len(chunks)} 段原文" + ("（已截断）" if truncated else ""),
        degraded=data.get("degraded"),
    )


registry.register(
    Tool(
        name="get_course_chunks",
        description=(
            "按课程批量获取资料原文片段（不是检索，是全量取回后按顺序使用）。"
            "生成复习计划、抽取考点前用它拿到课程的全部内容。"
            "结果可能被截断（truncated=true），此时要在回答里如实说明覆盖不全。"
        ),
        parameters={
            "type": "object",
            "properties": {
                "courseId": {"type": "string", "description": "课程 ID，省略则用当前上下文"},
                "limit": {
                    "type": "integer",
                    "description": f"取多少段，默认 {DEFAULT_LIMIT}，最大 {MAX_LIMIT}",
                    "minimum": 1,
                    "maximum": MAX_LIMIT,
                },
                "folderId": {"type": "string", "description": "限定某个文件夹，可选"},
            },
            "required": [],
        },
        handler=get_course_chunks,
    )
)
