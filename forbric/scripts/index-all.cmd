@echo off
REM Forbric index-all wrapper: index every upstream tree, validate, report.
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0index-all.ps1" %*
exit /b %ERRORLEVEL%
