"""考点抽取与出题：prompt 链路 + JSON 容错 + evidence 逐字校验。

这是「针对性复习」的**生成链路**，对应 docs/04 §5.3 / §5.4 的两段 prompt。

为什么不能只是"把 prompt 发过去、把 JSON 解析出来"
=================================================

实测一门课 11 个 PPT、1107 页，会切出 1000+ 个 chunk。串行喂给 LLM 是个
**长时间跑、必然有失败批**的任务。三个必须处理的问题：

1. **模型不吐纯 JSON**
   哪怕写了"不要 markdown 代码块"，它照样会包 ```json ... ```。
   直接 `json.loads` 会抛异常，整批考点全丢。所以要有三道兜底：
   剥代码块 → 抠第一个 `{` 到最后一个 `}` → 修复尾逗号/中文引号。

2. **evidence 编造（幻觉）**
   模型会写出一条看着合理、但原文里根本没有的考点。这是复习模块最致命的错误：
   学生按编造的考点去复习，考试不考，信任立刻归零。
   **硬约束：evidence 必须在原文里逐字找到，找不到就整条丢弃。**
   这道校验放在代码里，不放在 prompt 里——prompt 是"请求"，代码才是"保证"。

3. **单批失败不能整单失败**
   30 批里有 1 批超时，计划应该照样生成（少几个考点），而不是整个计划 FAILED。
   单批重试 2 次，仍失败就跳过并记 WARN。

考点权重
========

`weight = 出现批次数 × 重要度系数`

"出现批次数"比"被抽到几次"更有意义：一个考点在 6 个 PPT 里都出现过，
说明它是贯穿全课的主线，权重天然应该高。重要度系数按 core=1.5 / normal=1.0 /
minor=0.6，体现"有定义公式的比举例说明的更重要"。
"""

from __future__ import annotations

import asyncio
import json
import logging
import os
import re
import time
from dataclasses import dataclass, field
from typing import Any, Iterable

logger = logging.getLogger("zhidu.exam")

# ---- 抽取参数 ----
# 每批喂多少字。8000 字约 6000 token，留出输出空间后仍在模型窗口内。
BATCH_CHARS = int(os.getenv("EXAM_BATCH_CHARS", "8000"))
# 单个片段最多抽多少条（prompt 里写 8，代码里也校验一次）
MAX_POINTS_PER_BATCH = int(os.getenv("EXAM_MAX_POINTS_PER_BATCH", "8"))
# 单批失败重试次数
BATCH_RETRY = int(os.getenv("EXAM_BATCH_RETRY", "2"))
# 每批之间的间隔，避免把上游打限流
BATCH_INTERVAL_SECONDS = float(os.getenv("EXAM_BATCH_INTERVAL", "0.4"))

# 抽取/出题这类**非流式长输出**请求的超时（秒）。
#
# 实测：一次 3,187 字的真实课件批次，模型要 47.7 秒才返回 1,580 字 JSON。
# 而 Agent 对话用的 LLM_REQUEST_TIMEOUT 是 60 秒——单次勉强够，
# 但只要模型稍有波动就超时，而且重试还会把整批再跑一遍（3 次 × 60s = 180s 全废）。
#
# 所以这里单独给一个宽松得多的超时。**非流式请求和流式对话的耗时特征完全不同**：
#   - 流式对话：首包 2 秒内，用户能感知到"在打字"
#   - 非流式抽取：模型要先把整段 JSON 想完才吐第一个字节，几十秒是正常的
# 用同一个超时同时服务两者，必然有一边不合适。
EXAM_REQUEST_TIMEOUT = float(os.getenv("EXAM_REQUEST_TIMEOUT", "180"))

IMPORTANCE_COEF = {"core": 1.5, "normal": 1.0, "minor": 0.6}


# ======================================================================
# JSON 容错解析
# ======================================================================


def parse_llm_json(raw: str) -> dict[str, Any] | None:
    """尽最大努力从模型输出里抠出 JSON 对象。

    三级兜底，逐级放宽：
      L1  直接 json.loads（模型听话时走这里，最快）
      L2  剥掉 ```json ``` 围栏后再试
      L3  取第一个 `{` 到最后一个 `}` 的子串再试（中间夹了"好的，以下是…"也能救）

    最后再做一次**常见畸形修复**：尾逗号、中文引号、全角括号。

    Args:
        raw: 模型原始输出。

    Returns:
        解析出的 dict；彻底失败返回 None（**不抛异常**，调用方按批次失败处理）。
    """
    if not raw or not raw.strip():
        return None

    text = raw.strip()

    # L1
    try:
        obj = json.loads(text)
        return obj if isinstance(obj, dict) else None
    except json.JSONDecodeError:
        pass

    # L2：剥 markdown 围栏
    fence = re.search(r"```(?:json)?\s*(.*?)```", text, re.DOTALL | re.IGNORECASE)
    if fence:
        candidate = fence.group(1).strip()
        try:
            obj = json.loads(candidate)
            return obj if isinstance(obj, dict) else None
        except json.JSONDecodeError:
            text = candidate

    # L3：抠首尾花括号
    start = text.find("{")
    end = text.rfind("}")
    if start == -1 or end == -1 or end <= start:
        logger.warning("模型输出里找不到 JSON 对象: %s", raw[:200])
        return None

    candidate = text[start : end + 1]

    try:
        obj = json.loads(candidate)
        return obj if isinstance(obj, dict) else None
    except json.JSONDecodeError:
        pass

    # 畸形修复：这些都是实测真的出现过的
    fixed = candidate
    fixed = re.sub(r",\s*([}\]])", r"\1", fixed)          # 尾逗号 {"a":1,}
    fixed = fixed.replace("“", '"').replace("”", '"')      # 中文双引号
    fixed = fixed.replace("‘", "'").replace("’", "'")      # 中文单引号
    fixed = fixed.replace("：", ":")                       # 全角冒号（只在 key 后出现才安全）

    try:
        obj = json.loads(fixed)
        return obj if isinstance(obj, dict) else None
    except json.JSONDecodeError as e:
        logger.warning("JSON 三级兜底后仍解析失败: %s | 片段: %s", e, candidate[:200])
        return None


# ======================================================================
# Prompt 模板（与 docs/04 §5.3 / §5.4 逐字对齐）
# ======================================================================


EXAM_POINT_PROMPT = """你是《{course_name}》课程的助教。下面是教师上传资料的一个片段。

资料片段（第 {batch_no}/{batch_total} 批，来源：《{file_name}》）：
\"\"\"
{chunk_text}
\"\"\"

请只提取资料中**明确写出**的考点，输出严格 JSON（不要 markdown 代码块）：
{{
  "points": [
    {{
      "point": "考点名称，不超过 20 字",
      "detail": "一句话说明这个考点要掌握什么，不超过 60 字",
      "importance": "core | normal | minor",
      "evidence": "原文中能支撑该考点的一句话，必须逐字摘抄"
    }}
  ]
}}

硬性要求：
1. 只提取上文出现过的内容，禁止补充常识、禁止编造章节号；
2. 每个片段最多 8 条；宁缺毋滥，凑不满就返回更少；
3. importance 判定：有定义/公式/定理/步骤的算 core；有举例说明的算 normal；其余 minor；
4. evidence 必须能在上文中逐字找到，找不到的条目直接丢弃。
"""


QUIZ_PROMPT = """根据下面的资料片段，为考点「{point}」出 {count} 道单选题，难度递进（易/中/难）。

资料：
\"\"\"
{chunk_text}
\"\"\"

输出严格 JSON：
{{"questions":[{{"stem":"题干","options":["选项1","选项2","选项3","选项4"],
"answer":2,"explanation":"解析，说明为什么选它、其他选项错在哪"}}]}}

要求：
1. 题目只能考察资料中明确出现的内容；
2. 干扰项要有迷惑性（改写原文措辞、颠倒因果、混淆相近概念），但不能是明显错误；
3. answer 是正确选项的下标（0-3），**必须让正确答案在各题之间分散**，
   不要连续多题都是同一个下标；
4. 出完题后自检：如果 {count} 道题的 answer 全相同，请重新调整选项顺序，
   让正确选项均衡分布在 0/1/2/3 上。
"""


# ======================================================================
# 数据结构
# ======================================================================


@dataclass
class ExamPoint:
    """一个考点。"""

    point: str
    detail: str
    importance: str
    evidence: str
    # 归属
    file_name: str = ""
    page: int | None = None
    chunk_id: str = ""
    # 该考点 evidence 所在的**原文段落**（用于出题时只喂这段）
    #
    # 为什么必须存下来：出题时如果喂的是整批合并文本，模型会拿别的考点的
    # 内容出题——实测出现过"题目考抽水蓄能，依据原文却是能量储存的定义"。
    # 只靠 chunk_id 不够：一个 chunk 也可能很长，里面有好几个考点。
    # 存下 evidence 定位到的具体那一段，出题时只喂它，才能做到
    # "题目、答案、依据原文"三者严格对应。
    source_text: str = ""
    # 合并后计算
    hit_batches: int = 1
    weight: float = 1.0

    def to_dict(self) -> dict[str, Any]:
        return {
            "point": self.point,
            "detail": self.detail,
            "importance": self.importance,
            "evidence": self.evidence,
            "fileName": self.file_name,
            "page": self.page,
            "chunkId": self.chunk_id,
            "sourceText": self.source_text,
            "hitBatches": self.hit_batches,
            "weight": round(self.weight, 3),
        }


@dataclass
class Question:
    """一道单选题。"""

    stem: str
    options: list[str]
    answer: int
    explanation: str
    difficulty: str = "normal"
    point: str = ""
    source_chunk_id: str = ""

    def validate(self) -> bool:
        """结构校验：四个选项、answer 在 0-3、题干非空。

        出题最容易出错的地方就是 answer 越界（模型会写 answer: 4 或 "A"）。
        不校验的话，前端渲染时 `options[answer]` 直接 undefined。
        """
        if not self.stem or not self.stem.strip():
            return False
        if not isinstance(self.options, list) or len(self.options) != 4:
            return False
        if not all(isinstance(o, str) and o.strip() for o in self.options):
            return False
        if not isinstance(self.answer, int) or not (0 <= self.answer <= 3):
            return False
        return True

    def to_dict(self) -> dict[str, Any]:
        return {
            "stem": self.stem,
            "options": self.options,
            "answer": self.answer,
            "explanation": self.explanation,
            "difficulty": self.difficulty,
            "point": self.point,
            "sourceChunkId": self.source_chunk_id,
        }


@dataclass
class ExtractResult:
    """一次抽取的汇总结果，给上层落库与打日志用。"""

    points: list[ExamPoint] = field(default_factory=list)
    batches_total: int = 0
    batches_ok: int = 0
    batches_failed: int = 0
    dropped_by_evidence: int = 0
    dropped_by_schema: int = 0
    failed_batches: list[int] = field(default_factory=list)

    def to_dict(self) -> dict[str, Any]:
        return {
            "points": [p.to_dict() for p in self.points],
            "pointCount": len(self.points),
            "batchesTotal": self.batches_total,
            "batchesOk": self.batches_ok,
            "batchesFailed": self.batches_failed,
            "droppedByEvidence": self.dropped_by_evidence,
            "droppedBySchema": self.dropped_by_schema,
            "failedBatches": self.failed_batches,
        }


# ======================================================================
# LLM 客户端
# ======================================================================


def create_llm_client() -> tuple[Any | None, str]:
    """构造一个非流式 LLM 客户端，供抽取/出题使用。

    集中在这里而不是每个调用点各 new 一个：`AsyncOpenAI` 内部持有
    httpx 连接池，反复 new 会反复建池，批量抽取时连接开销很可观。

    Returns:
        `(client, model)`；未配置 Key 时 `(None, "")`，调用方负责降级。
    """
    api_key = os.getenv("LLM_API_KEY", "")
    if not api_key:
        logger.warning("LLM_API_KEY 未配置，抽取/出题不可用")
        return None, ""

    from openai import AsyncOpenAI

    client = AsyncOpenAI(
        base_url=os.getenv("LLM_BASE_URL", "https://aistore.hztele.com.cn/v1"),
        api_key=api_key,
        # 用抽取/出题专用超时（默认 180s），不是对话用的 60s。
        # 见 EXAM_REQUEST_TIMEOUT 注释：非流式长输出几十秒是正常的。
        timeout=EXAM_REQUEST_TIMEOUT,
        max_retries=0,  # 重试由 _call_llm_json 自己控制
    )
    return client, os.getenv("LLM_MODEL", "Qwen3.8-flash")


# ======================================================================
# 核心：考点抽取
# ======================================================================


def _normalize_for_match(text: str) -> str:
    """把文本压成"逐字匹配"用的规范形式：只留汉字与字母数字。

    去掉的东西：空白、换行、全半角标点、全角空格。
    不去掉的东西：**汉字本身与字母数字**——那才是"内容"。

    为什么连标点一起丢掉
    ~~~~~~~~~~~~~~~~~~~~
    PPT 提取出来的文本是「互斥条件、请求和保持条件」，模型摘抄 evidence 时
    经常写成「互斥条件 请求和保持条件」或者干脆不加顿号。如果标点参与匹配，
    这类**真考点会被误杀**，而且误杀是静默的——学生看到的计划莫名其妙少了一半。

    误杀比漏放更糟：编造的内容即便去了标点，字词顺序也不可能与原文一致，
    所以去掉标点并不会让幻觉混进来。
    """
    if not text:
        return ""
    # 只保留 CJK、字母、数字
    out = re.sub(r"[^\u4e00-\u9fff\u3040-\u30ffa-zA-Z0-9]", "", text)
    return out.lower()


def evidence_supported(evidence: str, source_text: str, *, min_len: int = 6) -> bool:
    """校验 evidence 是否真的在原文里。

    Args:
        evidence: 模型摘抄的原文句子。
        source_text: 该批的原文全文。
        min_len: evidence 最短长度。太短的（"死锁"两个字）匹配上也没意义，
            反而放行了编造的短句。

    Returns:
        True 表示逐字找到。
    """
    ev = _normalize_for_match(evidence)
    if len(ev) < min_len:
        return False
    return ev in _normalize_for_match(source_text)


def _coerce_importance(value: Any) -> str:
    """把模型可能写出的各种重要度写法收敛到三个枚举值。"""
    if not isinstance(value, str):
        return "normal"
    v = value.strip().lower()
    if v in ("core", "high", "核心", "重要", "关键"):
        return "core"
    if v in ("minor", "low", "次要", "了解"):
        return "minor"
    return "normal"


async def extract_exam_points(
    batches: Iterable[dict[str, Any]],
    *,
    course_name: str,
    llm: Any,
    model: str,
) -> ExtractResult:
    """分批判考点抽取，合并去重，计算权重。

    Args:
        batches: 每个元素形如
            `{"text": str, "fileName": str, "page": int|None, "chunkId": str}`。
        course_name: 课程名，用于填 prompt。
        llm: 具备 `chat.completions.create(...)` 的异步客户端（测试可传假客户端）。
        model: 模型名。

    Returns:
        ExtractResult。**任何单批失败都不影响整体**。

    Notes:
        串行执行（batch=1）：线上 2 vCPU，并发只会让上游限流更严重，
        且考点抽取是一次性任务，慢一点可以接受。
    """
    batch_list = list(batches)
    result = ExtractResult(batches_total=len(batch_list))
    merged: dict[str, ExamPoint] = {}

    for i, batch in enumerate(batch_list, start=1):
        text = batch.get("text") or ""
        if not text.strip():
            logger.debug("第 %d 批为空，跳过", i)
            result.batches_ok += 1
            continue

        prompt = EXAM_POINT_PROMPT.format(
            course_name=course_name,
            batch_no=i,
            batch_total=len(batch_list),
            file_name=batch.get("fileName") or "未知文件",
            chunk_text=text[:BATCH_CHARS],
        )

        parsed = await _call_llm_json(llm, model, prompt, purpose=f"考点抽取第{i}批")

        if parsed is None:
            result.batches_failed += 1
            result.failed_batches.append(i)
            logger.warning("第 %d/%d 批考点抽取失败，已跳过（不整单失败）",
                           i, len(batch_list))
            continue

        result.batches_ok += 1
        points = parsed.get("points")
        if not isinstance(points, list):
            logger.warning("第 %d 批返回的 points 不是数组，跳过", i)
            continue

        for raw in points:
            if not isinstance(raw, dict):
                result.dropped_by_schema += 1
                continue

            name = str(raw.get("point") or "").strip()
            evidence = str(raw.get("evidence") or "").strip()
            detail = str(raw.get("detail") or "").strip()

            if not name:
                result.dropped_by_schema += 1
                continue

            # ---- 硬约束：evidence 找不到就丢弃 ----
            if not evidence_supported(evidence, text):
                result.dropped_by_evidence += 1
                logger.info("丢弃编造 evidence 的考点「%s」（原文中找不到）", name[:30])
                continue

            key = _normalize_for_match(name)
            # 按 evidence 反查真实页码、chunkId 和原文段落 —— 不能直接用批的首页，
            # 否则一批里所有考点都会标成同一页（实测 8 个考点全标第 1 页），
            # 出题时也会拿错原文。
            real_page, real_chunk, real_source = _page_for_evidence(batch, evidence)

            if key in merged:
                # 同名考点：累加出现批次，保留信息更全的那条
                existing = merged[key]
                existing.hit_batches += 1
                if len(detail) > len(existing.detail):
                    existing.detail = detail
                    existing.evidence = evidence
                    existing.source_text = real_source
                continue

            merged[key] = ExamPoint(
                point=name[:40],
                detail=detail[:120],
                importance=_coerce_importance(raw.get("importance")),
                evidence=evidence[:300],
                file_name=str(batch.get("fileName") or ""),
                page=real_page,
                chunk_id=real_chunk,
                source_text=real_source,
            )

        if i < len(batch_list):
            await asyncio.sleep(BATCH_INTERVAL_SECONDS)

    # ---- 合并后按权重降序 ----
    for p in merged.values():
        p.weight = p.hit_batches * IMPORTANCE_COEF.get(p.importance, 1.0)

    result.points = sorted(merged.values(), key=lambda p: (-p.weight, p.point))
    logger.info(
        "考点抽取完成：%d 批（成功 %d / 失败 %d），得考点 %d 条，"
        "因 evidence 编造丢弃 %d 条",
        result.batches_total, result.batches_ok, result.batches_failed,
        len(result.points), result.dropped_by_evidence,
    )
    return result


# ======================================================================
# 核心：出题
# ======================================================================


async def generate_quiz(
    point: str,
    source_text: str,
    *,
    llm: Any,
    model: str,
    count: int = 3,
    chunk_id: str = "",
) -> list[Question]:
    """为一个考点出题。

    Args:
        point: 考点名称。
        source_text: 该考点对应的原文片段（出题只能依据这段）。
        llm: 异步 LLM 客户端。
        model: 模型名。
        count: 出几道，默认 3（易/中/难）。
        chunk_id: 来源 chunk，落库时写进 quiz_questions.source_chunk_id。

    Returns:
        通过结构校验的题目列表。**可能少于 count，甚至为空**——
        宁可少出题，也不要放过 answer 越界的坏题。
    """
    prompt = QUIZ_PROMPT.format(point=point, count=count, chunk_text=source_text[:BATCH_CHARS])
    parsed = await _call_llm_json(llm, model, prompt, purpose=f"出题「{point[:20]}」")

    if parsed is None:
        return []

    raw_questions = parsed.get("questions")
    if not isinstance(raw_questions, list):
        logger.warning("出题返回的 questions 不是数组: %s", str(parsed)[:200])
        return []

    difficulties = ["easy", "normal", "hard"]
    out: list[Question] = []

    for i, raw in enumerate(raw_questions[:count]):
        if not isinstance(raw, dict):
            continue

        answer = raw.get("answer")
        # 模型有时把 answer 写成 "A"/"B" 或字符串 "0"
        if isinstance(answer, str):
            upper = answer.strip().upper()
            if upper in ("A", "B", "C", "D"):
                answer = "ABCD".index(upper)
            elif upper.isdigit():
                answer = int(upper)
        if not isinstance(answer, int):
            logger.warning("题目 answer 类型非法（%r），丢弃", raw.get("answer"))
            continue

        options = raw.get("options")
        if isinstance(options, list):
            options = [str(o).strip() for o in options]

        q = Question(
            stem=str(raw.get("stem") or "").strip(),
            options=options or [],
            answer=answer,
            explanation=str(raw.get("explanation") or "").strip(),
            difficulty=difficulties[min(i, len(difficulties) - 1)],
            point=point,
            source_chunk_id=chunk_id,
        )
        if not q.validate():
            logger.info("题目结构校验失败，丢弃：answer=%r options=%d",
                        q.answer, len(q.options))
            continue

        # ---- 内容校验：题目是否真的由这段原文支撑 ----
        #
        # 为什么需要这道校验：只校验结构（4 个选项、answer 在 0-3）挡不住
        # "题目考 A 考点、依据却是 B 考点原文"这种错位。
        # 实测出现过：给"抽水蓄能"出题，但喂的原文讲的是能量储存，
        # 模型就自由发挥出了一道题——结构完全合法，内容却无据可依。
        #
        # 判定方式：正确答案的**选项文本**里，应该能找到原文中的实词。
        # 这是弱校验（不是强蕴含判断），但足以拦掉"完全不在原文里"的题。
        correct_text = q.options[q.answer]
        if not _option_grounded_in_source(correct_text, source_text):
            logger.info("题目内容无原文支撑，丢弃：「%s」→ 选项「%s」",
                        q.stem[:30], correct_text[:40])
            continue

        out.append(q)

    return _balance_answer_positions(out)


def _option_grounded_in_source(option: str, source_text: str, *, min_overlap: int = 4) -> bool:
    """判断一个选项是否能在原文里找到依据。

    做法：把选项和原文都归一化，然后看选项里有多少个**长度 >= 2 的连续片段**
    出现在原文中。命中片段总长达到 min_overlap 就算有依据。

    为什么是弱校验而不是严格蕴含
    ~~~~~~~~~~~~~~~~~~~~~~~~~~~~
    严格判断"原文是否蕴含选项"需要 NLI 模型，本机没有也不该为它加依赖。
    这里的目标不是判对错，而是**拦掉明显无据的题**：
    真正的坏题（考点张冠李戴）往往整句都是别处的内容，一个 4 字以上片段都命不中。
    而好题的正确答案通常是原文的改写，普遍能命中多个短语。

    Notes:
        长度下限取 4 是折中：取 2-3 会把"的是""可以"这类通用词算作命中，
        校验形同虚设。
    """
    if not option or not source_text:
        return False

    opt = _normalize_for_match(option)
    src = _normalize_for_match(source_text)
    if not opt or not src:
        return False

    # 整句命中，直接通过
    if opt in src:
        return True

    # 滑窗找命中的连续片段，累计命中长度
    hit_len = 0
    i = 0
    n = len(opt)
    while i < n:
        matched = 0
        # 从当前位置开始，找最长能匹配上的片段
        for length in range(min(12, n - i), 1, -1):
            if opt[i : i + length] in src:
                matched = length
                break
        if matched >= 2:
            hit_len += matched
            i += matched
        else:
            i += 1

    return hit_len >= min_overlap


def _balance_answer_positions(questions: list[Question]) -> list[Question]:
    """把正确答案的位置打散，避免"全选 A 就能全对"。

    为什么必须做这一步
    ~~~~~~~~~~~~~~~~~~
    实测用真模型出一个考点 3 道题，**20 道题里 17 道的答案是 A**（83%）。
    原因是 prompt 的 JSON 示例里写了 `"answer":0`，模型倾向于照抄这个下标。

    光在 prompt 里写"请让答案分散"不可靠——这是概率系统，
    提示词只是提高概率，不是保证。真正的保证得在代码里做：
    **把选项顺序洗一遍，answer 跟着重新算**。这样无论模型怎么出，
    正确答案的位置都是均匀的。

    洗牌为什么不用 random
    ~~~~~~~~~~~~~~~~~~~~~
    用 `random.shuffle` 会导致同一份题库每次跑出来答案位置都不同，
    没法复现、也没法写测试断言。这里用"题干哈希 + 序号"做确定性旋转：
    同样的输入永远得到同样的输出，但不同题目之间位置不同。

    Args:
        questions: 已通过结构校验的题目。

    Returns:
        选项顺序被打散、answer 已重算的题目列表（原地修改并返回）。
    """
    if not questions:
        return questions

    for i, q in enumerate(questions):
        opts = list(q.options)
        if len(opts) != 4:
            continue
        if not (0 <= q.answer < 4):
            continue

        # 用题干长度 + 序号做确定性旋转量，范围 0-3
        rotate = (len(q.stem) + i * 7) % 4
        if rotate == 0:
            continue

        # **用下标追踪正确项，不能用文本 index()**。
        # 模型偶尔会给出两个内容相同的选项（例如两个干扰项都写成"以上都不对"），
        # 这时 `rotated.index(correct)` 会返回**第一个**匹配位置，
        # 而正确项实际可能被转到了另一个位置——答案就悄悄错了。
        # 这是确定性洗牌的一个隐蔽坑：不报错、不越界，只是答案错了。
        old_answer = q.answer
        rotated = opts[-rotate:] + opts[:-rotate]
        # 元素从位置 old_answer 被移到 (old_answer + rotate) % 4
        new_answer = (old_answer + rotate) % 4
        q.options = rotated
        q.answer = new_answer

    # 处理完再看一眼分布，若仍严重偏斜（>70% 同一项），用序号强制分散
    counts: dict[int, int] = {}
    for q in questions:
        counts[q.answer] = counts.get(q.answer, 0) + 1
    if questions:
        worst = max(counts.values())
        if worst / len(questions) > 0.7 and len(questions) >= 3:
            logger.info("答案分布仍偏斜 %s，按序号强制分散", counts)
            for i, q in enumerate(questions):
                target = i % 4
                if q.answer == target:
                    continue
                opts = list(q.options)
                if len(opts) != 4 or not (0 <= q.answer < 4):
                    continue
                # 按下标交换，同样不用文本 index()
                src = q.answer
                opts[src], opts[target] = opts[target], opts[src]
                q.options = opts
                q.answer = target

    return questions


# ======================================================================
# 内部：调 LLM 并解析 JSON
# ======================================================================


async def _call_llm_json(
    llm: Any, model: str, prompt: str, *, purpose: str = ""
) -> dict[str, Any] | None:
    """调一次非流式 LLM，把输出解析成 JSON。失败重试 BATCH_RETRY 次。

    **要求 `response_format={"type":"json_object"}`，并做二次解析兜底**——
    这是 docs/04 §9 风险表第 7 条明确写下的对策。

    Returns:
        dict 或 None（调用方按批次失败处理）。
    """
    from app import context as ctxmod

    policy = ctxmod.RetryPolicy(max_attempts=BATCH_RETRY + 1)
    last_err = ""

    for attempt in range(1, policy.max_attempts + 1):
        t0 = time.monotonic()
        try:
            resp = await llm.chat.completions.create(
                model=model,
                messages=[
                    {
                        "role": "system",
                        "content": "你只输出严格 JSON 对象，不要任何解释文字、不要 markdown 代码块。",
                    },
                    {"role": "user", "content": prompt},
                ],
                stream=False,
                temperature=0.2,
                response_format={"type": "json_object"},
            )
            elapsed = time.monotonic() - t0
            content = ""
            if resp and getattr(resp, "choices", None):
                content = resp.choices[0].message.content or ""

            parsed = parse_llm_json(content)
            if parsed is not None:
                logger.info("%s 完成，%.1fs，输出 %d 字", purpose, elapsed, len(content))
                return parsed

            last_err = "JSON 解析失败"
            logger.warning("%s 第 %d 次：输出无法解析为 JSON（%.1fs，%d 字）",
                           purpose, attempt, elapsed, len(content))

        except Exception as e:  # noqa: BLE001
            elapsed = time.monotonic() - t0
            last_err = str(e)
            logger.warning("%s 第 %d 次调用失败（%.1fs）: %s",
                           purpose, attempt, elapsed, e)
            # 参数类错误重试也没用，直接放弃该批
            if not ctxmod.is_retryable(e):
                break
            # 超时不再重试。
            # 非流式长输出一次要 47s+，超时后再试大概率还是超时，
            # 而 3 次就是 180s 白等——这期间整个计划生成都卡着。
            # 直接把这一批记为失败跳过，让上层拿到"部分成功"的结果更有用。
            if "timed out" in str(e).lower() or isinstance(e, (asyncio.TimeoutError, TimeoutError)):
                logger.warning("%s 超时，跳过重试（长输出重试代价过高）", purpose)
                break

        if attempt < policy.max_attempts:
            await asyncio.sleep(policy.backoff(attempt))

    logger.error("%s 最终失败：%s", purpose, last_err)
    return None


# ======================================================================
# 分批发工具
# ======================================================================


def make_batches(
    chunks: list[dict[str, Any]],
    *,
    batch_chars: int = BATCH_CHARS,
) -> list[dict[str, Any]]:
    """把 chunk 列表按文件分组、按字数攒批。

    为什么按文件分组：考点抽取 prompt 里要写"来源：《{fileName}》"，
    跨文件攒批就没法填这个字段了。而且同文件的内容上下文连续，
    抽出来的考点质量明显更好。

    Args:
        chunks: 每项含 `text` / `fileName` / `page` / `id`。
        batch_chars: 每批字数上限。

    Returns:
        批列表，每项含 `text` / `fileName` / `page` / `chunkId` / `chunkIds`
        以及 **`segments`**（每段原文的页码边界）。

    Notes:
        **`segments` 是必须的**。早先每批只记 `buf[0]` 的页码，
        结果 9 个 chunk 合并成 1 批后，整批的页码都是第一块的页码，
        抽出来的 8 个考点**全都标成第 1 页**——引用看着像真的，其实全错。

        `segments` 记录每段在合批后的字符区间及原页码，
        抽取完成后按 evidence 落在哪个区间反查真实页码（见 `_page_for_evidence`）。
    """
    by_file: dict[str, list[dict[str, Any]]] = {}
    for c in chunks:
        by_file.setdefault(str(c.get("fileName") or ""), []).append(c)

    batches: list[dict[str, Any]] = []
    for file_name, items in by_file.items():
        buf: list[dict[str, Any]] = []
        size = 0

        def flush() -> None:
            nonlocal buf, size
            if not buf:
                return
            text = "\n".join(str(x.get("text") or "") for x in buf)
            # 逐段记录页码边界：offset 是该段在合并文本里的起点
            segments: list[dict[str, Any]] = []
            cursor = 0
            for x in buf:
                seg_text = str(x.get("text") or "")
                segments.append({
                    "offset": cursor,
                    "length": len(seg_text),
                    "page": x.get("page"),
                    "chunkId": str(x.get("id") or ""),
                })
                cursor += len(seg_text) + 1  # +1 是 join 用的 "\n"

            batches.append({
                "text": text,
                "fileName": file_name,
                "page": buf[0].get("page"),
                "chunkId": str(buf[0].get("id") or ""),
                "chunkIds": [str(x.get("id") or "") for x in buf],
                "segments": segments,
            })
            buf = []
            size = 0

        for item in items:
            t = str(item.get("text") or "")
            if size + len(t) > batch_chars and buf:
                flush()
            buf.append(item)
            size += len(t)
        flush()

    return batches


def _page_for_evidence(batch: dict[str, Any], evidence: str) -> tuple[int | None, str, str]:
    """按 evidence 在合并文本里的位置，反查真实页码、chunkId 和**聚焦后的原文段落**。

    做法：把该批的合并文本按 `segments` 的 offset 切开，
    找到 evidence 落在哪一段，返回那一段的页码、chunkId 和**该段内以 evidence
    为中心的上下文窗口**。

    为什么返回"上下文窗口"而不是整段
    ~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~~
    一个 chunk 里常常有好几个考点。实测"压缩空气储能原理"和"飞轮储能工作原理"
    落在同一个 chunk 里——如果整段喂给模型，它会把飞轮的内容当压缩空气的来出题，
    出现"题考 A、选项讲 B"的混用。这是核对表里最难看的一类错误。

    所以在 evidence 前后各留 `EVIDENCE_CONTEXT_CHARS` 个字符做上下文：
    够模型理解语义，又不至于混入相邻考点的内容。

    Returns:
        `(page, chunkId, sourceText)`。定位不到时退化为批的首页 + 批的 chunkId +
        整批文本（宁可粗一点，也不要给错误信息）。
    """
    segments = batch.get("segments") or []
    fallback = (
        batch.get("page"),
        str(batch.get("chunkId") or ""),
        str(batch.get("text") or ""),
    )
    if not segments:
        return fallback

    text = str(batch.get("text") or "")
    norm_ev = _normalize_for_match(evidence)
    if not norm_ev:
        return fallback

    # 逐段在其原文范围内找 evidence —— 精确命中时在该段内做窗口截取
    for seg in segments:
        start = seg["offset"]
        end = start + seg["length"]
        seg_text = text[start:end]
        if norm_ev in _normalize_for_match(seg_text):
            return (
                seg.get("page"),
                str(seg.get("chunkId") or ""),
                _focus_on_evidence(seg_text, evidence),
            )

    # 跨段（evidence 横跨两个 chunk 拼接处）时，取 evidence 起点所在的段，
    # 并把后一段的前半拼上——否则这段原文里找不到完整 evidence。
    pos = _normalize_for_match(text).find(norm_ev)
    if pos >= 0:
        ratio = pos / max(1, len(_normalize_for_match(text)))
        approx = ratio * len(text)
        for idx, seg in enumerate(segments):
            if seg["offset"] <= approx < seg["offset"] + seg["length"]:
                start = seg["offset"]
                nxt = segments[idx + 1] if idx + 1 < len(segments) else None
                end = (nxt["offset"] + nxt["length"]) if nxt else seg["offset"] + seg["length"]
                return (
                    seg.get("page"),
                    str(seg.get("chunkId") or ""),
                    _focus_on_evidence(text[start:end], evidence),
                )

    return fallback


# evidence 前后各保留多少字符作为上下文。
#
# 取值依据（实测真实课件块长 220-460 字）：
#   - 太小（<40）模型看不到完整语义，出题容易断章取义
#   - 太大（>120）在 300 字的块里等于没截，相邻考点内容仍会混进来
# 取 80：窗口约 180-260 字，够模型理解一句定义 + 前后文，
# 又能把同一块里相邻考点的内容挡在外面。
EVIDENCE_CONTEXT_CHARS = int(os.getenv("EXAM_EVIDENCE_CONTEXT", "80"))


def _focus_on_evidence(seg_text: str, evidence: str) -> str:
    """从一段文本里截出以 evidence 为中心、前后各带上下文的小窗口。

    实现要点：**先在原文里直接找 evidence，不要先用归一化文本估位置**。

    早先的做法是「归一化 → 算比例 → 映射回原文偏移」，但归一化会删掉标点，
    长度比例不可靠，映射出来的位置经常偏几十字，截出来的窗口里反而没有 evidence，
    于是走兜底返回整段——**看起来没报错，实际窗口截取完全没生效**。

    改成优先在原文里精确找；找不到再退到"去标点后在原文里扫"的办法。
    只有彻底找不到时才返回整段。

    Args:
        seg_text: 该块的完整原文。
        evidence: 已经在该块里的一句原文。

    Returns:
        聚焦后的片段。
    """
    if not seg_text:
        return ""
    if not evidence:
        return seg_text

    pad = EVIDENCE_CONTEXT_CHARS
    orig_len = len(seg_text)

    # ① 原文里直接找（最常见：模型逐字摘抄，标点一致）
    idx = seg_text.find(evidence)
    ev_raw_len = len(evidence)

    # ② 原文找不到（模型改了个标点/空格），退化为去空白后找
    if idx < 0:
        stripped = re.sub(r"\s+", "", seg_text)
        target = re.sub(r"\s+", "", evidence)
        sidx = stripped.find(target)
        if sidx >= 0:
            # 把去空白文本的位置换算回原文位置：逐字符数回去
            count = 0
            for i, ch in enumerate(seg_text):
                if not ch.isspace():
                    if count == sidx:
                        idx = i
                        break
                    count += 1
            if idx >= 0:
                ev_raw_len = len(target)

    if idx < 0:
        # 实在找不到：返回整段。宁可粒度粗，也不要截掉支撑句。
        return seg_text

    start = max(0, idx - pad)
    end = min(orig_len, idx + ev_raw_len + pad)
    focused = seg_text[start:end]

    # 安全兜底：截完必须仍包含 evidence，否则宁可不截
    if evidence not in focused and re.sub(r"\s+", "", evidence) not in re.sub(r"\s+", "", focused):
        return seg_text
    return focused


def score_plan_feasibility(
    points: list[ExamPoint], days: int, daily_minutes: int, minutes_per_point: int = 8
) -> dict[str, Any]:
    """估算考点量是否装得进计划，给 Agent 一句实话。

    这个函数存在的理由很实际：大家一上来就要"7 天复习完整门课"，
    但 120 个考点 × 8 分钟 = 960 分钟，7 天 × 60 分钟只有 420 分钟。
    模型不会自己算这个，会硬排出一个每天 17 个点的计划——学生做不完，
    计划第一天就废了。

    Returns:
        `{capacity, needed, feasible, suggestion}`。
    """
    capacity = max(0, days) * max(0, daily_minutes)
    needed = len(points) * minutes_per_point
    feasible = needed <= capacity

    if feasible:
        suggestion = f"容量充足（需 {needed} 分钟 / 可用 {capacity} 分钟）"
    else:
        max_points = capacity // max(1, minutes_per_point)
        suggestion = (
            f"考点过多：需 {needed} 分钟，但 {days} 天 × {daily_minutes} 分钟"
            f"只有 {capacity} 分钟。建议只排权重最高的 {max_points} 个考点，"
            f"或把天数加到 {max(1, (needed + max(1, daily_minutes) - 1) // max(1, daily_minutes))} 天。"
        )

    return {
        "capacity": capacity,
        "needed": needed,
        "feasible": feasible,
        "suggestion": suggestion,
        "maxPoints": capacity // max(1, minutes_per_point),
    }
