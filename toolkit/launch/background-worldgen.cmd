@echo off
chcp 65001>nul
rem Local worldgen replay + render-only overlays: exactness against real loaded
rem chunks, ore-list equality, cache/perf numbers and overlay screenshots.
rem Own lane: -Dtoolkit.worldgenproof=true drives replay, comparison, screenshots
rem and writes <gameDir>/toolkit/worldgen-replay-proof.json.
rem
rem PRECONDITION: C:\temp\tk-worldgen-gd6 must be a FRESH stage of the pristine
rem world (see docs/WORLDGEN-REPLAY.md "Reproduce"). The driver's screenshot phase
rem teleports into the first test chunk, so a reused world directory would already
rem have that chunk's neighbourhood at FULL and the "clean" reference would no
rem longer be clean. The stage is: options.txt/ops.json/usercache.json from the
rem toolkit lane, mods\toolkit.jar, saves\demo-world copied from
rem probe\clientcheck\game\saves\forbric-clientcheck.
set "FORBRIC_HIDDEN_DESKTOP=1"
set "FORBRIC_EXTRA_JVM_ARGS=--sun-misc-unsafe-memory-access=allow;-Dtoolkit.worldgenproof=true;-Dtoolkit.index.build=false"
powershell -NoProfile -ExecutionPolicy Bypass -File "E:\forbric\probe\demo\launch-real-client.ps1" -GameDir "C:\temp\tk-worldgen-gd6" -WorldName demo-world -RunSeconds 300 -ScreenshotIntervalSeconds 0 -EvidenceDir "E:\forbric\toolkit\evidence\worldgen-2026-12-05"
if errorlevel 1 exit /b 1
exit /b 0
