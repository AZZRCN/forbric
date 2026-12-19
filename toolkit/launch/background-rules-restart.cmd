@echo off
chcp 65001>nul
rem Rules toggle-persistence guard rail: a FRESH JVM on the same game directory.
rem The previous run left long-reach+x-ray ON and the kill switch OFF in
rem toolkit/rules.json. This run must load that set at startup, re-apply it at
rem world join, and record the numbers plus a screenshot of the rules screen.
set "FORBRIC_HIDDEN_DESKTOP=1"
set "FORBRIC_EXTRA_JVM_ARGS=--sun-misc-unsafe-memory-access=allow;-Dtoolkit.rules.restartProof=true;-Dtoolkit.index.build=false"
powershell -NoProfile -ExecutionPolicy Bypass -File "E:\forbric\probe\demo\launch-real-client.ps1" -GameDir "C:\temp\tk-rules-gd2" -WorldName demo-world -RunSeconds 40 -ScreenshotIntervalSeconds 0 -EvidenceDir "E:\forbric\toolkit\evidence\rules-restart"
if errorlevel 1 exit /b 1
exit /b 0
