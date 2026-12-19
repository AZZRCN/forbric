@echo off
chcp 65001>nul
rem Region snapshot/restore, launch 2 (fresh JVM): the world saved by launch 1 is
rem loaded again and the restored region is compared, block-for-block and
rem NBT-for-NBT, against the snapshot file that travelled with the save.
rem This launch also takes the Snapshot-tab screenshot (clean UI state).
rem One game JVM at a time: launch this only when the Forbric lane is free.
set "FORBRIC_HIDDEN_DESKTOP=1"
set "FORBRIC_EXTRA_JVM_ARGS=--sun-misc-unsafe-memory-access=allow;-Dtoolkit.snapshot.proof=true;-Dtoolkit.snapshot.mode=run2;-Dtoolkit.snapshot.screenshot=true;-Dtoolkit.index.build=false"
powershell -NoProfile -ExecutionPolicy Bypass -File "E:\forbric\probe\demo\launch-real-client.ps1" -GameDir "C:\temp\toolkit-snap-gd2" -WorldName demo-world -RunSeconds 90 -ScreenshotIntervalSeconds 0 -EvidenceDir "E:\forbric\toolkit\evidence\snapshot-2026-12-05\run2"
if errorlevel 1 exit /b 1
exit /b 0
