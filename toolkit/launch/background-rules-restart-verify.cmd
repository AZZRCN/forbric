@echo off
chcp 65001>nul
rem Fresh-JVM toggle-persistence check after rules-final (final jar).
rem Expects toolkit/rules.json to hold long-reach+x-ray ON, kill switch OFF.
set "FORBRIC_HIDDEN_DESKTOP=1"
set "FORBRIC_EXTRA_JVM_ARGS=--sun-misc-unsafe-memory-access=allow;-Dtoolkit.rules.restartProof=true;-Dtoolkit.index.build=false"
powershell -NoProfile -ExecutionPolicy Bypass -File "E:\forbric\probe\demo\launch-real-client.ps1" -GameDir "C:\temp\tk-rules-gd4" -WorldName demo-world -RunSeconds 40 -ScreenshotIntervalSeconds 0 -EvidenceDir "E:\forbric\toolkit\evidence\rules-restart-verify"
if errorlevel 1 exit /b 1
exit /b 0
