param([switch]$Test)
$ErrorActionPreference = 'Stop'
$options = @()
if ($Test) { $options += '--test' }
$python = "$PSScriptRoot\..\..\pulseflow-agent\.venv\Scripts\python.exe"
& $python "$PSScriptRoot\demo.py" check @options
if ($LASTEXITCODE -ne 0) { throw 'Check Docker Desktop and run start-demo.ps1 again.' }
& "$PSScriptRoot\build-skill.ps1" -Check
& $python "$PSScriptRoot\verify.py" @options
if ($LASTEXITCODE -ne 0) { throw 'MCP check needs all 3 read scopes. Check client status, expiry and local token. Restart after Shanghai midnight for fresh synthetic profiles.' }
Write-Host 'PASS Web, Java, MCP stdio and Skill'
