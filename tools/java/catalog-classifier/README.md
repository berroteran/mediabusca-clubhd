# Actualizador del catálogo compacto

La base de mantenimiento es `private/identity-work/identity-work.sqlite` desde la raíz del proyecto.
`CatalogApplication` usa `CompactCatalogRepository` y no migra el esquema.
V1 y V2 nunca llaman este proceso.

El actualizador escribe en la base intermedia privada; véase el
[flujo de búsqueda, revisión y carga](../../../docs/IDENTITY_WORKFLOW.md).
`enrich` y `retry-unresolved` conservan sus resultados en esa auxiliar y no
escriben fallos ni candidatos en el catálogo de la interfaz. La carga se realiza con
`apply-identities`.

Use el lanzador de la raíz para actualizar la intermedia y publicar la proyección cuando esté revisada:

```powershell
.\Actualizar-Datos.bat verify
.\Actualizar-Datos.bat publish-interface
.\Actualizar-Datos.bat refresh-metadata
.\Actualizar-Datos.bat sync-jellyfin --url <URL> --parent-id <ID> --token-file private\Jellyfin-token.txt
```

Los comandos admitidos se enumeran al ejecutar el JAR sin argumentos. Las
operaciones antiguas de auditoría, reclasificación global, títulos alternativos,
migración y exportación HTML están retiradas para preservar el esquema compacto.
El exportador activo es `tools/python/catalog/export_embedded_catalog.py`.

El contenido siguiente es documentación histórica del esquema anterior; sus
comandos no forman parte del flujo operativo actual.

---

# Catalog Classifier

> En el proyecto consolidado, este módulo es un proceso independiente de
> actualización. La base operativa es `../data/catalog.sqlite` desde esta
> carpeta, o `data/catalog.sqlite` desde la raíz del proyecto. V1 y V2
> consultan SQLite directamente con JavaScript; no llaman este módulo.
> Los comandos de exportación descritos abajo son herramientas históricas;
> no deben utilizarse para sobrescribir las interfaces actuales.

Clasificador local y auditable para el catálogo Club-HD. Importa los enlaces, conserva la procedencia, guarda el estado en SQLite y genera un HTML estático.

## Ejecución base

```powershell
mvn test package
$jar = 'target/catalog-classifier-1.0.0.jar'
java -jar $jar import-original-links --db ../data/catalog.sqlite --source <HTML_ORIGEN>
java -jar $jar refresh-source-link-metadata --db ../data/catalog.sqlite
\# Configurar una sola vez con el token de lectura v4 de TMDb.
$env:TMDB_API_TOKEN = '<token-de-lectura-v4>'
java -jar $jar enrich --db ../data/catalog.sqlite --limit 100
java -jar $jar refresh-metadata --db ../data/catalog.sqlite
java -jar $jar refresh-titles --db ../data/catalog.sqlite
java -jar $jar normalize-title-variants --db ../data/catalog.sqlite
java -jar $jar refresh-ratings --db ../data/catalog.sqlite
java -jar $jar refresh-director-profiles --db ../data/catalog.sqlite
java -jar $jar load-imdb-ratings --db ../data/catalog.sqlite --ratings C:\datos\title.ratings.tsv.gz
java -jar $jar classify --db ../data/catalog.sqlite
java -jar $jar export-html --db ../data/catalog.sqlite --output ..\outputs\catalog-classification.html
java -jar $jar verify --db ../data/catalog.sqlite
```

`Todas` siempre se genera desde el catálogo completo. Las categorías importadas del Markdown quedan marcadas como `EDITORIAL`; las automáticas se identifican como `RULE` y solo se generan cuando existe metadata enriquecida.

Cada URL original conserva una fila única en `links`. Su título y año
publicados se mantienen separados de la identidad canónica de la película.
La calidad, el método, la variante y Dual se guardan en esa misma fila; no se
persisten idiomas. Las apariciones en archivos permanecen como procedencia.

El inventario físico único es `links`, con URL, título extraído, año, variante,
calidad, método, Dual y FK directa `movie_id`. No se guardan idiomas por enlace
ni existen `link_details`/`link_movie_match`. `source_link` y
`source_link_metadata` son vistas compatibles. Ambas interfaces visuales usan
`../data/catalog.sqlite`; véase [el ERD](../../../docs/DATABASE_ERD.md).
`import-original-links` conserva los originales sin crear películas nuevas;
`migrate-links` inicializa el esquema. Ensaye migraciones sobre una copia.

`movie` concentra una sola fila por entrada de película: `canonical_title` conserva nuestro nombre; `normalized_title` es un nombre de búsqueda sin acentos latinos, con puntuación y etiquetas técnicas normalizadas; `release_year` conserva el año del inventario; `english_title`, `international_title` y `original_title` mantienen los nombres documentados por el proveedor. El título inglés sólo se completa con una traducción `LOCALIZED` explícitamente inglesa, un `ORIGINAL` cuyo idioma original es inglés o un registro `ENGLISH` documentado; la etiqueta heredada `INTERNATIONAL/en` no acredita por sí sola que el texto esté en inglés. Los valores ausentes permanecen nulos. `normalized_key` sigue identificando el inventario original y no se recalcula ni se hace equivalente a `normalized_title`.

Las columnas `tmdb_id`, `imdb_id`, `matched_title`, `match_confidence`, `match_status`, `match_updated_at` y `title_updated_at` también se almacenan en esa misma fila. Las tablas antiguas `external_match` y `movie_primary_title` se migran a vistas de compatibilidad de sólo lectura; la primera sólo proyecta películas con `match_status` no nulo y la segunda expone `canonical_title` como `inventory_title`. Los escritores actualizan `movie`, nunca hacen `UPSERT` sobre las vistas. Las variantes localizadas y alternativas históricas siguen en `movie_title_variant` (1:N); los enlaces conservan sus títulos completos en `source_link.source_title`. La migración de columnas no decide fusiones por compartir TMDB/IMDb ni añade restricciones únicas a esos IDs o al nombre de búsqueda; la unificación de duplicados exige la revisión y trazabilidad descritas a continuación.

`MovieIdentitySchema.migrate` realiza la consolidación de forma transaccional e idempotente al inicializar el repositorio. Antes de retirar las tablas duplicadas copia y comprueba sus valores no nulos, incluidos sus literales y fechas; una discrepancia con valores centrales existentes o con el nombre del inventario aborta y revierte la migración. Esta operación debe ensayarse sobre un respaldo consistente antes de abrir la base autorizada para actualizarla. La evidencia y el historial de identidad permanecen en las tablas de auditoría existentes.

La unificación revisada de películas duplicadas conserva sus registros de origen en `movie_record_identity`: cada `record_id` histórico resuelve al `movie_id` activo, con su clave, nombre, año y JSON originales. El repositorio no crea esta tabla ni decide fusiones por coincidencia de IDs. Cuando la migración ya la incorporó, `upsertMovie` y `findMovieId` consultan también las claves históricas antes de crear una película; un nombre absorbido devuelve el ID canónico y conserva su alias sin sobrescribir el nombre principal. `upsertSourceLink` resuelve igualmente los IDs antiguos. Las claves activas e históricas contradictorias o las redirecciones sin destino se rechazan.

Las nuevas películas reciben un ID superior al máximo de los IDs activos e históricos, evitando reutilizar un registro absorbido. El repositorio conserva un autorregistro con JSON y SHA-256 reales. `original_sha256` identifica la representación JSON canónica: objetos con claves ordenadas recursivamente, arrays en su orden original, serialización compacta y Unicode UTF-8 sin convertir números en texto. Este contrato coincide con `json.dumps(json.loads(original_record_json), sort_keys=True, separators=(',', ':'), ensure_ascii=False)` del motor. Si un trigger ya capturó un JSON mínimo con hash nulo, se completa su hash canónico sin reescribir el literal de `original_record_json`. El trigger de respaldo debe rechazar la reutilización de cualquier `record_id`, incluidos IDs asignados automáticamente por SQLite. Sin registro histórico, el repositorio mantiene el funcionamiento previo sin crearlo implícitamente.

`movie.checked` es un booleano de comprobación positiva, con valor inicial `0`; no se deduce de `MATCHED`, de tener IDs ni de haber realizado una consulta. Puede ser `1` cuando hay al menos un ID válido y todos los IDs presentes están verificados para la misma obra con nombre/alias, año y tipo compatibles. Una identidad confirmada sólo en IMDb puede estar comprobada y seguir pendiente de TMDB. No encontrado, contradicción o error no constituyen comprobación positiva.

Cada comprobación conserva ejecución, fecha, resultado (`PASS`, `REJECT` o `ERROR`), regla, IDs verificados, identidad comparada y referencias de evidencia en `movie_identity_check`. Su FK apunta a `movie_record_identity(record_id)` cuando existe el registro histórico, y a `movie(id)` en bases anteriores. `movie_identity_input` genera el JSON exacto que deben compartir productor y guarda SQL; no se reconstruye en cada cliente con otro orden o codificación. La guarda exige un `PASS` ligado al estado actual y a todos sus IDs (IMDb vacío se trata como ausente); la verificación real de las fuentes corresponde al productor de ese `PASS`.

Las auditorías son de sólo anexado: no se modifican ni borran. Para la identidad actual prevalece el último resultado sustantivo (`PASS` o `REJECT`, según el ID de auditoría); un `ERROR` posterior no elimina una comprobación positiva anterior. Un `REJECT` del estado actual desactiva `checked` y bloquea la reutilización del `PASS` revocado hasta registrar otro `PASS`. Un rechazo referido a una identidad anterior no afecta a la nueva identidad ya comprobada.

Cambiar cualquiera de los doce campos de identidad invalida `checked` automáticamente, incluidos los nombres multilingües, año, clave, IDs y estado. Calidad, audio y fechas de actualización por sí solos no lo invalidan. Primero se guarda un cambio de identidad con `checked=0` y después se registra la comprobación del estado nuevo; no se puede mezclar el cambio y una activación positiva en el mismo `UPDATE`. La migración no realiza búsquedas ni completa comprobaciones históricas automáticamente. Actualiza únicamente el trigger propio del registro histórico para que las nuevas altas capturen todas las columnas actuales, sin reescribir los JSON o hashes anteriores ni los triggers ajenos.

`Director's Cut` se deriva exclusivamente de enlaces cuya fuente declara de forma explícita `Director's Cut`, `Director Cut` o `Final Cut`. No asume que una edición `Extended`, `Unrated` o remasterizada represente la versión deseada por el director; el enlace mostrado es precisamente el de la edición declarada.

`refresh-metadata` actualiza países, idioma, géneros, productoras, dirección, palabras clave y el reparto disponible de cada coincidencia TMDb verificada. `refresh-ratings` guarda por separado la valoración, número de votos, popularidad y fecha de captura de TMDb. Después de ejecutar `classify`, genera la categoría `TMDb >= 7.5`; no sustituye ni mezcla ese indicador con IMDb. `refresh-director-profiles` busca retratos solo de los directores incluidos en `Obras cumbre de sus directores`, primero por coincidencia exacta y luego por el crédito de una película TMDb verificada. Los premios se almacenan con organismo, nombre, resultado y procedencia; la curaduría actual registra los ganadores de `Academy Awards / Best Picture` presentes en la sección `Premiadas`.

## Enriquecimiento y límites de calidad

`enrich` requiere una credencial del usuario (`TMDB_API_TOKEN`) y no se ejecuta sin ella. Consulta TMDb, guarda países, idioma original, géneros, compañías, director y palabras clave. Solo persiste metadata cuando título normalizado y año coinciden con confianza alta; las coincidencias ambiguas quedan registradas para revisión y no alimentan reglas automáticas.

Las calificaciones IMDb no se infieren ni se consultan mediante scraping. Tras resolver los IDs de TMDb, descargue el dataset oficial `title.ratings.tsv.gz` de [IMDb Non-Commercial Datasets](https://datasets.imdbws.com/) y cárguelo con `load-imdb-ratings`. Cada fila conserva fecha de captura y número de votos; las categorías `IMDb >= 7.5` e `IMDb < 2` se generan en el siguiente `classify`.

## Correcciones manuales auditables

Cuando una película no tenga una coincidencia TMDb segura, genere la plantilla y complete solo `tmdb_id` con un ID verificado:

```powershell
java -jar $jar export-overrides-template --db ../data/catalog.sqlite --output ..\outputs\tmdb-overrides-template.csv
java -jar $jar apply-overrides --db ../data/catalog.sqlite --input ..\outputs\tmdb-overrides-template.csv
java -jar $jar classify --db ../data/catalog.sqlite
```

`apply-overrides` consulta el ID elegido en TMDb, reemplaza la coincidencia pendiente y guarda metadata, colección e ID IMDb de forma trazable.

## Comparación con Jellyfin

La sincronización es de solo lectura del servidor: actualiza la instantánea
local de Jellyfin sin modificar archivos, metadatos ni bibliotecas remotas.
IMDb es la llave principal para cruzar las películas ya existentes e
identificadas en el catálogo, incluidas las que solo tienen identidad IMDb.
Cuando Jellyfin no informa IMDb, se usa TMDb como segunda llave. Si informa
un IMDb distinto, TMDb no lo sustituye para forzar una coincidencia. No se
cruza solo por título/año ni se crean fichas.

En **V2**, `Lo tengo` indica que la película está identificada en Jellyfin,
independientemente de la resolución de sus archivos o de los enlaces del
catálogo. Las tarjetas muestran la banda `✓ YA LA TENGO` y la ficha muestra
la medalla sobre el póster. Los filtros y la lista usan el mismo criterio.

En **V1** y en las marcas individuales de los enlaces de ambas versiones,
la película y la resolución exacta del enlace deben coincidir con Jellyfin.
La sincronización consulta las dimensiones y el entrelazado de las pistas
de vídeo de todas las fuentes disponibles y guarda sus resoluciones en
`jellyfin_movie_quality`. Se usan las bandas de resolución de Jellyfin
(incluidos vídeos recortados, por ejemplo 1920×800 como 1080p), se conserva
la distinción 1080i/1080p y las resoluciones SD se agrupan como en el catálogo.
No se deduce la resolución del nombre del archivo. Sin dimensiones de vídeo
o sin resolución declarada en el enlace, ese enlace no recibe la marca.
Una instantánea anterior requiere volver a ejecutar `sync-jellyfin` para
obtener las resoluciones; exportarla por sí sola no las inventa.

Después de sincronizar la intermedia, el publicador regenera la proyección
y el embebido compartido por V1 y V2. Las bases de trabajo y las credenciales
permanecen locales; solo se distribuye la exportación autorizada.

```powershell
# Desde la raíz del repositorio:
.\Actualizar-Datos.bat sync-jellyfin --url <URL> --parent-id <ID> --token-file private\Jellyfin-token.txt
.\Actualizar-Datos.bat publish-interface
```

El [procedimiento de sincronización](../../../docs/JELLYFIN_SYNC.md) detalla
el respaldo, el ensayo, la publicación y la verificación separada de V1/V2.

El token se lee localmente desde el archivo indicado; no se guarda en SQLite, no se incluye en el HTML y no debe añadirse al repositorio.

## Selecciones editoriales en la versión 1

La instantánea revisada `tools/python/collections/fixtures/editorial-collections-20261128.json` contiene exclusivamente AFI 100 Movies (2007), ganadoras del César a mejor película (1976–2026) y ganadoras de Japan Academy a mejor película (1978–2026). Son 100, 52 y 49 entradas, respectivamente. El empate César de 1984 conserva ambas ganadoras; la categoría histórica `Meilleur Film de l'année` de 1987 también se incluye. Las nominadas no se importan.

Las selecciones se guardan en `editorial_collection` y `editorial_collection_member`, separadas de las sagas de TMDb. Cada integrante conserva posición, año del premio/selección, año de estreno, identificadores y URL de procedencia. La instantánea conserva además el título oficial y la evidencia de resolución de identidad; los casos ambiguos se revisaron por título, año y dirección. Las diferencias de fecha de *The African Queen* y *The Eternal Zero* están documentadas en esa evidencia.

```powershell
java -jar target/catalog-classifier-1.0.0.jar import-editorial-collections --db ../data/catalog.sqlite --input curation/editorial-collections-20261128.json
java -jar target/catalog-classifier-1.0.0.jar export-html --db ../data/catalog.sqlite --baseline ..\clasificacion-peliculas.html --output ..\outputs\catalog-editorial.html
```

`--baseline` conserva los datos y marcas de la versión 1 existente y añade/reemplaza las selecciones por su clave estable. Los miembros se cruzan por ID TMDb verificado, sin crear películas en el inventario. Si existen varias variantes de enlace, se prefiere una cuya resolución figure disponible en el HTML base; de lo contrario se elige un enlace estable. Los miembros sin enlace se conservan como `Falta`. Las selecciones mantienen su puesto AFI o año del premio y muestran una etiqueta pequeña con fuente y edición; las sagas existentes muestran `Fuente: TMDb`. La fuente de cada selección puede abrirse desde su vista de detalle.

`tools/python/collections/prepare_editorial_collections.py` está adaptado al esquema compacto de la base intermedia común: lee los IDs y los títulos canónico/original desde `movie` y conserva las ambigüedades para revisión. Ya no consulta las tablas históricas `external_match`, `movie_title_variant` ni `movie_primary_title`. Archiva las capturas oficiales y el JSON preparado en `work_artifact` y `work_artifact_ref`, sin cambiar películas, colecciones ni datos de Jellyfin. La proyección de la interfaz no se admite como base de trabajo. Véase el [flujo editorial vigente](../../../docs/CATALOG_WORK.md#preparación-de-colecciones-editoriales).

`tools/python/collections/resolve_editorial_identities.py` es la utilidad histórica que consulta TMDb y genera un JSON; este ajuste no modifica su flujo. La preparación y la resolución no equivalen a importar una selección. La importación exige una instantánea revisada; los comandos y ejemplos históricos de esta sección no autorizan escribir ni publicar la proyección web.

### Reconciliar una saga

Para resolver exclusivamente los miembros antes marcados como `Falta` de una saga TMDb existente:

```powershell
java -jar $jar export-html --db <copia-sqlite> --baseline <html-actual> --reconcile-collection <id-tmdb> --output <html-revisado>
```

El cruce utiliza la identidad TMDb del catálogo y exige un título/año único dentro de esa saga y un enlace presente en `Todas` del HTML base. Conserva su disponibilidad por resolución, las demás colecciones y todo el HTML fuera de los datos JSON. Los miembros aún sin coincidencia conservan `Falta`; este modo no importa ni actualiza selecciones editoriales. Sin esta opción se mantiene el comportamiento habitual de `--baseline`.

### Mosfilm

`tools/python/collections/fixtures/mosfilm-catalog-20261128.json` incorpora el catálogo oficial de Mosfilm como selección de tipo `CATALOG`, con nombre corto y etiqueta `Fuente: Mosfilm`. Representa las fichas del estudio, no una lista exhaustiva de todo el cine soviético o ruso. La captura recorre las 65 páginas públicas y conserva las 1.612 fichas, sus URLs y datos de procedencia. La auditoría de captura y resolución queda en `outputs/mosfilm-20261128/mosfilm-audit.json` desde la raíz del proyecto.

Se identificaron 1.269 fichas por título, año y dirección; dos corresponden a versiones de la misma película y se agrupan conservando ambas fuentes. La colección contiene 1.268 películas identificadas y 278 fichas `Por identificar`. Diez series se excluyen y otras 55 fichas se muestran aparte como `Formato por confirmar`. Una identidad pendiente no se etiqueta como `Falta`, ni se inventa un identificador. TMDb se utiliza para resolver identidades, mientras Mosfilm determina la pertenencia. La excepción de fecha de *Комиссар* conserva el año de la ficha oficial y su explicación documentada.

Los catálogos de estudio conservan todos los enlaces y resoluciones coincidentes del inventario. Cada enlace muestra exclusivamente su propia disponibilidad Jellyfin; las colecciones anteriores mantienen su presentación. La importación no crea películas ni enlaces y solo reemplaza la selección indicada.

```powershell
$pilot = "$env:LOCALAPPDATA/Codex/scratch/club-hd-mosfilm"
python -B -m tools.python.collections.prepare_mosfilm_collection --output $pilot --workers 3
python -B -m tools.python.collections.resolve_mosfilm_collection --source "$pilot/mosfilm-source.json" --cache "$pilot/tmdb-cache" --token-file <token-local> --output "$pilot/mosfilm-catalog.json" --audit "$pilot/mosfilm-audit.json" --reviews tools/python/collections/fixtures/mosfilm-reviewed-identities-20261128.json --workers 3

# Comandos históricos con las rutas de la instalación original.
java -jar target/catalog-classifier-1.0.0.jar import-editorial-collections --db ../data/catalog.sqlite --input curation/mosfilm-catalog-20261128.json
java -jar target/catalog-classifier-1.0.0.jar export-html --db ../data/catalog.sqlite --baseline ../clasificacion-peliculas.html --output ../outputs/mosfilm-20261128/catalog-mosfilm.html
```

## Créditos y premios con trazabilidad

El módulo [enrichment](enrichment/README.md) amplía la misma base SQLite con todo el reparto y equipo técnico recibido de TMDB, participaciones complementarias de Wikidata, premios y nominaciones. Conserva múltiples cargos/personajes, declaraciones y evidencias por fuente. Tiene compilación, comandos y estado de actualización propios, y mantiene intactas las tablas utilizadas por las fichas visuales y la curaduría. Su documentación incluye piloto en copia, carga reanudable, verificación de evidencia y consulta/exportación de procedencia.
