"""Exercise real MCP stdio against a simulated internal Java endpoint."""
import asyncio
import json
import shutil
import sys
import tempfile
import threading
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path

from mcp import ClientSession, StdioServerParameters
from mcp.client.stdio import stdio_client


class Handler(BaseHTTPRequestHandler):
    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        assert self.path == "/internal/v1/agent-tools/metrics/query"
        assert body["metric"] == "CLICKS" and body["dimensions"] == body["filters"] == []
        self.send_response(200 if self.headers.get("X-PulseFlow-Agent-Token") == "dummy" else 401)
        self.end_headers()
        self.wfile.write(json.dumps(dict(metric="CLICKS", dimensions=[], metadata=dict(warnings=[]),
                                        rows=[dict(dimensions={}, value=self.server.value,
                                                   userId="PRIVATE")])).encode())


async def run():
    with tempfile.TemporaryDirectory() as tmp, HTTPServer(("127.0.0.1", 0), Handler) as api:
        path = shutil.copy(Path(__file__).with_name("server.py"), tmp)
        threading.Thread(target=api.serve_forever, daemon=True).start()
        params = StdioServerParameters(command=sys.executable, args=[path],
                                       env={"PULSEFLOW_LOCAL_PORT": str(api.server_port)})
        async with stdio_client(params) as streams, ClientSession(*streams) as client:
            await client.initialize()
            name = "previous_week_clickers"
            assert [t.name for t in (await client.list_tools()).tools] == [name]
            for token, api.value, error in [("dummy", 42, False), ("dummy", "42.00", False), ("bad", 42, True),
                                            ("dummy", "PRIVATE", True)]:
                Path(tmp, ".java-token").write_text(token)
                result = await client.call_tool(name, {})
                assert result.isError == error and "PRIVATE" not in str(result)
                if not error:
                    assert result.structuredContent["uniqueClickers"] == 42
        api.shutdown()
        print("PASS")


asyncio.run(run())
