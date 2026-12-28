@echo off
setlocal
set "ROOT_DIR=%~dp0"
set "SERVER_DIR=%ROOT_DIR%server"
set "VENV_DIR=%SERVER_DIR%\.venv"

if not exist "%VENV_DIR%\Scripts\python.exe" (
  python -m venv "%VENV_DIR%"
)

call "%VENV_DIR%\Scripts\activate.bat"
python -m pip install --quiet -r "%SERVER_DIR%\requirements.txt" pyinstaller

pyinstaller --noconfirm --clean --onefile --name PhoneCamStudio ^
  --paths "%SERVER_DIR%" ^
  --add-data "%SERVER_DIR%\web;web" ^
  --collect-all zeroconf ^
  --collect-all qrcode ^
  --distpath "%ROOT_DIR%dist" ^
  --workpath "%ROOT_DIR%build\pyinstaller" ^
  "%SERVER_DIR%\run_entry.py"

echo.
echo Built Windows executable: %ROOT_DIR%dist\PhoneCamStudio.exe
