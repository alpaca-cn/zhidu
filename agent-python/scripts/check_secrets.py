"""提交前脱敏自检：扫 Key / 学号 / 真实姓名 / 不该进包的大目录。

为什么需要它
============

`docs/03` §五 的脱敏清单是手写的"逐项勾"，很容易漏。
尤其 `.env` 里刚填了真 Key——万一哪次 `git add -A` 就进仓库了。
这个脚本把"人工勾选"变成"机器检查"，提交前跑一次即可。

检查项（对应 docs/03 §五 脱敏清单）：
  1. 仓库里有没有 `.env`（不是 `.env.example`）
  2. 有没有硬编码的 API Key / 密码
  3. 有没有真实学号（2024 开头 13 位）
  4. 有没有 .venv / node_modules / dist / target / __pycache__ 被跟踪
  5. .gitignore 是否覆盖了上述目录

用法：
    python scripts/check_secrets.py
    python scripts/check_secrets.py --strict   # 有 WARN 也返回非 0
"""

from __future__ import annotations

import argparse
import re
import subprocess
import sys
from pathlib import Path

sys.stdout.reconfigure(encoding="utf-8")

REPO = Path(__file__).resolve().parent.parent.parent

# 不该被 git 跟踪的目录（docs/03 §五）
FORBIDDEN_TRACKED = [
    ".venv/", "venv/", "node_modules/", "dist/", "target/",
    "__pycache__/", ".pytest_cache/", ".preview/",
]

# 硬编码密钥的特征
SECRET_PATTERNS = [
    (re.compile(r"sk-[A-Za-z0-9]{20,}"), "疑似 API Key（sk- 开头）"),
    (re.compile(r"(?i)(api[_-]?key|password|secret|token)\s*[:=]\s*['\"][^'\"\s]{12,}['\"]"),
     "疑似硬编码密钥/密码"),
]

# 真实学号：2024 开头共 13 位数字（本队学号的形态）。
# 这里**不能把真实学号写进注释**——否则这个"查泄露"的脚本自己就是泄露源。
# 早期版本注释里写了完整学号，结果被脚本自己抓出来，属于典型的搬起石头砸自己脚。
STUDENT_NO = re.compile(r"\b2024\d{9}\b")

# 这些文件/目录天然会有示例值，不算泄露
EXEMPT_NAMES = {
    ".env.example", "check_secrets.py", "mock_api.py",
}
EXEMPT_SUFFIXES = {".lock", ".png", ".jpg", ".jpeg", ".gif", ".mp4", ".zip", ".ico", ".pdf"}


def run(cmd: list[str]) -> str:
    try:
        return subprocess.run(
            cmd, cwd=REPO, capture_output=True, text=True, encoding="utf-8",
            errors="replace", timeout=60,
        ).stdout
    except (OSError, subprocess.SubprocessError):
        return ""


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--strict", action="store_true", help="WARN 也视为失败")
    args = ap.parse_args()

    errors: list[str] = []
    warns: list[str] = []

    print("=" * 64)
    print("提交前脱敏自检")
    print("=" * 64)

    # ---------- 1. 有没有 .env 被跟踪 ----------
    print("\n=== 1. .env 是否被 git 跟踪 ===")
    tracked = run(["git", "ls-files"]).splitlines()
    env_tracked = [f for f in tracked
                   if Path(f).name == ".env" or Path(f).name.startswith(".env.local")]
    if env_tracked:
        errors.append(f".env 被 git 跟踪了！{env_tracked}")
        print(f"  ✗ {env_tracked}")
    else:
        print("  ✓ 没有 .env 被跟踪")

    # ---------- 2. 不该进包的目录 ----------
    print("\n=== 2. 不该进包的目录是否被跟踪 ===")
    bad_dirs: list[str] = []
    for f in tracked:
        for d in FORBIDDEN_TRACKED:
            if d in f.replace("\\", "/") and not f.endswith(".gitkeep"):
                bad_dirs.append(f)
                break
    if bad_dirs:
        errors.append(f"以下目录被跟踪：{bad_dirs[:10]}")
        print(f"  ✗ {bad_dirs[:10]}")
    else:
        print(f"  ✓ 没有 {', '.join(d.rstrip('/') for d in FORBIDDEN_TRACKED)} 被跟踪")

    # ---------- 3. 扫硬编码密钥 ----------
    print("\n=== 3. 扫硬编码密钥 ===")
    hits: list[str] = []
    scanned = 0
    for f in tracked:
        p = REPO / f
        if not p.is_file():
            continue
        if p.name in EXEMPT_NAMES or p.suffix.lower() in EXEMPT_SUFFIXES:
            continue
        try:
            text = p.read_text(encoding="utf-8", errors="ignore")
        except OSError:
            continue
        scanned += 1
        for pat, desc in SECRET_PATTERNS:
            for m in pat.finditer(text):
                snippet = m.group(0)
                # 示例文件里的占位值不算
                if any(k in snippet.lower() for k in ("change-me", "your-", "xxx", "<", "示例")):
                    continue
                hits.append(f"{f}: {desc} -> {snippet[:40]}")

    if hits:
        for h in hits[:10]:
            print(f"  ✗ {h}")
        errors.append(f"发现 {len(hits)} 处疑似密钥")
    else:
        print(f"  ✓ {scanned} 个文件里没发现硬编码密钥")

    # ---------- 4. 扫真实学号 ----------
    print("\n=== 4. 扫真实学号（2024 开头 13 位）===")
    sno_hits: list[str] = []
    for f in tracked:
        p = REPO / f
        if not p.is_file() or p.suffix.lower() in EXEMPT_SUFFIXES:
            continue
        try:
            text = p.read_text(encoding="utf-8", errors="ignore")
        except OSError:
            continue
        for m in STUDENT_NO.finditer(text):
            line_no = text[: m.start()].count("\n") + 1
            sno_hits.append(f"{f}:{line_no} -> {m.group(0)}")

    if sno_hits:
        # docs/ 里的学号是提交命名规则的一部分，属于"已知且必要"
        doc_hits = [h for h in sno_hits if h.startswith(("docs/", "CONTRIBUTING", "README"))]
        code_hits = [h for h in sno_hits if h not in doc_hits]
        if code_hits:
            for h in code_hits[:10]:
                print(f"  ✗ {h}")
            errors.append(f"代码里发现真实学号 {len(code_hits)} 处")
        if doc_hits:
            print(f"  ⚠ 文档里有 {len(doc_hits)} 处（提交命名规则所需，属正常）")
            for h in doc_hits[:3]:
                print(f"      {h}")
    else:
        print("  ✓ 没发现真实学号")

    # ---------- 5. .gitignore 覆盖 ----------
    print("\n=== 5. .gitignore 关键条目 ===")
    gi = REPO / ".gitignore"
    gi_text = gi.read_text(encoding="utf-8") if gi.exists() else ""
    need = [".env", "node_modules/", ".venv/", "dist/"]
    missing = [n for n in need if n not in gi_text]
    if missing:
        warns.append(f".gitignore 缺少：{missing}")
        print(f"  ⚠ 缺少 {missing}")
    else:
        print(f"  ✓ 关键条目齐全（{', '.join(need)}）")

    # ---------- 汇总 ----------
    print("\n" + "=" * 64)
    if errors:
        print(f"✗ 发现 {len(errors)} 个必须修的问题：")
        for e in errors:
            print(f"    - {e}")
        print("=" * 64)
        return 1
    if warns:
        print(f"⚠ {len(warns)} 个提醒（不阻塞提交）：")
        for w in warns:
            print(f"    - {w}")
        print("=" * 64)
        return 1 if args.strict else 0
    print("✓ 脱敏自检通过，可以打包")
    print("=" * 64)
    return 0


if __name__ == "__main__":
    sys.exit(main())
