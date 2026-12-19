@echo off
chcp 65001>nul
rem i18n control: the same editor in en_us, to show the extraction did not change the
rem English UI. The game dir options.txt already selects en_us; this script does not
rem rewrite it. One game JVM at a time.
set "FORBRIC_HIDDEN_DESKTOP=1"
set "FORBRIC_EXTRA_JVM_ARGS=--sun-misc-unsafe-memory-access=allow;-Dtoolkit.i18n.proof=true;-Dtoolkit.i18n.lang=en_us;-Dtoolkit.index.build=false"
powershell -NoProfile -ExecutionPolicy Bypass -File "E:\forbric\probe\demo\launch-real-client.ps1" -GameDir "C:\temp\toolkit-i18n-en-gd1" -WorldName demo-world -RunSeconds 90 -ScreenshotIntervalSeconds 0 -EvidenceDir "E:\forbric\toolkit\evidence\i18n-2026-12-05\run-en"
if errorlevel 1 exit /b 1
exit /b 0
