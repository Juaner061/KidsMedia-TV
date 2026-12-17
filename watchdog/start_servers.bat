@echo off
rem TV Assistant PC backend: start ASR(8300) + Media(8090) + Brain(8310),
rem each wrapped in a restart-on-crash supervisor window (minimized).
setlocal
rem 仓库根 = 本脚本上一级目录
set ROOT=%~dp0..
set LOGDIR=%ROOT%\watchdog\logs
if not exist "%LOGDIR%" mkdir "%LOGDIR%"

powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%ROOT%\watchdog\start_servers.ps1"
exit /b %errorlevel%
