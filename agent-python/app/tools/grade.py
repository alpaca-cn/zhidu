"""工具：批改作业（写草稿分）。

RESTful 接口：
  GET   /internal/v1/assignments/{assignmentId}/submissions  待批改列表
  PATCH /internal/v1/submissions/{submissionId}/draft        AI 写草稿分

**这个工具只能写草稿分，写不了最终成绩。**

为什么把这条限制放在工具层而不只放在 Java 侧：模型是会"自作主张"的。
如果不给它一个明确的、名字里就写着 draft 的工具，它会把"批改"理解成
"定分"，然后在对话里告诉学生"你这题 85 分"。学生信了，教师没确认，
这条分数没有出现在任何成绩单上——但学生已经按 85 分规划了后面的学习。

所以工具名、description、返回值里的每一个字段都在重复同一句话：
**这是参考分，不是成绩。**
"""

from __future__ import annotations

import logging
from typing import Any

from app import upstream
from app.tools.registry import Tool, ToolContext, ToolResult, registry

logger = logging.getLogger("zhidu.tools.grade")


async def list_submissions(args: dict[str, Any], ctx: ToolContext) -> ToolResult:
    assignment_id = args.get("assignmentId")
    if not assignment_id:
        return ToolResult(
            ok=False, error="INVALID_ARGUMENT: 缺少 assignmentId", summary="缺少作业信息"
        )

    only_pending = args.get("onlyPending")
    try:
        data = await upstream.get(
            f"/internal/v1/assignments/{assignment_id}/submissions",
            params={
                "onlyPending": "false" if only_pending is False else "true",
                "limit": args.get("limit") or 20,
            },
        )
    except upstream.UpstreamError as e:
        return ToolResult(ok=False, error=str(e), summary="作业提交接口暂不可用")

    items = data.get("items", [])
    return ToolResult(
        ok=True,
        data={
            "assignmentId": data.get("assignmentId"),
            "title": data.get("title"),
            # 题干一起给：批改要对着题目要求看
            "content": data.get("content"),
            "items": items,
        },
        summary=f"共 {len(items)} 份待批改",
    )


async def write_draft(args: dict[str, Any], ctx: ToolContext) -> ToolResult:
    submission_id = args.get("submissionId")
    if not submission_id:
        return ToolResult(
            ok=False, error="INVALID_ARGUMENT: 缺少 submissionId", summary="缺少提交信息"
        )

    score = args.get("score")
    comment = args.get("comment")

    # 分数区间在这里先兜一道：越界的分数送上去也是 400，
    # 但本地拦掉能省一次网络往返，并且给模型更明确的错误信息（它可以自我修正）
    if score is not None:
        try:
            score = float(score)
        except (TypeError, ValueError):
            return ToolResult(
                ok=False,
                error=f"INVALID_ARGUMENT: score 必须是数字，收到 {score!r}",
                summary="分数格式不对",
            )
        if score < 0 or score > 100:
            return ToolResult(
                ok=False,
                error=f"INVALID_ARGUMENT: score 必须在 0-100 之间，收到 {score}",
                summary="分数超出范围",
            )

    try:
        data = await upstream.patch(
            f"/internal/v1/submissions/{submission_id}/draft",
            {"score": score, "comment": comment},
        )
    except upstream.UpstreamError as e:
        return ToolResult(ok=False, error=str(e), summary="写入草稿分失败")

    return ToolResult(
        ok=True,
        data={
            "submissionId": data.get("submissionId"),
            "draftScore": data.get("draftScore"),
            "draftComment": data.get("draftComment"),
            # 回显 finalScore：让模型自己看到 "final 仍然是 null"，
            # 比在 prompt 里写十遍"你只是给参考分"更有用
            "finalScore": data.get("finalScore"),
            "teacherConfirmed": data.get("teacherConfirmed"),
            # 给模型一句可直接复述的话，避免它自己组织语言时说成"已给分"
            "notice": "这是 AI 草稿分，不是成绩。最终分数由教师确认后才会出现在学生成绩里。",
        },
        summary=f"已写入草稿分 {data.get('draftScore')}（待教师确认）",
    )


registry.register(
    Tool(
        name="list_assignment_submissions",
        description=(
            "列出某份作业的待批改提交（含学生原文和作业题干）。"
            "批改前先用它拿到提交内容。默认只返回教师还没确认的那些。"
        ),
        parameters={
            "type": "object",
            "properties": {
                "assignmentId": {"type": "string", "description": "作业 ID"},
                "onlyPending": {
                    "type": "boolean",
                    "description": "true=只看未确认的（默认），false=全部",
                },
                "limit": {"type": "integer", "description": "最多返回几条，默认 20，上限 50"},
            },
            "required": ["assignmentId"],
        },
        handler=list_submissions,
    )
)

registry.register(
    Tool(
        name="write_draft_score",
        description=(
            "给一份作业提交写 AI 草稿分与评语。"
            "【重要】这只写入参考分，不会成为学生的成绩——教师确认后 finalScore 才会有值。"
            "回复学生时必须说明这是参考分。分数给不出把握时，score 传 null 只写评语。"
        ),
        parameters={
            "type": "object",
            "properties": {
                "submissionId": {"type": "string", "description": "提交 ID"},
                "score": {
                    "type": ["number", "null"],
                    "description": "0-100 的参考分。没把握就传 null，只写评语",
                },
                "comment": {"type": "string", "description": "分项评语，指出对错在哪"},
            },
            "required": ["submissionId"],
        },
        handler=write_draft,
        # 写操作：必须由 skill 显式授权 + 二次确认，不能靠"模型觉得该批了"
        write=True,
    )
)
