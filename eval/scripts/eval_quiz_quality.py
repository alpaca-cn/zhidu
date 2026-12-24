# -*- coding: utf-8 -*-
"""出题质量评测：读取 quiz_quality_eval.jsonl（2026-12-16 人工逐题核对），汇总正确率与依据原文匹配情况。"""
import json, os
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DS = os.path.join(ROOT, "dataset")
lines = [json.loads(l) for l in open(os.path.join(DS, "quiz_quality_eval.jsonl"), encoding="utf-8") if l.strip()]
meta = lines[0].get("_meta", {})
rows = [r for r in lines if "id" in r]
correct = sum(1 for r in rows if r.get("human_verdict") == "correct")
mismatch = sum(1 for r in rows if r.get("source_mismatch"))
by_point = {}
for r in rows:
    by_point.setdefault(r["point"], {"n": 0, "correct": 0})
    by_point[r["point"]]["n"] += 1
    if r.get("human_verdict") == "correct": by_point[r["point"]]["correct"] += 1
summary = {
    "dataset": "quiz_quality_eval v1（20 题）", "meta": meta,
    "n_questions": len(rows), "correct": correct, "accuracy": round(correct / len(rows), 4),
    "source_mismatch": mismatch, "by_point": by_point,
    "note": "该 20 题来自真实课件《储能技术》节选（9 块）的一次人工核对；非当前操作系统课程的在线实时重测。原 audit_result.json 未入库，标签依据报告最终版逐题判定回填。",
}
out = os.path.join(ROOT, "results", "quiz_quality_results.json")
json.dump({"summary": summary, "rows": rows}, open(out, "w", encoding="utf-8"), ensure_ascii=False, indent=1)
print(json.dumps(summary, ensure_ascii=False, indent=2))
