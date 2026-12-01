@echo off
cd /d "%~dp0"
python scripts\prepare_database.py
if errorlevel 1 echo No se pudo preparar la base. Revisa el mensaje anterior.
pause
