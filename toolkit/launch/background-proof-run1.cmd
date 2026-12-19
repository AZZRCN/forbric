@echo off
chcp 65001>nul
rem Spike 1, launch 1: baseline + edit + patch export.
rem One game JVM at a time: launch this only when the Forbric lane is free.
set "FORBRIC_HIDDEN_DESKTOP=1"
set "FORBRIC_EXTRA_JVM_ARGS=--sun-misc-unsafe-memory-access=allow;-Dtoolkit.spike.hardness=true;-Dtoolkit.spike.newHardness=0.15;-Dtoolkit.spike.screenshot=true;-Dtoolkit.index.build=true"
powershell -NoProfile -ExecutionPolicy Bypass -File "E:\forbric\probe\demo\launch-real-client.ps1" -GameDir "C:\temp\toolkit-gd1" -WorldName demo-world -RunSeconds 75 -ScreenshotIntervalSeconds 0 -EvidenceDir "E:\forbric\toolkit\evidence\run1"
if errorlevel 1 exit /b 1
exit /b 0
