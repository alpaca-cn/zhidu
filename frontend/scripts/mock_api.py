"""本地演示用 mock API（M3 页面预览 + Agent 真模型联调专用）。

为什么需要它
============

M3 的页面和 Agent 都要调 Java 的 `/internal/v1/*` 与 `/api/v1/*`。
真实实现要等 M1/M2，而本机 Docker / Maven 都不可用，Java 起不来。

为了让「页面能打开」和「Agent 能用真模型跑通完整工具循环」两件事都能
在本地验证，这里起一个最小 mock，挂在 8081（正好是 vite 代理目标、
也是 `JAVA_BASE_URL` 默认值）。

**它只服务于本地演示与联调**。Java 真实接口就位后直接删掉这个脚本，
前端和 Agent 一行都不用改——路径、响应信封、字段名全部按 `docs/08` 来。

覆盖的接口
==========

对外（浏览器）：
    GET    /api/v1/mistakes?courseId=        错题本
    PATCH  /api/v1/review-items/{id}         改掌握度

内网（Agent 工具调用）：
    GET    /internal/v1/courses/{id}/materials   检索
    GET    /internal/v1/courses/{id}/outline     大纲
    GET    /internal/v1/courses/{id}/assignments 作业
    GET    /internal/v1/courses/{id}/stats       学情
    GET    /internal/v1/courses/{id}/chunks      批量原文  ← 考点抽取用
    POST   /internal/v1/review-plans             建计划
    POST   /internal/v1/quiz-questions           落库题目
    POST   /internal/v1/mastery                  写掌握度
    POST   /internal/v1/mistakes                 写错题

用法：
    python scripts/mock_api.py                 # :8081
    python scripts/mock_api.py --empty         # 错题本空数据（演示空状态）
"""

from __future__ import annotations

import argparse
import json
import sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

# Windows 控制台默认是 GBK，打印中文/符号会抛 UnicodeEncodeError 直接崩掉。
# 起服务这种"看起来不可能失败"的地方反而最容易栽在这上面。
try:
    sys.stdout.reconfigure(encoding="utf-8")
    sys.stderr.reconfigure(encoding="utf-8")
except (AttributeError, ValueError):
    pass

EMPTY_MODE = False

# ---- 与前端 api.ts 的 Mistake 接口对齐（docs/08 §3.6）----
MISTAKES = [
    {
        "knowledgePoint": "死锁的四个必要条件",
        "wrongCount": 3,
        "lastWrongAt": "2026-12-14T21:10:00",
        "mastery": 0,
        "reviewItemId": "ri_1",
        "courseId": "1",
    },
    {
        "knowledgePoint": "银行家算法的安全性检查",
        "wrongCount": 2,
        "lastWrongAt": "2026-12-14T20:02:00",
        "mastery": 1,
        "reviewItemId": "ri_2",
        "courseId": "1",
    },
    {
        "knowledgePoint": "页面置换算法（LRU 与 OPT）",
        "wrongCount": 2,
        "lastWrongAt": "2026-12-13T19:40:00",
        "mastery": 1,
        "reviewItemId": "ri_3",
        "courseId": "1",
    },
    {
        "knowledgePoint": "时间片轮转的调度开销",
        "wrongCount": 1,
        "lastWrongAt": "2026-12-13T18:15:00",
        "mastery": 2,
        "reviewItemId": "ri_4",
        "courseId": "1",
    },
    {
        "knowledgePoint": "进程状态转换",
        "wrongCount": 1,
        "lastWrongAt": "2026-12-12T22:00:00",
        "mastery": 3,
        "reviewItemId": "ri_5",
        "courseId": "1",
    },
]

# ---- 检索用的真实课件片段（内容与页码来自《操作系统》第 3 章）----
CITATIONS = [
    {
        "id": "1",
        "title": "第3章 处理机调度与死锁.pptx",
        "page": 93,
        "score": 0.881,
        "snippet": (
            "产生死锁的四个必要条件：1、互斥条件（只能一人使用）——进程对所分配到的资源"
            "进行排它性使用；2、请求和保持条件（兜里攒着一个，又要求另一个）——进程已经保持"
            "了至少一个资源，但又提出了新的资源请求；3、不剥夺条件（占着，不给）——进程已获得"
            "的资源在未使用完之前不能被剥夺；4、环路等待条件（自己不释放，抢对方的）——"
            "发生死锁时必然存在一个进程-资源的环形链。"
        ),
        "chunkId": "c_001",
        "documentId": "d_001",
    },
    {
        "id": "2",
        "title": "第3章 处理机调度与死锁.pptx",
        "page": 118,
        "score": 0.854,
        "snippet": (
            "银行家算法是一种避免死锁的算法。在资源分配前，先判断系统是否处于安全状态："
            "若存在一个安全序列使所有进程都能顺利完成，则分配是安全的；否则暂不分配，"
            "让请求进程等待。"
        ),
        "chunkId": "c_002",
        "documentId": "d_001",
    },
    {
        "id": "3",
        "title": "第3章 处理机调度与死锁.pptx",
        "page": 150,
        "score": 0.734,
        "snippet": (
            "死锁的检测与解除：通过资源分配图化简判断是否存在环路。"
            "解除死锁的方法包括资源剥夺法、撤销进程法和进程回退法。"
        ),
        "chunkId": "c_003",
        "documentId": "d_001",
    },
    {
        "id": "4",
        "title": "第3章 处理机调度与死锁.pptx",
        "page": 45,
        "score": 0.576,
        "snippet": (
            "进程调度的基本方式包括：先来先服务（FCFS）、短作业优先（SJF）、"
            "时间片轮转（RR）、优先级调度和多级反馈队列。"
        ),
        "chunkId": "c_004",
        "documentId": "d_001",
    },
]

OUTLINE = {
    "courseId": "1",
    "courseName": "操作系统",
    "chapters": [
        {"no": 1, "title": "操作系统引论", "knowledgePoints": ["OS 定义与功能", "并发与共享"]},
        {"no": 2, "title": "进程的描述与控制",
         "knowledgePoints": ["PCB", "进程状态转换", "进程同步", "PV 操作"]},
        {"no": 3, "title": "处理机调度与死锁",
         "knowledgePoints": ["调度算法", "死锁的四个必要条件", "预防死锁",
                             "银行家算法", "死锁的检测与解除"]},
        {"no": 4, "title": "存储器管理", "knowledgePoints": ["连续分配", "分页", "分段", "页表"]},
        {"no": 5, "title": "虚拟存储器",
         "knowledgePoints": ["请求分页", "页面置换算法", "抖动"]},
        {"no": 6, "title": "输入输出系统",
         "knowledgePoints": ["I/O 控制方式", "缓冲", "磁盘调度"]},
        {"no": 7, "title": "文件管理", "knowledgePoints": ["文件结构", "目录", "共享与保护"]},
        {"no": 8, "title": "磁盘存储器管理", "knowledgePoints": ["磁盘结构", "RAID"]},
    ],
}

ASSIGNMENTS = [
    {"id": "a1", "title": "实验一：进程调度算法实现",
     "dueAt": "2026-12-18T23:59:00", "type": "LAB"},
    {"id": "a2", "title": "作业二：银行家算法计算题",
     "dueAt": "2026-12-22T23:59:00", "type": "HOMEWORK"},
]

STATS = {
    "courseId": "1",
    "scope": "self",
    "avg": 76.5,
    "weakPoints": [
        {"knowledgePoint": "死锁的四个必要条件", "masteryScore": 0.42},
        {"knowledgePoint": "银行家算法的安全性检查", "masteryScore": 0.38},
        {"knowledgePoint": "页面置换算法", "masteryScore": 0.61},
    ],
    "trend": [
        {"week": "2026-W48", "score": 71.0},
        {"week": "2026-W49", "score": 74.5},
        {"week": "2026-W50", "score": 76.5},
    ],
    "note": "个人学情数据",
}

# ---- 批量原文（考点抽取数据源）：按页拆，带文件名与页码 ----
CHUNKS = [
    {"id": f"ck_{i:03d}", "text": c["snippet"], "fileName": c["title"], "page": c["page"]}
    for i, c in enumerate(CITATIONS, start=1)
]


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):  # noqa: A003
        # 只打印非探测请求，避免刷屏；报错行仍然要打
        if "GET /api/v1/ping" in str(args):
            return
        print(f"  [mock] {args[0] if args else ''}")

    def _send(self, code: int, payload: dict) -> None:
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Access-Control-Allow-Origin", "*")
        self.end_headers()
        self.wfile.write(body)

    def _ok(self, data: dict) -> None:
        self._send(200, {"code": "OK", "data": data})

    def do_OPTIONS(self):  # noqa: N802
        self.send_response(204)
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Access-Control-Allow-Methods", "GET,PATCH,POST,OPTIONS")
        self.send_header("Access-Control-Allow-Headers", "Content-Type,Authorization,X-Internal-Token")
        self.end_headers()

    # ---------------- GET ----------------

    def do_GET(self):  # noqa: N802
        parsed = urlparse(self.path)
        path = parsed.path
        qs = parse_qs(parsed.query)

        # --- 对外：错题本 ---
        if path == "/api/v1/mistakes":
            self._ok({"items": [] if EMPTY_MODE else MISTAKES})
            return
        if path == "/api/v1/ping":
            self._send(200, {"ok": True, "service": "mock-api", "empty": EMPTY_MODE})
            return

        # --- 内网：课程资料检索 ---
        if path.endswith("/materials"):
            q = (qs.get("q") or [""])[0]
            limit = int((qs.get("limit") or ["6"])[0])
            pool = CITATIONS
            if q:
                hit = [c for c in pool if any(
                    tok in c["snippet"] for tok in _keywords(q))]
                # 未命中就返回空，**不能**回退成"全部内容"。
                #
                # 早期这里写的是 `pool = hit or pool`，结果「资料里有没有 RAID」
                # 这类问题永远"命中" 16 条与 RAID 毫无关系的片段，
                # 模型于是拿着死锁的内容去回答 RAID。
                # 真实实现（ToolMockController）在 hits 为空时返回空列表，
                # 桩必须一致——否则桩会把真问题掩盖掉。
                pool = hit
            self._ok({"citations": pool[:limit], "total": len(pool[:limit]), "degraded": None})
            return

        if path.endswith("/outline"):
            self._ok(OUTLINE)
            return

        if path.endswith("/assignments"):
            self._ok({"courseId": "1", "items": ASSIGNMENTS})
            return

        if path.endswith("/stats"):
            scope = (qs.get("scope") or ["self"])[0]
            data = dict(STATS, scope=scope)
            if scope == "class":
                data["note"] = "班级维度数据已脱敏，仅返回聚合值与伪名"
            self._ok(data)
            return

        if path.endswith("/chunks"):
            limit = int((qs.get("limit") or ["300"])[0])
            self._ok({"chunks": CHUNKS[:limit], "total": len(CHUNKS),
                      "truncated": len(CHUNKS) > limit, "degraded": None})
            return

        # 真实掌握度（InternalLearningController 的对应实现）。
        # M3 的 get_learning_stats 现在优先打这条，拿 review_items 的掌握度；
        # 不打它就测不到"薄弱点来自真实数据"这条路径。
        if path.endswith("/mastery"):
            weak_only = (qs.get("weakOnly") or ["false"])[0].lower() == "true"
            items = []
            for m in MISTAKES:
                mst = m.get("mastery")
                mst = 0 if mst is None else int(mst)
                if weak_only and mst >= 2:
                    continue
                items.append({
                    "itemId": m.get("reviewItemId"),
                    "knowledgePoint": m["knowledgePoint"],
                    "summary": None,
                    "mastery": mst,
                    "status": "TODO",
                    "estMinutes": 8,
                })
            avg = round(sum(i["mastery"] for i in items) / len(items), 2) if items else 0.0
            self._ok({"courseId": "1", "items": items, "avgMastery": avg})
            return

        self._send(404, {"code": "NOT_FOUND", "message": f"mock 未实现: {path}"})

    # ---------------- POST ----------------

    def do_POST(self):  # noqa: N802
        path = urlparse(self.path).path
        body = self._read_json()

        if path == "/internal/v1/review-plans":
            items = body.get("items") or []
            self._ok({"planId": f"plan_mock_{len(items)}_{abs(hash(json.dumps(body, sort_keys=True))) % 99999}",
                      "dayCount": len(items)})
            return

        if path == "/internal/v1/quiz-questions":
            qs_ = body.get("questions") or []
            self._ok({"inserted": len(qs_),
                      "questionIds": [f"q_{i}" for i in range(1, len(qs_) + 1)]})
            return

        if path == "/internal/v1/mastery":
            kp = body.get("knowledgePoint", "")
            m = body.get("mastery")
            for x in MISTAKES:
                if x["knowledgePoint"] == kp:
                    if isinstance(m, int):
                        x["mastery"] = m
                    self._ok({"ok": True, "wrongCount": x["wrongCount"]})
                    return
            self._ok({"ok": True, "wrongCount": 1})
            return

        if path == "/internal/v1/mistakes":
            kp = body.get("knowledgePoint", "")
            for x in MISTAKES:
                if x["knowledgePoint"] == kp:
                    x["wrongCount"] += 1
                    self._ok({"wrongCount": x["wrongCount"]})
                    return
            MISTAKES.append({"knowledgePoint": kp, "wrongCount": 1,
                             "lastWrongAt": "2026-12-16T12:00:00", "mastery": 0,
                             "reviewItemId": f"ri_{len(MISTAKES)+1}", "courseId": "1"})
            self._ok({"wrongCount": 1})
            return

        self._send(404, {"code": "NOT_FOUND", "message": f"mock 未实现: {path}"})

    # ---------------- PATCH ----------------

    def do_PATCH(self):  # noqa: N802
        path = urlparse(self.path).path
        body = self._read_json()

        if path.startswith("/api/v1/review-items/"):
            item_id = path.rsplit("/", 1)[-1]
            mastery = body.get("mastery")
            for m in MISTAKES:
                if m["reviewItemId"] == item_id:
                    if isinstance(mastery, int) and 0 <= mastery <= 3:
                        m["mastery"] = mastery
                        self._ok({"ok": True, **m})
                        return
            self._send(404, {"code": "NOT_FOUND", "message": f"无此复习条目: {item_id}"})
            return
        self._send(404, {"code": "NOT_FOUND", "message": f"mock 未实现: {path}"})

    # ---------------- 辅助 ----------------

    def _read_json(self) -> dict:
        length = int(self.headers.get("Content-Length") or 0)
        if not length:
            return {}
        raw = self.rfile.read(length)
        try:
            return json.loads(raw or b"{}")
        except json.JSONDecodeError:
            return {}


def _keywords(q: str) -> list[str]:
    """从查询里挑几个关键词做朴素匹配（mock 用，不用分词）。"""
    seps = ["的", "是什么", "什么", "怎么", "如何", "？", "?", " ", "，", ","]
    for s in seps:
        q = q.replace(s, " ")
    return [t for t in q.split() if len(t) >= 2] or [q]


def main() -> int:
    global EMPTY_MODE
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", type=int, default=8081)
    ap.add_argument("--empty", action="store_true", help="错题本返回空列表")
    args = ap.parse_args()
    EMPTY_MODE = args.empty

    server = ThreadingHTTPServer(("127.0.0.1", args.port), Handler)
    print("=" * 60)
    print(f"知渡 mock API 已启动：http://127.0.0.1:{args.port}"
          + ("  [空数据模式]" if EMPTY_MODE else ""))
    print("  对外   GET   /api/v1/mistakes?courseId=")
    print("         PATCH /api/v1/review-items/{id}")
    print("  内网   GET   /internal/v1/courses/{id}/{materials,outline,assignments,stats,chunks}")
    print("         POST  /internal/v1/{review-plans,quiz-questions,mastery,mistakes}")
    print("  [注意] 这是演示桩，Java 真实接口就位后删掉本脚本即可")
    print("=" * 60)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\n已停止")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
