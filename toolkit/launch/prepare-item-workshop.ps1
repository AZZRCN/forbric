# Fresh game directory for the item-workshop lane.
#
# One copy of the demo world, the built jar as the only mod, GUI scale 2 so the
# panel's labels are legible in the screenshot, and a clean toolkit/ directory
# for the proof report and the presets the driver writes.
#
# options.txt is written with UTF-8 **without** BOM: a BOM here was measured to
# break startup in this repository. Do not rewrite it with Set-Content.

param(
    [string]$GameDir = 'C:\temp\tk-item-gd1',
    [string]$SourceGameDir = 'C:\temp\tk-worldpredict-gd1',
    [string]$Jar = 'E:\forbric\toolkit\build\libs\toolkit.jar'
)

$ErrorActionPreference = 'Stop'
$utf8 = New-Object System.Text.UTF8Encoding($false)

if (-not (Test-Path -LiteralPath $Jar)) { throw "missing jar: $Jar" }
if (-not (Test-Path -LiteralPath (Join-Path $SourceGameDir 'saves\demo-world'))) {
    throw "missing demo world under $SourceGameDir (point -SourceGameDir at a staged game dir)"
}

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

$options = @'
guiScale:2
onboardAccessibility:false
pauseOnLostFocus:false
'@
[System.IO.File]::WriteAllText((Join-Path $GameDir 'options.txt'), $options, $utf8)

Write-Output "prepared $GameDir (mods\toolkit.jar, saves\demo-world, options.txt without BOM)"
