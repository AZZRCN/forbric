@echo off
chcp 65001>nul
rem Persistence removal test, step 2: EDIT (final jar).
rem Entity NBT (villager gossip+offers, cow invulnerable), chest item count,
rem player xp/food, level difficulty; re-applies twice; forces the game save.
set "FORBRIC_HIDDEN_DESKTOP=1"
set "FORBRIC_EXTRA_JVM_ARGS=--sun-misc-unsafe-memory-access=allow;-Dtoolkit.persist.proof=true;-Dtoolkit.persist.mode=edit;-Dtoolkit.index.build=false"
powershell -NoProfile -ExecutionPolicy Bypass -File "E:\forbric\probe\demo\launch-real-client.ps1" -GameDir "C:\temp\tk-persist-gd2" -WorldName demo-world -RunSeconds 60 -ScreenshotIntervalSeconds 0 -EvidenceDir "E:\forbric\toolkit\evidence\persist2-edit"
if errorlevel 1 exit /b 1
exit /b 0
