@echo off
:: Double-click-friendly wrapper around deploy.ps1.
:: Uses pwsh (PowerShell 7) if available, falls back to Windows PowerShell.
:: -ExecutionPolicy Bypass avoids a global ExecutionPolicy change on the box.

setlocal
set "SCRIPT=%~dp0deploy.ps1"

where pwsh >nul 2>&1
if %ERRORLEVEL%==0 (
    pwsh -NoLogo -NoProfile -ExecutionPolicy Bypass -File "%SCRIPT%" %*
) else (
    powershell -NoLogo -NoProfile -ExecutionPolicy Bypass -File "%SCRIPT%" %*
)

exit /b %ERRORLEVEL%
