"""工具注册表与调度。

设计要点（见 docs/03 §2.3）：
  - 每个工具声明 JSON Schema，直接喂给 OpenAI function-calling
  - 执行前做**白名单校验**：工具必须在该 skill 的 tools 列表里
  - 所有工具都要能失败得体面：返回 ok=False + error，不抛异常打断循环
"""

from __future__ import annotations

import logging
import time
from dataclasses import dataclass, field
from typing import Any, Awaitable, Callable

logger = logging.getLogger("zhidu.tools")


@dataclass
class ToolResult:
    """工具执行结果。

    Attributes:
        ok: 是否成功
        data: 结构化结果（喂回给模型时会被序列化）
        summary: 给前端状态条显示的一句话
        degraded: 降级标记，如 "bm25" 表示向量检索不可用
        latency_ms: 耗时
    """

    ok: bool
    data: Any = None
    summary: str = ""
    degraded: str | None = None
    latency_ms: int = 0
    error: str | None = None


@dataclass
class Tool:
    """一个可被模型调用的工具。"""

    name: str
    description: str
    parameters: dict[str, Any]
    handler: Callable[[dict[str, Any], "ToolContext"], Awaitable[ToolResult]]
    # 是否写操作（会改数据库/落库）。
    # 用于"无 skill 时默认放行哪些工具"：只读工具放行，写操作必须由 skill
    # 显式授权 + confirm 二次确认，两道都不能省。
    write: bool = False

    def openai_schema(self) -> dict[str, Any]:
        """转成 OpenAI function-calling 的 tools 数组元素。"""
        return {
            "type": "function",
            "function": {
                "name": self.name,
                "description": self.description,
                "parameters": self.parameters,
            },
        }


@dataclass
class ToolContext:
    """工具执行上下文。"""

    user_id: str
    role: str
    course_id: str | None = None
    extra: dict[str, Any] = field(default_factory=dict)


class ToolRegistry:
    """工具注册表。"""

    def __init__(self) -> None:
        self._tools: dict[str, Tool] = {}

    def register(self, tool: Tool) -> None:
        if tool.name in self._tools:
            logger.warning("工具 %s 已存在，将被覆盖", tool.name)
        self._tools[tool.name] = tool
        logger.info("注册工具: %s", tool.name)

    def get(self, name: str) -> Tool | None:
        return self._tools.get(name)

    def all_tools(self) -> list[Tool]:
        return list(self._tools.values())

    def schemas_for(self, allowed: list[str] | None = None) -> list[dict[str, Any]]:
        """返回给模型的 tools 定义。

        Args:
            allowed: 白名单。为 None 时返回全部；否则只返回名单内的。
        """
        tools = self.all_tools() if allowed is None else [
            t for t in self.all_tools() if t.name in allowed
        ]
        return [t.openai_schema() for t in tools]

    def readonly_schemas(self) -> list[dict[str, Any]]:
        """只读工具的定义，用于"没有选定 skill 时的默认工具集"。

        为什么需要这个方法见 `app/loop.py` 里"无 skill 时的默认工具集"注释：
        早先没有 skill 就一个工具都不给，导致最基础的问答也检索不到资料。
        """
        return [t.openai_schema() for t in self.all_tools() if not t.write]

    async def dispatch(
        self, name: str, args: dict[str, Any], ctx: ToolContext, allowed: list[str]
    ) -> ToolResult:
        """执行工具。**白名单校验在这里做**。"""
        start = time.monotonic()

        if name not in allowed:
            logger.warning("工具 %s 不在当前 skill 白名单内，已拒绝", name)
            return ToolResult(
                ok=False,
                error=f"TOOL_NOT_ALLOWED: {name} 不在当前技能允许的工具列表内",
                summary=f"已拒绝调用 {name}（无权限）",
                latency_ms=int((time.monotonic() - start) * 1000),
            )

        tool = self.get(name)
        if tool is None:
            return ToolResult(
                ok=False,
                error=f"TOOL_NOT_FOUND: {name}",
                summary=f"工具 {name} 不存在",
                latency_ms=int((time.monotonic() - start) * 1000),
            )

        try:
            result = await tool.handler(args, ctx)
            result.latency_ms = int((time.monotonic() - start) * 1000)
            return result
        except Exception as e:  # noqa: BLE001 - 工具失败不能打断循环
            logger.exception("工具 %s 执行失败", name)
            return ToolResult(
                ok=False,
                error=f"TOOL_FAILED: {e}",
                summary=f"{name} 执行失败",
                latency_ms=int((time.monotonic() - start) * 1000),
            )


# 全局注册表
registry = ToolRegistry()
