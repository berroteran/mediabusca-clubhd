@echo off
setlocal
cd /d "%~dp0"
python -B -m tools.python.catalog.catalog_statistics
if errorlevel 1 (
    echo No se pudo actualizar el comparativo privado. Se abrira el catalogo publicado.
    start "" "%~dp0estadisticas.html"
    pause
    exit /b 1
)
start "" "%~dp0estadisticas.html"
