#!/usr/bin/env python3
"""把本地已有向量导出成 SQL，供线上导入（线上不跑 embedding 也能检索）。

为什么需要这个
==============

线上是 2 vCPU / 4 GiB / 2 Mbps。**批量索引不做**（154 页 × 3 个课件 = 400+ 个 chunk，
逐个调 embedding 要几分钟、还吃带宽和额度）。更稳的做法是：

    本地（有百炼额度）把向量生成好 → 导出 SQL → 线上直接导入

线上只做查询向量化（一次 60ms），不跑批量索引。

用法
====

    # 1. 本地：导出（连本地 MySQL）
    python scripts/export-vectors.py --out deploy/vectors.sql

    # 2. 拷到线上后导入
    mysql -uroot -p zhidu < deploy/vectors.sql

导出什么
========

- documents 行（没有文档记录，chunks 的外键对不上）
- chunks 行（带 vector BLOB）
- `INSERT ... ON DUPLICATE KEY UPDATE`：可重复执行，不会撞主键

不导出什么
==========

- users / courses / course_members：线上有自己的种子数据（init-schema.sql）
- review_plans / quiz_questions：由线上生成，依赖 LLM
- **不导出 `.env` / 密钥**：永远不写进 SQL
"""

from __future__ import annotations

import argparse
import json
import subprocess
import sys
from pathlib import Path

try:
    sys.stdout.reconfigure(encoding="utf-8")
except Exception:
    pass

ROOT = Path(__file__).resolve().parent.parent


def run_mysql(sql: str) -> str:
    """在容器里执行 SQL，返回制表符分隔的输出。"""
    cmd = [
        "wsl", "-e", "bash", "-c",
        "docker exec -i -e MYSQL_PWD=zhidu123456 zhidu-mysql "
        "mysql -uroot zhidu --default-character-set=utf8mb4 -N",
    ]
    r = subprocess.run(cmd, input=sql.encode("utf-8"), capture_output=True, timeout=120)
    err = (r.stderr or b"").decode("utf-8", errors="replace").strip()
    if r.returncode != 0 and err:
        raise RuntimeError(f"mysql 执行失败: {err[:200]}")
    return (r.stdout or b"").decode("utf-8", errors="replace").replace("\r\n", "\n").strip()


def run_mysql_hex(sql: str) -> bytes:
    """执行返回 HEX 列的命令，解出原始字节。

    <p>为什么用 HEX 取文本而不是直接取：
    走文本通道时，换行会被 mysql 客户端转成 `\\n` 两个字符，
    我们再转义一次就变成字面 `\\\\n`（实测导入后原文里的换行
    全成了字面反斜杠 n）。HEX 走的是纯 ASCII，没有任何转义歧义。
    """
    cmd = [
        "wsl", "-e", "bash", "-c",
        "docker exec -i -e MYSQL_PWD=zhidu123456 zhidu-mysql "
        "mysql -uroot zhidu --default-character-set=utf8mb4 -N",
    ]
    r = subprocess.run(cmd, input=sql.encode("utf-8"), capture_output=True, timeout=120)
    err = (r.stderr or b"").decode("utf-8", errors="replace").strip()
    if r.returncode != 0 and err:
        raise RuntimeError(f"mysql 执行失败: {err[:200]}")
    return (r.stdout or b"")


def hex_to_bytes(h: str) -> bytes:
    """HEX('...') 的结果转回字节。空/None 返回 b''。"""
    h = h.strip()
    if h in ("", "NULL"):
        return b""
    return bytes.fromhex(h)


def sql_str(s: str) -> str:
    """转义成 SQL 字符串字面量。"""
    if s is None:
        return "NULL"
    return "'" + s.replace("\\", "\\\\").replace("'", "''").replace("\n", "\\n").replace("\r", "") + "'"


def main() -> int:
    ap = argparse.ArgumentParser(description="导出文档与向量为 SQL")
    ap.add_argument("--out", default=str(ROOT / "deploy" / "vectors.sql"),
                    help="输出 SQL 路径")
    ap.add_argument("--course-id", type=int, default=None,
                    help="只导出指定课程（默认全部）")
    ap.add_argument("--no-docs", action="store_true",
                    help="不导出 documents（线上已有文档记录时用）")
    args = ap.parse_args()

    out = Path(args.out)
    out.parent.mkdir(parents=True, exist_ok=True)

    course_filter = f" AND d.course_id = {args.course_id}" if args.course_id else ""

    # ---- 1. documents ----
    doc_sql = (
        "SELECT d.id, d.file_md5, d.name, d.ext, d.size_bytes, d.owner_id, "
        "d.course_id, d.folder_id, d.scope, d.status, d.vector_status, "
        "d.chunk_count, d.error_msg, d.object_key, DATE_FORMAT(d.created_at,'%Y-%m-%d %H:%i:%s') "
        f"FROM documents d WHERE 1=1{course_filter} ORDER BY d.id;"
    )
    doc_rows = run_mysql(doc_sql).splitlines() if not args.no_docs else []

    # ---- 2. chunks ----
    #
    # text 用 HEX 取：走文本通道时换行会被转义一次，我们再转义一次就成字面 \n。
    # HEX 是纯 ASCII，没有歧义。HEX 长度上限够（MEDIUMTEXT 最多 16MB → HEX 32MB，
    # 但 mysql 的 max_allowed_packet 默认 64MB，且我们每个 chunk 只有几百到两千字）。
    chunk_sql = (
        "SELECT c.id, c.document_id, c.folder_id, c.course_id, c.chunk_index, "
        "HEX(c.vector), c.vector_dim, c.page_no, HEX(c.text) "
        "FROM chunks c JOIN documents d ON d.id = c.document_id "
        f"WHERE c.vector IS NOT NULL{course_filter} ORDER BY c.id;"
    )
    raw_rows = run_mysql(chunk_sql).splitlines()
    chunk_rows: list[list[str]] = []
    for row in raw_rows:
        f = row.split("\t")
        if len(f) < 9:
            continue
        # 第 9 列是 HEX(text)，解成真实文本
        try:
            text = hex_to_bytes(f[8]).decode("utf-8", errors="replace")
        except Exception:
            text = ""
        f[8] = text
        chunk_rows.append(f)
    print(f"documents: {len(doc_rows)} 行, chunks(带向量): {len(chunk_rows)} 行")

    lines: list[str] = []
    lines.append("-- 知渡 · 向量离线迁移脚本")
    lines.append("-- 由 scripts/export-vectors.py 生成，请勿手改。")
    lines.append("-- 用法：mysql -uroot -p zhidu < vectors.sql")
    lines.append("-- 幂等：INSERT ... ON DUPLICATE KEY UPDATE，可重复执行。")
    lines.append("")
    lines.append("SET NAMES utf8mb4;")
    lines.append("USE zhidu;")
    lines.append("")

    # documents
    if doc_rows:
        lines.append("-- ---- documents ----")
        for row in doc_rows:
            f = row.split("\t")
            if len(f) < 15:
                continue
            (did, md5, name, ext, size_b, owner, course, folder, scope, status,
             vstatus, chunk_count, err, objkey, created) = f[:15]
            def nz(v):
                return "NULL" if v in ("NULL", "") else v
            lines.append(
                "INSERT INTO documents (id, file_md5, name, ext, size_bytes, owner_id, "
                "course_id, folder_id, scope, status, vector_status, chunk_count, "
                "error_msg, object_key, created_at) VALUES ("
                f"{did}, {sql_str(md5)}, {sql_str(name)}, {sql_str(ext)}, "
                f"{nz(size_b)}, {nz(owner)}, {nz(course)}, {nz(folder)}, "
                f"{sql_str(scope)}, {sql_str(status)}, {sql_str(vstatus)}, "
                f"{nz(chunk_count)}, {sql_str('' if err == 'NULL' else err)}, "
                f"{sql_str('' if objkey == 'NULL' else objkey)}, {sql_str(created)}) "
                "ON DUPLICATE KEY UPDATE "
                "name=VALUES(name), course_id=VALUES(course_id), folder_id=VALUES(folder_id), "
                "vector_status=VALUES(vector_status), chunk_count=VALUES(chunk_count);"
            )
        lines.append("")

    # chunks
    lines.append("-- ---- chunks（含 vector BLOB，HEX 形式）----")
    for f in chunk_rows:
        if len(f) < 9:
            continue
        cid, did, folder, course, idx, hexv, dim, page, text = f[:9]
        vec = "NULL" if hexv in ("NULL", "") else f"X'{hexv}'"
        def nz2(v):
            return "NULL" if v in ("NULL", "") else v
        lines.append(
            "INSERT INTO chunks (id, document_id, folder_id, course_id, chunk_index, "
            "page_no, text, vector, vector_dim) VALUES ("
            f"{cid}, {did}, {nz2(folder)}, {nz2(course)}, {nz2(idx)}, "
            f"{nz2(page)}, {sql_str(text)}, {vec}, {nz2(dim)}) "
            "ON DUPLICATE KEY UPDATE "
            "text=VALUES(text), vector=VALUES(vector), vector_dim=VALUES(vector_dim), "
            "page_no=VALUES(page_no), course_id=VALUES(course_id);"
        )
    lines.append("")
    lines.append("-- 完成。验证：SELECT COUNT(*), COUNT(vector) FROM chunks;")

    out.write_text("\n".join(lines) + "\n", encoding="utf-8")
    print(f"已写入 {out}  ({out.stat().st_size / 1024:.1f} KB)")
    print(f"  documents: {len(doc_rows)} 条")
    print(f"  chunks:    {len(chunk_rows)} 条")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
