@echo off
cd /d "%~dp0"
echo Setting up the losermod trainer (one time, takes a few minutes)...
where python >nul 2>nul
if errorlevel 1 (
  echo.
  echo Python was not found. Install Python 3.12 from https://www.python.org/downloads/
  echo and tick "Add python.exe to PATH" in the installer, then run this again.
  pause
  exit /b 1
)
python -m venv venv
if errorlevel 1 (echo Could not make the venv folder. & pause & exit /b 1)
venv\Scripts\python -m pip install --upgrade pip
venv\Scripts\python -m pip install numpy
echo Installing PyTorch with NVIDIA GPU support...
venv\Scripts\python -m pip install torch --index-url https://download.pytorch.org/whl/cu124
if errorlevel 1 (
  echo GPU version failed, installing the normal version instead...
  venv\Scripts\python -m pip install torch
)
venv\Scripts\python -c "import torch; print('GPU found: ' + torch.cuda.get_device_name(0) if torch.cuda.is_available() else 'No NVIDIA GPU found, training will use the CPU - slower, still works')"
echo.
echo Done. The trainer now starts by itself with Minecraft (or run start_trainer.bat).
pause
