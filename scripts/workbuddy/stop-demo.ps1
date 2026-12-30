param([switch]$Test)
$ErrorActionPreference = 'Stop'
$options = @()
if ($Test) { $options += '--test' }
& "$PSScriptRoot\..\..\pulseflow-agent\.venv\Scripts\python.exe" "$PSScriptRoot\demo.py" stop @options
if ($LASTEXITCODE -ne 0) { throw 'Could not stop this demo. Check Docker Desktop and retry.' }
Write-Host 'Demo stopped. Volumes and credentials retained.'
