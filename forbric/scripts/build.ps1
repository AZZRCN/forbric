#requires -Version 5.1
<#
.SYNOPSIS
    Build all Forbric Java modules with plain javac (no Gradle).

.DESCRIPTION
    This machine has no Gradle cache and the upstream Minecraft 26.2 toolchain
    cannot be resolved offline, so the tooling layer is deliberately built as
    "zero external dependencies, JDK-only compile": each module keeps sources
    under <module>/src/main/java and <module>/src/test/java, and everything is
    compiled in one pass into a single output directory so module ordering does
    not need to be modelled.

    IMPORTANT: keep this file ASCII-only. Windows PowerShell 5.1 reads .ps1
    files using the ANSI code page unless a UTF-8 BOM is present; non-ASCII
    characters here would be mis-decoded and break parsing. Chinese
    documentation belongs in .md files instead.

    IMPORTANT: PowerShell variable names are case-insensitive. Never name a
    local the same as a parameter modulo case (e.g. $modules vs $Modules):
    they are the same variable, and a typed parameter such as [string[]] will
    silently coerce every value assigned to it.

    The javac argfile is written via System.IO.File::WriteAllLines with a
    BOM-less UTF8Encoding, because Set-Content -Encoding UTF8 on 5.1 emits a
    BOM which javac would treat as part of the first argument.

.PARAMETER Clean
    Delete the output directory before compiling.

.PARAMETER Run
    Fully qualified main class to execute after a successful build.

.PARAMETER RunAll
    Execute every compiled class whose name ends in Test or SmokeTest.
    This is the zero-dependency self-check convention for this project.

.PARAMETER Release
    Target Java release. Defaults to 21 for forward compatibility with the
    JDK 25 toolchain that NeoForge pins.

.PARAMETER OutDir
    Output directory. Defaults to build/classes. Parallel workstreams should
    pass a private directory so they cannot clobber each other.

.PARAMETER Modules
    Restrict the build to these module directory names, separated by comma or
    semicolon (for example -Modules core,json). Declared as a plain string
    rather than [string[]] because powershell -File does not split a
    comma-separated argument into an array, so the value is split here instead.
#>
param(
    [switch]$Clean,
    [string]$Run,
    [switch]$RunAll,
    [string]$Release = '21',
    [string]$OutDir = '',
    [string]$Modules = ''
)

$ErrorActionPreference = 'Stop'

# Make Java UTF-8 output readable on a GBK console.
try { [Console]::OutputEncoding = [System.Text.Encoding]::UTF8 } catch { }

$projectRoot = Split-Path -Parent $PSScriptRoot
$buildRoot = Join-Path $projectRoot 'build'

if ($OutDir) {
    $resolvedOutDir = if ([IO.Path]::IsPathRooted($OutDir)) { $OutDir } else { Join-Path $projectRoot $OutDir }
} else {
    $resolvedOutDir = Join-Path $buildRoot 'classes'
}

# Discover module directories that actually contain sources.
$moduleDirs = @(Get-ChildItem -Path $projectRoot -Directory |
    Where-Object { Test-Path (Join-Path $_.FullName 'src/main/java') } |
    Sort-Object Name)

# Optional module filter, so parallel workstreams can compile only what they own.
if ($Modules) {
    $moduleFilter = @($Modules -split '[,;]' |
        ForEach-Object { $_.Trim() } |
        Where-Object { $_ })
    $moduleDirs = @($moduleDirs | Where-Object { $moduleFilter -contains $_.Name })
}

if ($moduleDirs.Count -eq 0) {
    throw "No modules found under $projectRoot. Expected <module>/src/main/java; -Modules filter was '$Modules'."
}

$sourceRoots = @()
foreach ($dir in $moduleDirs) {
    $sourceRoots += (Join-Path $dir.FullName 'src/main/java')
    $testRoot = Join-Path $dir.FullName 'src/test/java'
    if (Test-Path $testRoot) {
        $sourceRoots += $testRoot
    }
}

$sources = @()
foreach ($srcRoot in $sourceRoots) {
    $sources += @(Get-ChildItem -Path $srcRoot -Recurse -Filter *.java -File |
        Select-Object -ExpandProperty FullName)
}

if ($sources.Count -eq 0) {
    throw 'No .java sources found.'
}

if ($Clean -and (Test-Path $resolvedOutDir)) {
    Remove-Item -Recurse -Force $resolvedOutDir
}
New-Item -ItemType Directory -Force -Path $resolvedOutDir | Out-Null
New-Item -ItemType Directory -Force -Path $buildRoot | Out-Null

# Write the javac argfile without a BOM. The file name is derived from the
# output directory so concurrent workstreams do not overwrite each other.
$argFile = Join-Path $buildRoot ("javac-" + (Split-Path -Leaf $resolvedOutDir) + ".args")
$argLines = @()
$argLines += '-d'
$argLines += '"' + ($resolvedOutDir -replace '\\', '/') + '"'
$argLines += '--release'
$argLines += $Release
$argLines += '-encoding'
$argLines += 'UTF-8'
$argLines += '-Xlint:all,-serial,-this-escape'
foreach ($src in $sources) {
    $argLines += '"' + ($src -replace '\\', '/') + '"'
}
$utf8NoBom = New-Object System.Text.UTF8Encoding($false)
[System.IO.File]::WriteAllLines($argFile, $argLines, $utf8NoBom)

Write-Host "Modules : $(($moduleDirs | Select-Object -ExpandProperty Name) -join ', ')"
Write-Host "Sources : $($sources.Count) file(s)"
Write-Host "Output  : $resolvedOutDir"

$javacCmd = Get-Command javac -ErrorAction SilentlyContinue
if (-not $javacCmd) {
    throw 'javac is not on PATH; install a JDK first.'
}

& javac "@$argFile"
$code = $LASTEXITCODE
if ($code -ne 0) {
    throw "javac failed with exit code $code"
}

Write-Host 'BUILD OK' -ForegroundColor Green

$javaProps = @(
    '-Dstdout.encoding=UTF-8',
    '-Dstderr.encoding=UTF-8',
    '-Dfile.encoding=UTF-8'
)
$classpath = @($resolvedOutDir) -join [IO.Path]::PathSeparator

if ($Run) {
    Write-Host "Run     : $Run"
    & java @javaProps -cp $classpath $Run
    if ($LASTEXITCODE -ne 0) {
        throw "Running $Run failed with exit code $LASTEXITCODE"
    }
}

if ($RunAll) {
    $testClasses = @(Get-ChildItem -Path $resolvedOutDir -Recurse -Filter *.class -File |
        Where-Object { $_.Name -match '(Test|SmokeTest|Check)\.class$' } |
        Sort-Object FullName)

    if ($testClasses.Count -eq 0) {
        Write-Host 'No self-check classes found.' -ForegroundColor Yellow
    }

    $failed = @()
    foreach ($testClass in $testClasses) {
        $fqcn = $testClass.FullName.Substring($resolvedOutDir.Length + 1)
        $fqcn = $fqcn -replace '\.class$', ''
        $fqcn = $fqcn -replace '[\\/]', '.'
        Write-Host "Check   : $fqcn"
        & java @javaProps -cp $classpath $fqcn
        if ($LASTEXITCODE -ne 0) {
            Write-Host "  FAILED: $fqcn" -ForegroundColor Red
            $failed += $fqcn
        }
    }

    if ($failed.Count -gt 0) {
        throw "$($failed.Count) self-check class(es) failed: $($failed -join ', ')"
    }
    Write-Host "ALL CHECKS PASSED ($($testClasses.Count) class(es))" -ForegroundColor Green
}
