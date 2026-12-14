"""知渡 · Python 智能层（Agent 编排）。

职责见 ../docs/03-小组分工与实施计划.md §2.3：
  - 手敲 OpenAI function-calling 循环（不套框架）
  - skill 加载与工具白名单
  - 产出 tool.call / tool.result / token / confirm.required / done 帧

端口 8090，仅内网暴露。
"""

__version__ = "0.1.0"
