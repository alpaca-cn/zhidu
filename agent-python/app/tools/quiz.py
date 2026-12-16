"""工具：为考点出题并落库（写操作，需人工确认）。

RESTful 接口：
  POST /internal/v1/quiz-questions      落库题目（集合资源 + POST 创建）

为什么要单独一个出题工具，而不是让模型直接写题
==============================================

两条路在演示里效果完全不同：

  - 让模型"在回答里写 3 道题"：题存在正文里，前端要解析 markdown，
    answer 没法机器判分，答错了也进不了错题本。**复习闭环断了**。
  - 工具出题：题目结构化落库，前端渲染成可点选的选项，学生选完
    `POST /api/v1/quiz-attempts` 判分、写 mistakes、回流掌握度。**闭环成立**。

所以出题必须走工具，且必须是**写操作**（写库）+ 人工确认（学生点了
"生成自测题"才生成，不然后台自己乱写库）。

生成逻辑复用 `app/exam.py` 的 `generate_quiz`：
  - 只依据工具取回的原文（不允许模型自由发挥）
  - answer 必须在 0-3，坏题丢弃
  - 结构校验不通过的不落库
"""

from __future__ import annotations

import logging
import os
from typing import Any

from app import upstream
from app.exam import create_llm_client
from app.exam import generate_quiz as gen_quiz
from app.tools.registry import Tool, ToolContext, ToolResult, registry

logger = logging.getLogger("zhidu.tools.quiz")

DEFAULT_COUNT = 3
MAX_COUNT = 5


async def generate_quiz_tool(args: dict[str, Any], ctx: ToolContext) -> ToolResult:
    point = (args.get("point") or "").strip()
    if not point:
        return ToolResult(ok=False, error="INVALID_ARGUMENT: point 不能为空", summary="缺少考点名")

    course_id = args.get("courseId") or ctx.course_id
    if not course_id:
        return ToolResult(ok=False, error="INVALID_ARGUMENT: 缺少 courseId", summary="缺少课程信息")

    count = int(args.get("count") or DEFAULT_COUNT)
    count = max(1, min(count, MAX_COUNT))

    # ---- 1. 取该考点对应的原文 ----
    # 出题只能依据原文。没拿到原文就不出题——否则就是让模型凭空编题，
    # 这正是"AI 出题不可信"的根源。
    source_text = (args.get("sourceText") or "").strip()
    source_chunk_id = str(args.get("chunkId") or "")

    if not source_text:
        query = args.get("query") or point
        try:
            data = await upstream.get(
                f"/internal/v1/courses/{course_id}/materials",
                params={"q": query, "limit": 3},
            )
        except upstream.UpstreamError as e:
            return ToolResult(ok=False, error=str(e), summary="检索原文失败，未出题")

        citations = data.get("citations") or []
        if not citations:
            return ToolResult(
                ok=False,
                error="NOT_FOUND: 该考点在资料库中检索不到原文，拒绝凭常识出题",
                summary=f"「{point}」找不到原文，未出题",
            )
        source_text = "\n".join(str(c.get("snippet") or "") for c in citations)
        source_chunk_id = source_chunk_id or str(citations[0].get("chunkId") or "")

    # ---- 2. 调 LLM 出题 ----
    llm, model = create_llm_client()
    if llm is None:
        return ToolResult(
            ok=False,
            error="UPSTREAM_UNAVAILABLE: 未配置 LLM_API_KEY",
            summary="出题服务未配置",
        )

    questions = await gen_quiz(
        point, source_text, llm=llm, model=model, count=count, chunk_id=source_chunk_id
    )

    if not questions:
        return ToolResult(
            ok=False,
            error="TOOL_FAILED: 模型输出无法解析为合法题目（已按结构校验丢弃坏题）",
            summary=f"「{point}」出题失败",
        )

    # ---- 3. 落库 ----
    try:
        data = await upstream.post(
            "/internal/v1/quiz-questions",
            {
                "courseId": course_id,
                "reviewItemId": args.get("reviewItemId"),
                "point": point,
                "questions": [q.to_dict() for q in questions],
            },
        )
    except upstream.UpstreamError as e:
        # 落库失败时把题目回传给模型，让它在回答里直接展示，
        # 不让学生白等一场。
        logger.warning("题目落库失败，改为仅回传: %s", e)
        return ToolResult(
            ok=False,
            error=str(e),
            data={"questions": [q.to_dict() for q in questions], "persisted": False},
            summary=f"已生成 {len(questions)} 道题但未能保存",
        )

    return ToolResult(
        ok=True,
        data={
            "inserted": data.get("inserted", len(questions)),
            "questionIds": data.get("questionIds", []),
            "questions": [q.to_dict() for q in questions],
            "persisted": True,
        },
        summary=f"为「{point}」出了 {len(questions)} 道题并已保存",
    )


def _get_llm():
    """兼容旧调用点的薄壳，实际实现集中在 app.exam.create_llm_client。"""
    return create_llm_client()


registry.register(
    Tool(
        name="generate_quiz",
        description=(
            "为某个考点生成 3 道单选题并保存。**这是写操作**。"
            "必须先在资料里找到该考点的原文（不凭常识出题）。"
            "生成后把题干与选项展示给学生，等其作答。"
        ),
        parameters={
            "type": "object",
            "properties": {
                "point": {"type": "string", "description": "考点名称"},
                "courseId": {"type": "string", "description": "课程 ID"},
                "reviewItemId": {"type": "string", "description": "关联的复习条目 ID，可选"},
                "chunkId": {"type": "string", "description": "来源 chunk ID，可选"},
                "sourceText": {
                    "type": "string",
                    "description": "出题依据的原文片段。不传则按考点名去资料库检索。",
                },
                "count": {
                    "type": "integer",
                    "description": f"题目数量，默认 {DEFAULT_COUNT}，最大 {MAX_COUNT}",
                    "minimum": 1,
                    "maximum": MAX_COUNT,
                },
            },
            "required": ["point"],
        },
        handler=generate_quiz_tool,
        # 写操作：无 skill 时不暴露，必须由 skill 显式列入白名单 + 人工确认
        write=True,
    )
)
