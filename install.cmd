@echo off
setlocal
chcp 65001 >nul

where pwsh.exe >nul 2>&1
if errorlevel 1 (
    rem Let Windows PowerShell load its own modules if started from PowerShell 7.
    set "PSModulePath="
    set "PS_EXE=powershell.exe"
) else (
    set "PS_EXE=pwsh.exe"
)

echo 正在校验并安装 Epoch Nexus，请保持两个 Forge 实例关闭。
"%PS_EXE%" -NoProfile -ExecutionPolicy Bypass -File "%~dp0scripts\install_releases.ps1" %*
set "EXIT_CODE=%ERRORLEVEL%"

echo.
if "%EXIT_CODE%"=="0" (
    echo 1.18.2-Forge 和 1.20.1-Forge 均已安装并通过校验。
) else (
    echo 安装未全部完成，请查看上方提示。
)
if not defined NEXUS_NO_PAUSE pause
exit /b %EXIT_CODE%
