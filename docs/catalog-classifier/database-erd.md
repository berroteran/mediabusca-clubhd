# Base SQLite privada y relaciones

Base operativa: `data/catalog-export-snapshot.db`. El inventario, las identidades,
las colecciones y la biblioteca personal comparten esa SQLite. Las copias de
respaldo, los pilotos y los artefactos exportados no son bases operativas
adicionales ni se eliminan durante la migración.

Este diagrama muestra las relaciones del inventario y la biblioteca con sus
campos principales. El [esquema físico completo](database-full.mmd) incluye
todas las tablas, columnas y claves foráneas obtenidas de SQLite.

```mermaid
erDiagram
    links ||--o| link_details : detalla
    links ||--o| link_movie_match : relaciona
    links ||--o{ link_source_occurrence : procede_de
    movie o|--o{ link_movie_match : identifica
    movie ||--o{ movie_title_variant : nombres
    movie ||--o{ jellyfin_catalog_match : disponible_en
    jellyfin_movie ||--o{ jellyfin_catalog_match : corresponde
    jellyfin_movie ||--o{ jellyfin_movie_quality : resoluciones

    links {
        INTEGER id PK
        TEXT link UK
        TEXT extracted_title
        INTEGER release_year
        TEXT variant
        INTEGER dual_audio
    }
    link_movie_match {
        INTEGER id PK
        INTEGER link_id FK,UK
        INTEGER movie_id FK
        TEXT imdb_id
        INTEGER tmdb_id
    }
    link_details {
        INTEGER link_id PK,FK
        TEXT source_title
        TEXT quality
        TEXT audio_languages
        TEXT subtitle_languages
        TEXT version
        TEXT edition
        TEXT parser_version
        TEXT updated_at
    }
    link_source_occurrence {
        INTEGER link_id FK
        TEXT source_file PK
        INTEGER anchor_ordinal PK
        TEXT published_title
    }
    movie {
        INTEGER id PK
        TEXT canonical_title
        INTEGER release_year
        TEXT imdb_id
        INTEGER tmdb_id
        INTEGER checked
    }
    jellyfin_movie {
        TEXT jellyfin_item_id PK
        TEXT title
        INTEGER production_year
        TEXT media_path
        TEXT last_seen_at
    }
    jellyfin_catalog_match {
        INTEGER movie_id PK,FK
        TEXT jellyfin_item_id PK,FK
        TEXT match_method
        REAL confidence
    }
    jellyfin_movie_quality {
        TEXT jellyfin_item_id PK,FK
        TEXT quality PK
    }
```

## Inventario y cruces

`links` es una tabla física y no depende de haber identificado la película.
Cada URL literal publicada ocupa una fila. Un cambio del slug de un mismo hilo
puede producir otra URL original; ambas pueden apuntar a la misma película.
Las apariciones repetidas en diferentes archivos se guardan en
`link_source_occurrence`, no duplican la URL en `links`.

`extracted_title`, `release_year` y `dual_audio` proceden del texto publicado;
no se reemplazan por títulos o años de TMDb. `variant` combina únicamente la
calidad/resolución, versión y edición declaradas, separadas por ` | `.
`dual_audio=1` significa que se declaró Dual; `0` significa que no se declaró,
sin acreditar que el archivo sea monolingüe. Los campos no interpretables son
NULL y el enlace se conserva.

`link_movie_match.movie_id` puede ser NULL. Los IDs IMDb/TMDb de esta tabla
proyectan la identidad actualmente registrada en `movie`; los triggers los
mantienen coherentes. No constituyen una detección independiente ni una nueva
verificación. La prueba de identidad y su estado siguen en
`movie_identity_check` y `movie.checked`. No se fusionan películas por compartir
un ID externo durante esta migración.

`source_link` y `source_link_metadata` son vistas de compatibilidad: no hay un
segundo inventario físico. La primera expone enlaces con película asociada;
la segunda expone los datos por enlace. Admiten UPDATE compatible; los DELETE
de `source_link` eliminan su enlace y dependencias. Los INSERT/UPSERT nuevos
se hacen mediante el repositorio, contra `links`, `link_details` y
`link_movie_match`; SQLite no admite UPSERT sobre vistas.

## Biblioteca personal: La tengo

Los datos personales están exclusivamente en las tablas `jellyfin_movie`,
`jellyfin_movie_quality` y `jellyfin_catalog_match`, dentro de la misma base.
No se mezclan rutas de archivo ni disponibilidad con `links` o `movie`.

La vista `personal_link_availability(link_id,movie_id,owned)` calcula La tengo:
exige una coincidencia de película y de resolución. Un archivo 1080p no marca
automáticamente un enlace 2160p. La marca refleja la última captura local,
no comprueba por sí sola la existencia actual del archivo en el disco.

Para extraer el bloque personal basta consultar esas tres tablas y sus IDs.
Una exportación pública debe usar una lista explícita de tablas permitidas y
excluirlas junto con `personal_link_availability`; los exportadores existentes
son los encargados de producir sus artefactos públicos o privados.

## Fuentes y reproducción

La carga revisa los cinco HTML originales de películas, las tres actualizaciones
de películas del 22 de noviembre y la lista limpia. No utiliza listas de series
ni `RESUBIDOS.html`, cuyo contenido es mixto. Se toma el primer cuerpo del
mensaje de inventario, excluyendo navegación y respuestas.
Sólo se aceptan URLs completas `https://club-hd.com/threads/<slug>.<id>/` o
`https://club-hd.com/threads/<id>/`, sin consultas, fragmentos ni rutas de posts.
Se excluyen enlaces a imágenes, sitios externos, índices y la demo de clips 4K.
Es una validación del archivo original; no consulta ni prueba el estado HTTP
actual de cada hilo.

La rutina reproducible es `tools/python/migrations/migrate_original_links.py`: genera backup,
piloto, auditoría de fuentes y prueba de repetición. El replay usa la misma
migración SQL que Java, verifica el fingerprint del destino y aplica sólo las
tablas autorizadas dentro de una transacción. La revisión independiente del
piloto y el ensayo deben pasar antes del replay real.

```powershell
java -jar target/catalog-classifier-1.0.0.jar import-original-links `
  --db data/catalog-export-snapshot.db --source '..\archivo-original-peliculas.html'
```

Este comando conserva enlaces y procedencia sin crear películas ni asignar
IMDb/TMDb automáticamente. Sólo una URL con el mismo ID de hilo y una única
película ya relacionada hereda esa relación.
