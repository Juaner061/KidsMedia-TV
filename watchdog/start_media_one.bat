@echo off
rem Start ONLY the media server supervisor (used when asr/brain already running).
for %%I in ("%~dp0..\media\media_server.py") do set "SCRIPT=%%~fI"
if not exist "%~dp0logs" mkdir "%~dp0logs"
start "KMTV-MEDIA" /min cmd /c ""%~dp0run_one.bat" "%~dp0logs\media.log" "%SCRIPT%""
