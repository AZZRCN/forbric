# Fresh game directory for the fill-the-gaps measurement lane (rules + physics).
#
# Only toolkit.jar is in mods\. options.txt is copied byte-for-byte from a
# measured-good directory (it is never rewritten here, so it cannot gain a BOM);
# the demo-world save and the op/user caches are copied, and every toolkit
# config from an earlier run is deliberately absent so the physics panel starts
# at vanilla values.

param(
    [string]$GameDir = 'C:\temp\tk-gaps-gd1',
    [string]$SourceGameDir = 'C:\temp\tk-worldpredict-gd1',
    [string]$Jar = 'E:\forbric\toolkit\build\libs\toolkit.jar'
)

$ErrorActionPreference = 'Stop'

if (-not (Test-Path -LiteralPath $Jar)) { throw "missing jar: $Jar" }
if (-not (Test-Path -LiteralPath (Join-Path $SourceGameDir 'saves\demo-world'))) {
    throw "missing demo world under $SourceGameDir"
}

if (Test-Path -LiteralPath $GameDir) { Remove-Item -LiteralPath $GameDir -Recurse -Force }
New-Item -ItemType Directory -Force -Path (Join-Path $GameDir 'mods') | Out-Null
New-Item -ItemType Directory -Force -Path (Join-Path $GameDir 'saves') | Out-Null
New-Item -ItemType Directory -Force -Path (Join-Path $GameDir 'logs') | Out-Null

Copy-Item -LiteralPath $Jar -Destination (Join-Path $GameDir 'mods\toolkit.jar') -Force
Copy-Item -LiteralPath (Join-Path $SourceGameDir 'saves\demo-world') `
    -Destination (Join-Path $GameDir 'saves\demo-world') -Recurse -Force

# The demo world's datapack builds the sandstone floor on the first tick only
# while its `#built` score is 0; setup.mcfunction resets it on load, but that
# function starts with `scoreboard objectives add`, which fails and aborts when
# the objective already persists in the copied save. Dropping the scoreboard
# fixture makes the load function create the objective, reset #built and let the
# tick function build the floor before the player can fall into the void.
$scoreboard = Join-Path $GameDir 'saves\demo-world\data\minecraft\scoreboard.dat'
if (Test-Path -LiteralPath $scoreboard) {
    Remove-Item -LiteralPath $scoreboard -Force
    Write-Host '  scoreboard.dat: removed so the demo-world floor build runs'
}
foreach ($name in @('options.txt', 'ops.json', 'usercache.json', 'usernamecache.json')) {
    $source = Join-Path $SourceGameDir $name
    if (Test-Path -LiteralPath $source) {
        Copy-Item -LiteralPath $source -Destination (Join-Path $GameDir $name) -Force
    }
}

# A BOM in options.txt once broke startup; refuse rather than launch.
$optionsPath = Join-Path $GameDir 'options.txt'
$bytes = [System.IO.File]::ReadAllBytes($optionsPath)
if ($bytes.Length -ge 3 -and $bytes[0] -eq 0xEF -and $bytes[1] -eq 0xBB -and $bytes[2] -eq 0xBF) {
    throw 'options.txt carries a UTF-8 BOM; the client will not start correctly'
}
if (-not (Test-Path -LiteralPath (Join-Path $GameDir 'toolkit'))) {
    New-Item -ItemType Directory -Force -Path (Join-Path $GameDir 'toolkit') | Out-Null
}

Write-Host ("staged {0}" -f $GameDir)
Write-Host ("  jar:   {0} ({1} bytes)" -f $Jar, (Get-Item -LiteralPath $Jar).Length)
Write-Host ("  mods:  {0}" -f ((Get-ChildItem (Join-Path $GameDir 'mods') | ForEach-Object Name) -join ', '))
Write-Host ("  world: {0}" -f (Join-Path $GameDir 'saves\demo-world'))
Write-Host ("  options.txt: copied byte-for-byte, no BOM")
