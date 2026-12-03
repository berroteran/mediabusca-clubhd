@echo off
setlocal
cd /d "%~dp0"
set "WORK_DB=private\identity-work\identity-work.sqlite"
if /i "%~1"=="initialize-work" (
  python -B -m tools.python.catalog.catalog_work --initialize
  if errorlevel 1 exit /b 1
  exit /b 0
)
if not exist "%WORK_DB%" (
  echo No existe la base intermedia. Ejecuta Actualizar-Datos.bat initialize-work.
  pause
  exit /b 1
)
if "%~1"=="" (
  echo Uso: Actualizar-Datos.bat comando [opciones]
  echo Ejemplo: Actualizar-Datos.bat sync-jellyfin --url URL --parent-id ID --token-file private\Jellyfin-token.txt
  echo Los cambios quedan en la base intermedia. Usa publish-interface para regenerar V1 y V2.
  pause
  exit /b 1
)
if /i "%~1"=="publish-interface" (
  python -B -m tools.python.catalog.prepare_database
  if errorlevel 1 exit /b 1
  exit /b 0
)
for %%A in (%*) do (
  if "%%~A"=="--db" (
    echo No indiques --db: el actualizador utiliza la base intermedia.
    pause
    exit /b 1
  )
)
set "BUILD_DIR=%LOCALAPPDATA%\Codex\scratch\club-hd-updater-build"
call mvn -q -f tools\java\catalog-classifier\pom.xml "-Dcatalog.build.directory=%BUILD_DIR%" -Dmaven.test.skip=true package
if errorlevel 1 exit /b 1
java "-Djava.io.tmpdir=%BUILD_DIR%" -jar "%BUILD_DIR%\catalog-classifier-1.0.0.jar" %* --db "%WORK_DB%"
set "updateResult=%ERRORLEVEL%"
if not "%updateResult%"=="0" exit /b %updateResult%
echo Resultado del proceso: %updateResult%
pause
exit /b %updateResult%
