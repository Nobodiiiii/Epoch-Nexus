@echo off
setlocal
chcp 65001 >nul
pushd "%~dp0"

where pwsh >nul 2>&1
if %ERRORLEVEL% EQU 0 (
    pwsh -NoProfile -ExecutionPolicy Bypass -File "%~dp0scripts\quickplay.ps1" %*
) else (
    powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0scripts\quickplay.ps1" %*
)

set "EXIT_CODE=%ERRORLEVEL%"
popd

if not "%EXIT_CODE%"=="0" (
    echo.
    echo [ERROR] quickplay failed with exit code %EXIT_CODE%.
    if /i "%NEXUS_NO_PAUSE%"=="" pause
    exit /b %EXIT_CODE%
)

if /i "%NEXUS_NO_PAUSE%"=="" timeout /t 2 >nul 2>&1
exit /b 0
