@echo off
chcp 65001>nul
rem Rules layer measured proof, launch 1. Fresh game directory, fresh jar.
rem Measures flight rise, high-jump apex, long-reach A/B, instant-break A/B,
rem freecam camera divergence, x-ray screenshots, toggle reload, kill switch.
rem One game JVM at a time: launch this only when the Forbric lane is free.
set "FORBRIC_HIDDEN_DESKTOP=1"
set "FORBRIC_EXTRA_JVM_ARGS=--sun-misc-unsafe-memory-access=allow;-Dtoolkit.rules.proof=true;-Dtoolkit.index.build=false"
powershell -NoProfile -ExecutionPolicy Bypass -File "E:\forbric\probe\demo\launch-real-client.ps1" -GameDir "C:\temp\tk-rules-gd1" -WorldName demo-world -RunSeconds 100 -ScreenshotIntervalSeconds 0 -EvidenceDir "E:\forbric\toolkit\evidence\rules-run1"
if errorlevel 1 exit /b 1
exit /b 0
