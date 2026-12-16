"""工具：写掌握度与错题回流。

RESTful 接口：
  PATCH /api/v1/review-items/{id}   更新掌握度（对外接口，Agent 走内网等价路径）
  POST  /internal/v1/mistakes       写错题（错一次 wrong_count + 1）

为什么掌握度要由 `新的计划生成` 反向读取
========================================

「答错 → 次日回顾日出现该知识点」是复习模块的**闭环验收点**
（docs/04 §6 D3、docs/03 §四 D3）。闭环成立需要三步，缺一不可：

  1. 答题结果落 `quiz_attempts`（判分）
  2. 答错写 `mistakes.wrong_count + 1`（记账）
  3. **排期时读 mistakes，把错题塞进回顾日**（生效）

本工具负责第 2 步。第 3 步在 Java 的排期算法里，但 Agent 这边必须
保证：写完能立刻读回来验证，否则"写了但没生效"这种 bug 要到演示现场才暴露。

掌握度口径（0-3，与契约一致）
=============================

    0  完全不会      → 进错题本，次日必复习
    1  有印象        → 进错题本，次日复习
    2  基本掌握      → 不进错题本，排期降权
    3  熟练          → 不进错题本，可从计划中移除

**为什么不用 0-100 分**：学生自己给自己打分，100 分制他会给自己打 80 分，
然后就不复习了。4 档强制二选一，比连续分数诚实。
"""

from __future__ import annotations

import logging
from typing import Any

from app import upstream
from app.tools.registry import Tool, ToolContext, ToolResult, registry

logger = logging.getLogger("zhidu.tools.mastery")

# 掌握度 <= 该阈值视为"没掌握"，自动进错题本
WEAK_THRESHOLD = 1


async def update_mastery(args: dict[str, Any], ctx: ToolContext) -> ToolResult:
    course_id = args.get("courseId") or ctx.course_id
    if not course_id:
        return ToolResult(ok=False, error="INVALID_ARGUMENT: 缺少 courseId", summary="缺少课程信息")

    knowledge_point = (args.get("knowledgePoint") or "").strip()
    if not knowledge_point:
        return ToolResult(
            ok=False,
            error="INVALID_ARGUMENT: knowledgePoint 不能为空",
            summary="缺少知识点名称",
        )

    mastery = args.get("mastery")
    try:
        mastery = int(mastery)
    except (TypeError, ValueError):
        return ToolResult(
            ok=False,
            error="INVALID_ARGUMENT: mastery 必须是 0-3 的整数",
            summary="掌握度取值非法",
        )
    if not (0 <= mastery <= 3):
        return ToolResult(
            ok=False,
            error=f"INVALID_ARGUMENT: mastery 必须在 0-3 之间，收到 {mastery}",
            summary="掌握度超出范围",
        )

    # 学生只能写自己的掌握度
    student_id = args.get("studentId") or ctx.user_id
    if ctx.role != "TEACHER" and student_id != ctx.user_id:
        return ToolResult(
            ok=False,
            error="FORBIDDEN: 只能更新自己的掌握度",
            summary="无权更新他人掌握度",
        )

    review_item_id = args.get("reviewItemId")
    payload: dict[str, Any] = {
        "studentId": student_id,
        "courseId": course_id,
        "knowledgePoint": knowledge_point,
        "mastery": mastery,
    }
    if review_item_id:
        payload["reviewItemId"] = review_item_id

    try:
        data = await upstream.post("/internal/v1/mastery", payload)
    except upstream.UpstreamError as e:
        return ToolResult(ok=False, error=str(e), summary="掌握度保存失败")

    # ---- 弱掌握度 → 同时写错题本 ----
    # 这不是"两件事"，而是一件：没掌握的知识点必须在明天的回顾日出现，
    # 而回顾日读的是 mistakes 表。分开写会出现"掌握度 0 但错题本没有"的不一致。
    mistake_written = False
    wrong_count = data.get("wrongCount")

    if mastery <= WEAK_THRESHOLD:
        try:
            mdata = await upstream.post(
                "/internal/v1/mistakes",
                {
                    "studentId": student_id,
                    "courseId": course_id,
                    "knowledgePoint": knowledge_point,
                },
            )
            mistake_written = True
            wrong_count = mdata.get("wrongCount", wrong_count)
        except upstream.UpstreamError as e:
            # 错题本失败不能让掌握度失败——掌握度已经写进去了
            logger.warning("写错题本失败（掌握度已保存）: %s", e)

    return ToolResult(
        ok=True,
        data={
            "knowledgePoint": knowledge_point,
            "mastery": mastery,
            "mistakeWritten": mistake_written,
            "wrongCount": wrong_count,
            "willReviewTomorrow": mastery <= WEAK_THRESHOLD,
        },
        summary=(
            f"「{knowledge_point}」掌握度记为 {mastery}"
            + ("，已加入错题本，明天的回顾日会再练" if mistake_written else "")
        ),
    )


registry.register(
    Tool(
        name="update_mastery",
        description=(
            "记录学生对某知识点的掌握度（0-3：0 完全不会 / 1 有印象 / 2 基本掌握 / 3 熟练）。"
            "**这是写操作**。掌握度 0-1 会自动进错题本并在次日回顾日重现。"
            "答完题或学生自评后调用。"
        ),
        parameters={
            "type": "object",
            "properties": {
                "knowledgePoint": {"type": "string", "description": "知识点/考点名称"},
                "mastery": {
                    "type": "integer",
                    "description": "掌握度 0-3",
                    "minimum": 0,
                    "maximum": 3,
                },
                "courseId": {"type": "string", "description": "课程 ID"},
                "reviewItemId": {"type": "string", "description": "复习条目 ID，可选"},
                "studentId": {"type": "string", "description": "学生 ID，默认当前用户"},
            },
            "required": ["knowledgePoint", "mastery"],
        },
        handler=update_mastery,
        # 写操作：无 skill 时不暴露，必须由 skill 显式列入白名单 + 人工确认
        write=True,
    )
)
