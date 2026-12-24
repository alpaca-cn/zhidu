# -*- coding: utf-8 -*-
"""构建考点标注集（20 个章节核心考点）并把 2026-12-16 的 20 题出题抽查表转成机器可读评测集。"""
import json, os, re, sys
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
REPO = os.path.dirname(ROOT)
DS = os.path.join(ROOT, "dataset")

# ---------- 1) 考点标注集（20 个核心考点；关键词用于粗粒度覆盖判定） ----------
GOLD_POINTS = [
    ("G01", "处理机调度三层次（高级/中级/低级）", ["处理机调度的层次", "高级调度", "低级调度", "中级调度"]),
    ("G02", "作业、作业步与作业控制块 JCB", ["作业控制块", "JCB", "作业和作业步", "作业进入系统时"]),
    ("G03", "低级调度（进程调度）的主要功能", ["低级调度的主要功能"]),
    ("G04", "进程调度方式：非抢占 / 抢占", ["非抢占方式", "抢占方式", "非抢占式"]),
    ("G05", "调度算法的目标与评价指标", ["调度算法的目标", "周转时间", "调度算法的性能"]),
    ("G06", "先来先服务 FCFS", ["FCFS"]),
    ("G07", "短作业 / 短进程优先 SJF / SPF", ["短作业优先", "短进程优先", "SPF", "SJF"]),
    ("G08", "优先权调度（静态 / 动态优先权）", ["优先权优先调度算法", "静态优先权", "动态优先权"]),
    ("G09", "高响应比优先调度算法", ["高响应比"]),
    ("G10", "时间片轮转调度", ["轮转调度", "时间片"]),
    ("G11", "多级反馈队列调度", ["多级反馈队列"]),
    ("G12", "实时调度基本条件与分类", ["实时调度", "硬实时", "软实时"]),
    ("G13", "最早截止时间优先 EDF", ["最早截止时间优先", "EDF"]),
    ("G14", "最低松弛度优先 LLF", ["最低松弛度优先", "LLF"]),
    ("G15", "死锁原因与四个必要条件", ["四个必要条件", "死锁的原因", "死锁的基本方法"]),
    ("G16", "预防死锁（破坏必要条件）", ["预防死锁"]),
    ("G17", "安全状态与安全序列", ["安全状态", "安全序列", "T0时刻的安全性"]),
    ("G18", "银行家算法数据结构", ["银行家算法", "Allocation", "Available", "Need"]),
    ("G19", "安全性算法", ["安全性算法"]),
    ("G20", "死锁检测 / 资源分配图化简", ["死锁的检测", "资源分配图", "化简"]),
]
with open(os.path.join(DS, "exam_points_eval.jsonl"), "w", encoding="utf-8") as f:
    for pid, name, kws in GOLD_POINTS:
        f.write(json.dumps({"id": pid, "name": name, "match_keywords": kws,
                            "corpus": "第3章 处理机调度与死锁.pptx", "label_type": "粗粒度关键词覆盖（人工抽检核对）"},
                           ensure_ascii=False) + "\n")
print("exam_points_eval.jsonl:", len(GOLD_POINTS))

# ---------- 2) 出题质量 20 题（来自 12-16 人工核对表 + 报告最终判定） ----------
src = os.path.join(REPO, "docs", "internal", "创作日志", "出题抽查表.md")
lines = [l.rstrip("\n") for l in open(src, encoding="utf-8")]
rows = []
for l in lines:
    if not l.startswith("|"):
        continue
    cells = [c.strip() for c in l.strip("|").split("|")]
    if len(cells) >= 11 and cells[0].isdigit():
        idx = int(cells[0])
        rows.append({
            "id": f"Q{idx:02d}", "number": idx, "point": cells[1], "stem": cells[2],
            "options": {"A": cells[3], "B": cells[4], "C": cells[5], "D": cells[6]},
            "reference_answer": cells[7], "explanation": cells[8], "source_text": cells[9],
            # 报告 12-16-出题质量抽查报告.md「三、逐题判定（最终版）」20 题全部为 ✅；
            # 原 audit_result.json 未入库，这里按报告最终判定回填 machine-readable label。
            "human_verdict": "correct", "source_mismatch": False,
        })
assert len(rows) == 20, len(rows)
meta = {"dataset": "quiz_quality_eval v1（20 题）", "origin": "真实课件《储能技术》节选（9 块）",
        "generator": "Qwen3.8-flash；2026-12-16 人工逐题对照原文核对（江正雨）",
        "label_source": "docs/internal/创作日志/12-16-出题质量抽查报告.md 第三节逐题判定（20/20 ✅）",
        "note": "原抽取脚本与标签文件 audit_result.json 未入库（.gitignore）；本文件由入库的核对表 + 报告最终判定重建。"}
with open(os.path.join(DS, "quiz_quality_eval.jsonl"), "w", encoding="utf-8") as f:
    f.write(json.dumps({"_meta": meta}, ensure_ascii=False) + "\n")
    for r in rows:
        f.write(json.dumps(r, ensure_ascii=False) + "\n")
print("quiz_quality_eval.jsonl:", len(rows))
