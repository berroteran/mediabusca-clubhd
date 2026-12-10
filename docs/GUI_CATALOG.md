# Club-HD 2026: base compartida de las interfaces

`data/Club-HD 2026.sqlite` es la proyección de lectura de V1 y V2.
Se regenera a partir de la base intermedia privada del actualizador.
El publicador construye también `shared/catalog-embedded.js` con el codificador compartido:
una única exportación comprimida con gzip y codificada en Base64 para ambas
interfaces. Abra el `index.html` de la raíz y elija V1 o V2: el catálogo carga
automáticamente, sin seleccionar archivos ni ejecutar un servidor.
Cada pestaña consulta en memoria la misma exportación de solo lectura.

La selección se deriva de las consultas actuales de `shared/catalog-data.js`,
los totales de `shared/launcher.js` y las comprobaciones de esquema del lector.
No se copiaron motores, disparadores de auditoría ni registros internos.

En V2, «Lo tengo» indica que la película está identificada en Jellyfin,
independientemente de su resolución. Tarjetas, fichas, filtros y la lista
«Lo tengo» comparten ese criterio; las tarjetas lo muestran con una banda
«✓ YA LA TENGO» a todo el ancho, debajo del póster.

Las marcas de cada enlace siguen exigiendo coincidencia de película y
resolución. V1 conserva ese criterio por enlace mediante su adaptador.
Tener una película en SD o 720p no marca como disponible un enlace 1080p o 4K.
Esta separación se calcula al consultar la exportación existente; no requiere
modificar SQLite ni regenerar el embebido.

En las fichas de película de V2, la medalla «La tengo» se superpone a la
esquina inferior derecha del póster.

## Datos incluidos

- Películas y enlaces; idioma, géneros, nombres de directores, pósteres y sinopsis.
- Última calificación IMDb disponible por película, sin las calificaciones anteriores.
- Reparto de `movie_cast` y los perfiles de actores y directores referenciados.
- Identificadores Jellyfin, relaciones con el catálogo y resoluciones: suficientes
  para reproducir exactamente «Lo tengo». No se copiaron rutas privadas de medios.
- Categorías y asignaciones; sagas, colecciones editoriales y sus miembros pendientes.
- Premios y nominaciones mostrados; vídeos YouTube utilizados como candidatos a tráiler.

`movie_award` guarda las candidaturas conciliadas. Tanto los listados de V1
como la ficha de V2 muestran el resultado, el certamen y la fuente disponible.
El importador concilia en la base intermedia privada. Allí archiva el respaldo,
las entradas de los proveedores y el informe de conflictos. Al publicar se
copian solo los campos visibles de premios. La clave interna de conciliación
permanece en la intermedia. Véase [mantenimiento y publicación](CATALOG_WORK.md).

Se mantienen 21 tablas con los nombres que ya consultan las interfaces. Solo
contienen los campos leídos por las pantallas y sus claves de relación. La base
no incluye `enrichment_*`, historial de identificaciones, registros de fusiones,
títulos alternativos no consultados ni evidencias técnicas.

## Duración de cortometrajes

V1 muestra la duración junto al enlace y V2 en la tarjeta y en la ficha. Se
muestra la duración en minutos de la obra identificada en IMDb.

Para actualizar la instalación local, importa el `title.basics.tsv.gz` de
IMDb a la base intermedia y revisa el resultado antes de regenerar la interfaz
con el [publicador](CATALOG_WORK.md):

```powershell
python -B -m tools.python.metadata.import_short_runtimes "C:\ruta\title.basics.tsv.gz"
```

La importación exige identificación, año, tipo y duración compatibles para
todo el lote. Conserva la evidencia y el SHA-256 del dataset en la intermedia.
Las duraciones importadas y el catálogo resultante son para uso personal
local según las [condiciones de IMDb](https://help.imdb.com/article/imdb/general-information/can-i-use-imdb-data-in-my-software/G5JTRESSHJBBHTGX).

## Títulos IMDb de uso personal

La ficha de V2 puede mostrar los títulos localizados de IMDb al abrirse desde
`file://`. Para actualizar esos títulos a partir de una copia local del
archivo oficial `title.akas.tsv.gz`, ejecuta desde la raíz del repositorio:

```powershell
python -B -m tools.python.metadata.prepare_local_imdb_titles "C:\ruta\title.akas.tsv.gz"
```

El módulo cruza los alias con los IMDb ID identificados del catálogo y genera
`private/imdb-titles.js`. Busca primero las variantes de Guatemala y México
para español y la de Estados Unidos para inglés. Ante variantes ambiguas, usa
otra región con un título identificable. En la ficha, el título internacional
ocupa el encabezado y el español aparece debajo si es distinto. Si falta el
internacional se usa el español, y si faltan ambos se usa el título del
catálogo. Para la línea del título original se usa el de IMDb si está
disponible y el del catálogo en su defecto. El año figura junto a las
calificaciones. El archivo privado queda fuera de la exportación compartida y
puede regenerarse después de actualizar el catálogo.

## Resultado de la copia del 2026-11-30

- Tamaño: **28.073.984 bytes (28,1 MB)**.
- Películas: **6.531**; enlaces registrados: **8.301**.
- Enlaces asociados que muestran las interfaces: **8.281**.
- Actores distintos mostrados: **141.088**; participaciones de reparto: **248.704**.
- Ítems Jellyfin: **370**; enlaces marcados «Lo tengo»: **369**, para **297 películas**.
- Relaciones SQLite sin errores; `quick_check`: `ok`.

Se ejecutó el código compartido que prepara los datos de ambas interfaces contra
el origen y contra la copia. Los resultados de arranque, actores, directores,
colecciones, detalles de películas y categorías de V1 coincidieron. Esta
comprobación compara los datos; no constituye una inspección visual del navegador.
La fuente conservó el mismo SHA-256 antes y después de copiarla.

## Volver a generar

Después de actualizar la única base y cerrar el escritor:

```powershell
python -B -m tools.python.catalog.prepare_database
```

El comando prepara el mismo archivo y regenera `shared/catalog-embedded.js`.
`build_gui_catalog.py` se conserva como alias del exportador: ya no copia tablas
ni crea una SQLite de salida. El actualizador usa las mismas 21 tablas y sus
columnas existentes, sin restaurar información de auditoría descartada.

El exportador comprueba que la decodificación recupera exactamente los bytes
originales y no modifica la SQLite. El navegador vuelve a verificar su SHA-256
antes de consultar. El JavaScript generado se incluye en Git por autorización
del propietario, con el catálogo, los identificadores Jellyfin y las marcas de
«Lo tengo». Así, descargar el repositorio permite abrir ambas versiones sin
preparar datos adicionales. La SQLite original y los tokens siguen excluidos.

El catálogo exportado funciona sin conexión; las imágenes y vídeos externos
necesitan conexión. Se requiere un navegador actual con WebAssembly,
DecompressionStream y Web Crypto (comprobado en Chrome para Windows con `file://`).

Los informes detallados de esta generación están fuera del proyecto:
`%LOCALAPPDATA%\Codex\scratch\club-hd-gui-catalog-20261130\`.
