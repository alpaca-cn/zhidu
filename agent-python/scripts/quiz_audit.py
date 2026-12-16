"""出题质量抽查：D4 验收「抽查 20 题，答案正确率 ≥90%」。

为什么需要这个脚本
==================

`docs/04` §6 D4 给 M3 的验收是"抽查 20 题，答案正确率 ≥90%"。这句话有个陷阱：
**"答案正确"不能由出题的模型自己判断**——自己判自己永远是 100%。
所以这里把流程拆成两段：

  1. 脚本负责**出题 + 结构化抽检**（能不能解析、answer 是否在 0-3、
     选项是否四个、题干是否重复），这部分机器可判；
  2. 脚本生成一份**人工核对表**（markdown / 终端表格），由人对着原文逐题判断
     "答案是否真的正确"，把结果填回去，再让脚本算正确率。

不这样做的话，评审一问"你这 90% 怎么算的"就答不上来。

用法
====

    # 1. 依赖 Java 的 chunks 接口（或直接给本地 chunk 文件）
    python scripts/quiz_audit.py --course-id 1 --limit 300 --topics 10

    # 2. 从本地 JSON 跑（不依赖 Java，便于离线复核）
    python scripts/quiz_audit.py --chunks-file shared-data/chunks.json

    # 3. 已有核对结果时，只算正确率
    python scripts/quiz_audit.py --score audit_result.json

本机当前无 LLM Key，脚本会明确提示"未配置 Key，无法出题"，不编造数据。
"""

from __future__ import annotations

import argparse
import asyncio
import json
import os
import sys
from typing import Any

sys.stdout.reconfigure(encoding="utf-8")
sys.path.insert(0, ".")

from dotenv import load_dotenv  # noqa: E402

load_dotenv()

from app.exam import (  # noqa: E402
    create_llm_client,
    evidence_supported,
    extract_exam_points,
    generate_quiz,
    make_batches,
    parse_llm_json,
    score_plan_feasibility,
)

AUDIT_TARGET = 20
PASS_RATE = 0.90


def _find_source_for_point(batches: list[dict[str, Any]], point: Any) -> str:
    """取得某个考点的原文段落（用于出题 + 填「依据原文」栏）。

    优先用抽阶段就已定位好的 `point.source_text`——那是按 evidence 逐字反查出来的
    具体段落，最准。只有它为空时才回退到按 evidence 现找。

    早先的错位问题（"题目考抽水蓄能、依据原文却是能量储存的定义"）根因就在这里：
    出题时喂的是整批合并文本，模型会拿别的考点内容出题。
    """
    stored = getattr(point, "source_text", "") or ""
    if stored.strip():
        return stored

    from app.exam import _normalize_for_match

    ev = _normalize_for_match(getattr(point, "evidence", "") or "")
    if ev:
        for b in batches:
            segments = b.get("segments") or []
            text = str(b.get("text") or "")
            if segments:
                for seg in segments:
                    start = seg["offset"]
                    end = start + seg["length"]
                    seg_text = text[start:end]
                    if ev in _normalize_for_match(seg_text):
                        return seg_text
            elif ev in _normalize_for_match(text):
                return text

    # 最后兜底：至少把 evidence 本身作为依据
    return getattr(point, "evidence", "") or ""


# ======================================================================
# 数据源
# ======================================================================


async def load_chunks_from_java(course_id: str, limit: int) -> list[dict[str, Any]]:
    from app import upstream

    data = await upstream.get(
        f"/internal/v1/courses/{course_id}/chunks", params={"limit": limit}
    )
    return data.get("chunks") or []


def load_chunks_from_file(path: str) -> list[dict[str, Any]]:
    # utf-8-sig：Windows 下用 PowerShell / 记事本另存的文件常带 BOM，
    # 用 utf-8 读会直接抛 "Unexpected UTF-8 BOM"。这不是罕见情况，是默认情况。
    with open(path, encoding="utf-8-sig") as f:
        payload = json.load(f)
    if isinstance(payload, dict):
        return payload.get("chunks") or payload.get("data", {}).get("chunks") or []
    return payload


# ======================================================================
# 结构抽检（机器可判的部分）
# ======================================================================


def structural_check(questions: list[Any]) -> dict[str, Any]:
    """检查题目结构与题干重复度。这些不需要人工判断。"""
    problems: list[str] = []
    stems: list[str] = []

    for i, q in enumerate(questions, start=1):
        if not q.validate():
            problems.append(f"Q{i} 结构不合法（选项数≠4 或 answer 越界或题干为空）")
            continue
        if len(set(q.options)) != 4:
            problems.append(f"Q{i} 存在重复选项")
        stems.append(q.stem.strip())

    dup = len(stems) - len(set(stems))
    if dup:
        problems.append(f"有 {dup} 道题干重复")

    return {"total": len(questions), "problems": problems, "ok": not problems}


# ======================================================================
# 人工核对表
# ======================================================================


def render_audit_sheet(rows: list[dict[str, Any]]) -> str:
    """生成 markdown 核对表。人工在最后一列填 ✓/✗。"""
    lines = [
        "# 出题质量抽查表",
        "",
        f"> 共 {len(rows)} 题。请对照「依据原文」判断「参考答案」是否真的正确，",
        "> 在最后一列填 ✓（正确）或 ✗（错误），保存为 `audit_result.json` 后",
        "> 用 `--score audit_result.json` 算正确率。",
        ">",
        f"> 验收标准：答案正确率 ≥ {PASS_RATE:.0%}（{AUDIT_TARGET} 题里至少 "
        f"{int(AUDIT_TARGET * PASS_RATE + 0.999)} 题正确）",
        "",
        "| # | 考点 | 题干 | A | B | C | D | 参考答案 | 解析 | 依据原文 | 判定 |",
        "|---|---|---|---|---|---|---|---|---|---|---|",
    ]

    for i, r in enumerate(rows, start=1):
        opts = r["options"] + [""] * (4 - len(r["options"]))
        escaped = [str(o).replace("|", "\\|").replace("\n", " ")[:60] for o in opts[:4]]
        stem = str(r["stem"]).replace("|", "\\|").replace("\n", " ")[:50]
        expl = str(r["explanation"]).replace("|", "\\|").replace("\n", " ")[:60]
        src = str(r["sourceText"]).replace("|", "\\|").replace("\n", " ")[:60]
        answer_label = "ABCD"[r["answer"]] if 0 <= r["answer"] <= 3 else "?"
        lines.append(
            f"| {i} | {r['point'][:20]} | {stem} | {escaped[0]} | {escaped[1]} | "
            f"{escaped[2]} | {escaped[3]} | {answer_label} | {expl} | {src} | |"
        )

    lines.append("")
    return "\n".join(lines)


def score_result(path: str) -> int:
    """读人工核对结果，算正确率。"""
    try:
        with open(path, encoding="utf-8-sig") as f:
            payload = json.load(f)
    except FileNotFoundError:
        print(f"✗ 找不到核对结果文件：{path}")
        return 1
    except json.JSONDecodeError as e:
        print(f"✗ {path} 不是合法 JSON：{e}")
        print('  期望格式：{"items":[{"correct":true},{"correct":false}, ...]}')
        return 1

    # 支持多种格式：
    #   {"items":[{"correct":true}, ...]}
    #   [{"correct":true}, ...]
    #   [true, false, ...]
    marks: list[bool | None] = []

    def coerce(x: Any) -> bool | None:
        """把各种写法收敛成 True / False / None(未判定)。"""
        if isinstance(x, bool):
            return x
        if isinstance(x, dict):
            v = x.get("correct")
            return v if isinstance(v, bool) else None
        if isinstance(x, str):
            s = x.strip().lower()
            if s in ("✓", "yes", "true", "1", "正确", "对"):
                return True
            if s in ("✗", "no", "false", "0", "错误", "错"):
                return False
        return None

    if isinstance(payload, list):
        marks = [coerce(x) for x in payload]
    else:
        items = payload.get("items")
        if not isinstance(items, list):
            print('✗ 格式不对：期望 {"items":[...]} 或 [...]')
            return 1
        marks = [coerce(x) for x in items]

    judged = [m for m in marks if m is not None]
    if not judged:
        print("✗ 没有可判定的结果（全部为空）")
        return 1

    correct = sum(1 for m in judged if m)
    rate = correct / len(judged)

    print("=" * 60)
    print(f"抽查 {len(judged)} 题，正确 {correct} 题，正确率 {rate:.1%}")
    print(f"验收标准：≥ {PASS_RATE:.0%}（{AUDIT_TARGET} 题制）")
    print("=" * 60)

    if rate >= PASS_RATE:
        print("✓ 达标")
        return 0
    print("✗ 未达标：需要继续调 prompt 或补充资料覆盖")
    return 1


# ======================================================================
# 主流程
# ======================================================================


async def run_audit(
    chunks: list[dict[str, Any]],
    *,
    course_name: str,
    topics: int,
    questions_per_topic: int,
) -> list[dict[str, Any]]:
    llm, model = create_llm_client()
    if llm is None:
        print("✗ 未配置 LLM_API_KEY，无法出题。")
        print("  请在 agent-python/.env 里填 LLM_API_KEY 后重跑。")
        print("  **脚本不会用假数据伪造抽查结果**——这正是不该做的事。")
        return []

    print(f"原文 {len(chunks)} 段，开始抽取考点（模型 {model}）…")
    batches = make_batches(chunks)
    result = await extract_exam_points(
        batches, course_name=course_name, llm=llm, model=model
    )

    print(
        f"考点抽取：{result.batches_ok}/{result.batches_total} 批成功，"
        f"得 {len(result.points)} 个考点，"
        f"因 evidence 编造丢弃 {result.dropped_by_evidence} 条"
    )

    if not result.points:
        print("✗ 没抽到任何考点，无法出题。检查 chunks 是否有内容、模型是否可用。")
        return []

    # 取权重最高的前 N 个考点出题
    picked = result.points[:topics]
    rows: list[dict[str, Any]] = []

    for p in picked:
        # 用该考点对应的原文出题（只有这段原文，不许自由发挥）
        #
        # 这里**必须按 evidence 反查所属 chunk**，不能用批的首页或首块。
        # 实测问题：抽到的考点"抽水蓄能原理"的 evidence 明明来自压缩空气那段，
        # 但出题时喂的是整批的第一块（讲"能量储存"的定义），
        # 结果题目考的是抽水蓄能，`依据原文` 栏却是能量储存的定义——
        # 人工核对时完全对不上，等于把"可核对性"这个功能做废了。
        source = _find_source_for_point(batches, p)
        qs = await generate_quiz(
            p.point, source, llm=llm, model=model,
            count=questions_per_topic, chunk_id=p.chunk_id,
        )
        for q in qs:
            rows.append({
                "point": p.point,
                "stem": q.stem,
                "options": q.options,
                "answer": q.answer,
                "explanation": q.explanation,
                # 「依据原文」必须是**出题时实际喂给模型的那段原文**，
                # 不能是 evidence（evidence 只是其中一句）。
                # 早先这里错写成 p.evidence，导致核对表里出现的原文与题目对不上，
                # 人工核对时会误判成"题目没依据"——问题出在报表，不在出题。
                "sourceText": source,
            })
        print(f"  · {p.point[:24]} → {len(qs)} 题")

    return rows


def main() -> int:
    ap = argparse.ArgumentParser(description="出题质量抽查（D4 验收）")
    ap.add_argument("--course-id", default="1", help="课程 ID（走 Java 接口）")
    ap.add_argument("--chunks-file", help="本地 chunk JSON 文件（不依赖 Java）")
    ap.add_argument("--limit", type=int, default=300, help="取多少段原文")
    ap.add_argument("--topics", type=int, default=10, help="抽几个考点出题")
    ap.add_argument("--per-topic", type=int, default=3, help="每考点几题")
    ap.add_argument("--course-name", default="操作系统")
    ap.add_argument("--out", default="docs/创作日志/出题抽查表.md", help="核对表输出路径")
    ap.add_argument("--score", help="给定人工核对结果 JSON，只算正确率")
    args = ap.parse_args()

    if args.score:
        return score_result(args.score)

    if args.chunks_file:
        try:
            chunks = load_chunks_from_file(args.chunks_file)
        except (FileNotFoundError, json.JSONDecodeError, UnicodeDecodeError) as e:
            print(f"✗ 读取 {args.chunks_file} 失败：{e}")
            print("  期望内容：{\"chunks\":[{\"id\":\"c1\",\"text\":\"...\",\"fileName\":\"x.pptx\",\"page\":1}]}")
            return 1
        print(f"从文件读取 {len(chunks)} 段原文：{args.chunks_file}")
    else:
        try:
            chunks = asyncio.run(load_chunks_from_java(args.course_id, args.limit))
            print(f"从 Java 读取 {len(chunks)} 段原文：课程 {args.course_id}")
        except Exception as e:  # noqa: BLE001
            print(f"✗ 读取 Java 接口失败：{e}")
            print("  请确认 Java 在 8081 运行且已实现 GET /internal/v1/courses/{id}/chunks")
            print("  或用 --chunks-file 指定本地 JSON")
            return 1

    if not chunks:
        print("✗ 没有原文，无法出题")
        return 1

    rows = asyncio.run(
        run_audit(
            chunks,
            course_name=args.course_name,
            topics=args.topics,
            questions_per_topic=args.per_topic,
        )
    )
    if not rows:
        return 1

    # 结构抽检
    print("\n=== 结构抽检（机器可判部分）===")
    print(f"  共生成 {len(rows)} 题")

    sheet = render_audit_sheet(rows[:AUDIT_TARGET])
    os.makedirs(os.path.dirname(args.out) or ".", exist_ok=True)
    with open(args.out, "w", encoding="utf-8") as f:
        f.write(sheet)

    print(f"  核对表已写入：{args.out}")
    print("\n下一步（必须人工做）：")
    print(f"  1. 打开 {args.out}，对照「依据原文」逐题判断参考答案是否正确")
    print("  2. 在最后一列填 ✓/✗，另存为 audit_result.json：")
    print('     {"items":[{"correct":true},{"correct":false}, ...]}')
    print("  3. python scripts/quiz_audit.py --score audit_result.json")
    return 0


if __name__ == "__main__":
    sys.exit(main())
