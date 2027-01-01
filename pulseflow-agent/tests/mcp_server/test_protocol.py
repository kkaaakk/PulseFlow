"""Exercise the actual stdio transport from an unrelated directory against a local HTTP stub."""

import asyncio
import json
import sys
from collections.abc import Iterator
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
from secrets import token_hex
from threading import Thread
from uuid import UUID, uuid4

import pytest
from mcp import ClientSession, StdioServerParameters
from mcp.client.stdio import stdio_client

from pulseflow_agent.mcp_server.server import WRITE

PERIOD = {
    "fromInclusive": "2026-12-14T00:00:00+08:00",
    "toExclusive": "2026-12-21T00:00:00+08:00",
}
QUERY = {"timeRange": PERIOD, "metric": "CLICKS"}
TOKEN = token_hex(32)
PRIVATE = "private-sentinel@example.com"


class Handler(BaseHTTPRequestHandler):
    def do_POST(self) -> None:
        assert self.path == "/external/v1/mcp/metrics/query"
        assert "X-PulseFlow-Agent-Token" not in self.headers
        assert "X-PulseFlow-Read-Scope" not in self.headers
        UUID(self.headers["X-MCP-Trace-Id"])
        args = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        response = {
            **QUERY,
            "metadata": {
                "source": "campaign-facts",
                "queryId": str(uuid4()),
                "generatedAt": PERIOD["toExclusive"],
                "dataVersion": None,
                "warnings": [],
            },
            "dimensions": [],
            "sampleSize": 2,
            "rows": [{"dimensions": {}, "value": 2, "sampleSize": 2}],
        }
        if args["metric"] == "SENT":
            response.update(userId=PRIVATE)
        if self.headers.get("X-MCP-Token") != TOKEN:
            self.send_error(401, PRIVATE)
            return
        self.send_response(200)
        self.end_headers()
        self.wfile.write(json.dumps(response).encode())


@pytest.fixture
def api() -> Iterator[HTTPServer]:
    with HTTPServer(("127.0.0.1", 0), Handler) as api:
        thread = Thread(target=api.serve_forever, daemon=True)
        thread.start()
        try:
            yield api
        finally:
            api.shutdown()
            thread.join()


async def test_real_sdk_stdio(api: HTTPServer, tmp_path: Path) -> None:
    credential = tmp_path / "受限 token"
    log = tmp_path / "audit"
    params = StdioServerParameters(
        command=sys.executable,
        args=["-I", "-m", "pulseflow_agent.mcp_server"],
        cwd=tmp_path,
        env={
            "PULSEFLOW_MCP_URL": f"http://127.0.0.1:{api.server_port}",
            "PULSEFLOW_MCP_TOKEN_FILE": str(credential),
            "PULSEFLOW_AGENT_ENV": "production",
            "PULSEFLOW_AGENT_INTERNAL_TOKEN": PRIVATE,
        },
    )
    with log.open("w") as stderr:
        async with (
            stdio_client(params, errlog=stderr) as (reader, writer),
            ClientSession(reader, writer) as session,
        ):
            assert (await session.initialize()).serverInfo.name == "pulseflow"
            tools = (await session.list_tools()).tools
            assert len(tools) == 8 and {t.name for t in tools} == {
                "query_metrics",
                "compare_metrics",
                "breakdown_metrics",
                "estimate_audience",
                "lookup_campaign",
                "get_campaign",
                "create_campaign_draft",
                "review_campaign",
            }
            for tool in tools:
                assert tool.inputSchema["additionalProperties"] is False
                assert tool.outputSchema and tool.outputSchema["additionalProperties"] is False
                assert tool.annotations and tool.annotations.readOnlyHint == (tool.name != WRITE)
            assert (await session.call_tool("query_metrics", QUERY)).isError
            credential.write_text(token_hex(32))
            assert (await session.call_tool("query_metrics", QUERY)).isError
            credential.write_text(TOKEN)
            invalid_cases: list[dict[str, object]] = [
                {},
                {**QUERY, "metric": PRIVATE},
                {**QUERY, "userId": PRIVATE},
                {**QUERY, "rowLimit": 21},
                {**QUERY, "rowLimit": True},
                {**QUERY, "timeRange": {**PERIOD, "toExclusive": PERIOD["fromInclusive"]}},
                {**QUERY, "timeRange": {**PERIOD, "toExclusive": "2027-02-14T12:00:00+08:00"}},
                {**QUERY, "timeRange": {**PERIOD, "toExclusive": "2026-12-17T12:00:00Z"}},
                {**QUERY, "metric": "SENT"},
            ]
            for invalid in invalid_cases:
                error = await session.call_tool("query_metrics", invalid)
                assert error.isError and PRIVATE not in str(error) and TOKEN not in str(error)
            for unknown in ["approve_campaign", "execute_campaign", "send_message", PRIVATE]:
                assert (await session.call_tool(unknown, {})).isError
            invalid_dsl = await session.call_tool(
                "estimate_audience", {"audience": {"logic": "OR", "conditions": []}}
            )
            assert invalid_dsl.isError
            result = await session.call_tool("query_metrics", QUERY)
            assert not result.isError and result.structuredContent
            assert float(result.structuredContent["rows"][0]["value"]) == 2
            query_id = result.structuredContent["metadata"]["queryId"]
    content = log.read_text()
    assert all(key not in content for key in (TOKEN, PRIVATE, "Traceback", "CLICKS", "userId"))
    records = [json.loads(line) for line in content.splitlines()]
    assert records[0]["result"] == "configuration_error"
    assert records[1]["result"] == "unauthorized"
    assert records[-1]["result"] == "ok"
    assert records[-1]["queryId"] == query_id != records[-1]["traceId"]
    assert all(UUID(record["traceId"]) and record["elapsedMs"] >= 0 for record in records)


async def test_stdout_is_only_json_rpc_and_eof_is_clean(tmp_path: Path) -> None:
    # A tolerant client could ignore unrelated startup output. Inspect the wire directly.
    request = {
        "jsonrpc": "2.0",
        "id": 1,
        "method": "initialize",
        "params": {
            "protocolVersion": "2025-11-25",
            "capabilities": {},
            "clientInfo": {"name": "protocol-test", "version": "1"},
        },
    }
    process = await asyncio.create_subprocess_exec(
        sys.executable,
        "-I",
        "-m",
        "pulseflow_agent.mcp_server",
        cwd=tmp_path,
        stdin=asyncio.subprocess.PIPE,
        stdout=asyncio.subprocess.PIPE,
        stderr=asyncio.subprocess.PIPE,
    )
    try:
        assert process.stdin and process.stdout
        process.stdin.write((json.dumps(request) + "\n").encode())
        await process.stdin.drain()
        response = json.loads(await asyncio.wait_for(process.stdout.readline(), timeout=45))
        process.stdin.close()
        out, err = await asyncio.wait_for(process.communicate(), timeout=15)
        assert process.returncode == 0 and out == b"" and b"Traceback" not in err
    finally:
        if process.returncode is None:
            process.kill()
            await process.wait()
    assert response["jsonrpc"] == "2.0" and response["id"] == 1
    assert response["result"]["serverInfo"]["name"] == "pulseflow"
