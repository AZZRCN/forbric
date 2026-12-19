# Scratch: compile ONE native module against the deployed class path, for iteration only.
# Mirrors build.ps1's Get-CompileClasspath globs. ASCII-only, BOM-less UTF-8 argfile.
param(
    [Parameter(Mandatory = $true)][string]$Module,
    [string[]]$ExtraClasspath = @()
)
$ErrorActionPreference = 'Stop'
$env:JAVA_HOME = 'C:\Program Files\Java\jdk-25.0.4.1'
$javac = Join-Path $env:JAVA_HOME 'bin\javac.exe'

$root = 'E:\forbric\platform\fabric-api-native'
$repo = 'E:\forbric'
$fc = Join-Path $env:USERPROFILE '.gradle\caches\modules-2\files-2.1'

function One($pattern) {
    $hit = @(Get-ChildItem -Path $pattern -ErrorAction SilentlyContinue | Where-Object { $_.Name -notmatch 'sources|javadoc' })
    if ($hit.Count -ne 1) { throw "expected exactly one $pattern, found $($hit.Count)" }
    return $hit[0].FullName
}

$cp = New-Object System.Collections.Generic.List[string]
$cp.Add((Join-Path $repo 'platform\neoforge\build\moddev\artifacts\minecraft-patched-26.2.0.88.jar'))
$cp.Add((One (Join-Path $fc 'net.neoforged\neoforge\26.2.0.88\*\neoforge-26.2.0.88-universal.jar')))
$cp.Add((One (Join-Path $fc 'net.neoforged\bus\8.0.5\*\bus-8.0.5.jar')))
$cp.Add((One (Join-Path $fc 'com.mojang\datafixerupper\10.0.21\*\datafixerupper-10.0.21.jar')))
$cp.Add((One (Join-Path $fc 'org.slf4j\slf4j-api\2.0.17\*\slf4j-api-2.0.17.jar')))
$cp.Add((One (Join-Path $fc 'net.neoforged\mergetool\2.0.7\*\mergetool-2.0.7-api.jar')))
$cp.Add((One (Join-Path $fc 'org.jetbrains\annotations\26.0.2-1\*\annotations-26.0.2-1.jar')))
$cp.Add((One (Join-Path $fc 'org.jspecify\jspecify\1.0.0\*\jspecify-1.0.0.jar')))
$cp.Add((One (Join-Path $fc 'it.unimi.dsi\fastutil\8.5.18\*\fastutil-8.5.18.jar')))
$cp.Add((One (Join-Path $fc 'com.mojang\authlib\9.0.75\*\authlib-9.0.75.jar')))
$cp.Add((One (Join-Path $fc 'io.netty\netty-buffer\4.2.15.Final\*\netty-buffer-4.2.15.Final.jar')))
$cp.Add((One (Join-Path $fc 'io.netty\netty-transport\4.2.15.Final\*\netty-transport-4.2.15.Final.jar')))
$cp.Add((One (Join-Path $fc 'io.netty\netty-common\4.2.15.Final\*\netty-common-4.2.15.Final.jar')))
$cp.Add((One (Join-Path $fc 'com.google.guava\guava\33.6.0-jre\*\guava-33.6.0-jre.jar')))
$cp.Add((One (Join-Path $fc 'org.apache.commons\commons-lang3\3.20.0\*\commons-lang3-3.20.0.jar')))
$cp.Add((One (Join-Path $fc 'com.mojang\brigadier\1.3.10\*\brigadier-1.3.10.jar')))
$cp.Add((Join-Path $repo 'platform\neoforge\build\classes\java\main'))

foreach ($dep in @('fabric-api-base', 'fabric-api-lookup-api-v1', 'fabric-lifecycle-events-v1', 'fabric-networking-api-v1')) {
    $d = Join-Path $root "bin\$dep\classes"
    if (Test-Path $d) { $cp.Add($d) }
}
foreach ($x in $ExtraClasspath) { $cp.Add($x) }

$classesDir = Join-Path $root "bin\$Module\classes-scratch"
if (Test-Path $classesDir) { Remove-Item -LiteralPath $classesDir -Recurse -Force }
New-Item -ItemType Directory -Force -Path $classesDir | Out-Null

$srcDir = Join-Path $root "modules\$Module\src\main\java"
$sources = @(Get-ChildItem -LiteralPath $srcDir -Recurse -File -Filter *.java)
Write-Host "compiling $($sources.Count) sources for $Module"

$argFile = Join-Path $root "bin\tmp\$Module.scratch.javac.args"
New-Item -ItemType Directory -Force -Path (Split-Path -Parent $argFile) | Out-Null
$lines = New-Object System.Collections.Generic.List[string]
$lines.Add('-encoding'); $lines.Add('UTF-8')
$lines.Add('--release'); $lines.Add('21')
$lines.Add('-Xlint:all')
$lines.Add('-classpath'); $lines.Add(($cp -join ';'))
$lines.Add('-d'); $lines.Add($classesDir)
foreach ($s in $sources) { $lines.Add($s.FullName) }

$utf8 = New-Object System.Text.UTF8Encoding($false)
[System.IO.File]::WriteAllLines($argFile, [string[]]$lines, $utf8)

& $javac "@$argFile"
$code = $LASTEXITCODE
Write-Host "javac exit=$code"
if ($code -eq 0) {
    Write-Host ("class files: {0}" -f (Get-ChildItem -LiteralPath $classesDir -Recurse -File -Filter *.class).Count)
}
exit $code
