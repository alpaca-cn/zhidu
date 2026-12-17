"""知渡 · Python 智能层（Agent 编排）。

职责见 ../docs/03-小组分工与实施计划.md §2.3：
  - 手敲 OpenAI function-calling 循环（不套框架）
  - skill 加载与工具白名单
  - 产出 tool.call / tool.result / token / confirm.required / done 帧

端口 8090，仅内网暴露。
"""

from __future__ import annotations

import logging
import os
from pathlib import Path

__version__ = "0.1.0"

# .env 必须在**任何子模块读环境变量之前**加载。
#
# 现状：`main.py` 顶部（第 56~66 行）已经有 `load_dotenv()`，而且顺序是对的
# ——在 `from app.loop import AgentLoop` 之前。serve 起来时配置是生效的。
#
# 那这里为什么还要再加载一次？因为**不是所有入口都经过 main.py**：
#
#     python -m pytest              → 直接 import app.tools / app.loop
#     python scripts/selftest.py    → 同上
#     python -c "import app.exam"   → 同上
#
# `loop.py` / `context.py` / `exam.py` / `upstream.py` 里都是模块级
# `os.getenv(...)`，**在 import 那一刻就求值并固化成模块常量**。
# 这些入口不会执行 main.py，于是拿到的全是默认值。
#
# 放在 `app/__init__.py` 是唯一无死角的挂载点：Python 保证父包先初始化，
# 任何 `from app.xxx import ...` 之前本文件顶部一定已执行。
#
# 与 main.py 重复调用安全吗？安全。两处都是 `override=False`，
# 已存在的环境变量不会被覆盖；第二次调用等于空操作。
#
# 代价：`app` 被 import 时多读一次 .env（文件存在才读）。对单测无害。
#
# 找不到 python-dotenv 时**不静默降级**：打一条 WARNING 后继续。
# 原因：本地开发不该因为少装一个包就起不了服务，但"配了 .env 却不生效"
# 是极难排查的故障（现象是 LLM_API_KEY 明明写了、服务却说没配），
# 所以必须留痕。

try:
    from dotenv import load_dotenv as _load_dotenv
except ImportError:  # pragma: no cover - 依赖已写进 requirements.txt
    logging.getLogger("zhidu").warning(
        "未安装 python-dotenv，.env 不会被加载；请 pip install python-dotenv"
    )
else:
    # 定位仓库内的 .env（agent-python/.env）：本文件在 agent-python/app/，
    # 上一级就是 agent-python/。用绝对路径，避免"从别的目录启动就找不到"。
    _ENV_FILE = Path(__file__).resolve().parent.parent / ".env"
    if _ENV_FILE.is_file():
        # override=False：真实环境变量优先于 .env，
        # 这样 CI / docker-compose 注入的配置不会被仓库里的开发 .env 覆盖。
        _load_dotenv(_ENV_FILE, override=False)
    elif os.getenv("ZHIDU_SKIP_ENV_WARN") != "1":
        logging.getLogger("zhidu").info(
            "未找到 %s，仅使用进程环境变量（本地开发请 cp .env.example .env）",
            _ENV_FILE,
        )
