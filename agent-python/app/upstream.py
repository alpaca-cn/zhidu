"""上游 Java 服务客户端。

所有工具最终都通过这里调 Java 的内网接口，统一带 X-Internal-Token。

接口路径遵循 RESTful 约定：资源用名词，课程作为父资源。
详见 backend-java 的 ToolMockController 类注释。
"""

from __future__ import annotations

import logging
import os
from typing import Any

import httpx

logger = logging.getLogger("zhidu.upstream")

JAVA_BASE_URL = os.getenv("JAVA_BASE_URL", "http://127.0.0.1:8081")
INTERNAL_TOKEN = os.getenv("INTERNAL_TOKEN", "change-me-in-dev")
TIMEOUT = float(os.getenv("UPSTREAM_TIMEOUT_SECONDS", "30"))


class UpstreamError(Exception):
    """上游调用失败。"""


def _headers() -> dict[str, str]:
    return {"X-Internal-Token": INTERNAL_TOKEN}


async def get(path: str, params: dict[str, Any] | None = None) -> dict[str, Any]:
    """GET 内网接口，返回解包后的 data。"""
    url = f"{JAVA_BASE_URL}{path}"
    # 过滤掉 None 值，避免拼出 ?courseId=None
    clean = {k: v for k, v in (params or {}).items() if v is not None}
    try:
        async with httpx.AsyncClient(timeout=TIMEOUT) as client:
            resp = await client.get(url, params=clean, headers=_headers())
            if resp.status_code != 200:
                raise UpstreamError(f"HTTP {resp.status_code}: {resp.text[:300]}")
            return _unwrap(resp.json())
    except httpx.HTTPError as e:
        raise UpstreamError(f"请求 {url} 失败: {e}") from e


async def post(path: str, body: dict[str, Any]) -> dict[str, Any]:
    """POST 内网接口，返回解包后的 data。"""
    url = f"{JAVA_BASE_URL}{path}"
    headers = {**_headers(), "Content-Type": "application/json"}
    try:
        async with httpx.AsyncClient(timeout=TIMEOUT) as client:
            resp = await client.post(url, json=body, headers=headers)
            if resp.status_code not in (200, 201, 202):
                raise UpstreamError(f"HTTP {resp.status_code}: {resp.text[:300]}")
            return _unwrap(resp.json())
    except httpx.HTTPError as e:
        raise UpstreamError(f"请求 {url} 失败: {e}") from e


async def patch(path: str, body: dict[str, Any]) -> dict[str, Any]:
    """PATCH 内网接口，返回解包后的 data。

    批改走 PATCH 而不是 PUT：只写"分数"这一个子属性，
    不回传 student 的 content——教师浏览器不该成为改动学生原文的通道。
    """
    url = f"{JAVA_BASE_URL}{path}"
    headers = {**_headers(), "Content-Type": "application/json"}
    try:
        async with httpx.AsyncClient(timeout=TIMEOUT) as client:
            resp = await client.patch(url, json=body, headers=headers)
            if resp.status_code != 200:
                raise UpstreamError(f"HTTP {resp.status_code}: {resp.text[:300]}")
            return _unwrap(resp.json())
    except httpx.HTTPError as e:
        raise UpstreamError(f"请求 {url} 失败: {e}") from e



def _unwrap(payload: Any) -> dict[str, Any]:
    """拆掉 ApiResponse 信封，返回 data。

    Java 侧统一返回 {"code":"OK","data":{...}}，
    工具层只关心 data，不该到处解包。
    """
    if not isinstance(payload, dict):
        raise UpstreamError(f"响应不是 JSON 对象: {payload!r}")
    code = payload.get("code")
    if code is not None and code != "OK":
        raise UpstreamError(f"上游返回错误码 {code}: {payload.get('message')}")
    data = payload.get("data")
    if data is None:
        raise UpstreamError("响应缺少 data 字段")
    return data if isinstance(data, dict) else {"value": data}
