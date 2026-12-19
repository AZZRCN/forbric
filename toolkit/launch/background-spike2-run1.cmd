@echo off
chcp 65001>nul
rem Spike 2, launch 1: villager reputation -> trade price A/B (and the baked-price
rem finding), generic gossip edit, entity UUID edit + identity repair, patch export,
rem then restore the world and save it for the fresh-JVM verify run.
rem One game JVM at a time: launch this only when the Forbric lane is free.
set "FORBRIC_HIDDEN_DESKTOP=1"
set "FORBRIC_EXTRA_JVM_ARGS=--sun-misc-unsafe-memory-access=allow;-Dtoolkit.spike2=true;-Dtoolkit.spike2.mode=run1;-Dtoolkit.spike2.screenshot=true;-Dtoolkit.index.build=false"
powershell -NoProfile -ExecutionPolicy Bypass -File "E:\forbric\probe\demo\launch-real-client.ps1" -GameDir "C:\temp\toolkit2-gd1" -WorldName demo-world -RunSeconds 100 -ScreenshotIntervalSeconds 0 -EvidenceDir "E:\forbric\toolkit\evidence\spike2-run1"
if errorlevel 1 exit /b 1
exit /b 0
