"""上游 Java 服务客户端。

所有工具最终都通过这里调 Java 的内网接口，统一带 X-Internal-Token。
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


async def get(path: str, params: dict[str, Any] | None = None) -> dict[str, Any]:
    """GET 内网接口。"""
    url = f"{JAVA_BASE_URL}{path}"
    headers = {"X-Internal-Token": INTERNAL_TOKEN}
    try:
        async with httpx.AsyncClient(timeout=TIMEOUT) as client:
            resp = await client.get(url, params=params, headers=headers)
            if resp.status_code != 200:
                raise UpstreamError(f"HTTP {resp.status_code}: {resp.text[:300]}")
            return resp.json()
    except httpx.HTTPError as e:
        raise UpstreamError(f"请求 {url} 失败: {e}") from e


async def post(path: str, body: dict[str, Any]) -> dict[str, Any]:
    """POST 内网接口。"""
    url = f"{JAVA_BASE_URL}{path}"
    headers = {"X-Internal-Token": INTERNAL_TOKEN, "Content-Type": "application/json"}
    try:
        async with httpx.AsyncClient(timeout=TIMEOUT) as client:
            resp = await client.post(url, json=body, headers=headers)
            if resp.status_code not in (200, 201, 202):
                raise UpstreamError(f"HTTP {resp.status_code}: {resp.text[:300]}")
            return resp.json()
    except httpx.HTTPError as e:
        raise UpstreamError(f"请求 {url} 失败: {e}") from e
