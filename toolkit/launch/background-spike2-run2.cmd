@echo off
chcp 65001>nul
rem Spike 2, launch 2 (fresh JVM, fresh game directory): auto-apply the patch set
rem exported by launch 1, then re-measure the offer price from the patched
rem reputation and re-check the UUID identity repair (old id gone, new id resolves,
rem entity still ticks).
rem One game JVM at a time: launch this only when the Forbric lane is free.
set "FORBRIC_HIDDEN_DESKTOP=1"
set "FORBRIC_EXTRA_JVM_ARGS=--sun-misc-unsafe-memory-access=allow;-Dtoolkit.spike2=true;-Dtoolkit.spike2.mode=verify;-Dtoolkit.patches.autoapply=true;-Dtoolkit.spike2.screenshot=true;-Dtoolkit.index.build=false"
powershell -NoProfile -ExecutionPolicy Bypass -File "E:\forbric\probe\demo\launch-real-client.ps1" -GameDir "C:\temp\toolkit2-gd2" -WorldName demo-world -RunSeconds 100 -ScreenshotIntervalSeconds 0 -EvidenceDir "E:\forbric\toolkit\evidence\spike2-run2"
if errorlevel 1 exit /b 1
exit /b 0
