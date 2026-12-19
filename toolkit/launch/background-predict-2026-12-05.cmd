@echo off
chcp 65001>nul
rem Prediction measured proof: enchanting offers + unopened-chest loot, both
rem predicted first and then compared against the actual action. Own lane:
rem -Dtoolkit.predict.proof=true drives a fixture setup + measurement in one
rem singleplayer launch; the report is written to <gameDir>/toolkit/predict-proof.json.
set "FORBRIC_HIDDEN_DESKTOP=1"
set "FORBRIC_EXTRA_JVM_ARGS=--sun-misc-unsafe-memory-access=allow;-Dtoolkit.predict.proof=true;-Dtoolkit.index.build=false"
powershell -NoProfile -ExecutionPolicy Bypass -File "E:\forbric\probe\demo\launch-real-client.ps1" -GameDir "C:\temp\tk-predict-gd1" -WorldName demo-world -RunSeconds 120 -ScreenshotIntervalSeconds 0 -EvidenceDir "E:\forbric\toolkit\evidence\predict-2026-12-05"
if errorlevel 1 exit /b 1
exit /b 0
