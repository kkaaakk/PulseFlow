param(
    [Parameter(Mandatory=$true)][string]$Output,
    [switch]$Offline
)

$ErrorActionPreference = 'Stop'
$repo = (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path
$dest = [System.IO.Path]::GetFullPath($Output)
New-Item -ItemType Directory -Force -Path $dest | Out-Null

Push-Location $repo
try {
    foreach ($ref in @('76a0487','b82cc17')) {
        $snapshot = Join-Path $dest $ref
        New-Item -ItemType Directory -Path $snapshot | Out-Null
        git archive --format=zip "--output=$snapshot/source.zip" $ref pulseflow
        if ($LASTEXITCODE -ne 0) { throw "git archive failed for $ref" }
        Expand-Archive "$snapshot/source.zip" "$snapshot/source"
        Push-Location "$snapshot/source/pulseflow"
        try {
            $maven = @('-B','-ntp','-Dmaven.test.skip=true','package')
            if ($Offline) { $maven = @('-o') + $maven }
            mvn @maven *> "$snapshot/build.log"
            if ($LASTEXITCODE -ne 0) { throw "Maven failed. See $snapshot/build.log" }
            $hash = Get-FileHash 'pulseflow-boot/target/pulseflow-boot-1.0.0-SNAPSHOT.jar'
            $hash.Hash.ToLowerInvariant() | Set-Content "$snapshot/jar.sha256" -Encoding ascii
        } finally {
            Pop-Location
        }
    }
    $jar = Join-Path $dest '76a0487/source/pulseflow/pulseflow-boot/target/pulseflow-boot-1.0.0-SNAPSHOT.jar'
    $classpath = Join-Path $dest 'classpath'
    $harness = Join-Path $dest 'harness'
    New-Item -ItemType Directory -Path $classpath,$harness | Out-Null
    Push-Location $classpath
    try {
        jar xf $jar BOOT-INF
        if ($LASTEXITCODE -ne 0) { throw 'Could not extract the compile classpath' }
    } finally {
        Pop-Location
    }
    javac -encoding UTF-8 -cp "$classpath/BOOT-INF/classes;$classpath/BOOT-INF/lib/*" -d $harness `
        "$PSScriptRoot/Bench.java" "$PSScriptRoot/CacheChecks.java"
    if ($LASTEXITCODE -ne 0) { throw 'Harness compilation failed' }
} finally {
    Pop-Location
}
