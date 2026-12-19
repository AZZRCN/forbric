@echo off
chcp 65001>nul
rem Seed-derived world prediction measured proof: seed, structure placements and
rem slime chunks predicted from the integrated server's world seed, then checked
rem against the game's own structure start + spawn-rule answers. Own lane:
rem -Dtoolkit.worldproof=true drives prediction, verification and the screenshot
rem in one singleplayer launch; the report is written to
rem <gameDir>/toolkit/world-predict-proof.json.
set "FORBRIC_HIDDEN_DESKTOP=1"
set "FORBRIC_EXTRA_JVM_ARGS=--sun-misc-unsafe-memory-access=allow;-Dtoolkit.worldproof=true;-Dtoolkit.index.build=false"
powershell -NoProfile -ExecutionPolicy Bypass -File "E:\forbric\probe\demo\launch-real-client.ps1" -GameDir "C:\temp\tk-worldpredict-gd1" -WorldName demo-world -RunSeconds 150 -ScreenshotIntervalSeconds 0 -EvidenceDir "E:\forbric\toolkit\evidence\seed-2026-12-05"
if errorlevel 1 exit /b 1
exit /b 0
