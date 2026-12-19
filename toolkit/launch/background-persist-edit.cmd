@echo off
chcp 65001>nul
rem Persistence removal test, step 2 of 3: EDIT.
rem Applies entity NBT, block-entity, player-data and level.dat edits through the
rem same PatchStore path the GUI uses, verifies the saved form, exports the patch
rem set, and forces the game's own full save.
set "FORBRIC_HIDDEN_DESKTOP=1"
set "FORBRIC_EXTRA_JVM_ARGS=--sun-misc-unsafe-memory-access=allow;-Dtoolkit.persist.proof=true;-Dtoolkit.persist.mode=edit;-Dtoolkit.index.build=false"
powershell -NoProfile -ExecutionPolicy Bypass -File "E:\forbric\probe\demo\launch-real-client.ps1" -GameDir "C:\temp\tk-persist-gd1" -WorldName demo-world -RunSeconds 60 -ScreenshotIntervalSeconds 0 -EvidenceDir "E:\forbric\toolkit\evidence\persist-edit"
if errorlevel 1 exit /b 1
exit /b 0
