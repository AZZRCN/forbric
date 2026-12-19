@echo off
chcp 65001>nul
rem Region snapshot/restore, launch 1: build the formation, snapshot it, damage it,
rem diff, restore, verify block-for-block and NBT-for-NBT, prove the pre-restore
rem safety net, exercise every rail, save through the game.
rem One game JVM at a time: launch this only when the Forbric lane is free.
set "FORBRIC_HIDDEN_DESKTOP=1"
set "FORBRIC_EXTRA_JVM_ARGS=--sun-misc-unsafe-memory-access=allow;-Dtoolkit.snapshot.proof=true;-Dtoolkit.snapshot.mode=run1;-Dtoolkit.snapshot.screenshot=true;-Dtoolkit.index.build=false"
powershell -NoProfile -ExecutionPolicy Bypass -File "E:\forbric\probe\demo\launch-real-client.ps1" -GameDir "C:\temp\toolkit-snap-gd1" -WorldName demo-world -RunSeconds 120 -ScreenshotIntervalSeconds 0 -EvidenceDir "E:\forbric\toolkit\evidence\snapshot-2026-12-05\run1"
if errorlevel 1 exit /b 1
exit /b 0
