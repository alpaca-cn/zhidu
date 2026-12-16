#!/usr/bin/env python3
"""端到端验证：真实课件 → 入库 → 向量化 → 检索。

<注意事项>
1. 中文不要通过 docker exec 传给 mysql 查（多层 shell 转义会丢编码），
   改用 --default-character-set=utf8mb4 且 SQL 从 stdin 传入。
2. 内网接口需要 X-Internal-Token，从 .env 读取。
3. 测试数据没有关联 courseId，检索时用"不限课程"语义验证。
"""

import json
import os
import subprocess
import sys
import time
import urllib.request
from pathlib import Path

sys.stdout.reconfigure(encoding="utf-8")

BASE = "http://127.0.0.1:8081"
ROOT = Path(r"E:\idea\program\zhidu")
COURSEWARE = ROOT / "shared-data" / "课件" / "第3章 处理机调度与死锁.pptx"
ENV_FILE = ROOT / "backend-java" / ".env"


def load_env() -> dict:
    """读 .env（本地测试用，不提交）。"""
    env = {}
    if not ENV_FILE.exists():
        return env
    for line in ENV_FILE.read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        k, v = line.split("=", 1)
        env[k.strip()] = v.strip()
    return env


ENV = load_env()
INTERNAL_TOKEN = ENV.get("INTERNAL_TOKEN", "")


def mysql_script(sql: str) -> str:
    """把 SQL 通过 stdin 送进容器，避免 shell 转义丢中文。"""
    cmd = [
        "wsl", "-e", "bash", "-c",
        "docker exec -i -e MYSQL_PWD=zhidu123456 zhidu-mysql "
        "mysql -uroot zhidu --default-character-set=utf8mb4 -N",
    ]
    r = subprocess.run(cmd, input=sql.encode("utf-8"), capture_output=True, timeout=40)
    return (r.stdout or b"").decode("utf-8", errors="replace").strip()


def get(path: str, with_token: bool = True) -> dict:
    headers = {}
    if with_token and INTERNAL_TOKEN:
        headers["X-Internal-Token"] = INTERNAL_TOKEN
    req = urllib.request.Request(BASE + path, headers=headers)
    with urllib.request.urlopen(req, timeout=30) as r:
        return json.loads(r.read().decode("utf-8"))


def check(label: str, cond: bool, extra: str = "") -> bool:
    print(f"  {'✓' if cond else '✗'} {label}" + (f"  {extra}" if extra else ""))
    return cond


def main():
    ok = True

    print("=== 0. 环境检查 ===")
    try:
        h = json.loads(urllib.request.urlopen(f"{BASE}/api/v1/health", timeout=5).read())
        ok &= check("Java 服务", h.get("ok") is True)
    except Exception as e:
        check("Java 服务", False, str(e))
        return 1
    ok &= check("内网 token 已配置", bool(INTERNAL_TOKEN),
                f"长度 {len(INTERNAL_TOKEN)}" if INTERNAL_TOKEN else "⚠ .env 里没有 INTERNAL_TOKEN")

    print("\n=== 1. 清空测试数据 ===")
    mysql_script("DELETE FROM chunks; DELETE FROM documents;")
    print("    已清空")

    print("\n=== 2. 入库真实课件 ===")
    print(f"    文件: {COURSEWARE.name} ({COURSEWARE.stat().st_size/1024/1024:.1f} MB)")

    boundary = "----zhidu-e2e-boundary"
    body = (
        f"--{boundary}\r\n"
        f'Content-Disposition: form-data; name="file"; filename="{COURSEWARE.name}"\r\n'
        f"Content-Type: application/vnd.openxmlformats-officedocument.presentationml.presentation\r\n\r\n"
    ).encode("utf-8") + COURSEWARE.read_bytes() + f"\r\n--{boundary}--\r\n".encode("utf-8")

    req = urllib.request.Request(
        f"{BASE}/api/v1/documents", data=body,
        headers={"Content-Type": f"multipart/form-data; boundary={boundary}"}, method="POST")
    try:
        resp = json.loads(urllib.request.urlopen(req, timeout=300).read().decode("utf-8"))
        d = resp.get("data", {})
        print(f"    docId={d.get('documentId')} {d.get('pageCount')}页 "
              f"{d.get('chunkCount')}chunk 耗时{d.get('elapsedMs')}ms")
        ok &= check("上传成功", resp.get("code") == "OK")
        doc_id = d.get("documentId")
    except Exception as e:
        ok &= check("上传成功", False, str(e))
        return 1

    print("\n=== 3. 验证入库（页码是引用功能的根基）===")
    total = mysql_script("SELECT COUNT(*) FROM chunks;")
    ok &= check("chunk 数", int(total or 0) > 0, f"{total} 条")

    pages = mysql_script("SELECT MIN(page_no), MAX(page_no) FROM chunks;").split("\t")
    print(f"    页码范围: {pages[0]} ~ {pages[1]}")

    p93 = mysql_script("SELECT LEFT(text,50) FROM chunks WHERE page_no=93 LIMIT 1;")
    ok &= check("第 93 页有内容", bool(p93), p93[:40] if p93 else "")
    ok &= check("第 93 页含「死锁」", "死锁" in p93)

    print("\n=== 4. 等待向量化完成 ===")
    for i in range(60):
        v = mysql_script("SELECT COUNT(*) FROM chunks WHERE vector IS NOT NULL;")
        st = mysql_script("SELECT vector_status FROM documents ORDER BY id DESC LIMIT 1;")
        done = int(v or 0)
        total_c = int(total or 0)
        print(f"    [{i*2}s] {done}/{total_c} 已向量化，状态={st}")
        if st == "COMPLETED":
            break
        time.sleep(2)

    vlen = mysql_script("SELECT LENGTH(vector) FROM chunks WHERE vector IS NOT NULL LIMIT 1;")
    ok &= check("向量已生成", int(v or 0) > 0, f"{v} 条")
    ok &= check("向量长度 4096", vlen == "4096", f"{vlen} 字节")
    ok &= check("状态 COMPLETED", st == "COMPLETED", st)

    print("\n=== 5. 关键词检索（ngram，走 Java 接口）===")
    try:
        r = get("/internal/v1/courses/1/materials?q=%E6%AD%BB%E9%94%81&limit=5")
        cits = r.get("data", {}).get("citations", [])
        ok &= check("「死锁」检索有结果", len(cits) > 0, f"{len(cits)} 条")
        for c in cits[:3]:
            print(f"      [{c.get('id')}] 第{c.get('page')}页 score={c.get('score')}")
            if c.get("page") is None:
                ok &= check("引用带页码", False, "page 为空")
    except Exception as e:
        ok &= check("检索接口", False, str(e))

    print("\n=== 6. 语义检索（向量路验证）===")
    try:
        r = get("/internal/v1/courses/1/materials?q=%E9%93%B6%E8%A1%8C%E5%AE%B6%E7%AE%97%E6%B3%95&limit=3")
        cits = r.get("data", {}).get("citations", [])
        ok &= check("「银行家算法」检索有结果", len(cits) > 0, f"{len(cits)} 条")
        for c in cits[:2]:
            print(f"      第{c.get('page')}页 score={c.get('score')} {c.get('snippet','')[:40]}")
    except Exception as e:
        ok &= check("语义检索", False, str(e))

    print("\n" + ("=== 全链路通过 ===" if ok else "=== 存在失败项 ==="))
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
