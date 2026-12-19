@echo off
chcp 65001>nul
rem Pathfinding measured proof: the exact pre-A* lite walk vs A* through the same maze,
rem a sealed-box named failure, and the auto-mine / kill-switch no-regression checks.
rem Enables the in-game proof driver only (-Dtoolkit.automation.proof=true).
set "FORBRIC_HIDDEN_DESKTOP=1"
set "FORBRIC_EXTRA_JVM_ARGS=--sun-misc-unsafe-memory-access=allow;-Dtoolkit.automation.proof=true;-Dtoolkit.index.build=false"
powershell -NoProfile -ExecutionPolicy Bypass -File "E:\forbric\probe\demo\launch-real-client.ps1" -GameDir "C:\temp\tk-path-gd3" -WorldName demo-world -RunSeconds 300 -ScreenshotIntervalSeconds 0 -EvidenceDir "E:\forbric\toolkit\evidence\pathfinding-2026-12-05"
if errorlevel 1 exit /b 1
exit /b 0
