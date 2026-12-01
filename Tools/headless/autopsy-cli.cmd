@echo off
rem Runs Autopsy headless from the command line. See autopsy-cli.ps1 for details.
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0autopsy-cli.ps1" %*
exit /b %ERRORLEVEL%
