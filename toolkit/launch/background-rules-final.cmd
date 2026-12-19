@echo off
chcp 65001>nul
rem Rules measured proof, FINAL jar (sha256 recorded in evidence/SUMMARY.md).
rem Ends with long-reach+x-ray ON and kill switch OFF for the restart check.
set "FORBRIC_HIDDEN_DESKTOP=1"
set "FORBRIC_EXTRA_JVM_ARGS=--sun-misc-unsafe-memory-access=allow;-Dtoolkit.rules.proof=true;-Dtoolkit.index.build=false"
powershell -NoProfile -ExecutionPolicy Bypass -File "E:\forbric\probe\demo\launch-real-client.ps1" -GameDir "C:\temp\tk-rules-gd4" -WorldName demo-world -RunSeconds 100 -ScreenshotIntervalSeconds 0 -EvidenceDir "E:\forbric\toolkit\evidence\rules-final"
if errorlevel 1 exit /b 1
exit /b 0
