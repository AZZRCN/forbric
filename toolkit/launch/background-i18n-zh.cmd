@echo off
chcp 65001>nul
rem i18n evidence: the game dir options.txt already selects zh_cn (this script does not
rem rewrite it). Open the tab row, rules legend, automation, prediction NO DATA and the
rem snapshot restore confirmation, at GUI scale 2, plus tab row/automation at scale 3.
rem One game JVM at a time: run only when no other game launch is active.
set "FORBRIC_HIDDEN_DESKTOP=1"
set "FORBRIC_EXTRA_JVM_ARGS=--sun-misc-unsafe-memory-access=allow;-Dtoolkit.i18n.proof=true;-Dtoolkit.i18n.lang=zh_cn;-Dtoolkit.index.build=false"
powershell -NoProfile -ExecutionPolicy Bypass -File "E:\forbric\probe\demo\launch-real-client.ps1" -GameDir "C:\temp\toolkit-i18n-gd1" -WorldName demo-world -RunSeconds 120 -ScreenshotIntervalSeconds 0 -EvidenceDir "E:\forbric\toolkit\evidence\i18n-2026-12-05\run-zh"
if errorlevel 1 exit /b 1
exit /b 0
