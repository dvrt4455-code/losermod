@echo off
cd /d "%~dp0"
if not exist venv\Scripts\python.exe (echo Run setup_trainer.bat first. & pause & exit /b 1)
venv\Scripts\python trainer.py
pause
