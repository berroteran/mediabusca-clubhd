# Sincronizar «Lo tengo» en V1 y V2

Las dos interfaces leen el mismo `shared/catalog-embedded.js`, generado desde
`private/identity-work/identity-work.sqlite` por el publicador. Se obtiene una
sola instantánea de Jellyfin; la presentación y la verificación de sus marcas
son diferentes en cada versión.

| Destino | Condición para mostrar «Lo tengo» |
| --- | --- |
| V1 | El enlace pertenece a una película identificada en Jellyfin y su resolución exacta figura en la biblioteca. |
| V2: tarjeta, ficha, filtros y lista | La película está identificada en Jellyfin, aunque sus archivos tengan otra resolución que los enlaces. |
| Marcas de enlaces dentro de V2 | Se conserva el mismo criterio de resolución exacta que en V1. |

IMDb es la llave principal. Solo se usa TMDb cuando Jellyfin no informa IMDb.
Un IMDb informado que no coincide no se sustituye por TMDb para forzar el
cruce. No se empareja solo por nombre/año ni se agregan fichas. Los casos sin
coincidencia se registran para revisión, sin marcarlos por suposición.

## Preparación y ensayo

1. Revisar `AGENTS.md`, el inventario privado y los cambios locales. Conservar
   el trabajo ajeno y registrar los conteos iniciales de las tres tablas
   `jellyfin_movie`, `jellyfin_movie_quality` y `jellyfin_catalog_match`.
2. Comprobar el acceso de lectura al servidor y a la biblioteca configurados
   con el token local. El cliente usa `Authorization: MediaBrowser Token="…"`.
   Ante HTTP 401, comprobar URL, cabecera y credencial; el rechazo no demuestra
   por sí solo que la clave haya caducado. No interpretar ese fallo como una
   biblioteca vacía ni publicar marcas calculadas con una lectura incompleta.
3. Crear un respaldo consistente de la intermedia y una copia de ensayo en
   `%LOCALAPPDATA%\Codex\scratch\<tarea>\`. Respaldar también la proyección y
   el embebido existentes. No guardar esas copias en Git.
4. Compilar el actualizador y ejecutar `sync-jellyfin` sobre la copia de
   ensayo. La consulta usa `CollapseBoxSetItems=false` para recibir películas
   individuales, aunque Jellyfin las agrupe en colecciones en su interfaz.
   El cliente rechaza elementos de otro tipo antes de reemplazar el corte.
   Comprobar todas las páginas y comparar los ítems incorporados y retirados,
   las coincidencias por identificador y las marcas ganadas o perdidas.
   Investigar las pérdidas: una colección no sustituye a sus películas.
5. Verificar que la sincronización solo cambió las tres tablas Jellyfin,
   conservando películas, enlaces, identidades y metadatos. La resolución se
   obtiene de las pistas de vídeo; no del nombre del archivo. No se infiere
   la edición o la duración de un enlace.

## Aplicación y publicación local

Desde la raíz del repositorio, con la biblioteca y el ensayo comprobados:

```powershell
.\Actualizar-Datos.bat sync-jellyfin --url <URL> --parent-id <ID> --token-file private\Jellyfin-token.txt
.\Actualizar-Datos.bat publish-interface
```

El primer comando actualiza la intermedia privada. El segundo invoca el
publicador, única vía autorizada para regenerar `data/Club-HD 2026.sqlite`
y `shared/catalog-embedded.js`.
No actualizar la proyección con SQL manual ni editar el Base64 a mano.

Antes de publicar, comparar la proyección de ensayo con la vigente: el
publicador exporta el catálogo completo y puede incluir cambios anteriores
de mantenimiento, además de Jellyfin. Conservar e identificar esas diferencias
y resolver cualquier cambio que no pertenezca al alcance autorizado.

Tras publicar, comprobar integridad SQLite, claves foráneas y que los bytes
descomprimidos del embebido coincidan con la proyección canónica. Registrar
los conteos y los identificadores esperados de películas y enlaces marcados.

## Comprobación de V1

- Abrir `v1/index.html` desde `file://` y recargar la página.
- Comprobar que cada marca provenga del enlace, sin heredar la disponibilidad
  global de la película usada por V2.
- Comparar el conjunto completo de enlaces marcados con la consulta siguiente.
  Una película disponible en 720p no debe marcar sus enlaces 1080p o 4K.

```sql
SELECT l.id
FROM links l
WHERE EXISTS (
  SELECT 1 FROM jellyfin_catalog_match j
  JOIN jellyfin_movie_quality q USING (jellyfin_item_id)
  WHERE j.movie_id = l.movie_id AND q.quality = l.quality
)
ORDER BY l.id;
```

## Comprobación de V2

- Abrir `v2/index.html` desde `file://` y recargar la página.
- Comparar el conjunto de películas marcadas con la consulta siguiente.
- Comprobar la banda de las tarjetas, la medalla de las fichas, la lista
  «Lo tengo» y los filtros. Incluir una película cuya resolución en Jellyfin
  no coincida con ningún enlace: la película debe estar marcada, mientras
  sus enlaces conservan sus marcas individuales sin forzarlas.
- Comprobar también cortos y las tarjetas reutilizadas en actores,
  directores y colecciones; no aplicar allí una regla distinta.

```sql
SELECT DISTINCT movie_id
FROM jellyfin_catalog_match
ORDER BY movie_id;
```

Los totales de V1 y V2 cuentan entidades distintas: enlaces y películas.
La validación debe comparar los identificadores completos, no solo totales.

## Evidencia y distribución

Guardar el corte inicial/final, los cambios de marcas, los casos sin
coincidencia y los resultados del navegador en la evidencia local de la tarea.
No copiar tokens ni rutas de medios a informes compartibles.

Actualizar localmente no equivale a hacer commit/push. Cuando esté autorizada
la publicación Git, incluir la exportación compartida actualizada y la
documentación del alcance revisado. Las bases de trabajo, respaldos,
credenciales y evidencia privada permanecen fuera del repositorio.
