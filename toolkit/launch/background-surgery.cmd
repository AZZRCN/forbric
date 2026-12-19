@echo off
chcp 65001>nul
rem Method-surgery proof lane. Two phases, each in its own fresh game JVM:
rem
rem   apply   run 1: surgery.json disables
rem           net.minecraft.world.item.ItemStack#getMaxStackSize()I
rem           with constant 1. A PASS requires getMaxStackSize()=1, the
rem           independent Items.DIAMOND.getDefaultMaxStackSize()=64, and
rem           isStackable()=false.
rem   revert  run 2 (fresh JVM, empty profile): a PASS requires the same call
rem           back at 64, independent 64, and isStackable()=true.
rem
rem A class transformed in one JVM cannot be untransformed in that JVM, so the
rem revert phase is a separate launch, not a button in the UI.
rem
rem This file does NOT trust the game process exit code. After each phase it
rem reads <gameDir>\toolkit\surgery-proof.json and exits non-zero unless
rem "proven" is true. An apply phase with actual=64 (reason
rem "provider-not-collected") is a FAILED proof, never a pass with a warning.
rem
rem Usage:  background-surgery.cmd [apply|revert]     (no argument = both phases)
rem
rem Stage both game dirs first:
rem   powershell -NoProfile -ExecutionPolicy Bypass -File E:\forbric\toolkit\launch\prepare-surgery.ps1
rem
rem The driver (SurgeryProof, -Dtoolkit.surgery.proof=true) writes
rem <gameDir>/toolkit/surgery-proof.json, a .PASS/.FAIL marker and
rem screenshots/01-surgery.png. One game JVM at a time.
set "PHASE=%~1"
set "FORBRIC_HIDDEN_DESKTOP=1"
set "FORBRIC_EXTRA_JVM_ARGS=--sun-misc-unsafe-memory-access=allow;-Dtoolkit.surgery.proof=true;-Dtoolkit.index.build=false"

if /I "%PHASE%"=="apply" goto apply
if /I "%PHASE%"=="revert" goto revert
if "%PHASE%"=="" goto both
echo usage: background-surgery.cmd [apply^|revert] 1>&2
exit /b 2

:both
call :apply
if errorlevel 1 exit /b 1
call :revert
exit /b %ERRORLEVEL%

:apply
powershell -NoProfile -ExecutionPolicy Bypass -File "E:\forbric\probe\demo\launch-real-client.ps1" -GameDir "C:\temp\tk-surgery-gd1" -WorldName demo-world -RunSeconds 90 -ScreenshotIntervalSeconds 0 -EvidenceDir "E:\forbric\toolkit\evidence\surgery-2026-12-06"
call :check "C:\temp\tk-surgery-gd1" apply
exit /b %ERRORLEVEL%

:revert
powershell -NoProfile -ExecutionPolicy Bypass -File "E:\forbric\probe\demo\launch-real-client.ps1" -GameDir "C:\temp\tk-surgery-gd2" -WorldName demo-world -RunSeconds 90 -ScreenshotIntervalSeconds 0 -EvidenceDir "E:\forbric\toolkit\evidence\surgery-2026-12-06-revert"
call :check "C:\temp\tk-surgery-gd2" revert
exit /b %ERRORLEVEL%

:check
powershell -NoProfile -Command "$p = Join-Path '%~1' 'toolkit\surgery-proof.json'; if (-not (Test-Path -LiteralPath $p)) { Write-Host 'SURGERY-PROOF-MISSING path=' $p; exit 4 }; $j = Get-Content -LiteralPath $p -Raw | ConvertFrom-Json; if ($j.proven -ne $true) { Write-Host ('SURGERY-PROOF-FAILED phase=' + $j.phase + ' reason=' + $j.reason + ' actual=' + $j.actualMaxStackSize + ' independent=' + $j.independentItemMaxStackSize); exit 3 }; if ($j.phase -ne '%~2') { Write-Host ('SURGERY-PROOF-WRONG-PHASE expected=%~2 got=' + $j.phase); exit 5 }; Write-Host ('SURGERY-PROOF-PASS phase=' + $j.phase + ' actual=' + $j.actualMaxStackSize + ' independent=' + $j.independentItemMaxStackSize + ' stackable=' + $j.isStackable); exit 0"
exit /b %ERRORLEVEL%
