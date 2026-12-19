@echo off
chcp 65001>nul
rem Persistence REMOVAL TEST, step 3: toolkit.jar has been deleted from mods/.
rem Same game directory, same world, fresh JVM. The client must enter the world
rem (world load + player join), let it tick, then quit and save through the
rem vanilla path only. No toolkit code exists in this process.
set "FORBRIC_HIDDEN_DESKTOP=1"
set "FORBRIC_EXTRA_JVM_ARGS=--sun-misc-unsafe-memory-access=allow"
powershell -NoProfile -ExecutionPolicy Bypass -File "E:\forbric\probe\demo\launch-real-client.ps1" -GameDir "C:\temp\tk-persist-gd2" -WorldName demo-world -RunSeconds 40 -ScreenshotIntervalSeconds 0 -EvidenceDir "E:\forbric\toolkit\evidence\persist2-removal"
if errorlevel 1 exit /b 1
exit /b 0
