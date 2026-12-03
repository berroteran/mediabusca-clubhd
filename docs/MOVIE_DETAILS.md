# Datos de la ficha de películas

V2 muestra la puntuación IMDB y el porcentaje de usuarios TMDB en la cabecera,
y el título original debajo del título de inventario. El porcentaje TMDB se
calcula redondeando `tmdb_rating * 10`; conserva la fecha de la puntuación en
el atributo `title` del enlace. Los valores ausentes no generan una calificación.

El catálogo mantiene sus 21 tablas. `movie` incorpora `original_title`,
`tmdb_rating` y `tmdb_rating_date`. El trigger `movie_details_identity_change`
invalida estos tres campos si cambia el identificador TMDB de la película.
El repositorio compacto y la aplicación de identidades guardan estos datos
cuando reciben detalles TMDB. Una puntuación sin votos no se guarda.

Las fotografías se leen de `actor_profile.profile_image_url`, asociadas al
identificador TMDB de cada actor. Se mantiene «Sin imagen» cuando falta el dato
o falla la carga de la imagen remota.

## Recuperación desde una fuente histórica

`tools/python/metadata/restore_movie_details.py` amplía el esquema y completa únicamente los
datos faltantes. Coteja el identificador TMDB y el año de la película, además
del identificador IMDB cuando está presente. Recupera las URLs de actores por
su identificador TMDB, únicamente para personas incluidas en el reparto actual.

Antes de ejecutarlo, crear un respaldo SQLite consistente en una carpeta local
y comprobar la recuperación sobre una copia. La fuente se abre en lectura.
El cambio se realiza en una transacción que verifica la conservación de los
datos anteriores, las claves foráneas y la integridad SQLite. La repetición
sobre el mismo catálogo no vuelve a modificar los valores recuperados.

```powershell
python -B -m tools.python.metadata.restore_movie_details --database <destino.sqlite> --source <historico.db> --report <reporte-local.json>
python -B -m tools.python.catalog.export_embedded_catalog --scratch-dir <carpeta-local>
```

Las puntuaciones recuperadas conservan su fecha histórica. Las URLs recuperadas
son referencias a imágenes; el proceso de recuperación no descarga las fotos.
La base histórica no sustituye la base actual.

## Dirección y guion

La tabla situada bajo el póster muestra `movie_metadata.director_names` y
`writer_names`. Los guionistas se extraen de los créditos TMDB con los roles
`Writer`, `Screenplay`, `Teleplay`, `Co-Writer` y `Scenario Writer`, eliminando
duplicados por identificador de persona. Otros roles de escritura, como autores
de novelas, historias, personajes o canciones, no se presentan como guionistas.

La importación inicial utiliza las instantáneas TMDB verificadas de la fuente
histórica y consulta únicamente los identificadores que faltan en ellas:

```powershell
python -B -m tools.python.metadata.import_writing_credits prepare --database <catalogo.sqlite> --source <historico.db> --token-file <token-local> --stage <creditos-local.json>
python -B -m tools.python.metadata.import_writing_credits apply --database <copia.sqlite> --stage <creditos-local.json> --report <reporte-local.json>
```

Tras validar la copia, aplicar el mismo archivo al catálogo respaldado y volver
a exportarlo. La aplicación coteja los identificadores vigentes y conserva los
datos existentes. Si falta la fila de metadata, se crea con los nombres de
dirección y guion obtenidos; idioma y géneros quedan sin datos conocidos.
`movie_writers_identity_change` invalida los guionistas si cambia el ID TMDB.

El cliente TMDB y las rutas de enriquecimiento, corrección y aplicación de
identidades también conservan los guionistas en posteriores actualizaciones.

## Fichas de directores en V2

Cada director identificado bajo el póster enlaza a `#/director/<id-TMDB>`.
El nombre tiene un tamaño de 1 rem frente a los 0,8 rem del resto de la tabla.
La ficha agrupa todas las películas del catálogo que acreditan a esa persona
como `Director`, por su identificador y sin aplicar los filtros de la lista de
películas. Los homónimos mantienen fichas separadas y las películas con varios
directores aparecen en la ficha de cada uno.

La asociación reside en `movie_metadata.director_credits`, como una lista JSON
de `personId`, `name` y `profileImageUrl`. Se conserva `director_names` para los
flujos existentes. Los créditos y retratos se recuperan de las instantáneas TMDB
disponibles, consultando solo las películas sin una instantánea válida:

```powershell
python -B -m tools.python.metadata.import_director_credits prepare --database <catalogo.sqlite> --source <historico.db> --token-file <token-local> --stage <directores-local.json>
python -B -m tools.python.metadata.import_director_credits apply --database <copia.sqlite> --stage <directores-local.json> --report <reporte-local.json>
```

Validar la copia antes de aplicar sobre el catálogo respaldado y regenerar la
exportación local. El importador conserva las tablas y los valores anteriores,
coteja los identificadores vigentes y completa únicamente los créditos ausentes.
El trigger `movie_directors_identity_change` invalida la asociación si cambia
la identidad TMDB de la película. El proceso habitual de actualización también
guarda estos créditos. La selección de «Obras cumbre» conserva su propio alcance.

El parámetro `pelicula` en el enlace al director conserva el origen para volver
a la ficha de esa película. La ficha del director también admite acceso directo
y recarga del HTML local.
