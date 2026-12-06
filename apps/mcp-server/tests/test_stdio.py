"""The installed command over stdio, as Claude Desktop or Claude Code start it."""

from __future__ import annotations

import os
import sys

from conftest import run
from mcp import Client, StdioServerParameters


def test_the_command_serves_the_tools_over_stdio(tmp_path):
    env = {
        **os.environ,
        # nothing listens on port 9: the tool call fails cleanly, and no real service is contacted
        "TEAMBRAIN_API_URL": "http://127.0.0.1:9",
        "TEAMBRAIN_TOKEN": "scripted-token",
        "TEAMBRAIN_MCP_CREDENTIALS": str(tmp_path / "credentials.json"),
    }
    params = StdioServerParameters(command=sys.executable, args=["-m", "teambrain_mcp"], env=env)

    async def go():
        async with Client(params) as client:
            tools = await client.list_tools()
            result = await client.call_tool("search", {"query": "kafka"})
        return [t.name for t in tools.tools], result

    names, result = run(go())
    assert sorted(names) == ["ask", "explore_entity", "find_experts", "get_document", "search"]
    assert result.is_error and "Can't reach TeamBrain at http://127.0.0.1:9" in result.content[0].text
