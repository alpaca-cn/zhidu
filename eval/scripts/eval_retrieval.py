# -*- coding: utf-8 -*-
"""检索评测：对 qa_eval.jsonl 的每道题调用线上同款混合检索接口，计算 Recall@k / MRR。

接口：GET /internal/v1/courses/{courseId}/materials?q=...&limit=6&userId=2
（内网接口与 Python Agent 的 course_material 工具调用的是同一个实现）

用法（在本地通过 SSH 隧道访问 Java 内网端口）：
  ZHIDU_INTERNAL_TOKEN=... python eval/scripts/eval_retrieval.py \
      --base-url http://127.0.0.1:18081 --out eval/results/retrieval_results.json
"""
import argparse, json, os, sys, time, urllib.parse, urllib.request

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DATASET = os.path.join(ROOT, "dataset", "qa_eval.jsonl")

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--base-url", default=os.environ.get("ZHIDU_INTERNAL_BASE", "http://127.0.0.1:18081"))
    ap.add_argument("--token", default=os.environ.get("ZHIDU_INTERNAL_TOKEN", ""))
    ap.add_argument("--user-id", type=int, default=2, help="student01，不是资料 owner，避免 owner 可见规则影响口径")
    ap.add_argument("--limit", type=int, default=6)
    ap.add_argument("--dataset", default=DATASET)
    ap.add_argument("--out", default=os.path.join(ROOT, "results", "retrieval_results.json"))
    args = ap.parse_args()
    items = [json.loads(l) for l in open(args.dataset, encoding="utf-8") if l.strip()]
    rows = []
    for it in items:
        q = it["question"]
        url = (f"{args.base_url.rstrip('/')}/internal/v1/courses/{it['course_id']}/materials?"
               + urllib.parse.urlencode({"q": q, "limit": args.limit, "userId": args.user_id}))
        req = urllib.request.Request(url, headers={"X-Internal-Token": args.token})
        last = None
        for attempt in range(3):
            try:
                t0 = time.time()
                with urllib.request.urlopen(req, timeout=60) as r:
                    data = json.loads(r.read().decode("utf-8"))
                elapsed = round(time.time() - t0, 3)
                break
            except Exception as e:
                last = e; time.sleep(2)
        else:
            raise RuntimeError(f"{it['id']} retrieval failed: {last}")
        if data.get("code") != "OK":
            raise RuntimeError(f"{it['id']} API error: {data}")
        cits = data["data"].get("citations", [])
        gold_file, gold_page = it.get("gold_file"), it.get("gold_page")
        rank = None
        rank_file = None
        for i, c in enumerate(cits, 1):
            if rank_file is None and c.get("title") == gold_file:
                rank_file = i
            if gold_file and c.get("title") == gold_file and c.get("page") == gold_page:
                if rank is None:
                    rank = i
        row = {"id": it["id"], "split": it["split"], "course_id": it["course_id"], "question": q,
               "gold_file": gold_file, "gold_page": gold_page, "rank": rank, "rank_file_only": rank_file,
               "elapsed_s": elapsed, "degraded": data["data"].get("degraded"),
               "top": [{"rank": i, "title": c.get("title"), "page": c.get("page"), "score": c.get("score"),
                        "chunkId": c.get("chunkId")} for i, c in enumerate(cits, 1)]}
        rows.append(row)
        print(f"{it['id']:>3} rank={rank} file_rank={rank_file} n={len(cits)} | {q[:40]}", flush=True)

    ans = [r for r in rows if r["split"] != "unanswerable"]
    def recall(k, key="rank"):
        return sum(1 for r in ans if r[key] is not None and r[key] <= k)
    def mrr(key="rank"):
        return sum((1.0 / r[key]) for r in ans if r[key] is not None) / max(len(ans), 1)
    summary = {
        "dataset": "qa_eval.jsonl v1", "retrieval_limit": args.limit, "user_id": args.user_id,
        "n_answerable": len(ans), "n_unanswerable": sum(1 for r in rows if r["split"] == "unanswerable"),
        "recall@1": recall(1), "recall@3": recall(3), "recall@6": recall(6),
        "recall@1_rate": round(recall(1) / len(ans), 4),
        "recall@3_rate": round(recall(3) / len(ans), 4),
        "recall@6_rate": round(recall(6) / len(ans), 4),
        "mrr": round(mrr(), 4),
        "file_recall@1": recall(1, "rank_file_only"), "file_recall@3": recall(3, "rank_file_only"),
        "file_recall@6": recall(6, "rank_file_only"),
        "file_mrr": round(mrr("rank_file_only"), 4),
        "by_split": {},
        "mean_retrieval_elapsed_s": round(sum(r["elapsed_s"] for r in rows) / len(rows), 3),
        "degraded_queries": sum(1 for r in rows if r.get("degraded")),
    }
    for sp in ("public", "courseware"):
        sub = [r for r in ans if r["split"] == sp]
        summary["by_split"][sp] = {
            "n": len(sub),
            "recall@1": sum(1 for r in sub if r["rank"] is not None and r["rank"] <= 1),
            "recall@3": sum(1 for r in sub if r["rank"] is not None and r["rank"] <= 3),
            "recall@6": sum(1 for r in sub if r["rank"] is not None and r["rank"] <= 6),
            "mrr": round(sum((1.0 / r["rank"]) for r in sub if r["rank"]) / max(len(sub), 1), 4),
        }
    os.makedirs(os.path.dirname(args.out), exist_ok=True)
    json.dump({"summary": summary, "rows": rows}, open(args.out, "w", encoding="utf-8"), ensure_ascii=False, indent=1)
    print(json.dumps(summary, ensure_ascii=False, indent=2))

if __name__ == "__main__":
    main()
