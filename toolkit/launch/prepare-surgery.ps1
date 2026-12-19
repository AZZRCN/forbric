# Fresh game directories for the two-phase method-surgery proof.
#
# Phase 1 (apply) gets surgery-profile-apply.json at
#   <gameDir>/toolkit/surgery.json
# Phase 2 (revert) gets an empty profile and runs in a fresh JVM:
#   a class transformed in one JVM cannot be untransformed in that same JVM.
#
# The profiles are copied, never rewritten here. options.txt is written with
# UTF-8 without BOM (a BOM broke startup in this repository before).

param(
    [string]$ApplyGameDir = 'C:\temp\tk-surgery-gd1',
    [string]$RevertGameDir = 'C:\temp\tk-surgery-gd2',
    [string]$SourceGameDir = 'C:\temp\tk-worldpredict-gd1',
    [string]$Jar = 'E:\forbric\toolkit\build\libs\toolkit.jar',
    [string]$Profiles = 'E:\forbric\toolkit\launch'
)

$ErrorActionPreference = 'Stop'
$utf8 = New-Object System.Text.UTF8Encoding($false)

if (-not (Test-Path -LiteralPath $Jar)) { throw "missing jar: $Jar" }
foreach ($profile in @('surgery-profile-apply.json', 'surgery-profile-revert.json')) {
    $path = Join-Path $Profiles $profile
    if (-not (Test-Path -LiteralPath $path)) { throw "missing profile: $path" }
}
if (-not (Test-Path -LiteralPath (Join-Path $SourceGameDir 'saves\demo-world'))) {
    throw "missing demo world under $SourceGameDir (point -SourceGameDir at a staged game dir)"
}

$options = @'
guiScale:2
onboardAccessibility:false
pauseOnLostFocus:false
'@

function New-SurgeryGameDir {
    param([string]$GameDir, [string]$ProfileFile)
    if (Test-Path -LiteralPath $GameDir) { Remove-Item -LiteralPath $GameDir -Recurse -Force }
    foreach ($sub in @('mods', 'saves', 'logs', 'toolkit')) {
        New-Item -ItemType Directory -Force -Path (Join-Path $GameDir $sub) | Out-Null
    }
    Copy-Item -LiteralPath $Jar -Destination (Join-Path $GameDir 'mods\toolkit.jar') -Force
    Copy-Item -LiteralPath (Join-Path $SourceGameDir 'saves\demo-world') `
        -Destination (Join-Path $GameDir 'saves\demo-world') -Recurse -Force
    foreach ($name in @('ops.json', 'usercache.json', 'usernamecache.json')) {
        $source = Join-Path $SourceGameDir $name
        if (Test-Path -LiteralPath $source) {
            Copy-Item -LiteralPath $source -Destination (Join-Path $GameDir $name) -Force
        }
    }
    Copy-Item -LiteralPath (Join-Path $Profiles $ProfileFile) `
        -Destination (Join-Path $GameDir 'toolkit\surgery.json') -Force
    [System.IO.File]::WriteAllText((Join-Path $GameDir 'options.txt'), $options, $utf8)
    Write-Output "prepared $GameDir with $ProfileFile"
}

New-SurgeryGameDir -GameDir $ApplyGameDir -ProfileFile 'surgery-profile-apply.json'
New-SurgeryGameDir -GameDir $RevertGameDir -ProfileFile 'surgery-profile-revert.json'
