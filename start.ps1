param([Parameter(ValueFromRemainingArguments=$true)]$ExtraArgs)
$ErrorActionPreference = "Stop"

$RootDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$ServerDir = Join-Path $RootDir "server"
$VenvDir = Join-Path $ServerDir ".venv"
$VenvPython = Join-Path $VenvDir "Scripts\python.exe"

if (-not (Test-Path $VenvPython)) {
    Write-Host "[PhoneCam Studio] Creating Python virtual environment..."
    python -m venv $VenvDir
}

Write-Host "[PhoneCam Studio] Ensuring core dependencies..."
& $VenvPython -m pip install --quiet -r (Join-Path $ServerDir "requirements.txt")

$env:PYTHONPATH = "$ServerDir;$env:PYTHONPATH"
& $VenvPython -m phonecam_server @ExtraArgs
