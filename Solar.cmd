@echo off
setlocal
set "PSModulePath="
powershell.exe -NoProfile -File "%~dp0SolarJewel\Solar.ps1" %*
if errorlevel 1 (
    echo Solar failed to start. See SolarJewel\README.md for setup.
    exit /b 1
)
