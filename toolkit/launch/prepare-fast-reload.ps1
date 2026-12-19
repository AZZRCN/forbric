# Fresh game directory for the fast-reload lane.
#
# The proof pack is a directory resource pack selected through options.txt, so the
# game loads it at startup the same way a user's pack would. The driver only ever
# rewrites files *inside* the already-selected pack (a language file and one block
# texture), which is exactly the "data changed on disk" case a targeted reload is
# supposed to handle. No pack-list change happens during the run.
#
# options.txt is written with UTF-8 **without** BOM. A BOM here once broke startup
# (recorded in the toolkit README); never use Set-Content on this file.

param(
    [string]$GameDir = 'C:\temp\tk-reload-gd1',
    [string]$SourceGameDir = 'C:\temp\tk-worldpredict-gd1',
    [string]$Jar = 'E:\forbric\toolkit\build\libs\toolkit.jar'
)

$ErrorActionPreference = 'Stop'
$utf8 = New-Object System.Text.UTF8Encoding($false)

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
foreach ($name in @('ops.json', 'usercache.json', 'usernamecache.json')) {
    $source = Join-Path $SourceGameDir $name
    if (Test-Path -LiteralPath $source) {
        Copy-Item -LiteralPath $source -Destination (Join-Path $GameDir $name) -Force
    }
}

$pack = Join-Path $GameDir 'resourcepacks\zzz-reload-proof'
New-Item -ItemType Directory -Force -Path (Join-Path $pack 'assets\minecraft\lang') | Out-Null
New-Item -ItemType Directory -Force -Path (Join-Path $pack 'assets\minecraft\textures\block') | Out-Null

$meta = @'
{
  "pack": {
    "description": "Toolkit fast-reload proof pack",
    "min_format": 88,
    "max_format": 88
  },
  "language": {
    "en_gb": {"name": "English (UK)", "region": "GB", "bidirectional": false}
  }
}
'@
[System.IO.File]::WriteAllText((Join-Path $pack 'pack.mcmeta'), $meta, $utf8)
$lang = '{"menu.returnToGame": "Reload proof: OLD text before the targeted reload"}'
[System.IO.File]::WriteAllText((Join-Path $pack 'assets\minecraft\lang\en_gb.json'), $lang, $utf8)

# options.txt: copy the measured-good file, then replace only the two lines this
# lane needs. Every other setting (guiScale 0 -> auto, onboardAccessibility false,
# pauseOnLostFocus false) stays exactly as the other lanes measured it.
$options = [System.IO.File]::ReadAllText((Join-Path $SourceGameDir 'options.txt'))
$options = [regex]::Replace($options, '(?m)^resourcePacks:.*$',
    'resourcePacks:["file/zzz-reload-proof"]')
$options = [regex]::Replace($options, '(?m)^incompatibleResourcePacks:.*$',
    'incompatibleResourcePacks:[]')
$options = [regex]::Replace($options, '(?m)^lang:.*$', 'lang:en_gb')
[System.IO.File]::WriteAllText((Join-Path $GameDir 'options.txt'), $options, $utf8)

$bytes = [System.IO.File]::ReadAllBytes((Join-Path $GameDir 'options.txt'))
if ($bytes.Length -ge 3 -and $bytes[0] -eq 0xEF -and $bytes[1] -eq 0xBB -and $bytes[2] -eq 0xBF) {
    throw 'options.txt was written with a UTF-8 BOM; the client will not start correctly'
}

Write-Host ("staged {0}" -f $GameDir)
Write-Host ("  mods: {0}" -f ((Get-ChildItem (Join-Path $GameDir 'mods') | ForEach-Object Name) -join ', '))
Write-Host ("  world: {0}" -f (Join-Path $GameDir 'saves\demo-world'))
Write-Host ("  pack:  {0}" -f $pack)
Write-Host ("  options: resourcePacks=[file/zzz-reload-proof] lang=en_gb, no BOM")
