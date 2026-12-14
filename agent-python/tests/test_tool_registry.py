"""工具与 skill 白名单的一致性检查。

这个测试防的是一类很隐蔽的 bug：**skill.md 里列了某个工具，但代码没注册它**。
表现是模型调用时被 dispatch 拒绝（TOOL_NOT_ALLOWED），但日志看起来像"权限问题"，
排查方向全错。所以让它在这里就失败。
"""

from __future__ import annotations

import pytest

from app import tools  # noqa: F401  触发注册
from app.skills.loader import load_skills
from app.tools.registry import registry


def test_all_tools_registered():
    """至少要注册一个工具，否则 Agent 只能纯文本回答。"""
    assert len(registry.all_tools()) > 0


def test_every_skill_tool_has_implementation():
    """每个 skill 白名单里的工具都必须有实现。

    这是本次 D0 踩到的真问题：skill.md 列了 5 个工具，
    但当时只注册了 1 个，模型调另外 4 个全被拒。
    """
    registered = {t.name for t in registry.all_tools()}

    problems = []
    for skill in load_skills():
        for name in skill.tools:
            if name not in registered:
                problems.append(f"{skill.id} 需要 {name}，但未注册")

    assert not problems, "skill 白名单与已注册工具不一致:\n  " + "\n  ".join(problems)


def test_confirm_tools_are_subset_of_allowed():
    """confirm 列表必须是 tools 列表的子集，否则永远不会触发确认。"""
    for skill in load_skills():
        extra = set(skill.confirm) - set(skill.tools)
        assert not extra, f"{skill.id} 的 confirm 里有不在 tools 中的工具: {extra}"


def test_tool_schemas_are_valid():
    """每个工具都要能产出合法的 OpenAI function schema。"""
    for tool in registry.all_tools():
        schema = tool.openai_schema()
        assert schema["type"] == "function"
        fn = schema["function"]
        assert fn["name"] == tool.name
        assert isinstance(fn["description"], str) and fn["description"]
        assert isinstance(fn["parameters"], dict)
        assert fn["parameters"].get("type") == "object"


def test_tools_for_whitelist():
    """schemas_for 只返回白名单内的工具。"""
    schemas = registry.schemas_for(["search_course_material"])
    names = {s["function"]["name"] for s in schemas}
    assert names == {"search_course_material"}


def test_tools_for_empty_whitelist():
    """空白名单返回空列表（无 skill 时不暴露任何工具）。"""
    assert registry.schemas_for([]) == []


@pytest.mark.asyncio
async def test_dispatch_rejects_non_whitelisted():
    """白名单外工具必须被拒绝。这是演示时能现场展示的安全边界。"""
    from app.tools.registry import ToolContext

    ctx = ToolContext(user_id="u1", role="STUDENT")
    result = await registry.dispatch(
        "create_review_plan", {"items": []}, ctx, allowed=["search_course_material"]
    )
    assert result.ok is False
    assert "TOOL_NOT_ALLOWED" in (result.error or "")


@pytest.mark.asyncio
async def test_dispatch_unknown_tool():
    from app.tools.registry import ToolContext

    ctx = ToolContext(user_id="u1", role="STUDENT")
    result = await registry.dispatch("no_such_tool", {}, ctx, allowed=["no_such_tool"])
    assert result.ok is False
    assert "TOOL_NOT_FOUND" in (result.error or "")
