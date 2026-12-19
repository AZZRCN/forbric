@echo off
chcp 65001>nul
rem Spike 1, launch 2 (fresh world / fresh JVM): apply the exported patch set
rem at world join, then measure the break time again. No baseline: the patch is
rem already in effect before the measurement starts.
set "FORBRIC_HIDDEN_DESKTOP=1"
set "FORBRIC_EXTRA_JVM_ARGS=--sun-misc-unsafe-memory-access=allow;-Dtoolkit.spike.hardness=true;-Dtoolkit.spike.reapply=true;-Dtoolkit.spike.full=true;-Dtoolkit.spike.newHardness=0.15;-Dtoolkit.spike.screenshot=true;-Dtoolkit.patches.autoapply=true"
powershell -NoProfile -ExecutionPolicy Bypass -File "E:\forbric\probe\demo\launch-real-client.ps1" -GameDir "C:\temp\toolkit-gd2" -WorldName demo-world -RunSeconds 75 -ScreenshotIntervalSeconds 0 -EvidenceDir "E:\forbric\toolkit\evidence\run2"
if errorlevel 1 exit /b 1
exit /b 0
