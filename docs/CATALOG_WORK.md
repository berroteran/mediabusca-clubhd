# Base intermedia y catálogo de la interfaz

- Intermedia privada: `private/identity-work/identity-work.sqlite`. Contiene el
  catálogo de trabajo, la cola de identidad y los archivos de respaldo y
  conciliación. Git ignora todo el directorio privado.
- Interfaz: `data/Club-HD 2026.sqlite` y su copia para abrir directamente en el
  navegador, `shared/catalog-embedded.js`. Ambos contienen la misma proyección
  SQLite de 21 tablas. No incluyen las colas, capturas, decisiones ni archivos
  históricos de la intermedia.

`Actualizar-Datos.bat` ejecuta los comandos Java sobre la intermedia. Las
operaciones de identidad usan esa misma base para registrar candidatos,
consultas y decisiones. En una descarga nueva, ejecuta primero `Actualizar-Datos.bat initialize-work`.
Con un SQLite local válido, lo lee como semilla. Si falta, valida el embebido
incluido y usa ese contenido para crear la intermedia privada. Para usar una
copia específica, ejecuta `python -B -m tools.python.catalog.catalog_work --initialize --seed <copia.sqlite>`.
La inicialización conserva cualquier intermedia existente y deja intactas la
proyección y su embebido. La primera publicación puede crear el SQLite local.

Para actualizar las marcas de biblioteca, seguir el
[procedimiento de sincronización Jellyfin](JELLYFIN_SYNC.md): una instantánea
compartida, con validación de V1 por enlace/resolución y de V2 por película.

La interfaz se regenera explícitamente después de
revisar el resultado:

```powershell
.\Actualizar-Datos.bat identity-report --report "$env:LOCALAPPDATA\Codex\scratch\club-hd-identity-report.html"
.\Actualizar-Datos.bat publish-interface
```

Para migrar una instalación con el nombre anterior, el publicador puede
crear `data/Club-HD 2026.sqlite` y actualizar los metadatos del embebido con
los mismos bytes SQLite de la publicación existente:

```powershell
python -B -m tools.python.catalog.catalog_work --rename-published
```

El modo de renombrado requiere que el archivo nuevo aún no exista. Si hay una
SQLite con el nombre anterior, se comprueba que sea idéntica al embebido.

Para conciliar premios, ejecuta el importador con la ruta de la intermedia,
el respaldo histórico comprimido, uno o más `--source` y un `--report` local.
Las fuentes, el respaldo y el informe se conservan en la intermedia por SHA-256.
Para repetir la conciliación con lo archivado:

```powershell
python -B -m tools.python.metadata.import_movie_awards private/identity-work/identity-work.sqlite --replay --report "$env:LOCALAPPDATA\Codex\scratch\club-hd-awards-report.json"
```

La proyección conserva certamen, categoría, resultado, año, ceremonia,
destinatarios y referencia de la fuente. La clave `event_key` solo se utiliza
para conciliar en la intermedia. El navegador conserva la lectura de copias
anteriores sin metadatos de premios.

Para preparar un piloto, copia la intermedia en un directorio local y usa
`python -B -m tools.python.catalog.catalog_work --work-db <copia.sqlite> --project <nueva.sqlite>`.
Las migraciones históricas de esquema se conservan para copias del esquema
correspondiente. La publicación valida la proyección y el respaldo privado
no se incorpora al archivo que consulta el navegador.

## Preparación de colecciones editoriales

`tools/python/collections/prepare_editorial_collections.py` prepara AFI,
César y Japan Academy con sus capturas oficiales. Utiliza la misma intermedia
que el resto de herramientas: `private/identity-work/identity-work.sqlite`.
Lee las identidades ya confirmadas en `movie`, con el título canónico y el
original disponibles en el esquema actual. No utiliza candidatos pendientes
ni reconstruye las antiguas tablas de alias. Los nombres sin coincidencia
única de título y año quedan como `UNRESOLVED` para revisión posterior.

Las tres capturas y el resultado se conservan, por SHA-256, en las tablas
existentes `work_artifact` y `work_artifact_ref`, con roles `editorial-source`
y `editorial-prepared`. No crea otra base ni tablas de trabajo adicionales.
El JSON de salida es una copia opcional del resultado archivado.

Desde la raíz del proyecto, para preparar una captura ya obtenida:

```powershell
python -B -m tools.python.collections.prepare_editorial_collections --sources <capturas-oficiales>
```

Para ensayarlo en una copia aislada, añada `--work-db <copia-intermedia.sqlite>`
y, si necesita examinar el JSON, `--output <resultado.json>`. La copia debe
conservar el marcador y el esquema de la base de mantenimiento. `--db` se
mantiene como alias de `--work-db` para llamadas anteriores.

La preparación solo añade artefactos privados: no cambia películas,
colecciones ni disponibilidad. Rechaza la base web, una SQLite sin el
marcador de mantenimiento y salidas que sobrescriban bases, capturas o el
artefacto del navegador, incluidos alias del mismo archivo. No importa las
selecciones ni ejecuta `publish-interface`; esos pasos requieren su alcance
y autorización propios. El importador Java fue el que cargó históricamente
las colecciones ya presentes en el catálogo.
