"""FastAPI 入口。

D0 阶段只提供连通性探针与 skill 列表；D1 由 M3 补上 /internal/v1/agent/stream。
"""

from __future__ import annotations

import logging
from datetime import datetime, timezone

from fastapi import FastAPI
from fastapi.middleware.cors import CORSMiddleware

from app.skills.loader import load_skills

logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s %(levelname)s [%(name)s] %(message)s",
)
logger = logging.getLogger("zhidu.agent")

app = FastAPI(
    title="知渡 Agent 服务",
    description="Python 智能层：function-calling 循环 + skill + 工具",
    version="0.1.0",
)

app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],
    allow_credentials=True,
    allow_methods=["*"],
    allow_headers=["*"],
)


@app.get("/api/v1/agent/ping")
async def ping() -> dict:
    """连通性探针。"""
    return {
        "ok": True,
        "service": "agent-python",
        "port": 8090,
        "time": datetime.now(timezone.utc).astimezone().isoformat(),
    }


@app.get("/api/v1/agent/skills")
async def list_skills() -> dict:
    """返回已加载的 skill 列表。

    只暴露 id / name / description / tools / confirm，
    **不返回 skill 正文**——正文属渐进式披露的第二层，选定后才注入。
    """
    skills = load_skills()
    return {
        "items": [
            {
                "id": s.id,
                "name": s.name,
                "description": s.description,
                "tools": s.tools,
                "confirm": s.confirm,
            }
            for s in skills
        ]
    }


@app.on_event("startup")
async def on_startup() -> None:
    skills = load_skills()
    logger.info("已加载 %d 个 skill: %s", len(skills), [s.id for s in skills])
