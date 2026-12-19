@echo off
chcp 65001>nul
rem Item-workshop in-game proof (one game JVM, hidden desktop).
rem
rem What the driver does, in order:
rem   1. prepares hotbar slot 0 with a diamond sword on the integrated server and
rem      the client mirror;
rem   2. opens the real ItemWorkshopScreen for hotbar slot 0 and applies a full
rem      edit (count 3, custom name, two lore lines, sharpness 10, unbreaking 4,
rem      an attack-damage modifier, unbreakable, damage 5, custom NBT) through the
rem      screen's own applyForEvidence (the same ItemTargets.write path as Apply);
rem   3. reads the integrated-server stack back and compares every field;
rem   4. saves, reloads, applies a named preset; refuses a version-99 preset and a
rem      malformed JSON preset;
rem   5. gives, duplicates and deletes through the real inventory path;
rem   6. edits the nearest villager's first offer when one is within 16 blocks;
rem   7. forces the game's own save and writes
rem      <gameDir>/toolkit/item-workshop-proof.json plus screenshots/01-item-workshop.png.
rem
rem Stage the game dir first:
rem   powershell -NoProfile -ExecutionPolicy Bypass -File E:\forbric\toolkit\launch\prepare-item-workshop.ps1
rem
rem Memory rule: do not start this while another game JVM runs or while the host
rem is short of free memory. See docs/ITEM-WORKSHOP.md section 5.
set "FORBRIC_HIDDEN_DESKTOP=1"
set "FORBRIC_EXTRA_JVM_ARGS=--sun-misc-unsafe-memory-access=allow;-Dtoolkit.item.proof=true;-Dtoolkit.index.build=false"
powershell -NoProfile -ExecutionPolicy Bypass -File "E:\forbric\probe\demo\launch-real-client.ps1" -GameDir "C:\temp\tk-item-gd1" -WorldName demo-world -RunSeconds 120 -ScreenshotIntervalSeconds 0 -EvidenceDir "E:\forbric\toolkit\evidence\item-workshop-2026-12-06"
if errorlevel 1 exit /b 1
exit /b 0
