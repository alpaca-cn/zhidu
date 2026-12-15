"""验证 Python Agent 能调通 Java mock 工具接口。

这是江正雨今天上午应该跑通的第一件事。
"""

import asyncio
import json
import sys

sys.stdout.reconfigure(encoding="utf-8")
sys.path.insert(0, ".")

from app import upstream  # noqa: E402


async def main():
    print("=== 1. 检索工具 ===")
    try:
        data = await upstream.get(
            "/internal/v1/tools/course-material",
            params={"q": "死锁", "courseId": "1", "topK": 5},
        )
        print(f"  code={data['code']}  total={data['data']['total']}")
        for c in data["data"]["citations"][:3]:
            print(f"    [{c['id']}] {c['title']} 第{c['page']}页  score={c['score']}")
    except Exception as e:
        print(f"  FAIL: {e}")

    print("\n=== 2. 课程大纲 ===")
    try:
        data = await upstream.get("/internal/v1/tools/course-outline", params={"courseId": "1"})
        ch = data["data"]["chapters"]
        print(f"  课程: {data['data']['courseName']}  章节数: {len(ch)}")
        print(f"  第3章: {ch[2]['chapterTitle']}  知识点: {ch[2]['knowledgePoints'][:3]}")
    except Exception as e:
        print(f"  FAIL: {e}")

    print("\n=== 3. 作业 ===")
    try:
        data = await upstream.get("/internal/v1/tools/assignments", params={"courseId": "1"})
        for a in data["data"]["items"]:
            print(f"  {a['assignmentTitle']}  截止 {a['dueTime']}")
    except Exception as e:
        print(f"  FAIL: {e}")

    print("\n=== 4. 学情 ===")
    try:
        data = await upstream.get(
            "/internal/v1/tools/learning-stats",
            params={"courseId": "1", "scope": "self", "studentId": "2"},
        )
        d = data["data"]
        print(f"  平均分 {d['avg']}")
        for w in d["weakPoints"]:
            print(f"    薄弱: {w['knowledgePoint']} ({w['masteryScore']})")
    except Exception as e:
        print(f"  FAIL: {e}")

    print("\n=== 5. 创建计划（写操作）===")
    try:
        data = await upstream.post(
            "/internal/v1/tools/review-plan",
            {"studentId": "2", "courseId": "1", "days": 6, "items": [{"date": "2026-12-16"}]},
        )
        print(f"  planId={data['data'].get('planId2')}  mock={data['data'].get('mock')}")
    except Exception as e:
        print(f"  FAIL: {e}")


asyncio.run(main())
