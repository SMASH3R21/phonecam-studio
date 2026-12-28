@echo off
setlocal
set "ROOT_DIR=%~dp0"
set "SERVER_DIR=%ROOT_DIR%server"
set "VENV_DIR=%SERVER_DIR%\.venv"

if not exist "%VENV_DIR%\Scripts\python.exe" (
  echo [PhoneCam Studio] Creating Python virtual environment...
  python -m venv "%VENV_DIR%"
)

call "%VENV_DIR%\Scripts\activate.bat"
echo [PhoneCam Studio] Ensuring core dependencies...
python -m pip install --quiet -r "%SERVER_DIR%\requirements.txt"

set "PYTHONPATH=%SERVER_DIR%;%PYTHONPATH%"
python -m phonecam_server %*
