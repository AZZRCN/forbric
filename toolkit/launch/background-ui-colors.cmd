@echo off
chcp 65001>nul
rem Colour-palette evidence lane: one screenshot of the rules screen with the
rem badge colours (OK green, WARN amber, LOCK red, MOD blue) and the selected
rem rule's detail panel. The driver is UiColorsProof
rem (-Dtoolkit.uicolors.proof=true); it writes
rem <gameDir>/toolkit/ui-colors-proof.json and screenshots/01-rules-colors.png.
rem
rem One game JVM at a time. Stage the game dir first (any of the prepared
rem prepare-*.ps1 scripts); this lane reuses C:\temp\tk-ui-colors-gd1.
set "FORBRIC_HIDDEN_DESKTOP=1"
set "FORBRIC_EXTRA_JVM_ARGS=--sun-misc-unsafe-memory-access=allow;-Dtoolkit.uicolors.proof=true;-Dtoolkit.index.build=false"
powershell -NoProfile -ExecutionPolicy Bypass -File "E:\forbric\probe\demo\launch-real-client.ps1" -GameDir "C:\temp\tk-ui-colors-gd1" -WorldName demo-world -RunSeconds 90 -ScreenshotIntervalSeconds 0 -EvidenceDir "E:\forbric\toolkit\evidence\ui-colors-2026-12-06"
if errorlevel 1 exit /b 1
exit /b 0
