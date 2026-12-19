@echo off
chcp 65001>nul
rem Rules measured proof + persistence fixes, final jar sha256 recorded in SUMMARY.
set "FORBRIC_HIDDEN_DESKTOP=1"
set "FORBRIC_EXTRA_JVM_ARGS=--sun-misc-unsafe-memory-access=allow;-Dtoolkit.rules.proof=true;-Dtoolkit.index.build=false"
powershell -NoProfile -ExecutionPolicy Bypass -File "E:\forbric\probe\demo\launch-real-client.ps1" -GameDir "C:\temp\tk-rules-gd5" -WorldName demo-world -RunSeconds 100 -ScreenshotIntervalSeconds 0 -EvidenceDir "E:\forbric\toolkit\evidence\rules-final2"
if errorlevel 1 exit /b 1
exit /b 0
