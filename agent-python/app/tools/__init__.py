"""工具包。导入本模块即完成所有工具注册。

新增工具时在下面加一行 import 即可，registry 会在导入时自动注册。
"""

from app.tools import (  # noqa: F401
    assignments,
    course_chunks,
    course_material,
    course_outline,
    grade,
    learning_stats,
    mastery,
    quiz,
    review_plan,
)
from app.tools.registry import Tool, ToolContext, ToolRegistry, ToolResult, registry

__all__ = ["registry", "ToolContext", "ToolResult", "Tool", "ToolRegistry"]
