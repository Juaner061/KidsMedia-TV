@echo off
setlocal
chcp 65001 >nul
cd /d "%~dp0"
set "MODEL=%~dp0sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17.tar.bz2"
if exist "%MODEL%" (
    "%~dp0runtime\python.exe" -X utf8 "%~dp0backend\core\asr\download_model.py" --archive "%MODEL%"
) else (
    "%~dp0runtime\python.exe" -X utf8 "%~dp0backend\core\asr\download_model.py"
)
pause
