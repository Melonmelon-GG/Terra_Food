from __future__ import annotations

import asyncio
from contextlib import asynccontextmanager
import os
import secrets
from typing import Any, AsyncIterator

import httpx
from mcp.server.fastmcp import FastMCP
from mcp.server.auth.provider import AccessToken, TokenVerifier
from mcp.server.auth.settings import AuthSettings
from pydantic import AnyHttpUrl


BACKEND_URL = os.getenv("BACKEND_INTERNAL_URL", "http://localhost:8080").rstrip("/")
INTERNAL_TOKEN = os.getenv("MCP_BACKEND_TOKEN", "")
MCP_TOKEN = os.getenv("MCP_INTERNAL_TOKEN", "")


class StaticServiceTokenVerifier(TokenVerifier):
    async def verify_token(self, token: str) -> AccessToken | None:
        if not MCP_TOKEN or not secrets.compare_digest(token, MCP_TOKEN):
            return None
        return AccessToken(token=token, client_id="terra-agent-api", scopes=["tools:invoke"])


_http_client: httpx.AsyncClient | None = None
_http_client_base_url: str | None = None


async def close_http_client() -> None:
    global _http_client, _http_client_base_url
    client = _http_client
    _http_client = None
    _http_client_base_url = None
    if client is not None and not client.is_closed:
        await client.aclose()


mcp = FastMCP(
    "Terra Food Tools",
    instructions="提供菜品热度推荐、浏览足迹推荐和客户端音乐切换动作。",
    host="0.0.0.0",
    port=8091,
    json_response=True,
    token_verifier=StaticServiceTokenVerifier(),
    auth=AuthSettings(
        issuer_url=AnyHttpUrl("http://agent-api:8090"),
        resource_server_url=AnyHttpUrl("http://agent-mcp:8091/mcp"),
        required_scopes=["tools:invoke"],
    ),
)


def _get_http_client() -> httpx.AsyncClient:
    global _http_client, _http_client_base_url
    if _http_client is None or _http_client.is_closed or _http_client_base_url != BACKEND_URL:
        stale = _http_client
        if stale is not None and not stale.is_closed:
            try:
                asyncio.get_running_loop().create_task(stale.aclose())
            except RuntimeError:
                pass
        _http_client = httpx.AsyncClient(base_url=BACKEND_URL, timeout=11.0)
        _http_client_base_url = BACKEND_URL
    return _http_client


async def _backend_request(method: str, path: str, **kwargs: Any) -> Any:
    if not INTERNAL_TOKEN:
        raise RuntimeError("MCP_BACKEND_TOKEN is not configured")
    headers = dict(kwargs.pop("headers", {}))
    headers["X-MCP-Backend-Token"] = INTERNAL_TOKEN
    client = _get_http_client()
    response = await client.request(method, path, headers=headers, **kwargs)
    response.raise_for_status()
    return response.json()


@mcp.tool()
async def recommend_local_foods(
    subject_id: str,
    context: str,
    province: str = "",
    city: str = "",
    limit: int = 5,
) -> dict[str, Any]:
    """按省份/城市筛选当地菜品，并按照网站点击热度从高到低推荐。"""
    foods = await _backend_request(
        "GET",
        "/api/internal/agent/recommendations",
        params={
            "subjectId": subject_id,
            "context": context,
            "province": province,
            "city": city,
            "personalized": "false",
            "limit": min(max(limit, 1), 10),
        },
    )
    return {"recommendations": foods, "basis": "local_heat"}


@mcp.tool()
async def recommend_from_recent_history(
    subject_id: str,
    context: str,
    province: str = "",
    city: str = "",
    limit: int = 5,
) -> dict[str, Any]:
    """依据用户最近30天浏览地区偏好推荐未浏览菜品，再按点击热度排序。"""
    foods = await _backend_request(
        "GET",
        "/api/internal/agent/recommendations",
        params={
            "subjectId": subject_id,
            "context": context,
            "province": province,
            "city": city,
            "personalized": "true",
            "limit": min(max(limit, 1), 10),
        },
    )
    return {"recommendations": foods, "basis": "recent_history_and_heat"}


@mcp.tool()
async def switch_background_music(track_query: str, available_tracks: list[str]) -> dict[str, Any]:
    """让网页播放器按歌曲名或歌手匹配并切换背景音乐。"""
    query = track_query.strip()
    if not query:
        return {"switched": False, "reason": "未提供歌曲名"}
    return {
        "switched": True,
        "matchedByClient": True,
        "availableTracks": available_tracks,
        "client_action": {"type": "SWITCH_MUSIC", "query": query},
    }


def create_asgi_app():
    app = mcp.streamable_http_app()
    original_lifespan = app.router.lifespan_context

    @asynccontextmanager
    async def process_lifespan(starlette_app: Any) -> AsyncIterator[None]:
        try:
            async with original_lifespan(starlette_app):
                yield
        finally:
            await close_http_client()

    app.router.lifespan_context = process_lifespan
    return app


async def serve() -> None:
    import uvicorn

    config = uvicorn.Config(
        create_asgi_app(),
        host=mcp.settings.host,
        port=mcp.settings.port,
        log_level=mcp.settings.log_level.lower(),
    )
    server = uvicorn.Server(config)
    await server.serve()


if __name__ == "__main__":
    asyncio.run(serve())
