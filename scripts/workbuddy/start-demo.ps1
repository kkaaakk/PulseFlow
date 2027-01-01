[CmdletBinding()]
param([switch]$Test)
$ErrorActionPreference = 'Stop'
$root = (Resolve-Path "$PSScriptRoot\..\..").Path
$dir = if ($Test) { "$root\runtime\workbuddy-test" } else { "$root\runtime\workbuddy-demo" }
$port = if ($Test) { 18404 } else { 18304 }
$options = @()
$flag = ''
if ($Test) { $options += '--test'; $flag = ' -Test' }

foreach ($tool in 'docker', 'java', 'mvn.cmd', 'node', 'npm.cmd', 'uv') {
    if (-not (Get-Command $tool -ErrorAction SilentlyContinue)) { throw "Install $tool and reopen PowerShell." }
}
docker info --format '{{.ServerVersion}}'
if ($LASTEXITCODE -ne 0) { throw 'Start Docker Desktop with Linux containers.' }
docker compose version
if ($LASTEXITCODE -ne 0) { throw 'Install Docker Compose 2.24.4 or later.' }
New-Item -ItemType Directory -Path $dir -Force | Out-Null
$sid = [Security.Principal.WindowsIdentity]::GetCurrent().User.Value
icacls.exe $dir /inheritance:r /grant:r ("*" + $sid + ":(OI)(CI)F") | Out-Null
if ($LASTEXITCODE -ne 0) { throw "Could not protect $dir. Use a local NTFS workspace." }

Write-Host 'Preparing locked Python 3.11 environment'
uv sync --project "$root\pulseflow-agent" --locked --python 3.11
if ($LASTEXITCODE -ne 0) { throw 'uv sync failed. Check Python 3.11 and package registry connectivity.' }
$python = "$root\pulseflow-agent\.venv\Scripts\python.exe"
Write-Host 'Building Java and web console'
Push-Location "$root\pulseflow"
try {
    mvn.cmd -q -DskipTests package
    if ($LASTEXITCODE -ne 0) { throw 'Maven package failed. Check JDK 17 and Maven dependencies.' }
} finally { Pop-Location }
Push-Location "$root\pulseflow-web"
$oldDemo = $env:VITE_DEMO_MODE
$oldApi = $env:VITE_API_BASE_URL
try {
    $hash = (Get-FileHash package-lock.json).Hash
    $stamp = 'node_modules\.workbuddy-lock'
    if (-not (Test-Path -LiteralPath $stamp) -or (Get-Content $stamp) -ne $hash) {
        npm.cmd ci --no-audit --no-fund
        if ($LASTEXITCODE -ne 0) { throw 'npm ci failed. Check Node version, registry and locked files.' }
        Set-Content -LiteralPath $stamp -Value $hash
    }
    $env:VITE_DEMO_MODE = 'false'
    $env:VITE_API_BASE_URL = '/api'
    npm.cmd run build -- --mode workbuddy --outDir "$dir\web" --emptyOutDir
    if ($LASTEXITCODE -ne 0) { throw 'Web build failed. Check Node and npm errors above.' }
} finally {
    $env:VITE_DEMO_MODE = $oldDemo
    $env:VITE_API_BASE_URL = $oldApi
    Pop-Location
}

& "$PSScriptRoot\build-skill.ps1"
& $python "$PSScriptRoot\demo.py" start @options
if ($LASTEXITCODE -ne 0) { throw "Docker startup failed. Check port conflicts and $dir\compose.log" }
& $python "$PSScriptRoot\seed.py" @options
if ($LASTEXITCODE -ne 0) { throw "Synthetic fixture failed. Check migrations and $dir\compose.log" }
& "$PSScriptRoot\generate-config.ps1" -Test:$Test
& "$PSScriptRoot\check-demo.ps1" -Test:$Test
Write-Host @"
PulseFlow synthetic demo ready. Initial client is read-only.
Manage scopes as admin in System > MCP clients. Existing grants are preserved.
Web console             http://127.0.0.1:$port/campaigns
Operator and admin      $dir\accounts.json
MCP (import manually)   $dir\mcp.json
Skill folder            $root\runtime\skills\pulseflow-marketing
Skill zip               $root\runtime\skills\pulseflow-marketing.zip
SQL results             $dir\summary.json
Docker logs             $dir\compose.log
Check                   & "$PSScriptRoot\check-demo.ps1"$flag
Stop, retain data       & "$PSScriptRoot\stop-demo.ps1"$flag
Load MCP and Skill in WorkBuddy yourself. Restart this script after Shanghai midnight.
"@
