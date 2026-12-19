@echo off
chcp 65001>nul
rem UI layout evidence: open the toolkit editor at GUI scale 2 and 3 and save the
rem six-tab row, the Automation tab, the Author tab and the Snapshot tab.
rem One game JVM at a time: run only when no other game launch is active.
set "FORBRIC_HIDDEN_DESKTOP=1"
set "FORBRIC_EXTRA_JVM_ARGS=--sun-misc-unsafe-memory-access=allow;-Dtoolkit.ui.proof=true;-Dtoolkit.ui.scales=1,2,3,4;-Dtoolkit.index.build=true;-Dtoolkit.refs.budget.ms=4000"
powershell -NoProfile -ExecutionPolicy Bypass -File "E:\forbric\probe\demo\launch-real-client.ps1" -GameDir "C:\temp\toolkit-ui-gd1" -WorldName demo-world -RunSeconds 90 -ScreenshotIntervalSeconds 0 -EvidenceDir "E:\forbric\toolkit\evidence\ui-polish-2026-12-05\run-final"
if errorlevel 1 exit /b 1
exit /b 0
