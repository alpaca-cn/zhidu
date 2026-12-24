# -*- coding: utf-8 -*-
"""考点/evidence 评测：对线上已生成的「期末冲刺」44 条复习考点做两项自动核验：
1) evidence grounding：每条 evidence 是否能在其引用的原文切片中逐字（去空白）定位；
2) 20 个核心考点的粗粒度关键词覆盖（需人工抽检核对，不等于语义精确率）。
数据：dataset/review_items_plan2.json（线上 review_items 快照）+ corpus_chunks.json + exam_points_eval.jsonl
"""
import json, os, re, sys
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DS = os.path.join(ROOT, "dataset")
def norm(s): return re.sub(r"\s+", "", s or "")
def load_jsonl(p): return [json.loads(l) for l in open(p, encoding="utf-8") if l.strip()]

items = json.load(open(os.path.join(DS, "review_items_plan2.json"), encoding="utf-8"))
chunks = {c["chunk_id"]: c for c in json.load(open(os.path.join(DS, "corpus_chunks.json"), encoding="utf-8"))}
golds = load_jsonl(os.path.join(DS, "exam_points_eval.jsonl"))

item_rows = []
for it in items:
    ids = [int(x) for x in re.findall(r"\d+", it["source_chunks"] or "") if int(x) in chunks]
    ev_n = norm(it["evidence"])
    grounded = bool(ev_n) and any(ev_n in norm(chunks[cid]["text"]) for cid in ids)
    item_rows.append({"id": it["id"], "knowledge_point": it["knowledge_point"], "source_chunk_ids": ids,
                      "evidence_len": len(it["evidence"] or ""), "grounded": grounded,
                      "empty_evidence": not bool(ev_n)})
n = len(item_rows)
grounded = sum(1 for r in item_rows if r["grounded"])
all_text = "\n".join((it["knowledge_point"] or "") + "\n" + (it["evidence"] or "") for it in items)
gold_rows = []
for g in golds:
    matched = [k for k in g["match_keywords"] if k in all_text]
    gold_rows.append({"id": g["id"], "name": g["name"], "matched_keywords": matched, "covered": bool(matched)})
covered = sum(1 for r in gold_rows if r["covered"])
summary = {
    "dataset": "exam_points_eval v1 + review_items_plan2 snapshot",
    "n_items": n, "unique_source_chunks": len(set(cid for r in item_rows for cid in r["source_chunk_ids"])),
    "corpus_chunks": 141, "evidence_nonempty": n - sum(1 for r in item_rows if r["empty_evidence"]),
    "evidence_grounded": grounded, "evidence_grounding_rate": round(grounded / n, 4),
    "evidence_len_min": min(r["evidence_len"] for r in item_rows),
    "evidence_len_avg": round(sum(r["evidence_len"] for r in item_rows) / n, 1),
    "evidence_len_max": max(r["evidence_len"] for r in item_rows),
    "short_evidence_lt30": sum(1 for r in item_rows if r["evidence_len"] < 30),
    "gold_points": len(gold_rows), "gold_points_keyword_covered": covered,
    "gold_points_keyword_coverage_rate": round(covered / len(gold_rows), 4),
    "note": "evidence grounding 为确定性核验；考点覆盖为关键词粗匹配，仅作覆盖度参考，不等同于语义精确率；3 条短 evidence 是图表标题/页内提问，属规则抽取的噪声。",
    "limitations": [
        "review_items_plan2 是规则抽取的既有计划快照，不是独立重跑的新模型样本",
        "20 个核心考点覆盖用关键词判定，存在同义表达漏检或误检可能；需人工抽检复核",
        "evidence 逐字命中由抽取实现处的确定性校验保证，本质上是合规率而非泛化精度",
    ],
}
out = os.path.join(ROOT, "results", "exam_points_results.json")
json.dump({"summary": summary, "items": item_rows, "gold_points": gold_rows}, open(out, "w", encoding="utf-8"), ensure_ascii=False, indent=1)
print(json.dumps(summary, ensure_ascii=False, indent=2))
