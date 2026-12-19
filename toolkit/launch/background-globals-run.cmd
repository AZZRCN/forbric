@echo off
chcp 65001>nul
rem globals.json proof: registry-time value applied at server start.
rem This is MOD-DEPENDENT by construction: the registry is rebuilt from game
rem code each launch, so removing toolkit.jar restores the vanilla value. No
rem world save can carry it, and the proof says so instead of claiming persistence.
set "FORBRIC_HIDDEN_DESKTOP=1"
set "FORBRIC_EXTRA_JVM_ARGS=--sun-misc-unsafe-memory-access=allow;-Dtoolkit.index.build=false"
powershell -NoProfile -ExecutionPolicy Bypass -File "E:\forbric\probe\demo\launch-real-client.ps1" -GameDir "C:\temp\tk-globals-gd" -WorldName demo-world -RunSeconds 20 -ScreenshotIntervalSeconds 0 -EvidenceDir "E:\forbric\toolkit\evidence\globals-run"
if errorlevel 1 exit /b 1
exit /b 0
