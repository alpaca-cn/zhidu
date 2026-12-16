"""用真模型跑考点抽取 + 出题（D3/D4 的核心验证）。

验证的是**内容质量**，不是逻辑——逻辑已经被 selftest 的 100 项覆盖了。
这里回答三个只有真模型才能回答的问题：

  1. 真实中文课件上，考点抽得出来吗？抽出多少？
  2. `evidence` 逐字校验的实际命中率是多少？（误杀 vs 拦住幻觉）
  3. 出的题质量如何？答案对不对？

用法：
    # 先造语料
    uv run python scripts/pptx_to_chunks.py --in <课件.pptx> --out .test_chunks.json

    # 再跑
    uv run python scripts/exam_live_test.py --chunks-file .test_chunks.json
"""

from __future__ import annotations

import argparse
import asyncio
import json
import sys
import time
from pathlib import Path

sys.stdout.reconfigure(encoding="utf-8")
sys.path.insert(0, ".")

from dotenv import load_dotenv  # noqa: E402

load_dotenv()

from app.exam import (  # noqa: E402
    create_llm_client,
    extract_exam_points,
    generate_quiz,
    make_batches,
    score_plan_feasibility,
)


async def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--chunks-file", default=".test_chunks.json")
    ap.add_argument("--course-name", default="储能技术")
    ap.add_argument("--topics", type=int, default=3, help="抽几个考点出题")
    ap.add_argument("--per-topic", type=int, default=3)
    args = ap.parse_args()

    llm, model = create_llm_client()
    if llm is None:
        print("✗ 未配置 LLM_API_KEY")
        return 1

    path = Path(args.chunks_file)
    if not path.exists():
        print(f"✗ 找不到 {path}，先跑 pptx_to_chunks.py")
        return 1

    payload = json.loads(path.read_text(encoding="utf-8"))
    chunks = payload.get("chunks") or payload
    print("=" * 70)
    print(f"真模型考点抽取验证  模型={model}")
    print(f"语料：{len(chunks)} 块 / {sum(len(c['text']) for c in chunks)} 字")
    print("=" * 70)

    batches = make_batches(chunks)
    print(f"\n分成 {len(batches)} 批（每批 ≤8000 字，按文件分组）")

    # ---------------- 1. 考点抽取 ----------------
    print("\n=== 1. 考点抽取 ===")
    t0 = time.monotonic()
    result = await extract_exam_points(
        batches, course_name=args.course_name, llm=llm, model=model
    )
    elapsed = time.monotonic() - t0

    print(f"\n耗时 {elapsed:.1f}s")
    print(f"  批次：{result.batches_ok} 成功 / {result.batches_failed} 失败")
    print(f"  考点：{len(result.points)} 个")
    print(f"  evidence 校验丢弃：{result.dropped_by_evidence} 条")
    print(f"  结构校验丢弃：{result.dropped_by_schema} 条")

    # 关键指标：evidence 命中率 = 保留 / (保留+丢弃)
    total_raw = len(result.points) + result.dropped_by_evidence + result.dropped_by_schema
    if total_raw:
        keep_rate = len(result.points) / total_raw
        print(f"  → 条目保留率 {keep_rate:.1%}（{len(result.points)}/{total_raw}）")

    if not result.points:
        print("\n✗ 一个考点都没抽到")
        return 1

    print("\n--- 抽到的考点（按权重）---")
    for i, p in enumerate(result.points[:12], 1):
        print(f"  {i:>2}. [{p.importance:<6} w={p.weight:.1f}] {p.point}")
        if p.detail:
            print(f"      {p.detail}")
        print(f"      出处：{p.file_name} 第{p.page}页")

    # evidence 抽查：确认抽到的确实是原文
    print("\n--- evidence 逐字核对（抽 3 条人工看）---")
    for p in result.points[:3]:
        print(f"  「{p.point}」")
        print(f"    evidence: {p.evidence[:100]}")

    # ---------------- 2. 出题 ----------------
    print(f"\n=== 2. 出题（前 {args.topics} 个考点，各 {args.per_topic} 题）===")
    picked = result.points[: args.topics]
    all_q = []

    for p in picked:
        # 用该考点专属的原文段落出题（抽阶段已按 evidence 精确定位）
        src = p.source_text or p.evidence or ""
        qs = await generate_quiz(
            p.point, src, llm=llm, model=model,
            count=args.per_topic, chunk_id=p.chunk_id,
        )
        all_q.extend(qs)
        print(f"\n  【{p.point}】→ {len(qs)} 题")
        for q in qs:
            ans = "ABCD"[q.answer] if 0 <= q.answer <= 3 else "?"
            print(f"    Q: {q.stem}")
            for j, opt in enumerate(q.options):
                mark = "✓" if j == q.answer else " "
                print(f"       {mark} {'ABCD'[j]}. {opt}")
            print(f"       答案 {ans} · {q.explanation[:80]}")

    # ---------------- 3. 汇总 ----------------
    print("\n" + "=" * 70)
    print(f"汇总：{len(result.points)} 个考点，{len(all_q)} 道题，耗时 {elapsed:.1f}s")

    bad = [q for q in all_q if not q.validate()]
    print(f"结构不合法的题：{len(bad)}")
    print(f"平均每题选项数：{sum(len(q.options) for q in all_q) / max(1, len(all_q)):.1f}")

    feas = score_plan_feasibility(result.points, days=6, daily_minutes=60)
    print(f"\n可行性估算（6 天 × 60 分钟）：{feas['suggestion']}")

    # 导出给人工核对
    out = Path("exam_live_result.json")
    out.write_text(
        json.dumps({
            "model": model,
            "batchCount": len(batches),
            "elapsedSeconds": round(elapsed, 1),
            "extract": result.to_dict(),
            "questions": [q.to_dict() for q in all_q],
        }, ensure_ascii=False, indent=2),
        encoding="utf-8",
    )
    print(f"\n完整结果已写入 {out}（可用于人工核对题库质量）")
    print("=" * 70)
    return 0


if __name__ == "__main__":
    sys.exit(asyncio.run(main()))
