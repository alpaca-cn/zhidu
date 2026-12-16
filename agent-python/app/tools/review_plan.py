"""工具：创建复习计划（写操作，需人工确认）。

RESTful 接口：POST /internal/v1/review-plans（集合资源 + POST 创建）

**这是写操作**，必须出现在 skill 的 confirm 列表里。
Agent 循环会先发 confirm.required 帧，等用户确认后才真正调用。

**合规约束**：AI 生成的计划必须由学生确认后才落库。
"""

from __future__ import annotations

import logging
from typing import Any

from app import upstream
from app.tools.registry import Tool, ToolContext, ToolResult, registry

logger = logging.getLogger("zhidu.tools.plan")


async def create_review_plan(args: dict[str, Any], ctx: ToolContext) -> ToolResult:
    course_id = args.get("courseId") or ctx.course_id
    if not course_id:
        return ToolResult(ok=False, error="INVALID_ARGUMENT: 缺少 courseId", summary="缺少课程信息")

    items = args.get("items")
    if not items or not isinstance(items, list):
        return ToolResult(
            ok=False,
            error="INVALID_ARGUMENT: items 必须是非空数组",
            summary="计划内容为空",
        )

    # 学生只能给自己建计划
    target_student = args.get("studentId") or ctx.user_id
    if ctx.role != "TEACHER" and target_student != ctx.user_id:
        return ToolResult(
            ok=False,
            error="FORBIDDEN: 只能为自己创建复习计划",
            summary="无权为他人创建计划",
        )

    try:
        data = await upstream.post(
            "/internal/v1/review-plans",
            {
                "studentId": target_student,
                "courseId": course_id,
                "days": args.get("days"),
                "dailyMinutes": args.get("dailyMinutes"),
                "items": items,
            },
        )
    except upstream.UpstreamError as e:
        return ToolResult(ok=False, error=str(e), summary="计划保存失败")

    return ToolResult(
        ok=True,
        data={"planId": data.get("planId"), "dayCount": len(items)},
        summary=f"计划已保存（{len(items)} 天）",
    )


registry.register(
    Tool(
        name="create_review_plan",
        description=(
            "把生成好的复习计划保存到学生的课表。**这是写操作，必须先让用户确认**。"
            "items 是逐日计划数组，每天含 date 与 knowledgePoints。"
        ),
        parameters={
            "type": "object",
            "properties": {
                "courseId": {"type": "string", "description": "课程 ID"},
                "studentId": {"type": "string", "description": "学生 ID，默认当前用户"},
                "days": {"type": "integer", "description": "计划总天数"},
                "dailyMinutes": {"type": "integer", "description": "每天预计时长（分钟）"},
                "items": {
                    "type": "array",
                    "description": "逐日计划",
                    "items": {
                        "type": "object",
                        "properties": {
                            "date": {"type": "string", "description": "YYYY-MM-DD"},
                            "knowledgePoints": {
                                "type": "array",
                                "items": {"type": "string"},
                            },
                            "estMinutes": {"type": "integer"},
                        },
                        "required": ["date", "knowledgePoints"],
                    },
                },
            },
            "required": ["items"],
        },
        handler=create_review_plan,
        # 写操作：无 skill 时不暴露，必须由 skill 显式列入白名单 + 人工确认
        write=True,
    )
)
