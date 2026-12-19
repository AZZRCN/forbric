@echo off
chcp 65001>nul
rem Author-mode evidence: provenance readers + impact, measured index time.
rem One short launch, hidden desktop, fresh game dir copy, in-game framebuffer screenshot.
set "FORBRIC_HIDDEN_DESKTOP=1"
set "FORBRIC_EXTRA_JVM_ARGS=--sun-misc-unsafe-memory-access=allow;-Dtoolkit.author.proof=true;-Dtoolkit.index.build=true;-Dtoolkit.refs.budget.ms=4000"
powershell -NoProfile -ExecutionPolicy Bypass -File "E:\forbric\probe\demo\launch-real-client.ps1" -GameDir "C:\temp\tk-author-gd2" -WorldName demo-world -RunSeconds 70 -ScreenshotIntervalSeconds 0 -EvidenceDir "E:\forbric\toolkit\evidence\author-2026-12-05"
if errorlevel 1 exit /b 1
exit /b 0
