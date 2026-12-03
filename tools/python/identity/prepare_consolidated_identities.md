# Plan de traslado de identidades

`prepare_consolidated_identities.py` genera un plan; no modifica bases, no hace
respaldos, no consulta la red y no lee credenciales. Abre exclusivamente los
respaldos con SQLite `mode=ro` y `query_only`.

```powershell
python -B -m tools.python.identity.prepare_consolidated_identities
```

Por defecto lee los dos respaldos de `data/catalog-consolidation-20261128` y las
decisiones finales v3/v4. Espera 239 identidades v3, 16 v4, una identificación
IMDb sin TMDB (1377), y 6276 asociaciones existentes protegidas. Los parámetros
`--run-dir`, `--v3-decisions`, `--v4-decisions` y `--output` permiten seleccionar
otros archivos explícitamente. Las expectativas forman parte de la validación;
no deben cambiarse para ocultar un conflicto de los datos de producción.

La salida contiene `updates`, las últimas `decisions` por película con su JSON
literal y hash de línea, y `fieldEvidence` con proveedor, URL, snapshot, ruta del
campo, fecha de captura y hash del cuerpo fuente. Conserva el estado anterior,
el estado propuesto, los enlaces, los conflictos y las diferencias de fecha.
Sólo permite diferencias de timestamp del estado previo si los otros cinco
campos de identificación coinciden exactamente.

Los títulos original e internacional proceden del detalle TMDB de la película
seleccionada, solicitado con `language=en-US`. Ese parámetro **no demuestra**
que el título sea inglés: `english_title` requiere una traducción explícita
`iso_639_1=en` o un original con `original_language=en`. Se conservan los valores
literales y la evidencia de idioma. La identificación exclusiva de IMDb no
recibe títulos o ID TMDB inventados.

Un detalle ausente o un conflicto se registra en el plan con
`readyForApply=false`; el proceso retorna código 2. Un plan válido retorna 0.
El orquestador debe rechazar cualquier plan cuyo indicador no sea verdadero.
Una ausencia de traducción inglesa se informa y no se rellena por inferencia.

El archivo se crea exclusivamente: nunca sobrescribe un plan anterior. El
archivo contiguo `plan.json.sha256` fija el hash SHA-256 de los bytes exactos del
plan. La revisión y la aplicación deben comprobar ese hash y los hashes de los
archivos de entrada. Para otra preparación se usa otro `--output`, preservando
el plan anterior y su revisión. Cambiar el contenido exige una nueva revisión;
la presencia del plan o de su hash no equivale a una aprobación.
