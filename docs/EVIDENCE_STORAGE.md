# Catálogo operativo sin auditoría de fuentes

Por decisión del usuario del 2026-11-30 se retiraron `enrichment_literal`,
`enrichment_snapshot` y `enrichment_evidence_record`. También se retiraron la
vista `enrichment_evidence`, sus disparadores e índices. V1 y V2 consultan las
tablas del catálogo estructurado y no dependían de estos objetos.

Se conservan películas, enlaces, personas, reparto, equipo técnico, premios,
metadatos, identidades, colecciones, Jellyfin y «Lo tengo». Las actualizaciones
siguen interpretando las respuestas de las fuentes para cargar esos datos, sin
persistir las capturas o sus referencias en el SQLite de V1/V2. La base
intermedia conserva los insumos archivados del mantenimiento.

## Actualizador y exportación

El escritor no crea las tablas retiradas cuando abre una base nueva o una base
sin auditoría. Las importaciones, reimportaciones y estados de error siguen
guardando los datos estructurados y sus cantidades. No se inventan identificadores
de capturas cuando esa persistencia está desactivada.

La verificación conserva integridad SQLite, claves foráneas y cantidades de
créditos y premios por proveedor. Los informes indican `sourceAuditAvailable:
false` y `literalAuditAvailable: false`. Las comprobaciones de huérfanos que
necesitaban las evidencias se representan como NULL, no como cero comprobado.
La exportación técnica obtiene directamente los hechos estructurados y marca
que la auditoría de fuentes no está disponible.

La compatibilidad con respaldos antiguos se conserva cuando estos contienen
sus tablas de auditoría. Los recursos `evidence-storage*.sql` son plantillas
históricas utilizadas en migraciones o pruebas explícitas; el actualizador
no los ejecuta para reinstalar la auditoría en una base que ya no la conserva.

## Historia y funciones retiradas

Posteriormente el usuario autorizó retirar también `movie_merge_archive`,
`catalog_resolution_evidence`, `catalog_field_evidence`, `identity_decision`,
`movie_merge_evidence_variant`, `identity_change`, `movie_merge_year_correction`
y `movie_record_identity`. Se retiraron sus vistas y disparadores dependientes.

Las 346 filas de `movie_identity_check` se conservan completas, con los mismos
identificadores y protecciones. Esta tabla e `identity_rollback` referencian ahora
`movie(id)`. Se conservan 346 películas validadas y 369 enlaces marcados como
«Lo tengo»; son estados distintos. La consulta de las interfaces no depende del
registro histórico eliminado. La carga ya contempla su ausencia y utiliza los
identificadores actuales de `movie`.

Los procesos que necesitan respuestas capturadas para auditoría o reprocesado
detectan su ausencia y rechazan esa operación con `CAPTURED_SOURCES_REMOVED`.
No producen un resultado vacío presentado como verificación satisfactoria.
Esta limitación corresponde a la capacidad que el usuario decidió retirar y
no afecta a la consulta de V1/V2.

## Migración y comprobaciones

`tools/python/migrations/remove_source_audit.py` prepara un ensayo a partir de un respaldo
SQLite consistente. La aplicación adquiere un bloqueo exclusivo y comprueba
que los datos actuales coincidan con el respaldo antes de efectuar cambios.
Migra el mismo archivo operativo; no lo sustituye por la copia piloto.

Se comparan todas las filas y columnas de las 52 tablas restantes, incluidos
sus tipos SQLite y los valores históricos retenidos. Se contrasta la vista de
disponibilidad personal en ambas direcciones y se comprueban esquema ajeno,
ausencia de dependencias SQL retiradas, integridad y claves foráneas.

Los respaldos, ensayos, informes y compilación aislada de esta última operación
están en `%LOCALAPPDATA%\Codex\scratch\club-hd-remove-source-audit-20261130\`.
Las pruebas cubren conservación, rollback, rechazo de concurrencia, replay
correcto, capacidades retiradas y el actualizador sin regenerar las tablas.
