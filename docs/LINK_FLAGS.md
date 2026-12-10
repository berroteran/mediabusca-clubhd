# Clasificación de publicaciones

`links.is_pack` y `links.is_corto` son enteros booleanos obligatorios, con
valor predeterminado `0` y restricción de valores `0` o `1`.

- `is_pack = 1`: publicación revisada que ofrece varias películas o cortos
  como pack o recopilación. No representa una película individual.
- `is_corto = 1`: publicación de un corto individual con evidencia de formato
  y de correspondencia con la obra publicada. Incluye `short` y `tvShort`
  compatibles, no episodios ni recopilaciones de cortos.
- `0` significa que no se ha aplicado esa etiqueta; no certifica que la
  publicación sea un largometraje ni que haya sido clasificada exhaustivamente.

Los flags pertenecen al enlace. Las variantes de una obra individual confirmada
reciben una clasificación coherente. Un pack no se marca como corto individual.
La clasificación inicial contiene 27 packs y 24 enlaces de 23 cortos. Los
montajes combinados de Batman y Superman, enlaces `744` y `6403`, quedan sin
marcar como packs y pendientes de revisión, por indicación del usuario.
Se completa únicamente el género `Documentary` ausente de *Deep Sea* (2448),
acreditado por sus dos publicaciones y el registro IMDb, para que ambos enlaces
aparezcan al combinar Cortometrajes y Documental. Idioma y dirección ausentes
no se infieren.

La evidencia y las URLs exactas de la clasificación inicial se encuentran en
`tools/python/migrations/link-flag-classification.json`. La clasificación de los 15 cruces de
identidad incorrectos no se deduce de sus IMDb equivocados. Esta operación no
corrige sus identificadores.

## Interfaces

La categoría **Cortometrajes** de V1 y V2 se deriva de los enlaces con
`is_corto = 1` e `is_pack = 0`. Puede combinarse con calidad, edición cuando
corresponda, puntuación, biblioteca y **Género → Documental**. Una película
documental también puede ser un corto; las dos clasificaciones no se excluyen.

En V2, **Cortos** abre ese filtro desde la barra principal. **Packs** muestra
una tarjeta por publicación con `is_pack = 1`, con su título y vínculo a
Club HD. Los títulos identificados se sustentan en el nombre de la publicación
o en los datos locales que coinciden con ella. Los demás quedan por verificar.

## Importación y mantenimiento

Las altas nuevas reciben `0` en ambos flags. La actualización de un enlace
existente conserva las etiquetas revisadas; no las infiere del nombre ni de
una duración arbitraria. Los threads `35588` (Ballard, temporada 1) y `25151`
(D.P., temporada 1) se excluyen explícitamente de ambas importaciones para que
las temporadas retiradas no reaparezcan, incluso si cambia su slug.

La migración `tools/python/migrations/migrate_link_flags.py` exige una copia de
trabajo independiente con el esquema compacto de 21 tablas. Rechaza la ruta
de la proyección y sus alias antes de abrir SQLite en modo escritura. Comprueba
las URLs del manifiesto y modifica la copia en una transacción; conserva las
demás columnas y tablas y verifica la integridad y las claves foráneas.
Para actualizar la web, incorpora primero los resultados aprobados al
flujo de la intermedia y usa el publicador.

La SQLite conserva 21 tablas. El contrato actual de `links` tiene 11 columnas;
la estructura se documenta en `SCHEMA_CURRENT.sql`.
