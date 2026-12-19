@echo off
chcp 65001>nul
rem Badge-derivation fix: fresh JVM on the same world (long-reach+x-ray ON).
rem Captures the rules screen so the committed screenshot shows LOCK rows for the
rem server-validated rules, and WARN only for the four PARTIAL ones.
set "FORBRIC_HIDDEN_DESKTOP=1"
set "FORBRIC_EXTRA_JVM_ARGS=--sun-misc-unsafe-memory-access=allow;-Dtoolkit.rules.restartProof=true;-Dtoolkit.index.build=false"
powershell -NoProfile -ExecutionPolicy Bypass -File "E:\forbric\probe\demo\launch-real-client.ps1" -GameDir "C:\temp\tk-rules-gd5" -WorldName demo-world -RunSeconds 40 -ScreenshotIntervalSeconds 0 -EvidenceDir "E:\forbric\toolkit\evidence\rules-badges-final"
if errorlevel 1 exit /b 1
exit /b 0
