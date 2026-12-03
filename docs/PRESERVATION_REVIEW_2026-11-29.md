# Conservación y cobertura del catálogo

Fecha: 29/11/2026. Revisión de sólo lectura sobre `data/catalog.sqlite`.
No se realizaron cargas, consultas nuevas a proveedores ni cambios de datos o código.

## Conservación comprobada

El archivo actual tiene SHA-256
`a8b0d7a944aa3ca652159680a3bd0422fa5b2771d9dd08f89fe6c420b660853c`.
Es idéntico al resultado de la simplificación de enlaces revisada independientemente,
que preservó exactamente las otras 52 tablas. Los recuentos relevantes coinciden
con `D:/DevCode/club-hd/private-backups/flat-links-20261129/before.db`.

La última migración **no eliminó reparto, créditos, metadatos, puntuaciones,
colecciones ni selecciones de cineastas existentes**. Esta comprobación no
demuestra cobertura universal del reparto ni corrección de todas las identidades.

## Datos y lectura actual

| Información | Datos comprobados | Lectura actual / límite |
|---|---|---|
| Reparto legado | 248.704 relaciones en `movie_cast`, para 6.159 películas; 141.088 IDs de persona TMDb | V1/V2 consultan esta tabla; máximo almacenado de 367 personas en una película. |
| Créditos fuente de reparto/equipo | 986.773 afirmaciones activas en `enrichment_credit`, para 6.371 películas | No son personas ni créditos canónicos únicos; la UI no consulta directamente todo este conjunto. |
| Reparto TMDb | 255.890 afirmaciones CAST | Con participaciones y evidencia. |
| Equipo técnico TMDb | 602.095 afirmaciones CREW | Con departamentos/cargos y evidencia. |
| Reparto Wikidata | 86.941 afirmaciones CAST | Puede corroborar/complementar TMDb; no sumar como personas distintas automáticamente. |
| Equipo técnico Wikidata | 41.847 afirmaciones CREW | Requiere conciliación, sin fusionar por nombre. |
| Premios/nominaciones enriquecidos | 19.161 afirmaciones para 1.944 películas | Las fichas actuales consultan `movie_award`, no todo el enriquecimiento. |
| Géneros | 6.161 películas con lista no vacía en `movie_metadata.genres` | La UI lee el JSON actual. |
| Productoras | 6.119 películas con lista no vacía en `movie_metadata.production_companies` | Almacenadas; las consultas compartidas no las incorporan a las fichas. |
| Dirección | 6.163 películas con lista de dirección | No equivale a filmografías completas por cineasta. |
| IMDb | 12.048 snapshots para 6.143 películas | Capturas del 14 y 15/11/2026. La UI lee la última almacenada por fecha; no se consultó IMDb hoy. |

`TmdbClient.cast()` recorre todos los elementos recibidos y ya no contiene el
antiguo límite de diez actores. `TmdbCreditsSource` también recorre `cast` y
`crew` sin un límite fijo. Agrupar visualmente reparto principal/restante no
elimina las filas restantes que se hayan leído.

`movie_cast` tiene clave por película/persona y no separa todas las participaciones
de una persona con varios personajes o cargos. El enriquecimiento sí conserva
las afirmaciones fuente. Existe un pendiente de integración/modelado; no hay
evidencia de borrado de esos datos por la última migración de enlaces.

## Colecciones y cineastas

| Fuente / selección | Miembros | Estado comprobado |
|---|---:|---|
| AFI 100 (2007) | 100 | Importada |
| César, mejor película | 52 | Importada |
| Japan Academy, mejor película | 49 | Importada |
| Mosfilm | 1.268 | Importada; además 278 pendientes de identidad y 55 de formato |
| Obras cumbre de sus directores | 12 asociaciones / 12 cineastas | Una película seleccionada por cineasta; no filmografías completas |
| BFI / Sight and Sound | Sin colección con miembros encontrada | Referencia documental; no importación acreditada en la base revisada |

BFI aparece en `D:/DevCode/club-hd/clasificacion-curada-peliculas.md`, en
«Criterios y fuentes». Los JSON de importación son
`tools/python/collections/fixtures/editorial-collections-20261128.json` y
`tools/python/collections/fixtures/mosfilm-catalog-20261128.json`. No acreditan una
colección BFI perdida: no presentarla como cargada o eliminada sin más evidencia.

Las selecciones de directores están en `movie_category`, categoría
`OBRAS_CUMBRE_DE_SUS_DIRECTORES`, con nombres en `note`; sus 12 retratos están
en `director_profile`. La aplicación forma grupos a partir de esos datos.

## Evidencia

- Aplicación y conservación: `D:/DevCode/club-hd/private-backups/flat-links-20261129/live-result.json`.
- Respaldo previo: `D:/DevCode/club-hd/private-backups/flat-links-20261129/before.db`.
- Lectura UI: `shared/catalog-data.js`.
- Recuperación: `tools/java/catalog-classifier/src/main/java/com/clubhd/catalog/service/TmdbClient.java`.
- Créditos recibidos: `tools/java/catalog-classifier/enrichment/src/main/java/com/clubhd/catalog/enrichment/TmdbCreditsSource.java`.
- Proveedores/evidencias: `tools/java/catalog-classifier/enrichment/README.md`.
