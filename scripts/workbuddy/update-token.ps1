# Run only after creating or rotating a client. No secrets in history, argv or output.
[CmdletBinding()]
param([switch]$Test)
$ErrorActionPreference = 'Stop'
$root = (Resolve-Path "$PSScriptRoot\..\..").Path
$dir = if ($Test) { "$root\runtime\workbuddy-test" } else { "$root\runtime\workbuddy-demo" }
$port = if ($Test) { 18403 } else { 18303 }
$destination = Join-Path $dir 'mcp.token'
$temp = Join-Path $dir ([IO.Path]::GetRandomFileName())
$secret = Read-Host "Paste the new MCP credential for $dir (hidden)" -AsSecureString
$ptr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secret)
try {
    $value = [Runtime.InteropServices.Marshal]::PtrToStringBSTR($ptr).Trim()
    if ($value -cnotmatch '^[0-9a-f]{64}$') { throw 'Unexpected credential format.' }
    # Java authenticates before checking the requested scope. A scoped denial is valid.
    try {
        $reply = Invoke-WebRequest -UseBasicParsing -MaximumRedirection 0 -TimeoutSec 8 -Uri "http://127.0.0.1:$port/external/v1/mcp/campaigns/lookup?recent=true" -Headers @{'X-MCP-Token'=$value}
        if ($reply.StatusCode -ne 200) { throw 'Unexpected response' }
    } catch {
        if ([int]$_.Exception.Response.StatusCode -ne 403) {
            throw 'Credential not accepted. Check client status and server. File unchanged.'
        }
    }
    [IO.File]::WriteAllText($temp, $value, [Text.Encoding]::ASCII)
    if ([IO.File]::Exists($destination)) {
        [IO.File]::Replace($temp, $destination, [System.Management.Automation.Language.NullString]::Value)
    } else {
        [IO.File]::Move($temp, $destination)
    }
    Write-Host "Updated $destination. Clear the clipboard. The next tool call reads this file."
} finally {
    [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($ptr)
    $secret.Dispose()
    $value = $null
    if ([IO.File]::Exists($temp)) { [IO.File]::Delete($temp) }
}
