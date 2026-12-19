@echo off
chcp 65001>nul
rem Automation measured proof: mine, walkTo, kill switch, walk-on-water, physics, screenshot.
set "FORBRIC_HIDDEN_DESKTOP=1"
set "FORBRIC_EXTRA_JVM_ARGS=--sun-misc-unsafe-memory-access=allow;-Dtoolkit.automation.proof=true;-Dtoolkit.index.build=false"
powershell -NoProfile -ExecutionPolicy Bypass -File "E:\forbric\probe\demo\launch-real-client.ps1" -GameDir "C:\temp\tk-auto-gd1" -WorldName demo-world -RunSeconds 240 -ScreenshotIntervalSeconds 0 -EvidenceDir "E:\forbric\toolkit\evidence\automation-2026-12-05"
if errorlevel 1 exit /b 1
exit /b 0
