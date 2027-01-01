param([switch]$Test)
$ErrorActionPreference = 'Stop'
$root = (Resolve-Path "$PSScriptRoot\..\..").Path
$dir = if ($Test) { "$root\runtime\workbuddy-test" } else { "$root\runtime\workbuddy-demo" }
$port = if ($Test) { 18403 } else { 18303 }
$python = (Get-Item -LiteralPath "$root\pulseflow-agent\.venv\Scripts\python.exe").FullName
$tokenFile = (Get-Item -LiteralPath "$dir\mcp.token").FullName

# Python gives the same two-space indentation on Windows PowerShell and PowerShell 7.
@'
import json, sys
from pathlib import Path
path, port, python = sys.argv[1:]
config = {
    "mcpServers": {
        "pulseflow": {
            "command": python,
            "args": ["-I", "-m", "pulseflow_agent.mcp_server"],
            "env": {
                "PULSEFLOW_MCP_URL": "http://127.0.0.1:" + port,
                "PULSEFLOW_MCP_TOKEN_FILE": path,
            }
        }
    }
}
Path(path).with_name("mcp.json").write_text(json.dumps(config, indent=2) + "\n", encoding="utf-8")
'@ | & $python -I - $tokenFile $port $python
if ($LASTEXITCODE -ne 0) { throw 'Could not export MCP configuration.' }
Write-Host "WorkBuddy MCP export  $dir\mcp.json"
