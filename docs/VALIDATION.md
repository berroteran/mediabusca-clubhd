# Validación de la consolidación local

Fecha: 29/11/2026.

## Estado de las pruebas de navegador

Se retiraron Node.js, los manifiestos de dependencias y las pruebas de
Playwright con su auxiliar de datos sintéticos. El proyecto ya no incluye
esas herramientas ni comandos para ejecutarlas. Los resultados de navegador
de la consolidación son históricos, anteriores a la retirada; no
representan pruebas ejecutadas nuevamente después de ese cambio.

Tras la retirada se comprobó la ausencia de los manifiestos, la carpeta de
dependencias y los dos scripts retirados, así como la existencia de los recursos
locales enlazados por los tres HTML. La revisión del código web propio y sus
scripts no encontró dependencias de Node.js. Son comprobaciones estáticas;
no se repitieron las pruebas de comportamiento en el navegador.

## Simplificación de enlaces

La migración posterior a la consolidación dejó 53 tablas físicas: `links`
contiene los nueve campos aprobados y ya no existen `link_details` ni
`link_movie_match`. Se preservaron exactamente las otras 52 tablas, incluidos
los datos personales y las comprobaciones de identidad.

Se conservaron los 8.301 IDs y URLs, títulos, años, indicadores Dual y relaciones
con películas; 20 enlaces siguen sin relación. Los 369 enlaces disponibles
conservan exactamente su marca por película y resolución. Variante, calidad
y método se almacenan separadamente, sin campos estructurados de idiomas en
`links`. Los métodos ausentes permanecen NULL; no se inventaron resoluciones
para las tres publicaciones que sólo declaraban DVD, WEB-DL o BDRip.

Pasaron 261 pruebas Java (58 del clasificador, 12 de enriquecimiento y 191 de
identidad). Las pruebas de navegador se ejecutaron primero contra el piloto
y luego contra la base operativa: V1 y V2 leyeron el mismo archivo, sin filtro
de idioma del enlace y con variante/método obtenidos de las columnas SQLite.
Se verificaron también actualización de lectura, colecciones, actores,
disponibilidad por resolución, rechazo de escrituras y de cabeceras WAL.

El respaldo completo, piloto, ensayo, gate independiente y reporte de la
transacción aplicada están fuera del proyecto, en
`D:/DevCode/club-hd/private-backups/flat-links-20261129/`. El ensayo se aprobó
antes de modificar la base operativa y el resultado final coincide con él.
Los apartados siguientes describen la consolidación anterior a esta migración.

## Conservación de datos

Se creó un respaldo consistente con la API SQLite antes de convertir las
interfaces. La base operativa conserva las 55 tablas de la fuente completa.
La comprobación SHA-256 confirmó igualdad con el respaldo completo; no se
modificaron los datos del catálogo durante esta consolidación.

Se comprobaron `PRAGMA quick_check`, claves foráneas e identidades históricas.
El cotejo con la fuente anterior no encontró URLs, IDs históricos ni ítems o
calidades Jellyfin faltantes. Los conteos y hashes detallados se guardan solo
localmente en `data/consolidation-verification.json`.

Dentro del proyecto hay una sola SQLite de catálogo: `data/catalog.sqlite`.
Los respaldos, instantáneas HTML anteriores y fragmentos de datos retirados
se conservaron fuera del proyecto. Los enlaces aún sin identidad permanecen
en la base y no se confunden con los enlaces asociados que muestran las vistas.

## Ejecución histórica

Los tres módulos Java compilaron y empaquetaron correctamente. Pasaron 260
pruebas: 57 del clasificador, 12 de enriquecimiento y 191 de identidad.

Las pruebas Chromium se ejecutaron sobre `file://`, sin servidor y con HTTP
bloqueado. Verificaron las dos interfaces con una base sintética temporal y con
el archivo completo real. Las bases sintéticas se crearon fuera del proyecto.

- Carga directa por páginas, con memoria WASM muy inferior al tamaño del archivo.
- Consulta de la misma base desde V1 y V2.
- Disponibilidad 1080p sin marcar la variante 4K ausente.
- Actores, fichas, premios y colecciones.
- Etiquetas editoriales, variantes y formato pendiente fuera del total de películas.
- Actualización externa y relectura de ambas interfaces.
- Rechazo de escritura desde el navegador y de archivos con cabecera WAL.
- Ausencia de solicitudes HTTP del motor SQL y de dependencias de Java en la interfaz.

Resultados y capturas locales: `data/browser-verification.json`,
`data/verification-v1.png` y `data/verification-v2.png`. Las capturas se revisaron
visualmente; las imágenes externas se bloquearon durante las pruebas.

Para repetir las pruebas Java:

```powershell
mvn -f tools/java/catalog-classifier/pom.xml test package
mvn -f tools/java/catalog-classifier/enrichment/pom.xml test package
mvn -f tools/java/catalog-classifier/identity/pom.xml test package
```

## Normalización de evidencia, 2026-11-29

Se ensayó la migración completa sobre un respaldo consistente y se aplicó después
en el archivo principal, bajo bloqueo exclusivo y comprobación previa de ausencia
de cambios concurrentes. Se compararon íntegramente las filas, columnas y tipos
SQLite de las 53 tablas originales, reconstruyendo los textos normalizados.

- Tamaño anterior: 1.877.336.064 bytes.
- Tamaño compactado: 1.541.038.080 bytes.
- Ahorro físico: 336.297.984 bytes (17,9 %).
- `integrity_check`: `ok`; cero errores de claves foráneas.
- 1.970.062 evidencias conservadas; 1.403.575 textos JSON distintos y ocho
  descripciones de transformación almacenadas una vez cada una.
- Vista `personal_link_availability` idéntica en ambas direcciones respecto al
  respaldo; disponibilidad Jellyfin y «Lo tengo» conservados.
- Ocho pruebas de migración y doce del importador: todas correctas. Incluyen
  colisiones de digest, conflictos ignorados sin crecimiento de diccionarios,
  FKs, rollback, concurrencia, replay exitoso y fallo posterior al commit.
- Escritor local recompilado y actualizado; esquema SQL incluido en el JAR
  cotejado con las fuentes. El navegador conserva su lectura mediante SQL nativo.

Respaldo, informes y compilación aislada:
`%LOCALAPPDATA%\Codex\scratch\club-hd-evidence-dedup-20261129\`.
Los informes vigentes son `pilot-reviewed.json`, `live.json` y `validation.json`.
Los ensayos anteriores de esa carpeta no son el gate de esta aplicación.

Los contratos de almacenamiento están en [EVIDENCE_STORAGE.md](EVIDENCE_STORAGE.md).

## Retirada de literales, 2026-11-30

El usuario autorizó retirar `enrichment_literal` y adaptar sus dependencias,
conservando catálogo, Jellyfin y «Lo tengo». Se retiraron esa tabla y
`enrichment_evidence_record.literal_id`; la vista compatible devuelve NULL para
el literal descartado. Se conservaron las capturas originales y los valores
históricos de las variantes de fusiones.

- Antes: 1.541.038.080 bytes; después: 1.004.806.144 bytes.
- Ahorro: 536.231.936 bytes (34,8 % sobre el tamaño anterior).
- Ensayo completo y replay en el mismo archivo bajo bloqueo exclusivo.
- Comparación completa de las 54 tablas restantes, excluyendo únicamente el
  campo retirado; 1.970.062 referencias de evidencia conservadas.
- Disponibilidad personal idéntica al respaldo; Jellyfin y «Lo tengo» conservados.
- `integrity_check`: `ok`; cero errores de FK; sin tabla ni referencias SQL al
  diccionario retirado, sin WAL/journal pendiente y sin páginas libres.
- Catorce pruebas Python y trece del escritor: todas correctas, incluidas
  compatibilidad anterior, escrituras sin regenerar literales, rollback y rechazo
  de cambios concurrentes.
- Las herramientas de calificadores producen exactamente los mismos 182
  candidatos y razones sobre respaldo y piloto, reconstruyendo desde las capturas
  únicamente cuando hace falta. No persisten otra copia de esos JSON.
- Escritor binario actualizado y cotejado con fuentes y ambos recursos de esquema.

Respaldo e informes vigentes:
`%LOCALAPPDATA%\Codex\scratch\club-hd-remove-literals-20261130\`:
`baseline.sqlite`, `pilot.json`, `qualifiers.json`, `live.json` y `validation.json`.
Este cambio retira la auditoría literal activa y reemplaza ese aspecto de la
conservación sin pérdida descrita en la sección histórica anterior.

## Retirada de capturas y referencias, 2026-11-30

El usuario autorizó eliminar también `enrichment_snapshot` y
`enrichment_evidence_record`. Se retiraron ambas tablas, la vista de evidencia,
sus disparadores e índices. Se conservaron íntegros los valores históricos de
`movie_merge_evidence_variant`, retirando únicamente sus dos FKs hacia las tablas
eliminadas. El diccionario histórico de transformaciones permanece.

- Antes: 1.004.806.144 bytes; después: 500.695.040 bytes.
- Ahorro: 504.111.104 bytes (50,2 % del tamaño anterior).
- Ensayo y replay sobre el archivo operativo, con respaldo y bloqueo exclusivo.
- Comparación completa de las 52 tablas conservadas; disponibilidad personal
  idéntica y datos estructurados del catálogo intactos.
- Integridad `ok`, cero errores de FK, sin dependencias SQL hacia los objetos
  retirados, sin sidecars pendientes ni páginas libres.
- Dieciocho pruebas Python y catorce del escritor correctas. Incluyen rollback,
  concurrencia, conservación histórica, importación/reimportación y exportación
  estructurada sin recrear las tablas.
- El actualizador no reinstala la auditoría al abrir esta base o una nueva.
  Las verificaciones de cantidades, integridad y FKs siguen activas; las que
  requerían capturas se declaran no disponibles, sin resultados vacíos falsos.

Respaldo, gate, informes y compilación:
`%LOCALAPPDATA%\Codex\scratch\club-hd-remove-source-audit-20261130\`:
`baseline.sqlite`, `pilot.json`, `live.json` y `validation.json`.
Esta operación retira las capturas que las etapas históricas anteriores habían
conservado por decisión previa del usuario.

## Límites

No se probó escritura simultánea desde Java mientras una interfaz está leyendo:
ese modo de acceso no está soportado. Se debe cerrar el escritor y reabrir el
archivo después de cada actualización. La UI es de consulta, no de edición.
No se efectuaron nuevas consultas a TMDb o Jellyfin para alterar el inventario.
No se realizaron commits, push ni modificaciones del historial remoto.
