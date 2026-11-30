@echo off
cd /d "%~dp0"
if not exist ".venv\Scripts\python.exe" (
  echo Setup has not been run yet. See README.md.
  pause
  exit /b 1
)
".venv\Scripts\python.exe" server.py %*
pause
