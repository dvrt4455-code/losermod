@echo off
cd /d "%~dp0"
echo Setting up the losermod trainer (one time, takes a few minutes)...
set PY=
py -3.12 --version >nul 2>nul && set PY=py -3.12
if not defined PY py -3 --version >nul 2>nul && set PY=py -3
if not defined PY python --version >nul 2>nul && set PY=python
if not defined PY (
  echo.
  echo Python was not found. Install Python 3.12 from https://www.python.org/downloads/windows/
  echo - "Windows installer 64-bit" - and tick "Add python.exe to PATH" in the installer, then run this again.
  pause
  exit /b 1
)
echo Using: %PY%
%PY% -m venv venv
if errorlevel 1 (echo Could not make the venv folder. & pause & exit /b 1)
venv\Scripts\python -m pip install --upgrade pip
venv\Scripts\python -m pip install numpy
echo Installing PyTorch with NVIDIA GPU support...
venv\Scripts\python -m pip install torch --index-url https://download.pytorch.org/whl/cu128
if errorlevel 1 venv\Scripts\python -m pip install torch --index-url https://download.pytorch.org/whl/cu126
if errorlevel 1 (
  echo GPU version failed, installing the normal version instead...
  venv\Scripts\python -m pip install torch
)
venv\Scripts\python -c "import torch; print('GPU found: ' + torch.cuda.get_device_name(0) if torch.cuda.is_available() else 'No NVIDIA GPU found, training will use the CPU - slower, still works')"
echo.
echo Done. The trainer now starts by itself with Minecraft (or run start_trainer.bat).
pause
