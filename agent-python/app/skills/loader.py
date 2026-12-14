"""Skill 加载器。

Skill 的本质是「一份 Markdown 指令 + 资源目录 + 工具白名单」。
文件结构：

    skills/<id>/skill.md      # YAML frontmatter + 正文
    skills/<id>/resources/    # 可选
    skills/<id>/prompts/      # 可选

加载策略（对应 Claude Skills 的渐进式披露）：
  1. 启动时扫描所有 skill.md，只解析 frontmatter
  2. **不注入正文**，正文在用户选定该 skill 后才拼进 system prompt
  3. 执行工具前校验白名单，越权直接拒绝
"""

from __future__ import annotations

import logging
from dataclasses import dataclass, field
from pathlib import Path

import yaml

logger = logging.getLogger("zhidu.skills")

SKILLS_DIR = Path(__file__).parent


@dataclass
class Skill:
    """一个可插拔的能力单元。"""

    id: str
    name: str
    description: str
    tools: list[str] = field(default_factory=list)
    confirm: list[str] = field(default_factory=list)
    max_turns: int = 6
    model: str | None = None
    body: str = ""
    path: Path | None = None

    def allows(self, tool_name: str) -> bool:
        """工具白名单校验。执行层必须调用这个方法。"""
        return tool_name in self.tools

    def needs_confirm(self, tool_name: str) -> bool:
        """是否是写操作、需要人工确认。"""
        return tool_name in self.confirm


def _parse_frontmatter(text: str) -> tuple[dict, str]:
    """拆出 YAML frontmatter 与正文。"""
    if not text.startswith("---"):
        return {}, text

    parts = text.split("---", 2)
    if len(parts) < 3:
        return {}, text

    try:
        meta = yaml.safe_load(parts[1]) or {}
    except yaml.YAMLError as e:
        logger.warning("frontmatter 解析失败: %s", e)
        return {}, text

    return meta, parts[2].strip()


def load_skills() -> list[Skill]:
    """扫描 skills/*/skill.md 并加载。

    单个 skill 文件出错只跳过该文件，**绝不因一个坏文件导致服务起不来**。
    """
    skills: list[Skill] = []

    if not SKILLS_DIR.exists():
        return skills

    for skill_file in sorted(SKILLS_DIR.glob("*/skill.md")):
        try:
            text = skill_file.read_text(encoding="utf-8")
            meta, body = _parse_frontmatter(text)

            skill_id = meta.get("id")
            if not skill_id:
                logger.warning("跳过 %s：缺少 id", skill_file)
                continue

            skill = Skill(
                id=skill_id,
                name=meta.get("name", skill_id),
                description=meta.get("description", ""),
                tools=list(meta.get("tools") or []),
                confirm=list(meta.get("confirm") or []),
                max_turns=int(meta.get("max_turns", 6)),
                model=meta.get("model"),
                body=body,
                path=skill_file.parent,
            )
            skills.append(skill)
            logger.info("加载 skill: %s (%d 个工具)", skill.id, len(skill.tools))

        except Exception as e:  # noqa: BLE001 - 单个 skill 失败不影响其它
            logger.warning("加载 %s 失败，已跳过: %s", skill_file, e)

    return skills


def get_skill(skill_id: str) -> Skill | None:
    """按 id 取单个 skill。"""
    for s in load_skills():
        if s.id == skill_id:
            return s
    return None
