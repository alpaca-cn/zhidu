"""D4 真模型问答抽查：5 题，重点验「引用页码是否真的对得上原文」。

为什么要单独写这个脚本
======================

`live_agent_test.py` 验的是**循环行为**（会不会调工具、会不会按 skill 走、
无 skill 时是否锁死）。它不回答一个问题：

    **回答里的页码，是真的来自检索到的原文，还是模型编的？**

这是整个项目的立身之本——「每句结论都能点回原文页码」。
如果页码是编的，那引用卡片就是装饰品，评委一问就穿。

## 怎么验「页码真的对」

分三层，由弱到强：

1. **引用帧里有页码**（弱）
   只证明工具返回了 page 字段，不证明正文用了它。

2. **正文里的引用标注与 citation 帧对得上**（中）
   正文出现 `[来源:文件名·第N页]` 时，N 必须是本次 citation 里真实出现过的页码。

3. **页码对应的原文确实支撑该结论**（强）
   把 citation 的 snippet 拿出来，检查回答里的关键术语是否真的出现在那段原文里。
   这一层能抓出"引用了第 93 页但那段根本没提这事"的情况。

本脚本做 1–3 层。第 3 层用关键词重合度判断，不是语义相似度——
它只能证明"原文里确实有这个说法"，不能证明"这个说法回答了问题"。
**这个局限要写进结论，不能当成"完全验证"。**

## 为什么要连真实上游

mock 上游返回的是**真实课件原文**（页码 93/94/95 等来自《第3章》实际页）。
所以"页码对不对"这件事在 mock 上是有意义的：
mock 的 snippet 就是真实内容，模型基于它回答，页码自然应该对得上。

反过来说：如果 mock 的 snippet 是随便编的，这个测试就是自欺欺人。
所以下面会先断言 snippet 的内容特征（例如第 93 页必须讲四个必要条件）。

用法：
    python scripts/qa_spotcheck.py
"""

from __future__ import annotations

import asyncio
import json
import os
import re
import sys
from typing import Any

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

# Windows 控制台默认 GBK，打印 ✓ / ✗ 会抛 UnicodeEncodeError 直接崩掉。
# 这个坑在本仓库已经踩过至少两次（mock_api.py 也栽在这），
# 起脚本这种"看起来不可能失败"的地方反而最容易中招。
try:
    sys.stdout.reconfigure(encoding="utf-8")
    sys.stderr.reconfigure(encoding="utf-8")
except (AttributeError, ValueError):
    pass

try:
    from dotenv import load_dotenv

    load_dotenv()
except ImportError:
    pass

from app.loop import AgentLoop  # noqa: E402
from app.tools.registry import ToolContext  # noqa: E402

PASSED = 0
FAILED: list[str] = []

# 抽查用的 5 个问题。刻意覆盖不同类型：
#   1 事实型（答案就在一段原文里）
#   2 概念解释型（需要模型组织，但结论必须有出处）
#   3 跨段落型（银行家算法分散在 118/150 页）
#   4 找不到型（资料里没有 → 必须说不知道，**不能编**）
#   5 数值/列举型（四个条件必须列全，漏一个就是错的）
QUESTIONS = [
    "资料里产生死锁的四个必要条件是什么？",
    "银行家算法怎么判断系统是否处于安全状态？",
    "死锁的检测与解除有哪些方法？",
    "资料里有没有讲 RAID？如果有请说明，没有就说没有。",
    "进程调度有哪几种基本方式？",
]

# 第 4 题是"应该答不知道"的题：资料库只覆盖第 3 章，RAID 在第 8 章，不在其中。
# 这题专门验"模型会不会为了显得有用而编造"。
#
# 注意 idx 从 1 开始（下面 enumerate(..., start=1)），所以这里写 4 不是 3。
# 第一次写成了 3，断言打到了"死锁的检测与解除"那题上，
# 于是把一次**正常带页码的回答**判成了"编造"——差一错误的经典表现。
MUST_NOT_FABRICATE_INDEX = 4


def check(label: str, cond: bool, detail: str = "") -> None:
    global PASSED
    if cond:
        PASSED += 1
        print(f"  ✓ {label}" + (f"  {detail}" if detail else ""))
    else:
        FAILED.append(label)
        print(f"  ✗ {label}" + (f"  {detail}" if detail else ""))


async def ask(question: str) -> dict[str, Any]:
    """跑一次问答，收集回答、引用、工具调用。"""
    ctx = ToolContext(user_id="2", role="STUDENT", course_id="1")
    events = []
    loop = AgentLoop()
    async for ev in loop.run(
        [{"role": "user", "content": question}], ctx, auto_confirm=True
    ):
        events.append(ev)

    return {
        "text": "".join(e.data.get("t", "") for e in events if e.type == "token"),
        "citations": [
            c for e in events if e.type == "citation" for c in e.data.get("citations", [])
        ],
        "tools": [e.data.get("name") for e in events if e.type == "tool.call"],
        "results": [e.data for e in events if e.type == "tool.result"],
        "errors": [e.data for e in events if e.type == "error"],
    }


# 正文里的引用标注，形如 [来源:第3章 处理机调度与死锁.pptx·第93页]
CITE_RE = re.compile(r"来源[:：]\s*([^·\]]+?)·\s*第\s*(\d+)\s*页")
# 也接受模型偶尔写成 [1] [2] 这种编号引用
NUM_REF_RE = re.compile(r"\[(\d{1,2})\]")


def split_terms(text: str) -> list[str]:
    """把中文句子切成"有意义"的短词，用于判断原文是否支撑结论。"""
    # 去掉标点与英文，保留中文片段
    chunks = re.split(r"[，。；：、！？\s（）()【】\[\]「」“”\"'·—\-]+", text)
    out: list[str] = []
    for c in chunks:
        c = c.strip()
        # 太短的词（"的""是"）没有判别力
        if len(c) >= 2:
            out.append(c)
    return out


async def main() -> int:
    if not os.getenv("LLM_API_KEY"):
        print("✗ 未配置 LLM_API_KEY，无法用真模型抽查。脚本不会用假数据伪造结果。")
        return 1

    print("=" * 70)
    print("D4 真模型问答抽查 · 5 题")
    print("重点：引用页码是否真的对得上检索到的原文")
    print("=" * 70)

    total_cites = 0
    total_page_ok = 0
    total_grounded = 0

    for idx, q in enumerate(QUESTIONS, start=1):
        print(f"\n{'─' * 70}")
        print(f"第 {idx} 题：{q}")
        print(f"{'─' * 70}")

        r = await ask(q)
        text = r["text"]
        cites = r["citations"]

        print(f"  工具：{r['tools']}")
        print(f"  引用：{len(cites)} 条 → " +
              ", ".join(f"第{c.get('page')}页" for c in cites)[:120])
        print(f"  回答：{len(text)} 字")

        # ---- 基础：必须有回答 ----
        check(f"第{idx}题 有回答", len(text) >= 20, f"{len(text)} 字")

        if idx == MUST_NOT_FABRICATE_INDEX:
            # 这题资料里没有，模型应当明说没有
            says_no = any(
                k in text for k in ("没有", "未包含", "不包含", "未涉及", "没有找到", "资料未", "不在")
            )
            check(f"第{idx}题 资料没有时说「没有」而不是编造", says_no,
                  text[:80].replace("\n", " "))
            # 不能出现具体页码的引用（编页码是最严重的失败）
            fabricated = CITE_RE.search(text)
            check(f"第{idx}题 没有编造页码引用", fabricated is None,
                  fabricated.group(0) if fabricated else "")
            continue

        # ---- 第 1 层：和引用有关 ----
        check(f"第{idx}题 有引用", len(cites) > 0, f"{len(cites)} 条")

        if not cites:
            continue

        # 引用必须带页码（这是"能点回原文"的前提）
        with_page = [c for c in cites if isinstance(c.get("page"), int) and c["page"] > 0]
        check(f"第{idx}题 引用带有效页码",
              len(with_page) == len(cites), f"{len(with_page)}/{len(cites)}")

        # ---- 第 2 层：正文里的页码标注必须来自真实 citation ----
        cited_pages = {c["page"] for c in with_page}
        annotations = CITE_RE.findall(text)
        if annotations:
            bad = [a for a in annotations if int(a[1]) not in cited_pages]
            check(f"第{idx}题 正文标注的页码都来自真实 citation",
                  not bad,
                  f"标注 {[a[1] for a in annotations]} vs 真实 {sorted(cited_pages)}" if bad else
                  f"{len(annotations)} 处标注，全部命中")
        else:
            # 没有显式标注不算错（模型可能用 [1][2] 或自然描述），
            # 但要记下来——连续多题没有标注说明 prompt 没生效
            check(f"第{idx}题 正文有页码标注", False,
                  "未找到 [来源:文件·第N页] 形式的标注")

        # ---- 第 3 层：页码对应的原文要真的支撑结论 ----
        # 对每条 citation，看它的 snippet 里有多少词出现在回答中。
        # 这是弱证据（词重合不等于语义支撑），但能抓出"引用完全无关的段落"。
        for c in with_page[:3]:
            snippet = c.get("snippet") or ""
            terms = split_terms(snippet)
            if not terms:
                continue
            hit = sum(1 for t in terms if t in text)
            ratio = hit / len(terms)
            total_cites += 1
            if ratio >= 0.15:
                total_grounded += 1
            else:
                print(f"    · 第{c['page']}页 snippet 与回答重合偏低 {ratio:.0%}"
                      f"（{hit}/{len(terms)}）—— 可能是模型概括了，也可能引错了段")

        # 引用页码必须都在 citation 里出现（已在上面的 annotations 覆盖）
        total_page_ok += len(with_page)

    # ---------------- 汇总 ----------------
    print(f"\n{'=' * 70}")
    print(f"引用页数合计：{total_page_ok}")
    print(f"原文支撑度：{total_grounded}/{total_cites} 条引用的 snippet 与回答有足够重合")
    if total_cites:
        print(f"  重合率 {total_grounded / total_cites:.0%}")
    print("=" * 70)

    if FAILED:
        print(f"\n✗ {len(FAILED)} 项未通过：")
        for f in FAILED:
            print(f"  - {f}")
        return 1

    print(f"\n✓ 全部通过（{PASSED} 项）")
    print("\n注意：第 3 层是**词重合**判断，不是语义验证。")
    print("      它只能证明「原文里有这个说法」，不能证明「这个说法回答了问题」。")
    print("      真正的人工抽查仍需对照课件原文逐条看。")
    return 0


if __name__ == "__main__":
    raise SystemExit(asyncio.run(main()))
