"""Run with python -I -m pulseflow_agent.mcp_server."""

import asyncio
import logging
import sys

from .server import run

if __name__ == "__main__":
    # Library diagnostics can contain URLs, tool names, validation input or tracebacks.
    # Only the explicit, allowlisted audit records are sent to stderr.
    logging.disable(logging.CRITICAL)
    try:
        asyncio.run(run())
    except KeyboardInterrupt:
        pass
    except Exception:
        print("mcp_server_unavailable", file=sys.stderr)
        sys.exit(1)
