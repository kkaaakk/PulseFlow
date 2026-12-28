"""Local stdio adapter. Keep the Java credential outside the MCP client."""
import logging
import os
import re
from datetime import datetime, timedelta, timezone
from pathlib import Path

import httpx
from mcp.server.fastmcp import FastMCP

app = FastMCP("pulseflow")
log = logging.getLogger("pulseflow.audit")
URL = "http://127.0.0.1:{}/internal/v1/agent-tools/metrics/query"


@app.tool()
def previous_week_clickers() -> dict[str, int | str]:
    """查询上海时区上一完整自然周全平台营销去重点击人数。无活动筛选，不代表订单或增量。"""
    status = "configuration_error"
    try:
        token = Path(__file__).with_name(".java-token").read_text().strip()
        if not token:
            raise ValueError
        port = int(os.environ["PULSEFLOW_LOCAL_PORT"])
        now = datetime.now(timezone(timedelta(hours=8)))
        end = now.replace(hour=0, minute=0, second=0, microsecond=0) - timedelta(days=now.weekday())
        window = {"fromInclusive": (end - timedelta(days=7)).isoformat(),
                  "toExclusive": end.isoformat()}
        status = "upstream_error"
        response = httpx.post(URL.format(port), trust_env=False, timeout=5,
                              headers={"X-PulseFlow-Agent-Token": token},
                              json={"metric": "CLICKS", "timeRange": window,
                                    "filters": [], "dimensions": [], "rowLimit": 1})
        if response.status_code in (401, 403):
            status = "unauthorized"
        response.raise_for_status()
        status = "invalid_response"
        data = response.json()
        row, = data["rows"]
        value = row["value"]
        if isinstance(value, str) and re.fullmatch(r"[0-9]{1,16}([.]0+)?", value):
            value = int(value.split(".")[0])
        if (data["metric"] != "CLICKS" or data["dimensions"] != []
                or row["dimensions"] != {} or data["metadata"]["warnings"] != []
                or type(value) not in (int, float) or not 0 <= value <= 2**53
                or int(value) != value):
            raise ValueError
        status = "ok"
        return {**window, "uniqueClickers": int(value)}
    except (OSError, KeyError, TypeError, ValueError, httpx.HTTPError):
        raise RuntimeError(status) from None
    finally:
        log.warning("tool=previous_week_clickers status=%s", status)


if __name__ == "__main__":
    app.run(transport="stdio")
