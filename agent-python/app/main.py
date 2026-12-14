"""FastAPI 入口。

提供：
  - /api/v1/agent/ping        连通性探针
  - /api/v1/agent/skills      技能列表（不含正文，渐进式披露第一层）
  - /internal/v1/agent/stream 核心：SSE 流式 Agent 循环

端口 8090，仅内网暴露。
"""

from __future__ import annotations

import json
import logging
from datetime import datetime, timezone
from typing import Any

from fastapi import FastAPI, Header, HTTPException
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import JSONResponse, StreamingResponse
from pydantic import BaseModel, Field

from app.loop import AgentLoop
from app.skills.loader import get_skill, load_skills
from app.tools.registry import ToolContext
from app import tools  # noqa: F401  触发工具注册

logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s %(levelname)s [%(name)s] %(message)s",
)
logger = logging.getLogger("zhidu.agent")

app = FastAPI(
    title="知渡 Agent 服务",
    description="Python 智能层：function-calling 循环 + skill + 工具",
    version="0.2.0",
    # 中文不转义成 \uXXXX，便于联调时肉眼核对
    default_response_class=JSONResponse,
)

app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],
    allow_credentials=True,
    allow_methods=["*"],
    allow_headers=["*"],
)


# ---------------- 请求模型 ----------------


class StreamRequest(BaseModel):
    runId: str | None = None
    userId: str
    role: str = "STUDENT"
    courseId: str | None = None
    skillId: str | None = None
    messages: list[dict[str, Any]] = Field(default_factory=list)
    lastSeq: int = 0


# ---------------- 探针与元信息 ----------------


@app.get("/api/v1/agent/ping")
async def ping() -> dict:
    return {
        "ok": True,
        "service": "agent-python",
        "port": 8090,
        "time": datetime.now(timezone.utc).astimezone().isoformat(),
    }


@app.get("/api/v1/agent/skills")
async def list_skills() -> dict:
    """技能列表。

    只暴露 id / name / description / tools / confirm，
    **不返回正文**——正文属渐进式披露的第二层，选定后才注入。
    """
    return {
        "items": [
            {
                "id": s.id,
                "name": s.name,
                "description": s.description,
                "tools": s.tools,
                "confirm": s.confirm,
            }
            for s in load_skills()
        ]
    }


@app.get("/api/v1/agent/tools")
async def list_tools() -> dict:
    """已注册工具清单，用于联调时确认工具都挂上了。"""
    return {
        "items": [
            {"name": t.name, "description": t.description}
            for t in tools.registry.all_tools()
        ]
    }


# ---------------- 核心：流式 Agent ----------------


@app.post("/internal/v1/agent/stream")
async def agent_stream(
    req: StreamRequest,
    x_internal_token: str | None = Header(default=None, alias="X-Internal-Token"),
) -> StreamingResponse:
    """执行 Agent 循环，以 SSE 逐事件返回。

    事件类型见 app/loop.py 的 Event。
    注意：先发 run.start，再发 tool.call / tool.result / citation / token，最后 run.end。
    """
    _check_internal_token(x_internal_token)

    skill = get_skill(req.skillId) if req.skillId else None
    if req.skillId and skill is None:
        raise HTTPException(status_code=400, detail=f"skill 不存在: {req.skillId}")

    ctx = ToolContext(user_id=req.userId, role=req.role, course_id=req.courseId)
    loop = AgentLoop()

    async def event_source():
        try:
            async for ev in loop.run(req.messages, ctx, skill=skill):
                # SSE 格式：event: <type>\ndata: <json>\n\n
                payload = json.dumps(ev.data, ensure_ascii=False)
                yield f"event: {ev.type}\ndata: {payload}\n\n"
        except Exception as e:  # noqa: BLE001
            logger.exception("流式执行异常")
            err = json.dumps({"code": "INTERNAL", "message": str(e)}, ensure_ascii=False)
            yield f"event: error\ndata: {err}\n\n"
            yield f'event: run.end\ndata: {json.dumps({"finishReason": "error"})}\n\n'

    return StreamingResponse(
        event_source(),
        media_type="text/event-stream",
        headers={
            "Cache-Control": "no-cache",
            "X-Accel-Buffering": "no",  # 防止 nginx 缓冲
            "Connection": "keep-alive",
        },
    )


def _check_internal_token(token: str | None) -> None:
    import os

    expected = os.getenv("INTERNAL_TOKEN", "")
    if not expected:
        logger.warning("INTERNAL_TOKEN 未配置，跳过校验（仅限本地开发）")
        return
    if token != expected:
        raise HTTPException(status_code=403, detail="内网令牌无效")


@app.on_event("startup")
async def on_startup() -> None:
    skills = load_skills()
    registered = [t.name for t in tools.registry.all_tools()]
    logger.info("已加载 %d 个 skill: %s", len(skills), [s.id for s in skills])
    logger.info("已注册 %d 个工具: %s", len(registered), registered)
    if not registered:
        logger.warning("没有注册任何工具，Agent 将只能纯文本回答")
