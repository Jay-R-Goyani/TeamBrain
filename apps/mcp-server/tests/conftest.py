"""Shared fixtures: settings pointing at fake hosts, a fake clock, and an in-process MCP client.

Every HTTP call goes through respx; an unexpected request fails the test, so these tests also
prove which hosts receive which credentials."""

from __future__ import annotations

import asyncio
from pathlib import Path

import httpx
import pytest
from mcp import Client

from teambrain_mcp.config import Settings

API = "https://teambrain.example.test"
ISSUER = "https://auth.example.test/realms/teambrain"
OIDC = f"{ISSUER}/protocol/openid-connect"
DISCOVERY = {
    "issuer": ISSUER,
    "device_authorization_endpoint": f"{OIDC}/auth/device",
    "token_endpoint": f"{OIDC}/token",
    "revocation_endpoint": f"{OIDC}/revoke",
}


def run(coro):
    return asyncio.run(coro)


@pytest.fixture
def settings(tmp_path: Path) -> Settings:
    return Settings.from_env(
        {
            "TEAMBRAIN_API_URL": API,
            "TEAMBRAIN_ISSUER": ISSUER,
            "TEAMBRAIN_MCP_CREDENTIALS": str(tmp_path / "config" / "credentials.json"),
        }
    )


class Clock:
    def __init__(self, now: float = 1_000_000.0):
        self.now = now

    def __call__(self) -> float:
        return self.now


@pytest.fixture
def clock() -> Clock:
    return Clock()


def http() -> httpx.AsyncClient:
    return httpx.AsyncClient(timeout=5)


async def call_tool(server, name: str, arguments: dict) -> tuple[bool, str]:
    """Calls a tool through the real MCP protocol (in-process client), as a desktop client would."""
    async with Client(server) as client:
        result = await client.call_tool(name, arguments)
    return result.is_error, "\n".join(c.text for c in result.content)
