param([switch]$Check)
$ErrorActionPreference = 'Stop'
$root = (Resolve-Path "$PSScriptRoot\..\..").Path
$options = @()
if ($Check) { $options += '--check' }
& "$root\pulseflow-agent\.venv\Scripts\python.exe" -I -m pulseflow_agent.sop.workbuddy "$root\runtime\skills" @options
if ($LASTEXITCODE -ne 0) { throw "Skill build or verification failed. Run uv sync --locked in pulseflow-agent and check the SOP and tools." }
