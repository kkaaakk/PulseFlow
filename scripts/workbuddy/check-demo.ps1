param([switch]$Test)
$ErrorActionPreference = 'Stop'
$options = @()
if ($Test) { $options += '--test' }
$python = "$PSScriptRoot\..\..\pulseflow-agent\.venv\Scripts\python.exe"
& $python "$PSScriptRoot\demo.py" check @options
if ($LASTEXITCODE -ne 0) { throw 'Check Docker Desktop and run start-demo.ps1 again.' }
& "$PSScriptRoot\build-skill.ps1" -Check
& $python "$PSScriptRoot\verify.py" @options
if ($LASTEXITCODE -ne 0) { throw 'MCP check failed. Check Java and rerun start-demo.ps1 to refresh the data.' }
Write-Host 'PASS Web, Java, MCP stdio and Skill'
