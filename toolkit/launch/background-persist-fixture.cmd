@echo off
chcp 65001>nul
rem Persistence removal test, step 1 of 3: FIXTURE.
rem Fresh world, spawns a tagged villager/cow and a chest, records baselines,
rem then saves through the game's own full save.
set "FORBRIC_HIDDEN_DESKTOP=1"
set "FORBRIC_EXTRA_JVM_ARGS=--sun-misc-unsafe-memory-access=allow;-Dtoolkit.persist.proof=true;-Dtoolkit.persist.mode=fixture;-Dtoolkit.index.build=false"
powershell -NoProfile -ExecutionPolicy Bypass -File "E:\forbric\probe\demo\launch-real-client.ps1" -GameDir "C:\temp\tk-persist-gd1" -WorldName demo-world -RunSeconds 40 -ScreenshotIntervalSeconds 0 -EvidenceDir "E:\forbric\toolkit\evidence\persist-fixture"
if errorlevel 1 exit /b 1
exit /b 0
