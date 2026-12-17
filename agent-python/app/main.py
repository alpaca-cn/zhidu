"""FastAPI 入口。

提供（与 docs/08 §五 的 Python Agent 接口一一对应）：

  GET  /api/v1/agent/health              探针（含运行数统计，排障用）
  GET  /api/v1/agent/ping                兼容旧路径的连通性探针
  GET  /api/v1/agent/skills              技能列表（不含正文，渐进式披露第一层）
  GET  /api/v1/agent/tools               已注册工具清单
  POST /qa-runs                          创建并驱动一次 Agent 运行（SSE）
  POST /internal/v1/agent/stream         同上（Java 内网调用用这个）
  GET  /qa-runs/{runId}/stream           重连：按 ?lastSeq= 补发（沿用原 seq）
  POST /qa-runs/{runId}/cancel           取消运行
  POST /qa-runs/{runId}/confirm          回填人工确认
  GET  /qa-runs/{runId}                  查运行状态

端口 8090，仅内网暴露。

**为什么流和创建分成两个接口**
==============================

Java 侧（M2 的 WS Hub）需要：先拿到 runId → 建 WS 连接 → 再拉流。
如果只有一个"POST 直接返流"的接口，runId 只能在流的第一帧里出现，
Java 就必须先读一帧才能建连接，断线重连时更是没法续——
因为重连时不能再 POST 一次（会重复跑一遍 LLM，白花钱）。

所以：

    POST /qa-runs              → 立即返回 {runId}，后台任务开始跑
    GET  /qa-runs/{id}/stream?lastSeq=0   → 拉流，可反复拉、可按 seq 续

`POST /internal/v1/agent/stream` 保留"建流合一"的老语义，给只想 curl 的场合用。
"""

from __future__ import annotations

import asyncio
import json
import logging
import os
from datetime import datetime, timezone
from typing import Any, AsyncIterator

from fastapi import FastAPI, Header, HTTPException, Query
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import JSONResponse, StreamingResponse
from pydantic import BaseModel, Field

# 必须在 import app.loop 之前加载 .env：
# app/loop.py 在模块级就执行 LLM_API_KEY = os.getenv(...)，
# 一旦那些常量定下来，之后再 load_dotenv 也不会生效。
#
# （踩过的坑：requirements.txt 里有 python-dotenv、.env 文件也建好了，
#   但没人调用 load_dotenv，于是 LLM_API_KEY 永远是空字符串，
#   表现为「无效的 API Key」，排查半天以为是密钥本身有问题。）
try:
    from dotenv import load_dotenv
    from pathlib import Path as _Path

    # 定位仓库根下的 agent-python/.env（不论从哪个 cwd 启动都能找到）
    _env_file = _Path(__file__).resolve().parent.parent / ".env"
    if _env_file.exists():
        load_dotenv(_env_file)
    else:
        load_dotenv()  # 退回默认：向上查找 .env
except ImportError:
    # 没装 python-dotenv 时不阻塞启动，只是配置得靠真实环境变量
    pass

from app.loop import AgentLoop
from app.exam_job import exam_jobs, run_extract_job
from app.runs import ConfirmDecision, RunState, run_registry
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
    version="0.3.0",
    default_response_class=JSONResponse,
)

app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],
    allow_credentials=True,
    allow_methods=["*"],
    allow_headers=["*"],
)

# 拉流时的心跳间隔（秒）。SSE 空闲超过这个时间就发一行注释保活，
# 防止中间的代理/nginx 把连接当成僵尸掐掉。
SSE_HEARTBEAT_SECONDS = 15.0


# ---------------- 请求模型 ----------------


class RunRequest(BaseModel):
    """创建一次问答运行。

    与 docs/08 §五 对齐，字段名保留 Java 侧的 camelCase。
    """

    runId: str | None = Field(default=None, description="可指定；不传则服务端生成")
    userId: str
    role: str = "STUDENT"
    courseId: str | None = None
    skillId: str | None = None
    messages: list[dict[str, Any]] = Field(default_factory=list)
    lastSeq: int = 0
    autoConfirm: bool = Field(
        default=False, description="演示/测试用：写操作自动确认。生产必须 False"
    )


class ConfirmRequest(BaseModel):
    """回填人工确认。字段与契约 `confirm` 上行帧一致。"""

    callId: str = Field(alias="toolCallId", description="待确认的 callId")
    decision: str = Field(default="approve", description="approve | reject")
    args: dict[str, Any] | None = Field(default=None, description="确认时修改后的参数")

    model_config = {"populate_by_name": True}


class ExamExtractRequest(BaseModel):
    """发起一次异步考点抽取。

    为什么是"发起"而不是"抽取"：一门课 30+ 批要 90 秒左右（docs/04 §5.6），
    同步接口会撞上网关 60 秒断连，Java 的定时任务也没法"提交即返回"。
    """

    courseId: str = Field(description="课程 ID，必填")
    courseName: str = Field(default="", description="课程名，用于填 prompt；不传则用 courseId")
    limit: int = Field(default=300, ge=1, le=800, description="最多取多少切片")
    folderId: str | None = Field(default=None, description="限定文件夹，可选")


# ---------------- 探针与元信息 ----------------


@app.get("/api/v1/agent/health")
async def health() -> dict:
    """健康检查。带运行数统计——排障时一眼看出有没有 run 泄漏或全卡在确认上。"""
    return {
        "ok": True,
        "service": "agent-python",
        "port": int(os.getenv("AGENT_PORT", "8090")),
        "version": app.version,
        "runs": run_registry.stats(),
        # 抽取 job 单独统计：排障时要能一眼看出是"问答卡住了"还是"抽取卡住了"
        "examJobs": exam_jobs.stats(),
        "llmConfigured": bool(os.getenv("LLM_API_KEY")),
        "time": datetime.now(timezone.utc).astimezone().isoformat(),
    }


@app.get("/api/v1/agent/ping")
async def ping() -> dict:
    """兼容 D0 起的旧探针路径。"""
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
    **不返回正文**——正文属渐进式披露的第二层，选定后才注入 system prompt。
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


# ---------------- 创建运行 ----------------


@app.post("/qa-runs")
async def create_qa_run(
    req: RunRequest,
    x_internal_token: str | None = Header(default=None, alias="X-Internal-Token"),
) -> JSONResponse:
    """创建一次运行，**立即返回 runId**，后台开始跑。

    前端/Java 拿到 runId 后去 `GET /qa-runs/{runId}/stream` 拉流。
    这样断线重连时可以重新拉流而不必重跑 LLM。
    """
    _check_internal_token(x_internal_token)
    run = _start_run(req)
    return JSONResponse(
        status_code=202,
        content={"ok": True, "data": {"runId": run.run_id, "state": run.state.value}},
    )


@app.post("/internal/v1/agent/stream")
async def agent_stream(
    req: RunRequest,
    x_internal_token: str | None = Header(default=None, alias="X-Internal-Token"),
) -> StreamingResponse:
    """建流合一：创建运行并直接把 SSE 流吐出来。

    注意：**先发 run.start，再发 tool.call / tool.result / citation / token，
    最后必然有 run.end**（契约硬要求）。
    """
    _check_internal_token(x_internal_token)
    run = _start_run(req)
    return _sse_response(run, last_seq=req.lastSeq)


@app.get("/qa-runs/{run_id}/stream")
async def stream_run(
    run_id: str,
    lastSeq: int = Query(default=0, alias="lastSeq", ge=0),
    x_internal_token: str | None = Header(default=None, alias="X-Internal-Token"),
) -> StreamingResponse:
    """重连拉流。

    Args:
        lastSeq: 客户端已收到的最大 seq。只补发 seq > lastSeq 的帧，
            **沿用原 seq 不重新编号**——前端据此丢弃重复帧。
    """
    _check_internal_token(x_internal_token)
    run = run_registry.get(run_id)
    if run is None:
        raise HTTPException(
            status_code=404,
            detail={"code": "NOT_FOUND", "message": f"运行不存在或已过期: {run_id}"},
        )
    return _sse_response(run, last_seq=lastSeq)


@app.get("/qa-runs/{run_id}")
async def get_run(run_id: str) -> dict:
    """查运行状态，供 Java 侧做超时兜底轮询。"""
    run = run_registry.get(run_id)
    if run is None:
        raise HTTPException(
            status_code=404,
            detail={"code": "NOT_FOUND", "message": f"运行不存在或已过期: {run_id}"},
        )
    return {
        "code": "OK",
        "data": {
            "runId": run.run_id,
            "state": run.state.value,
            "lastSeq": run.last_seq,
            "finishReason": run.finish_reason,
            "usage": run.usage,
            "cancelled": run.cancelled,
            "pendingConfirms": list(run.pending_confirms.keys()),
        },
    }


# ---------------- 取消与确认 ----------------


@app.post("/qa-runs/{run_id}/cancel")
async def cancel_run(run_id: str) -> dict:
    """取消运行。

    契约要求"点停止后 1 秒内流断"：这里只置标志位，
    循环在下一个检查点（进模型前 / 每个工具前 / 每块流之间）立刻退出。
    """
    run = run_registry.get(run_id)
    if run is None:
        raise HTTPException(
            status_code=404,
            detail={"code": "NOT_FOUND", "message": f"运行不存在: {run_id}"},
        )
    triggered = run.cancel()
    return {"ok": True, "data": {"runId": run_id, "triggered": triggered,
                                 "state": run.state.value}}


@app.post("/qa-runs/{run_id}/confirm")
async def confirm_run(run_id: str, body: ConfirmRequest) -> dict:
    """回填人工确认，唤醒挂起的循环。

    Args:
        body.callId: confirm.required 帧里的 callId。
        body.decision: approve / reject。
        body.args: 可选，确认时修改后的工具参数。
    """
    run = run_registry.get(run_id)
    if run is None:
        raise HTTPException(
            status_code=404,
            detail={"code": "NOT_FOUND", "message": f"运行不存在: {run_id}"},
        )
    ok = run.resolve_confirm(body.callId, body.decision, body.args)
    if not ok:
        # 已超时或 callId 写错。返回 409 而不是 404：
        # 资源（run）是存在的，"这个确认已经失效"才是冲突的原因。
        raise HTTPException(
            status_code=409,
            detail={
                "code": "CONFLICT",
                "message": f"该确认已失效（超时或 callId 不存在）: {body.callId}",
            },
        )
    return {"ok": True, "data": {"runId": run_id, "callId": body.callId,
                                 "decision": body.decision}}


# ---------------- 异步考点抽取 ----------------
#
# 这两个接口是给 Java 侧 `ReviewGenerationJob` 用的：它发起抽取后立刻拿到
# jobId，再用 jobId 轮询进度。**不能同步等**——30+ 批要 90 秒左右，
# 网关会先断连，用户看到的是 504 而不是"还在跑"。


@app.post("/internal/v1/exam-extract", status_code=202)
async def start_exam_extract(
    req: ExamExtractRequest,
    x_internal_token: str | None = Header(default=None, alias="X-Internal-Token"),
) -> JSONResponse:
    """发起一次异步考点抽取，立刻返回 jobId。

    幂等性说明：**不幂等**。同一课程重复发起会产生多个 job 各跑一遍。
    这是刻意的——抽取结果受模型采样影响，重跑一次可能抽得更全；
    但调用方要自己避免无节制地重复发起（那会白烧 token）。
    """
    _check_internal_token(x_internal_token)

    course_id = (req.courseId or "").strip()
    if not course_id:
        raise HTTPException(
            status_code=400,
            detail={"code": "INVALID_ARGUMENT", "message": "courseId 不能为空"},
        )

    job = exam_jobs.create(course_id, req.courseName)
    job.task = asyncio.create_task(
        run_extract_job(job, limit=req.limit, folder_id=req.folderId)
    )

    logger.info("发起考点抽取 job=%s course=%s limit=%d",
                job.job_id, course_id, req.limit)
    return JSONResponse(
        status_code=202,
        content={
            "ok": True,
            "data": {
                "jobId": job.job_id,
                "courseId": course_id,
                "state": job.state.value,
                "poll": f"/internal/v1/exam-extract/{job.job_id}",
            },
        },
    )


@app.get("/internal/v1/exam-extract/{job_id}")
async def get_exam_extract(
    job_id: str,
    includePoints: bool = Query(
        default=True, alias="includePoints",
        description="false 时只回进度不回考点正文，轮询阶段用它省流量",
    ),
    x_internal_token: str | None = Header(default=None, alias="X-Internal-Token"),
) -> dict:
    """查抽取进度与结果。

    `batchesDone/batchesTotal` 是**真实发生**的数字（每跑完一批更新一次），
    不是按耗时估的百分比——排障时要能看出是"卡在第 3 批"还是"跑完了但结果空"。

    `includePoints=false` 时只回进度不回考点正文，
    轮询阶段用它省流量（30+ 批可能抽出上百个考点）。
    """
    _check_internal_token(x_internal_token)
    job = exam_jobs.get(job_id)
    if job is None:
        raise HTTPException(
            status_code=404,
            detail={"code": "NOT_FOUND", "message": f"抽取任务不存在或已过期: {job_id}"},
        )
    return {"code": "OK", "data": job.to_dict(include_points=includePoints)}


# ---------------- 内部：运行装配与推流 ----------------


def _start_run(req: RunRequest) -> Any:
    """登记运行并在后台起驱动任务。同 runId 重复提交不会重复跑。"""
    run_id = req.runId or f"r_{os.urandom(8).hex()}"

    skill = None
    if req.skillId:
        skill = get_skill(req.skillId)
        if skill is None:
            raise HTTPException(
                status_code=400,
                detail={"code": "INVALID_ARGUMENT", "message": f"skill 不存在: {req.skillId}"},
            )

    run = run_registry.create(
        run_id,
        user_id=req.userId,
        role=req.role,
        course_id=req.courseId,
        skill_id=req.skillId,
    )

    if run.busy:
        # 重连场景：不要再跑一遍（重复调 LLM 是白花钱且会打乱 seq）
        logger.info("run %s 已在运行中，复用现有流", run_id)
        return run

    if run.ended:
        # 已跑完的运行再次 POST：同样直接复用缓冲帧
        logger.info("run %s 已结束，复用缓冲帧", run_id)
        return run

    ctx = ToolContext(
        user_id=req.userId,
        role=req.role,
        course_id=req.courseId,
        extra={"course_name": (req.messages[0].get("courseName") if req.messages else None)},
    )
    loop = AgentLoop()
    events = loop.run(req.messages, ctx, skill=skill,
                      auto_confirm=req.autoConfirm, run=run)
    run.task = asyncio.create_task(run.drive(events))
    return run


def _sse_response(run: Any, *, last_seq: int) -> StreamingResponse:
    """把运行的帧缓冲包装成 SSE 响应。"""

    async def source() -> AsyncIterator[str]:
        try:
            async for frame in run.frames_after(last_seq):
                payload = json.dumps(frame, ensure_ascii=False)
                yield f"event: {frame['type']}\ndata: {payload}\n\n"
        except asyncio.CancelledError:
            # 客户端断开：不取消底层 run（其它标签页可能还在看），
            # 只结束这条连接。
            logger.info("run %s 的拉流连接断开", run.run_id)
            raise
        except Exception as e:  # noqa: BLE001
            logger.exception("推流异常")
            err = {"code": "INTERNAL", "message": str(e), "retriable": False}
            yield f"event: error\ndata: {json.dumps(err, ensure_ascii=False)}\n\n"

    return StreamingResponse(
        source(),
        media_type="text/event-stream",
        headers={
            "Cache-Control": "no-cache",
            "X-Accel-Buffering": "no",  # 防止 nginx 缓冲
            "Connection": "keep-alive",
        },
    )


def _check_internal_token(token: str | None) -> None:
    """内网令牌校验。

    Notes:
        未配置 `INTERNAL_TOKEN` 时放行并打 WARNING。这是刻意的：
        本地开发时不该因为忘配环境变量就起不了服务，但生产必须配。
    """
    expected = os.getenv("INTERNAL_TOKEN", "")
    if not expected:
        logger.warning("INTERNAL_TOKEN 未配置，跳过校验（仅限本地开发）")
        return
    if token != expected:
        raise HTTPException(
            status_code=403,
            detail={"code": "FORBIDDEN", "message": "内网令牌无效"},
        )


@app.on_event("startup")
async def on_startup() -> None:
    skills = load_skills()
    registered = [t.name for t in tools.registry.all_tools()]
    logger.info("已加载 %d 个 skill: %s", len(skills), [s.id for s in skills])
    logger.info("已注册 %d 个工具: %s", len(registered), registered)
    if not os.getenv("LLM_API_KEY"):
        logger.warning("LLM_API_KEY 未配置：问答与出题不可用，可用 autoConfirm 跑空转联调")
    if not registered:
        logger.warning("没有注册任何工具，Agent 将只能纯文本回答")
