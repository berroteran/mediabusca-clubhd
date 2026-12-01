# Club HD 2026: base compartida de las interfaces

`data/Club HD 2026.sqlite` es la copia de consulta preparada para V1 y V2.
Se construye a partir de `data/catalog.sqlite`, que permanece intacta.
`scripts/export_embedded_catalog.py` la convierte en `shared/catalog-embedded.js`:
una única exportación comprimida con gzip y codificada en Base64 para ambas
interfaces. Abra el `index.html` de la raíz y elija V1 o V2: el catálogo carga
automáticamente, sin seleccionar archivos ni ejecutar un servidor.
Cada pestaña consulta en memoria la misma exportación de solo lectura.

La selección se deriva de las consultas actuales de `shared/catalog-data.js`,
los totales de `shared/launcher.js` y las comprobaciones de esquema del lector.
No se copiaron motores, disparadores de auditoría ni registros internos.

## Datos incluidos

- Películas y enlaces; idioma, géneros, nombres de directores, pósteres y sinopsis.
- Última calificación IMDb disponible por película, sin las calificaciones anteriores.
- Reparto de `movie_cast` y los perfiles de actores y directores referenciados.
- Identificadores Jellyfin, relaciones con el catálogo y resoluciones: suficientes
  para reproducir exactamente «Lo tengo». No se copiaron rutas privadas de medios.
- Categorías y asignaciones; sagas, colecciones editoriales y sus miembros pendientes.
- Premios y nominaciones mostrados; vídeos YouTube utilizados como candidatos a tráiler.

Se mantienen 21 tablas con los nombres que ya consultan las interfaces. Solo
contienen los campos leídos por las pantallas y sus claves de relación. La base
no incluye `enrichment_*`, historial de identificaciones, registros de fusiones,
títulos alternativos no consultados ni evidencias técnicas.

## Resultado de la copia del 2026-11-30

- Tamaño: **28.073.984 bytes (28,1 MB)**.
- Películas: **6.531**; enlaces registrados: **8.301**.
- Enlaces asociados que muestran las interfaces: **8.281**.
- Actores distintos mostrados: **141.088**; participaciones de reparto: **248.704**.
- Ítems Jellyfin: **370**; enlaces marcados «Lo tengo»: **369**, para **297 películas**.
- Relaciones SQLite sin errores; `quick_check`: `ok`.

Se ejecutó el código compartido que prepara los datos de ambas interfaces contra
el origen y contra la copia. Los resultados de arranque, actores, directores,
colecciones, detalles de películas y categorías de V1 coincidieron. Esta
comprobación compara los datos; no constituye una inspección visual del navegador.
La fuente conservó el mismo SHA-256 antes y después de copiarla.

## Volver a generar

`scripts/build_gui_catalog.py` realiza la copia desde una conexión SQLite de
solo lectura. Se niega a reemplazar un archivo de salida existente. Para una
nueva generación se puede indicar otro nombre con `--output`.

Esta es una base de consulta para las interfaces. Los comandos actuales de
actualización mantienen su base de origen; no se han redirigido automáticamente
a este esquema reducido. Después de preparar una nueva copia de consulta,
regenere su exportación con:

```powershell
python scripts/export_embedded_catalog.py
```

El exportador comprueba que la decodificación recupera exactamente los bytes
originales y no modifica la SQLite. El navegador vuelve a verificar su SHA-256
antes de consultar. El JavaScript generado contiene datos privados y está
excluido de Git. No se debe publicar sin preparar expresamente una versión pública.

El catálogo exportado funciona sin conexión; las imágenes y vídeos externos
necesitan conexión. Se requiere un navegador actual con WebAssembly,
DecompressionStream y Web Crypto (comprobado en Chrome para Windows con `file://`).

Los informes detallados de esta generación están fuera del proyecto:
`%LOCALAPPDATA%\Codex\scratch\club-hd-gui-catalog-20261130\`.
