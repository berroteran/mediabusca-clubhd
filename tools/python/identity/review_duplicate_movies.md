# Revisión de películas con identificadores compartidos

`review_duplicate_movies.py` lee el catálogo con SQLite `mode=ro` y nunca lo
modifica. Une en componentes analíticos los IDs TMDB o IMDb válidos compartidos;
los IMDb vacíos no identifican obras. Las propuestas quedan pendientes de una
revisión independiente.

```powershell
python -B -m tools.python.identity.review_duplicate_movies --fetch-missing
```

`--fetch-missing` habilita sólo lecturas de detalles TMDB faltantes, con un
máximo de cuatro solicitudes concurrentes y una separación global mínima de
0,36 segundos. Usa `TMDB-token.txt` como Bearer sin registrar ni guardar sus
cabeceras. Conserva cada respuesta en un archivo nuevo de `raw-sources`, con
URL, fecha, estado HTTP y SHA-256 del cuerpo. Respeta `Retry-After` y conserva
los errores como incertidumbre. Sin esa opción no consulta la red ni lee el
token.

Comprueba los hashes de los datasets oficiales locales `title.basics` y
`title.akas`, los recorre en streaming y conserva sólo las filas de los IMDb
consultados, con número de línea y hash. Los detalles TMDB conservados deben
coincidir en ID y puente IMDb. Contrasta títulos completos documentados y la
evidencia de identidad de cada miembro; no aplica una búsqueda fuzzy global.

Las etiquetas de versión, como Unrated o Director's Cut, se conservan como
atributos de enlaces de una misma obra cuando la identidad completa está
demostrada. Una colección o una edición que combina películas separadas no se
fusiona con una sola parte. Diferencias de años de publicación o reestreno no
rechazan por sí solas una coincidencia.

Las observaciones específicas de publicaciones se conservan en
`source-identity-findings.json` y `source-scope-findings*.json`. El generador
revalida sus cuerpos, hashes, URLs y hechos contra los detalles raw. Las
observaciones no se convierten en actores por inferencia, ni identifican caras.

El resultado es `group-review.json` y su archivo SHA-256. Nunca se sobrescribe
una salida. Para conservar una revisión anterior y volver a evaluar las mismas
filas oficiales sin recorrer otra vez todo el archivo:

```powershell
python -B -m tools.python.identity.review_duplicate_movies `
  --reuse-dataset-report catalog-classifier/data/catalog-deduplication-20261128/group-review.json `
  --output catalog-classifier/data/catalog-deduplication-20261128/group-review-v2.json
```

La reutilización verifica el hash del informe anterior, los archivos oficiales,
sus manifiestos y las filas retenidas. Un grupo `MERGE` propone como `canonicalId`
el menor ID existente sólo después de confirmar que sus miembros representan la
misma película. `REVIEW` y `NOT_SAME_FILM` no proponen ID canónico. Los nombres,
años, variantes, enlaces y referencias originales permanecen en el informe.
Ninguna propuesta ni su hash equivalen a una autorización de carga.
