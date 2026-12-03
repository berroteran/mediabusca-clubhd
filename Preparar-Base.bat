@echo off
cd /d "%~dp0"
python -B -m tools.python.catalog.prepare_database
if errorlevel 1 echo No se pudo preparar la base. Revisa el mensaje anterior.
pause
