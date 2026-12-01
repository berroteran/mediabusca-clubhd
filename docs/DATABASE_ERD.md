> Diagrama histórico del esquema anterior. La estructura activa de 21 tablas
> se encuentra en [SCHEMA_CURRENT.sql](SCHEMA_CURRENT.sql); este documento no
> autoriza migraciones ni describe la base única actual.

# Una base operativa, dos interfaces

**Esquema actualmente instalado.** La [propuesta siguiente](SCHEMA_PROPOSAL.md)
define la tabla propia de variantes y la organización completa de las colecciones;
su existencia en la documentación no implica que esté aplicada en SQLite.

V1 (`v1/index.html`) y V2 (`v2/index.html`) consultan el mismo archivo
`data/catalog.sqlite`. El selector concede acceso de lectura al archivo local;
no crea otra base ni genera un catálogo incrustado en HTML.

```mermaid
erDiagram
    movie o|--o{ links : movie_id
    links ||--o{ link_source_occurrence : procedencia
    movie ||--o{ jellyfin_catalog_match : disponible_en
    jellyfin_movie ||--o{ jellyfin_catalog_match : corresponde
    jellyfin_movie ||--o{ jellyfin_movie_quality : resoluciones

    links {
        INTEGER id PK
        TEXT link UK
        TEXT extracted_title
        INTEGER release_year
        TEXT variant
        TEXT quality
        TEXT method
        INTEGER dual_audio
        INTEGER movie_id FK
    }
    movie {
        INTEGER id PK
        TEXT canonical_title
        INTEGER release_year
        TEXT imdb_id
        INTEGER tmdb_id
        INTEGER checked
    }
    link_source_occurrence {
        INTEGER link_id FK
        TEXT source_file PK
        INTEGER anchor_ordinal PK
        TEXT published_title
    }
    jellyfin_movie {
        TEXT jellyfin_item_id PK
        TEXT title
        INTEGER production_year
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

La URL literal es única. `movie_id` se repite legítimamente entre variantes de
una película y queda NULL si la identificación está pendiente. IMDb/TMDb son
atributos canónicos de `movie`, sin duplicación en un cruce intermedio.

- `variant`: edición, corte o presentación explícita: Director's Cut, Extended,
  Remastered, IMAX, 3D, Open Matte, etc. No incluye la resolución.
- `quality`: resolución declarada, por ejemplo `2160p / 4K`, `1080p`, `720p` o
  `SD (≤576p)`. WEB-DL, BDRip y DVD no sustituyen una resolución ausente.
- `method`: etiqueta publicada, por ejemplo Blu-ray, BDRip, WEB-DL, WEBRip o
  Streaming. No se convierte una etiqueta en otra por inferencia. Si hay varias
  declaraciones se conservan separadas por ` / `.
- `dual_audio`: 1 si se declaró Dual; 0 si no se declaró; NULL si no se pudo
  interpretar. No es un inventario de idiomas ni prueba de audio monolingüe.

No existen las tablas físicas `link_details` ni `link_movie_match`. Las vistas
`source_link` y `source_link_metadata` mantienen compatibilidad de lectura para
Java anterior; no almacenan otros atributos. Los campos de idiomas se devuelven
vacíos y los antiguos campos de parser/fecha son NULL, sin inventar valores.

Los textos originales permanecen en la procedencia. Cuando una importación
mediante el repositorio no proporciona un archivo fuente, su texto se registra
con el origen `repository:source_title`. Las importaciones de archivos conservan
además sus apariciones reales. Los idiomas que existían como campos estructurados
se conservan únicamente en el respaldo completo anterior a esta migración.

La vista `personal_link_availability` calcula «La tengo» directamente con
`links.movie_id` y `links.quality` frente a las tablas `jellyfin_*`. Un archivo
1080p no marca automáticamente un enlace 4K. Las demás tablas de metadatos,
colecciones, reparto e identidad permanecen en la misma SQLite; el diagrama
muestra las entidades relevantes para este cambio.

Se retiraron `enrichment_literal`, `enrichment_snapshot`,
`enrichment_evidence_record` y su vista de compatibilidad. Las tablas del catálogo
estructurado permanecen. Véase [almacenamiento y mantenimiento](EVIDENCE_STORAGE.md).
