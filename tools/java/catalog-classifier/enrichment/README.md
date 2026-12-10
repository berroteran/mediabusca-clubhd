> Módulo histórico retirado del flujo activo. Rechaza `Club-HD 2026.sqlite`
> para no restaurar tablas de auditoría. Use el actualizador de la raíz.

# Catalog enrichment: TMDB + Wikidata

Extensión Java 21 para la misma base SQLite del catálogo. Se compila en un módulo independiente para que los cambios de presentación y sus procesos puedan continuar sin compartir `target` ni modificar sus tablas. Dependencias: las mismas versiones de SQLite/Jackson/JUnit del clasificador.

## Alcance y fuentes

- TMDB: todo el reparto (`cast`) y únicamente los cargos aprobados de dirección y guion de `crew`. Se conservan múltiples personajes por actor, sin límite de reparto. Se excluyen ayudantes y los demás oficios.
- Wikidata: resolución exacta por IMDb `P345` y TMDB película `P4947`; personas vinculadas por Wikidata y, si son únicos, TMDB persona `P4985`/IMDb `P345`. No se fusionan nombres.
- Participaciones Wikidata: `P161` (actores), `P725` y `P2438` (voz/narración), `P57` (director) y `P58` (guion). Se retienen declaraciones no obsoletas de estas propiedades.
- Premios/nominaciones: `P166`/`P1411` en la película y en cualquier entidad que relacione la declaración con la película mediante `P1686`, incluso si aún no aparece entre los créditos. No se atribuyen premios de carrera a películas ni premios individuales a todos los colaboradores.
- Una nominación no se deduce de una victoria. Se conservan ambas declaraciones si existen. La conciliación usa categoría, ceremonia/fecha y beneficiarios. Ceremonias diferentes siguen separadas; asociaciones de año o beneficiarios ambiguas permanecen pendientes y no inflan el contador de eventos confirmados.
- Cargos conservados en `enrichment_credit`: `Director`, `Co-Director`, `Screenplay`, `Writer`, `Co-Writer`, `Scenario Writer`, `Teleplay`, `Screenstory`, `Adaptation`, `Dialogue`, `Story`, `Original Story`, `Additional Writing`, `Series Writer` y `Staff Writer`, además de todo `CAST`. El criterio está centralizado en `SourceData.retainCredit` y también se aplica antes de escribir en SQLite.
- `received_credits` e `imported_credits` cuentan los créditos de los roles conservados, no todos los oficios recibidos en la respuesta original. La nota y el informe indican `CAST_DIRECTOR_WRITING`. Los premios y sus beneficiarios mantienen su tratamiento independiente.

Documentación oficial: [TMDB credits](https://developer.themoviedb.org/reference/movie-credits), [TMDB condiciones/atribución](https://developer.themoviedb.org/docs/faq), [Wikidata premios](https://www.wikidata.org/wiki/Wikidata:WikiProject_Award/en), [propiedades cinematográficas](https://www.wikidata.org/wiki/Wikidata:WikiProject_Movies/Properties), [acceso](https://www.wikidata.org/wiki/Wikidata:Data_access).

## Compilar y ejecutar

Desde esta carpeta (`catalog-classifier/enrichment`). El proceso es
independiente del navegador y usa la única base operativa del proyecto:

```powershell
mvn test package
$jar = 'target/catalog-enrichment-1.0.0.jar'
java -jar $jar tmdb --db ..\..\data\catalog.sqlite --token-file ..\..\private\TMDB-token.txt --limit 24 --cache ..\..\data\enrichment-cache --report ..\..\data\tmdb-report.json
java -jar $jar wikidata --db ..\..\data\catalog.sqlite --limit 24 --cache ..\..\data\enrichment-cache --report ..\..\data\wikidata-report.json
java -jar $jar verify --db ..\..\data\catalog.sqlite
java -jar $jar report --db ..\..\data\catalog.sqlite --report ..\..\data\coverage.json
java -jar $jar export --db ..\..\data\catalog.sqlite --output ..\..\data\credits-awards-evidence.jsonl
```

La credencial puede llegar también por `TMDB_API_TOKEN`. No se imprime ni se incluye en URLs/caché. No pasar el token directamente por la línea de comandos. La base debe existir; un error de ruta no crea otro catálogo.

Opciones de `tmdb`/`wikidata`: `--ids 1,2,3`, `--ids-file <txt>` (IDs locales), `--limit N`, `--force true`, `--offline true`, `--cache <directorio>`, `--report <json>`. TMDB admite `--workers 1..6` (4 por defecto). Las opciones booleanas requieren valor. Solo se procesan coincidencias TMDB verificadas del inventario. Las películas sin esa coincidencia permanecen pendientes del proceso de identificación existente.

Las nuevas tablas tienen estado/versionado propio: las capturas heredadas de diez actores no impiden la recarga. Una ejecución posterior omite éxitos de la versión actual; reintenta errores. `--force true` vuelve a procesar la selección, reutilizando caché válida hasta 24 horas. Para exigir consultas nuevas dentro de ese plazo, utilizar otro directorio de caché. `--offline true` permite reproducir las respuestas ya almacenadas, incluso antiguas, y falla explícitamente si falta alguna. Las entidades Wikidata tienen además versión de formato de caché.

La preparación Wikidata usa lotes de hasta 96 películas y hasta 40 entidades con declaraciones por petición, con un máximo de dos lecturas HTTP concurrentes y al menos un segundo entre solicitudes nuevas. Para identificar personas que solo aparecen en créditos se solicitan etiquetas e identificadores en lotes SPARQL de hasta 120, evitando descargar sus biografías completas. El acceso identifica el cliente, limita el ritmo y respeta `Retry-After`. Un aplazamiento largo bloquea nuevas peticiones y conserva su vencimiento en caché para respetarlo también tras reiniciar el proceso; la ejecución queda reanudable. Tres lotes de descubrimiento fallidos consecutivos activan el corte. Las consultas de red ocurren fuera de las transacciones SQLite. Las transacciones usan reserva de escritura `IMMEDIATE` y espera de hasta 60 segundos para evitar una conversión de lectura a escritura incompatible con otro escritor.

**Ejecutable estable:** copiar el JAR compilado a un nombre con su SHA256 antes de una carga larga. No recompilar/sustituir el JAR que un proceso Java está leyendo. El módulo tiene `target` independiente del clasificador.

## Modelo y trazabilidad

Las tablas `movie`, `source_link`, clasificaciones, presentación, reparto heredado y premios editoriales permanecen intactas. El esquema aditivo se identifica en `enrichment_schema`. Las categorías y el HTML continúan usando sus consultas existentes; esta ampliación no publica una ficha nueva.

| Tabla | Contenido |
|---|---|
| `enrichment_person`, `enrichment_person_id` | Persona e identificadores por proveedor; nombres nunca son clave de unión. |
| `enrichment_credit` | Cada participación, personaje, departamento/cargo, orden y estado activo/pendiente. |
| `enrichment_award`, `enrichment_award_recipient` | Declaraciones de premio/nominación y sus beneficiarios, sin deduplicar por película/nombre solamente. |
| `enrichment_evidence` | Registro literal, ruta/propiedad y transformación versionada que fundamentan una persona, crédito o premio. |
| `enrichment_snapshot` | Extracto relevante de respuesta comprimido, proveedor, entidad, URL, revisión cuando existe, fecha de consulta y SHA256. |
| `enrichment_state`, `enrichment_issue` | Estado independiente por película/proveedor, recuentos recibidos/importados, última consulta válida, conflictos y pendientes. |
| `enrichment_award_event` | Eventos confirmados: victoria y nominación explícitas se consultan sin duplicar el mismo evento. |

Los extractos Wikidata retienen etiquetas, identificadores, créditos, premios y metadatos de categorías/ceremonias necesarios para interpretar las declaraciones. No se conservan fechas de nacimiento, direcciones u otros campos biográficos generales. La revisión de origen permite identificar la entidad exacta cuando la API la facilita. Las identidades obtenidas mediante SPARQL se marcan con `_projection=wikidata-identifiers-v1`, conservan las filas originales en `_sourceBindings` y documentan el mapeo a etiquetas/identificadores; no se inventan identificadores de declaración ni revisiones. Sus cachés se separan de las entidades con declaraciones completas y no las sustituyen para importar premios. Los nombres/identificadores de personas y las etiquetas/fechas derivadas tienen evidencia de sus entidades de soporte. No se descargan imágenes ni vídeos.

Los premios editoriales existentes se copian al modelo nuevo con su procedencia original. Su fecha histórica desconocida permanece nula; no se inventa una fecha de consulta. Las tablas heredadas no se reescriben. No se presume que sus datos previos tengan evidencia que no fue conservada.

Una actualización exitosa sustituye únicamente el estado activo de esa película/proveedor. Los registros y evidencias anteriores permanecen disponibles. Un error de red no retira el último conjunto válido. La persistencia es transaccional por película/fuente; ante fallo se revierte toda esa actualización. Los errores y los vacíos válidos tienen estados distintos. Las identidades contradictorias se conservan como pendientes, sin fusionar personas establecidas.

Ejemplo para consultar la procedencia del reparto/equipo:

```sql
SELECT c.movie_id,c.kind,c.person_id,c.character_name,c.department,c.job,
       s.provider,s.entity_id,s.url,s.revision,s.fetched_at,
       e.source_path,e.literal_json,e.transformation
FROM enrichment_credit c
JOIN enrichment_evidence e ON e.fact_kind='CREDIT' AND e.fact_id=c.id
JOIN enrichment_snapshot s ON s.id=e.snapshot_id
WHERE c.active=1 AND c.movie_id=?;
```

Para premios sustituir `enrichment_credit`/`CREDIT` por `enrichment_award`/`AWARD`, y consultar beneficiarios mediante `enrichment_award_recipient`. Una evidencia de soporte describe cómo se obtuvieron etiquetas, organismo o fecha a partir de otras entidades; no sustituye la declaración original. `export` entrega JSONL con evidencias para créditos y premios.

## Piloto, carga y recuperación

1. Respaldar la base con SQLite Backup API mientras pueda haber otro escritor. Verificar `PRAGMA integrity_check` y abrir una copia restaurada. No copiar únicamente el archivo `.db` durante actividad.
2. Ejecutar el piloto sobre esa copia, comparar todos los créditos recibidos con los guardados, revisar premios individuales/compartidos y comprobar integridad, fuentes y repetición offline sin nuevos registros.
3. Comparar conteos y huellas de todas las tablas originales con el respaldo; los cambios deben limitarse a `enrichment_*`.
4. Tras superar el piloto, tomar un respaldo reciente de la base viva, esperar al otro escritor y cargar directamente esa base mediante lotes. **No sustituirla por la copia del piloto:** se perderían avances concurrentes.
5. Ejecutar `verify`, revisar cobertura y conservar informes y JAR identificado por hash. Los fallos se reanudan ejecutando el mismo comando. Para deshacer una ejecución deben usarse las evidencias/estados del proveedor o restaurarse un respaldo únicamente después de verificar que no se eliminarían cambios ajenos posteriores.

`verify` comprueba integridad SQLite, claves foráneas, recuentos por fuente, ausencia de créditos/premios sin evidencia, hashes de snapshots y correspondencia de los registros literales con sus rutas de origen. Las pruebas incluyen respuestas controladas, múltiples participaciones, premios duplicados/parciales, migración editorial, rollback, fallos y aplazamiento de proveedor. Los informes distinguen afirmaciones de premios, eventos conciliados y pendientes; no equivalen a un historial exhaustivo de premios reales.

TMDB permite uso no comercial con su atribución y condiciones; el uso comercial requiere su licencia. Los datos estructurados de Wikidata están disponibles bajo CC0. Esta carga es local; la redistribución/publicación tiene que respetar las condiciones del destino y proveedor. Véase `COMPLIANCE_REPORT.md`.

Créditos de datos: TMDB y Wikidata. Aviso de atribución TMDB: “This product uses the TMDB API but is not endorsed or certified by TMDB.” Los identificadores IMDb se usan para vincular entidades; esta ampliación no descarga datasets ni contenido de IMDb.
