param(
    [Parameter(Mandatory = $true)][string]$Output,
    [switch]$Offline
)

$ErrorActionPreference = 'Stop'
$repo = (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path
$dest = [System.IO.Path]::GetFullPath($Output)
$classpath = Join-Path $dest 'classpath'
$classes = Join-Path $dest 'classes'
New-Item -ItemType Directory -Force -Path $dest,$classpath,$classes | Out-Null

Push-Location (Join-Path $repo 'pulseflow')
try {
    $maven = @('-B', '-ntp', '-DskipTests', 'clean', 'package')
    if ($Offline) { $maven = @('-o') + $maven }
    mvn @maven *> (Join-Path $dest 'build.log')
    if ($LASTEXITCODE -ne 0) { throw "Maven failed. See $dest/build.log" }
    Copy-Item -LiteralPath 'pulseflow-boot/target/pulseflow-boot-1.0.0-SNAPSHOT.jar' -Destination "$dest/app.jar"
} finally {
    Pop-Location
}

Push-Location $classpath
try {
    jar xf "$dest/app.jar" BOOT-INF
    if ($LASTEXITCODE -ne 0) { throw 'Could not extract the compile classpath' }
    $separator = [System.IO.Path]::PathSeparator
    $cp = "${classpath}/BOOT-INF/classes${separator}${classpath}/BOOT-INF/lib/*"
    javac -encoding UTF-8 -parameters -cp $cp -d $classes "$PSScriptRoot/BenchMain.java" "$PSScriptRoot/CampaignRead.java"
    if ($LASTEXITCODE -ne 0) { throw 'Benchmark compilation failed' }
} finally {
    Pop-Location
}
