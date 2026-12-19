@echo off
chcp 65001>nul
rem Fast-reload measured proof: a plain full reload, the dependency map built during
rem a second full reload, a targeted reload of one language file (pause-screen text
rem visible), a targeted reload of one block texture (magenta stone wall, screenshots
rem compared), and a deliberately unknown path that must fall back to a full reload.
rem Own lane: -Dtoolkit.reloadproof=true drives it; the report is
rem <gameDir>/toolkit/fast-reload-proof.json. Stage the game dir with
rem toolkit\launch\prepare-fast-reload.ps1 first.
set "FORBRIC_HIDDEN_DESKTOP=1"
set "FORBRIC_EXTRA_JVM_ARGS=--sun-misc-unsafe-memory-access=allow;-Dtoolkit.reloadproof=true;-Dtoolkit.index.build=false"
powershell -NoProfile -ExecutionPolicy Bypass -File "E:\forbric\probe\demo\launch-real-client.ps1" -GameDir "C:\temp\tk-reload-gd1" -WorldName demo-world -RunSeconds 240 -ScreenshotIntervalSeconds 0 -EvidenceDir "E:\forbric\toolkit\evidence\fast-reload-2026-12-05"
if errorlevel 1 exit /b 1
exit /b 0
