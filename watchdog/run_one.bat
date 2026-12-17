@echo off
rem Restart-on-crash wrapper: run_one.bat <logfile> <script>
rem Restarts the python server 5s after any exit, forever.
setlocal
rem KMTV_PY > project .venv > PATH.
set "PY=%KMTV_PY%"
if not defined PY if exist "%~dp0..\.venv\Scripts\python.exe" set "PY=%~dp0..\.venv\Scripts\python.exe"
if not defined PY set "PY=python"
set "LOG=%~1"
set "SCRIPT=%~2"

:loop
"%PY%" -X utf8 "%SCRIPT%" >> "%LOG%" 2>&1
echo [%date% %time%] server exited rc=%errorlevel%, restart in 5s >> "%LOG%"
timeout /t 5 /nobreak >nul
goto loop
