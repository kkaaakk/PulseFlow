param([switch]$Test)
$ErrorActionPreference = 'Stop'
$root = (Resolve-Path "$PSScriptRoot\..\..").Path
$dir = if ($Test) { "$root\runtime\workbuddy-test" } else { "$root\runtime\workbuddy-demo" }
$port = if ($Test) { 18403 } else { 18303 }
$python = (Get-Item -LiteralPath "$root\pulseflow-agent\.venv\Scripts\python.exe").FullName
$tokenFile = (Get-Item -LiteralPath "$dir\mcp.token").FullName

# Keep this export separate from the user's project and global configurations.
$config = @{
    mcpServers = @{
        pulseflow = @{
            command = $python
            args = @('-I', '-m', 'pulseflow_agent.mcp_server')
            env = @{
                PULSEFLOW_MCP_URL = "http://127.0.0.1:$port"
                PULSEFLOW_MCP_TOKEN_FILE = $tokenFile
            }
        }
    }
}
[IO.File]::WriteAllText("$dir\mcp.json", ($config | ConvertTo-Json -Depth 6), [Text.UTF8Encoding]::new($false))
Write-Host "WorkBuddy MCP export  $dir\mcp.json"
