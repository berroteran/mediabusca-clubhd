@echo off
setlocal
cd /d "%~dp0"
if not exist "data\Club HD 2026.sqlite" (
  echo No existe la base "data\Club HD 2026.sqlite". No se creara un catalogo vacio.
  pause
  exit /b 1
)
if "%~1"=="" (
  echo Uso: Actualizar-Datos.bat comando [opciones]
  echo Ejemplo: Actualizar-Datos.bat sync-jellyfin --url URL --parent-id ID --token-file private\Jellyfin-token.txt
  echo La base es siempre "data\Club HD 2026.sqlite". Java no es utilizado por las interfaces web.
  pause
  exit /b 1
)
for %%A in (%*) do (
  if "%%~A"=="--db" (
    echo No indiques --db: este proyecto utiliza una sola base.
    pause
    exit /b 1
  )
)
if not exist tools\java\catalog-classifier\target\catalog-classifier-1.0.0.jar (
  call mvn -f tools\java\catalog-classifier\pom.xml "-Dcatalog.build.directory=%LOCALAPPDATA%\Codex\scratch\club-hd-updater-build" -Dmaven.test.skip=true package
  if errorlevel 1 (
    pause
    exit /b 1
  )
  if not exist tools\java\catalog-classifier\target mkdir tools\java\catalog-classifier\target
  copy /y "%LOCALAPPDATA%\Codex\scratch\club-hd-updater-build\catalog-classifier-1.0.0.jar" tools\java\catalog-classifier\target\catalog-classifier-1.0.0.jar >nul
  if errorlevel 1 exit /b 1
)
java -jar tools\java\catalog-classifier\target\catalog-classifier-1.0.0.jar %* --db "data\Club HD 2026.sqlite"
set "updateResult=%ERRORLEVEL%"
if not "%updateResult%"=="0" exit /b %updateResult%
python -B -m tools.python.catalog.prepare_database
if errorlevel 1 set "updateResult=1"
echo Resultado del proceso: %updateResult%
pause
exit /b %updateResult%
