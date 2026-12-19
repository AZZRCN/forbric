#requires -Version 5.1
<#
.SYNOPSIS
    Package the framework-neutral modules into a jar for platform projects.

.DESCRIPTION
    The platform/* Gradle projects link real loaders, so they must NOT be compiled
    by forbric/scripts/build.ps1 (plain javac, zero dependencies). They consume the
    neutral modules through this jar instead.

    Only the packages listed in -Packages are included. In particular the indexer
    is excluded: it uses com.sun.source and has no business on a game classpath.

    Keep this file ASCII-only (Windows PowerShell 5.1 reads .ps1 as ANSI unless a
    UTF-8 BOM is present).

.PARAMETER Packages
    Slash-separated package prefixes to include. Defaults to core and adapter.

.PARAMETER Out
    Output jar path. Defaults to <project>/build/forbric-neutral.jar.
#>
param(
    [string[]]$Packages = @('dev/forbric/core', 'dev/forbric/json', 'dev/forbric/adapter', 'dev/forbric/descriptor'),
    [string]$Out = ''
)

$ErrorActionPreference = 'Stop'

$projectRoot = Split-Path -Parent $PSScriptRoot
$classesDir = Join-Path $projectRoot 'build/classes'
if (-not $Out) {
    $Out = Join-Path $projectRoot 'build/forbric-neutral.jar'
}

if (-not (Test-Path $classesDir)) {
    throw "Compiled classes not found: $classesDir. Run forbric\scripts\build.cmd first."
}

# Locate a jar tool: prefer a JDK 25 install, fall back to whatever JDK is present.
$jarExe = $null
foreach ($candidate in @(
        'C:\Program Files\Java\jdk-25.0.4.1\bin\jar.exe',
        'C:\Program Files\Java\jdk-27\bin\jar.exe')) {
    if (Test-Path $candidate) { $jarExe = $candidate; break }
}
if (-not $jarExe) {
    $cmd = Get-Command jar -ErrorAction SilentlyContinue
    if ($cmd) { $jarExe = $cmd.Source }
}
if (-not $jarExe) {
    throw 'No jar tool found (looked for JDK 25/27 and PATH).'
}

# Stage only the requested packages.
$stage = Join-Path $projectRoot 'build/neutral-stage'
if (Test-Path $stage) { Remove-Item -Recurse -Force $stage }
New-Item -ItemType Directory -Force -Path $stage | Out-Null

$included = 0
foreach ($pkg in $Packages) {
    $src = Join-Path $classesDir ($pkg -replace '/', '\')
    if (-not (Test-Path $src)) {
        Write-Host "  skip (absent): $pkg" -ForegroundColor Yellow
        continue
    }
    $dst = Join-Path $stage ($pkg -replace '/', '\')
    New-Item -ItemType Directory -Force -Path (Split-Path -Parent $dst) | Out-Null
    Copy-Item -Recurse -Force $src $dst
    $n = @(Get-ChildItem $dst -Recurse -File).Count
    $included += $n
    Write-Host ("  {0,-24} {1} file(s)" -f $pkg, $n)
}

if ($included -eq 0) {
    throw 'Nothing staged; refusing to write an empty jar.'
}

if (Test-Path $Out) { Remove-Item $Out -Force }
Push-Location $stage
try {
    & $jarExe --create --file $Out .
    $code = $LASTEXITCODE
} finally {
    Pop-Location
}
if ($code -ne 0) {
    throw "jar failed with exit code $code"
}

Write-Host ("wrote {0}  ({1:N0} KB, {2} class file(s))" -f $Out, ((Get-Item $Out).Length / 1KB), $included) -ForegroundColor Green
