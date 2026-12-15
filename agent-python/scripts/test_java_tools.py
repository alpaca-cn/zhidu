"""验证 Python Agent 能调通 Java 工具接口（RESTful 路径）。

江正雨今天上午应该跑通的第一件事。
"""

import asyncio
import sys

sys.stdout.reconfigure(encoding="utf-8")
sys.path.insert(0, ".")

from app import upstream  # noqa: E402
from app.tools.registry import ToolContext  # noqa: E402
from app import tools  # noqa: E402,F401  触发工具注册
from app.tools.registry import registry  # noqa: E402


async def main():
    ctx = ToolContext(user_id="2", role="STUDENT", course_id="1")
    ok = True

    def check(label, cond, extra=""):
        nonlocal ok
        print(f"  {'✓' if cond else '✗'} {label}" + (f"  {extra}" if extra else ""))
        if not cond:
            ok = False

    print("=== 1. 直接调后端（验证 REST 路径）===")
    try:
        data = await upstream.get(
            "/internal/v1/courses/1/materials", params={"q": "死锁", "limit": 3}
        )
        check("GET /courses/1/materials", len(data["citations"]) > 0,
              f"{data['total']} 条")
        for c in data["citations"][:2]:
            print(f"      [{c['id']}] {c['title']} 第{c['page']}页")
    except Exception as e:
        check("GET /courses/1/materials", False, str(e))

    print("\n=== 2. 通过工具层调用（走 registry.dispatch）===")
    allowed = ["search_course_material", "get_course_outline",
               "list_assignments", "get_learning_stats"]

    r = await registry.dispatch("search_course_material", {"query": "死锁"}, ctx, allowed)
    check("search_course_material", r.ok, r.summary + (f" | {r.error}" if r.error else ""))

    r = await registry.dispatch("get_course_outline", {}, ctx, allowed)
    check("get_course_outline", r.ok, r.summary)

    r = await registry.dispatch("list_assignments", {}, ctx, allowed)
    check("list_assignments", r.ok, r.summary)

    r = await registry.dispatch("get_learning_stats", {"scope": "self"}, ctx, allowed)
    check("get_learning_stats", r.ok, r.summary)

    print("\n=== 3. 白名单拦截（应该被拒）===")
    r = await registry.dispatch("create_review_plan", {"items": [{"date": "2026-12-16"}]},
                                ctx, allowed)
    check("白名单外工具被拒", not r.ok, r.error or "")

    print("\n=== 4. 学生查班级学情（应该被拒）===")
    r = await registry.dispatch("get_learning_stats", {"scope": "class"}, ctx, allowed)
    check("学生查班级被拒", not r.ok, r.error or "")

    print("\n=== 5. 写操作（需确认，单独测）===")
    r = await registry.dispatch("create_review_plan",
                                {"items": [{"date": "2026-12-16",
                                            "knowledgePoints": ["死锁"]}]},
                                ctx, allowed + ["create_review_plan"])
    check("create_review_plan", r.ok, r.summary + (f" | {r.error}" if r.error else ""))

    print("\n" + ("=== 全部通过 ===" if ok else "=== 存在失败项 ==="))
    return 0 if ok else 1


sys.exit(asyncio.run(main()))
