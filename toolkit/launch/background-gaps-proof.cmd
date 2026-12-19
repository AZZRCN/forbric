@echo off
chcp 65001>nul
rem Fill-the-gaps measured proof: 5 rules (no-fall, noclip, step-up, fast-place,
rem auto-tool) + 5 physics controls (friction, air-drag, step-height,
rem jump-velocity, max-fall-speed). One game JVM, singleplayer integrated server.
set "FORBRIC_HIDDEN_DESKTOP=1"
set "FORBRIC_EXTRA_JVM_ARGS=--sun-misc-unsafe-memory-access=allow;-Dtoolkit.gaps.proof=true;-Dtoolkit.index.build=false"
powershell -NoProfile -ExecutionPolicy Bypass -File "E:\forbric\probe\demo\launch-real-client.ps1" -GameDir "C:\temp\tk-gaps-gd1" -WorldName demo-world -RunSeconds 320 -ScreenshotIntervalSeconds 0 -EvidenceDir "E:\forbric\toolkit\evidence\fill-2026-12-05"
if errorlevel 1 exit /b 1
exit /b 0
