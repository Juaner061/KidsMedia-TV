@echo off
setlocal
chcp 65001 >nul
cd /d "%~dp0"
"%~dp0runtime\python.exe" -X utf8 "%~dp0backend\core\asr\download_model.py"
pause
