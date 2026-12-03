@echo off
cd /d "%~dp0"
python -B -m tools.python.catalog.prepare_database
exit /b %ERRORLEVEL%
