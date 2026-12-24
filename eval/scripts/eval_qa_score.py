# -*- coding: utf-8 -*-
"""问答端到端结果评分：
- 可答题：要点覆盖率（语义等价组关键词，透明规则）、答案内联引用是否包含 gold 文件+页码；
- 资料外题：是否明确拒答（不编造）；
- 记录耗时、错误、拒答误判。
输入：dataset/qa_eval.jsonl + results/qa_eval_runs.jsonl（同一 id 取最后一条成功记录）
输出：results/qa_answer_results.json + 控制台摘要
"""
import json, os, re, statistics, sys
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DS = os.path.join(ROOT, "dataset")
RUNS = os.path.join(ROOT, "results", "qa_eval_runs.jsonl")
OUT = os.path.join(ROOT, "results", "qa_answer_results.json")

REFUSE_PATTERNS = [
    r"资料(中|里)?(也|都)?(并)?(没有|未|不包含|未包含|未涉及|没有涉及|未提到|没有提到|未提供|没有提供|未给出|没有给出|没有说明|未说明)",
    r"(没有|未|均未|均没有)(找到|命中|检索到)(相关|任何|有效)?内容?", r"无法给出", r"不能凭通用知识",
    r"无法基于(课程|资料|原文|出处)", r"超出知识截止时间", r"与课程无关", r"(资料库|资料中|课程资料).{0,12}(不包含|不涉及|没有收录|未收录)",
    r"未(提及|涉及|找到|提供|包含|出现|给出)", r"没有(提到|提及|涉及|相关|说明|包含|给出)",
    r"无法从(资料|课程|原文|给定)", r"无法回答", r"无法确定", r"找不到", r"查无", r"不在(资料|课程|本课程|给定)",
    r"超出了(资料|课程)", r"没有关于", r"未收录", r"没有收录",
]

def nospace(s): return re.sub(r"\s+", "", s or "")
def nmatch(s): return re.sub(r"[^0-9a-z\u4e00-\u9fff]+", "", (s or "").lower())

def is_refusal(ans):
    a = nospace(ans)
    return any(re.search(p, a) for p in REFUSE_PATTERNS)

def cites_gold(ans, gold_file, gold_page):
    a = nospace(ans)
    if not gold_file or gold_page is None: return False
    # 允许文件名与“第N页”之间出现 · / • / 空格 等分隔符
    pat = re.escape(nospace(gold_file)) + r"[^\n\[]{0,6}?第" + str(gold_page) + r"页"
    return re.search(pat, a) is not None

def main():
    items = {it["id"]: it for it in (json.loads(l) for l in open(os.path.join(DS, "qa_eval.jsonl"), encoding="utf-8") if l.strip())}
    runs = {}
    for l in open(RUNS, encoding="utf-8"):
        if not l.strip(): continue
        r = json.loads(l)
        # 同 id 多条：优先无错误的，其次取较晚的
        prev = runs.get(r["id"])
        if prev is None or (prev.get("error") and not r.get("error")) or (not r.get("error") and not prev.get("error")):
            runs[r["id"]] = r
    manual_path = os.path.join(ROOT, "results", "unanswerable_manual_review.json")
    manual = json.load(open(manual_path, encoding="utf-8")).get("verdicts", {}) if os.path.exists(manual_path) else {}
    rows = []
    for iid, it in items.items():
        r = runs.get(iid)
        row = {"id": iid, "split": it["split"], "question": it["question"], "run": None}
        if r is None:
            row["status"] = "missing"; rows.append(row); continue
        ans = r.get("answer", "")
        err = r.get("error")
        row.update({"status": "error" if err else "ok", "error": err, "elapsed_s": r.get("elapsed_s"),
                    "answer_len": len(ans), "citations_n": len(r.get("citations", [])),
                    "tool_calls": [x.get("name") for x in r.get("tool_calls", [])], "answer": ans})
        if it["split"] == "unanswerable":
            ref = is_refusal(ans)
            mv = manual.get(iid, {})
            row.update({"refusal_detected_auto": ref, "in_materials_refusal": mv.get("in_materials_refusal"),
                        "strict_refusal": mv.get("strict_refusal"), "manual_note": mv.get("note"),
                        "refusal_correct": bool(mv.get("in_materials_refusal")) and not err})
        else:
            ans_n = nmatch(ans)
            groups = it["keypoints"]
            matched = []
            for g in groups:
                if any(nmatch(alt) in ans_n for alt in g):
                    matched.append(g[0])
            ref = is_refusal(ans)
            gold_cite = cites_gold(ans, it["gold_file"], it["gold_page"])
            row.update({"keypoint_matched": matched, "keypoint_total": len(groups), "keypoint_coverage": round(len(matched) / len(groups), 4),
                        "all_keypoints": len(matched) == len(groups), "refusal_phrase_present": ref,
                        "refused_only": ref and not gold_cite,
                        "gold_file": it["gold_file"], "gold_page": it["gold_page"],
                        "gold_mentioned": it["gold_file"] in ans, "cites_gold": gold_cite,
                        "has_inline_citation": "[来源" in ans or "【来源" in ans})
        rows.append(row)

    ans_rows = [r for r in rows if r["split"] != "unanswerable" and r["status"] != "missing"]
    ok_ans = [r for r in ans_rows if r["status"] == "ok"]
    un_rows = [r for r in rows if r["split"] == "unanswerable" and r["status"] != "missing"]
    ok_un = [r for r in un_rows if r["status"] == "ok"]
    lat = [r["elapsed_s"] for r in rows if r.get("elapsed_s") is not None]
    summary = {
        "dataset": "qa_eval.jsonl v1",
        "n_total": len(items), "n_runs": len(runs),
        "n_answerable": len(ans_rows), "n_answerable_ok": len(ok_ans),
        "answerable_errors": sum(1 for r in ans_rows if r["status"] != "ok"),
        "n_unanswerable": len(un_rows), "n_unanswerable_ok": len(ok_un),
        "unanswerable_errors": sum(1 for r in un_rows if r["status"] != "ok"),
        "keypoint_full_match": sum(1 for r in ok_ans if r["all_keypoints"]),
        "keypoint_full_match_rate": round(sum(1 for r in ok_ans if r["all_keypoints"]) / max(len(ans_rows), 1), 4),
        "keypoint_avg_coverage": round(sum(r["keypoint_coverage"] for r in ok_ans) / max(len(ok_ans), 1), 4),
        "answer_cites_gold": sum(1 for r in ok_ans if r["cites_gold"]),
        "answer_cites_gold_rate": round(sum(1 for r in ok_ans if r["cites_gold"]) / max(len(ans_rows), 1), 4),
        "gold_mentioned": sum(1 for r in ok_ans if r["gold_mentioned"]),
        "answerable_refusal_only": sum(1 for r in ok_ans if r.get("refused_only")),
        "answerable_with_caveat_mentioning_no_extra_material": sum(1 for r in ok_ans if r.get("refusal_phrase_present")),
        "unanswerable_refusal_correct": sum(1 for r in ok_un if r["refusal_correct"]),
        "unanswerable_refusal_rate": round(sum(1 for r in ok_un if r["refusal_correct"]) / max(len(un_rows), 1), 4),
        "unanswerable_refusal_detected_auto": sum(1 for r in ok_un if r.get("refusal_detected_auto")),
        "unanswerable_strict_refusal": sum(1 for r in ok_un if r.get("strict_refusal")),
        "unanswerable_strict_refusal_rate": round(sum(1 for r in ok_un if r.get("strict_refusal")) / max(len(un_rows), 1), 4),
        "latency_s": {"mean": round(statistics.mean(lat), 2), "median": round(statistics.median(lat), 2),
                      "p95": round(sorted(lat)[max(0, int(len(lat) * 0.95) - 1)], 2), "max": round(max(lat), 2)} if lat else None,
        "note": "要点匹配为透明关键词规则，不是人工语义判分；引用命中=答案文本中出现 gold 文件名与 gold 页码；资料外题：8 道均由人工逐条复核是否明确说明资料中没有（in_materials_refusal）以及是否严格不给出通用知识答案（strict_refusal）。",
    }
    os.makedirs(os.path.dirname(OUT), exist_ok=True)
    json.dump({"summary": summary, "rows": rows}, open(OUT, "w", encoding="utf-8"), ensure_ascii=False, indent=1)
    print(json.dumps(summary, ensure_ascii=False, indent=2))
    print("\n-- answerable misses --")
    for r in rows:
        if r["split"] != "unanswerable" and r["status"] == "ok" and (not r["all_keypoints"] or not r["cites_gold"] or r["refused_only"]):
            print(r["id"], "kp:", r["keypoint_matched"], "/", r["keypoint_total"], "cites_gold:", r["cites_gold"], "refused_only:", r["refused_only"])
    print("\n-- unanswerable --")
    for r in rows:
        if r["split"] == "unanswerable":
            print(r["id"], r["status"], "auto:", r.get("refusal_detected_auto"), "in_materials:", r.get("in_materials_refusal"), "strict:", r.get("strict_refusal"), "|", (r.get("answer") or "")[:60].replace("\n", " "))

if __name__ == "__main__":
    main()
