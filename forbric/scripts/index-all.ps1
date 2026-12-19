#requires -Version 5.1
<#
.SYNOPSIS
    Run the Forbric interface indexer over every upstream loader tree, then
    validate the resulting records and write a coverage report.

.DESCRIPTION
    This is stage 1 of the work order in the baseline spec: turn the read-only
    upstream source trees into machine-readable ApiRecord JSON, validate it, and
    produce a report.

    The indexed trees are READ-ONLY. This script only reads them and writes its
    own output under <project>/data and <project>/build.

    Keep this file ASCII-only (PowerShell 5.1 reads .ps1 as ANSI/GBK without a
    BOM). Remember PowerShell variable names are case-insensitive.

.PARAMETER WorkspaceRoot
    Root containing the upstream clones. Defaults to the parent of the project.

.PARAMETER ClassesDir
    Directory holding the compiled indexer and records classes.
    Defaults to <project>/build/classes.

.PARAMETER OutDir
    Where the generated record JSON files go. Defaults to <project>/data/index.

.PARAMETER Only
    Comma-separated subset of target names to index (for example fabric-loader).

.PARAMETER SkipValidate
    Do not run the records validator/report afterwards.

.PARAMETER IncludeInternal
    Pass --include-internal to the indexer (keeps impl/internal/mixin symbols).
#>
param(
    [string]$WorkspaceRoot = '',
    [string]$ClassesDir = '',
    [string]$OutDir = '',
    [string]$Only = '',
    [switch]$SkipValidate,
    [switch]$IncludeInternal
)

$ErrorActionPreference = 'Stop'

try { [Console]::OutputEncoding = [System.Text.Encoding]::UTF8 } catch { }

$projectRoot = Split-Path -Parent $PSScriptRoot

if (-not $WorkspaceRoot) {
    $WorkspaceRoot = Split-Path -Parent $projectRoot
}
if (-not $ClassesDir) {
    $ClassesDir = Join-Path $projectRoot 'build/classes'
}
if (-not $OutDir) {
    $OutDir = Join-Path $projectRoot 'data/index'
}

if (-not (Test-Path $ClassesDir)) {
    throw "Classes directory not found: $ClassesDir. Run scripts\build.cmd first."
}

New-Item -ItemType Directory -Force -Path $OutDir | Out-Null

# Index targets. Each entry maps an upstream tree to the framework/artifact
# identity recorded in the emitted ApiRecords.
$targets = @(
    [pscustomobject]@{
        Name = 'forge'; Path = 'forge'; Framework = 'FORGE'
        Artifact = 'forge'; Version = '26.2'
    },
    [pscustomobject]@{
        Name = 'neoforge'; Path = 'neoforge'; Framework = 'NEOFORGE'
        Artifact = 'neoforge'; Version = '26.2.x'
    },
    [pscustomobject]@{
        Name = 'fancymodloader'; Path = 'fml-11.0.16-src'; Framework = 'NEOFORGE'
        Artifact = 'fancymodloader'; Version = '11.0.16'
    },
    [pscustomobject]@{
        Name = 'fabric-loader'; Path = 'fabric-loader'; Framework = 'FABRIC_LOADER'
        Artifact = 'fabric-loader'; Version = '0.19.5'
    },
    [pscustomobject]@{
        Name = 'fabric-api'; Path = 'fabric-api'; Framework = 'FABRIC_API'
        Artifact = 'fabric-api'; Version = '26.2'
    }
)

if ($Only) {
    $wanted = @($Only -split '[,;]' | ForEach-Object { $_.Trim() } | Where-Object { $_ })
    $targets = @($targets | Where-Object { $wanted -contains $_.Name })
    if ($targets.Count -eq 0) {
        throw "No index targets matched -Only '$Only'."
    }
}

$javaProps = @(
    '-Dstdout.encoding=UTF-8',
    '-Dstderr.encoding=UTF-8',
    '-Dfile.encoding=UTF-8'
)

$results = @()

foreach ($target in $targets) {
    $root = Join-Path $WorkspaceRoot $target.Path
    if (-not (Test-Path $root)) {
        Write-Host ("SKIP {0}: missing {1}" -f $target.Name, $root) -ForegroundColor Yellow
        $results += [pscustomobject]@{
            Target = $target.Name; Status = 'missing'; Records = 0; Out = ''
        }
        continue
    }

    $outFile = Join-Path $OutDir ("{0}.json" -f $target.Name)
    Write-Host ("INDEX {0}  <- {1}" -f $target.Name, $root)

    $cliArgs = @(
        '-cp', $ClassesDir,
        'dev.forbric.indexer.IndexerCli',
        '--root', $root,
        '--workspace', $WorkspaceRoot,
        '--framework', $target.Framework,
        '--artifact', $target.Artifact,
        '--version', $target.Version,
        '--out', $outFile
    )
    if ($IncludeInternal) {
        $cliArgs += '--include-internal'
    }

    & java @javaProps @cliArgs
    if ($LASTEXITCODE -ne 0) {
        Write-Host ("FAILED {0} (exit {1})" -f $target.Name, $LASTEXITCODE) -ForegroundColor Red
        $results += [pscustomobject]@{
            Target = $target.Name; Status = 'failed'; Records = 0; Out = $outFile
        }
        continue
    }

    # Count records by reading recordCount out of the produced document.
    $records = 0
    if (Test-Path $outFile) {
        $text = Get-Content -Raw -Path $outFile
        $match = [regex]::Match($text, '"recordCount"\s*:\s*(\d+)')
        if ($match.Success) {
            $records = [int]$match.Groups[1].Value
        }
    }

    $results += [pscustomobject]@{
        Target = $target.Name; Status = 'ok'; Records = $records; Out = $outFile
    }
}

Write-Host ''
Write-Host '=== index summary ==='
$results | Format-Table -AutoSize | Out-String | Write-Host

if (-not $SkipValidate) {
    Write-Host '=== validate ==='
    & java @javaProps -cp $ClassesDir dev.forbric.records.RecordsCli validate $OutDir --root $WorkspaceRoot
    $validateCode = $LASTEXITCODE

    $reportPath = Join-Path $OutDir 'coverage.md'
    Write-Host '=== report ==='
    & java @javaProps -cp $ClassesDir dev.forbric.records.RecordsCli report $OutDir --out $reportPath
    if (Test-Path $reportPath) {
        Write-Host ("report written: {0}" -f $reportPath)
    }

    if ($validateCode -ne 0) {
        throw "Records validation reported errors (exit $validateCode). See output above."
    }
}

Write-Host 'INDEX-ALL OK' -ForegroundColor Green
