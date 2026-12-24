# -*- coding: utf-8 -*-
"""端到端问答评测：对 qa_eval.jsonl 的每道题走线上真实链路（Java /api/v1/qa-runs → WebSocket 帧 → Python Agent → LLM），
收集最终答案、引用、耗时与错误，写入 results/qa_eval_runs.jsonl。

用法：
  ZHIDU_API_TOKEN=<student01 JWT> python eval/scripts/eval_qa.py \
      --http-base http://127.0.0.1:9527 --ws-base ws://127.0.0.1:9527 \
      --out eval/results/qa_eval_runs.jsonl --workers 3
  # 只跑指定题： --ids P01,U01
"""
import argparse, json, os, sys, threading, time, urllib.request, urllib.error
import websocket

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DATASET = os.path.join(ROOT, "dataset", "qa_eval.jsonl")

def run_one(it, args):
    q = it["question"]; t0 = time.time()
    rec = {"id": it["id"], "split": it["split"], "course_id": it["course_id"], "question": q,
           "answer": "", "citations": [], "tool_calls": [], "finish_reason": None,
           "error": None, "elapsed_s": None}
    body = json.dumps({"courseId": it["course_id"], "question": q}).encode("utf-8")
    req = urllib.request.Request(args.http_base.rstrip("/") + "/api/v1/qa-runs", data=body, method="POST",
                                 headers={"Content-Type": "application/json", "Authorization": "Bearer " + args.token})
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            data = json.loads(r.read().decode("utf-8"))
        if data.get("code") != "OK":
            rec["error"] = f"create failed: {data}"; return rec
        run_id = data["data"]["runId"]
    except Exception as e:
        rec["error"] = f"create exception: {e}"; return rec
    url = f"{args.ws_base.rstrip('/')}/ws?token={args.token}&runId={run_id}"
    last_seq = 0
    try:
        ws = websocket.create_connection(url, timeout=20, suppress_origin=True)
        ws.settimeout(30)
        deadline = time.time() + args.timeout
        while time.time() < deadline:
            try:
                raw = ws.recv()
            except websocket.WebSocketTimeoutException:
                continue
            if not raw: continue
            try: f = json.loads(raw)
            except Exception: continue
            typ = f.get("type"); d = f.get("data") or {}
            seq = f.get("seq")
            if isinstance(seq, int) and seq > 0:
                if seq <= last_seq: continue
                last_seq = seq
            if typ == "token":
                rec["answer"] += str(d.get("t") or "")
            elif typ == "citation":
                lst = d.get("citations")
                if isinstance(lst, list): rec["citations"] = lst
            elif typ == "tool.call":
                rec["tool_calls"].append({"name": d.get("name"), "display": d.get("display")})
            elif typ == "error":
                rec["error"] = str(d.get("message") or d.get("code") or "unknown")
            elif typ == "run.end":
                rec["finish_reason"] = str(d.get("finishReason") or "stop")
                break
        ws.close()
    except Exception as e:
        rec["error"] = (rec["error"] + " | " if rec["error"] else "") + f"ws exception: {e}"
    rec["elapsed_s"] = round(time.time() - t0, 2)
    rec["_runId"] = run_id
    return rec

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--http-base", default="http://127.0.0.1:9527")
    ap.add_argument("--ws-base", default="ws://127.0.0.1:9527")
    ap.add_argument("--token", default=os.environ.get("ZHIDU_API_TOKEN", ""))
    ap.add_argument("--dataset", default=DATASET)
    ap.add_argument("--out", default=os.path.join(ROOT, "results", "qa_eval_runs.jsonl"))
    ap.add_argument("--ids", default="")
    ap.add_argument("--workers", type=int, default=1)
    ap.add_argument("--timeout", type=int, default=180)
    args = ap.parse_args()
    if not args.token:
        sys.exit("ZHIDU_API_TOKEN is required")
    items = [json.loads(l) for l in open(args.dataset, encoding="utf-8") if l.strip()]
    ids = set(x.strip() for x in args.ids.split(",") if x.strip())
    if ids: items = [x for x in items if x["id"] in ids]
    os.makedirs(os.path.dirname(args.out), exist_ok=True)
    # resume: keep already completed records
    done = {}
    if os.path.exists(args.out):
        for l in open(args.out, encoding="utf-8"):
            if l.strip():
                try:
                    r = json.loads(l)
                    if not r.get("error") and r.get("answer"): done[r["id"]] = r
                except Exception: pass
    todo = [x for x in items if x["id"] not in done]
    print(f"items={len(items)} already_done={len(done)} todo={len(todo)} workers={args.workers}", flush=True)
    lock = threading.Lock()
    def work(it):
        r = run_one(it, args)
        with lock:
            with open(args.out, "a", encoding="utf-8") as f:
                f.write(json.dumps(r, ensure_ascii=False) + "\n")
            print(f"{r['id']:>3} finish={r['finish_reason']} err={r['error']} len={len(r['answer'])} cites={len(r['citations'])} {r['elapsed_s']}s", flush=True)
        return r
    if args.workers <= 1:
        for it in todo: work(it)
    else:
        from concurrent.futures import ThreadPoolExecutor
        with ThreadPoolExecutor(max_workers=args.workers) as ex:
            list(ex.map(work, todo))
    print("DONE")

if __name__ == "__main__":
    main()
