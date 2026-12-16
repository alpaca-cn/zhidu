"""课件（.pptx）→ chunks.json：给考点抽取准备真实语料。

为什么需要这个脚本
==================

`app/exam.py` 的考点抽取要的是"按文件分组、带文件名和页码的 chunk 列表"。
真实来源应该是 M1 的解析链路落库后的 `chunks` 表（走
`GET /internal/v1/courses/{id}/chunks`）。但那条链路要 Java + MySQL + 上传，
在只做 Agent 侧验证时不方便每次都拉起来。

所以这里提供一个**离线版**：直接从 `.pptx` 提取文本，按 M1 相同的规则切片
（页内断句，目标 300–450 字，80 字重叠，丢纯样板页），产出与
`/internal/v1/courses/{id}/chunks` 响应同构的 JSON。

用途：
  1. 真 Key 到手后，无需等 Java 就能验证"考点抽取在真实中文课件上效果如何"
  2. 给 M1 做解析结果的交叉对照（同一份 PPTX，两边 chunk 数应该接近）

**这不是替代 M1 的解析器**，M1 的 `PptxParser` + `PageChunker` 最终会替换它。
这里只保证"喂给抽取链路的数据形态是真的"。

切片规则（对齐 `docs/D1-解析与切片开发记录.md`）
==============================================

  - PPTX：逐 slide 提取，页码 = slide 序号（1 开始）
  - 丢样板页：整页只有图题编号 / (a)(b) / 纯页码 / 纯符号
  - 页内按句末标点断句，攒到 300–450 字切一块，块间 80 字重叠
  - 太短的页（< 3 字）直接丢

用法：
    python scripts/pptx_to_chunks.py --in <课件目录> --out chunks.json
    python scripts/pptx_to_chunks.py --in a.pptx --out chunks.json --course-name 操作系统
"""

from __future__ import annotations

import argparse
import json
import re
import sys
from pathlib import Path

sys.stdout.reconfigure(encoding="utf-8")

# ---- 切片参数（与 M1 的 ChineseChunker 对齐）----
TARGET_MIN = 300
TARGET_MAX = 450
OVERLAP = 80

# ---- 样板内容判定（来自 D1 记录里"按语义过滤"那一版）----
# 注意最后一条：只匹配"不含任何字母数字汉字"的串（纯符号/空格）。
BOILERPLATE_PATTERNS = [
    re.compile(r"^(Tu|Fig|Figure|图|表|Table)?\s*\d+[-–.]\d+\s*[A-Za-z]?$"),
    re.compile(r"^[（(][\w一二三四五六七八九十\d]{1,3}[)）]$"),
    re.compile(r"^-?\s*\d{1,3}\s*-?$"),
    re.compile(r"^[^\w\u4e00-\u9fff]+$"),
]

SENT_END = re.compile(r"(?<=[。！？；!?;])")


def is_boilerplate(text: str) -> bool:
    """整页是否只是样板内容。

    注意：只在整个页面的文本**整体**匹配样板模式时才判定为样板。
    「图3-5 实时进程调度四种情况」这种带说明文字的不是样板，要保留。
    """
    t = text.strip()
    if not t:
        return True
    if len(t) < 3:
        return True
    return any(p.match(t) for p in BOILERPLATE_PATTERNS)


def extract_slide_text(slide) -> str:
    """提取一张 slide 的文本。

    按 shape 顺序拼接，表格按行拼。文本框里的段落用换行分隔，
    这样后面断句时能保留原有的语义边界。
    """
    parts: list[str] = []

    for shape in slide.shapes:
        # 表格
        if getattr(shape, "has_table", False):
            try:
                for row in shape.table.rows:
                    cells = [c.text.strip() for c in row.cells]
                    line = " | ".join(c for c in cells if c)
                    if line:
                        parts.append(line)
            except Exception:  # noqa: BLE001 - 表格结构异常不影响整页
                pass
            continue

        if not getattr(shape, "has_text_frame", False):
            continue

        for para in shape.text_frame.paragraphs:
            text = "".join(run.text for run in para.runs).strip()
            if text:
                parts.append(text)

    return "\n".join(parts)


def split_sentences(text: str) -> list[str]:
    """按句末标点断句。中文正文里这比按字数硬切更不容易切碎术语。"""
    # 先把换行当断句点
    chunks: list[str] = []
    for line in text.split("\n"):
        line = line.strip()
        if not line:
            continue
        for seg in SENT_END.split(line):
            seg = seg.strip()
            if seg:
                chunks.append(seg)
    return chunks


def pack_chunks(sentences: list[str]) -> list[str]:
    """把句子攒成 300–450 字的块，块间保留 80 字重叠。

    重叠的作用：一个考点如果正好跨在两块交界处，不重叠就会两边都抽不全。

    为什么不到下限就不切
    ~~~~~~~~~~~~~~~~~~~~
    初版是"攒到 >= TARGET_MIN 就切"，结果真实课件上平均块长只有 135 字。
    原因是 PPT 单页文本本来就短（一页往往就一两句话），
    按"页内断句 → 攒够才切"的逻辑，**每页都攒不够，于是每页都成一块**。
    135 字的块喂给 LLM 信息量太少，抽不出像样的考点。

    正确做法是**跨页攒**：把整个文件的句子先连起来，再统一按字数打包，
    每块记录它**起始页**的页码。这样块长能真正落在 300–450，
    而页码仍然指向该块内容的起点，引用依然可用。
    """
    if not sentences:
        return []

    blocks: list[str] = []
    buf: list[str] = []
    size = 0

    for sent in sentences:
        buf.append(sent)
        size += len(sent)

        if size >= TARGET_MIN:
            block = "".join(buf)
            blocks.append(block)
            tail = block[-OVERLAP:] if len(block) > OVERLAP else ""
            buf = [tail] if tail else []
            size = len(tail)

    if buf:
        rest = "".join(buf)
        if blocks and len(rest) < TARGET_MIN // 2:
            blocks[-1] += rest
        elif rest.strip():
            blocks.append(rest)

    return [b for b in blocks if len(b.strip()) >= 20]


def parse_pptx(path: Path) -> tuple[list[dict], dict]:
    """解析一个 .pptx，返回 (chunk 列表, 统计信息)。

    实现要点：**先把所有有效页的句子连成一条流，再跨页打包**。
    早先是逐页 pack_chunks，导致块长被页长卡死（平均只有 135 字）。
    改成跨页攒之后，块长由 TARGET_MIN 决定，而页码记录每块的**起始页**。
    """
    from pptx import Presentation

    prs = Presentation(str(path))
    total_pages = 0
    kept_pages = 0
    stem = path.stem

    # (句子, 页码) 序列
    stream: list[tuple[str, int]] = []

    for page_no, slide in enumerate(prs.slides, start=1):
        total_pages += 1
        text = extract_slide_text(slide)
        if is_boilerplate(text):
            continue
        kept_pages += 1
        for sent in split_sentences(text):
            stream.append((sent, page_no))

    if not stream:
        return [], {"pages": total_pages, "keptPages": kept_pages}

    # ---- 跨页打包：攒够 TARGET_MIN 才切，记录起始页 ----
    chunks: list[dict] = []
    buf: list[str] = []
    buf_pages: list[int] = []
    size = 0

    def flush() -> None:
        nonlocal buf, buf_pages, size
        if not buf:
            return
        block = "".join(buf)
        if len(block.strip()) >= 20:
            chunks.append({
                "id": f"{stem}#{buf_pages[0]}#{len(chunks)+1}",
                "text": block,
                "fileName": path.name,
                # 页码取该块**起始**位置所在页，引用时指向考点开始的地方
                "page": buf_pages[0],
            })
        buf = []
        buf_pages = []
        size = 0

    for sent, page_no in stream:
        # 换页时如果已攒够下限，就在页边界切一刀——
        # 这样一块不会横跨太多页，页码更有意义
        if buf and page_no != buf_pages[-1] and size >= TARGET_MIN:
            flush()

        buf.append(sent)
        buf_pages.append(page_no)
        size += len(sent)

        if size >= TARGET_MIN:
            block = "".join(buf)
            # 保留尾部做重叠，页码跟着尾部走
            tail = block[-OVERLAP:] if len(block) > OVERLAP else ""
            pages_snapshot = buf_pages[:]
            # 先落盘当前块
            if len(block.strip()) >= 20:
                chunks.append({
                    "id": f"{stem}#{pages_snapshot[0]}#{len(chunks)+1}",
                    "text": block,
                    "fileName": path.name,
                    "page": pages_snapshot[0],
                })
            buf = [tail] if tail else []
            buf_pages = [pages_snapshot[-1]] if tail else []
            size = len(tail)

    if buf:
        rest = "".join(buf)
        if chunks and len(rest) < TARGET_MIN // 2:
            chunks[-1]["text"] += rest
        elif len(rest.strip()) >= 20:
            chunks.append({
                "id": f"{stem}#{buf_pages[0]}#{len(chunks)+1}",
                "text": rest,
                "fileName": path.name,
                "page": buf_pages[0],
            })

    return chunks, {"pages": total_pages, "keptPages": kept_pages}


def main() -> int:
    ap = argparse.ArgumentParser(description="课件 .pptx → chunks.json")
    ap.add_argument("--in", dest="src", required=True, help="课件目录或单个 .pptx")
    ap.add_argument("--out", default="chunks.json", help="输出 JSON")
    ap.add_argument("--course-name", default="", help="课程名（写进 JSON 顶层）")
    args = ap.parse_args()

    src = Path(args.src)
    if not src.exists():
        print(f"✗ 路径不存在: {src}")
        return 1

    files = sorted(src.glob("*.pptx")) if src.is_dir() else [src]
    if not files:
        print(f"✗ {src} 下没有 .pptx 文件")
        return 1

    all_chunks: list[dict] = []
    stats: list[dict] = []

    print(f"待解析 {len(files)} 个文件\n")
    for f in files:
        try:
            chunks, info = parse_pptx(f)
        except Exception as e:  # noqa: BLE001 - 单文件失败不中断整批
            print(f"  ✗ {f.name}: {e}")
            continue

        all_chunks.extend(chunks)
        chars = sum(len(c["text"]) for c in chunks)
        stats.append({"file": f.name, **info, "chunks": len(chunks), "chars": chars})
        print(f"  ✓ {f.name[:40]:<42} {info['pages']:>4} 页 → "
              f"{len(chunks):>4} 块 / {chars:>6} 字")

    if not all_chunks:
        print("\n✗ 没有提取到任何内容")
        return 1

    total_chars = sum(len(c["text"]) for c in all_chunks)
    print(f"\n合计：{len(all_chunks)} 块 / {total_chars} 字")
    print(f"平均块长：{total_chars // max(1, len(all_chunks))} 字")

    payload = {
        "courseName": args.course_name,
        "chunks": all_chunks,
        "total": len(all_chunks),
        "truncated": False,
        "degraded": None,
    }

    out = Path(args.out)
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(json.dumps(payload, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"\n已写入 {out}")

    # 抽样看几块，确认不是乱码/切碎
    print("\n--- 抽样 2 块 ---")
    for c in all_chunks[:2]:
        print(f"[{c['fileName']} 第{c['page']}页] {c['text'][:120]}...")

    return 0


if __name__ == "__main__":
    sys.exit(main())
