@echo off
REM Forbric build wrapper.
REM Script files cannot be run directly under the default execution policy,
REM so always invoke PowerShell with -ExecutionPolicy Bypass.
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0build.ps1" %*
exit /b %ERRORLEVEL%
