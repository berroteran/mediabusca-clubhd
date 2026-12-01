# MediaBusca ClubHD

La única base de datos es **`data/Club HD 2026.sqlite`**. El actualizador escribe
allí y el exportador genera **`shared/catalog-embedded.js`**, la exportación
comprimida en gzip/Base64 que leen V1 y V2. No se crea una segunda SQLite.

## Consultar

Abra `index.html` con doble clic y elija V1 o V2. No necesita instalar nada,
seleccionar archivos ni ejecutar un servidor. Cada pestaña consulta en memoria
la misma exportación de solo lectura. Las imágenes y vídeos externos requieren
conexión. El navegador debe admitir WebAssembly, DecompressionStream y Web Crypto.

## Actualizar

El proceso de actualización es independiente de las interfaces:

```powershell
.\Actualizar-Datos.bat sync-jellyfin --url <URL> --parent-id <ID> --token-file private\Jellyfin-token.txt
```

El launcher fija `data/Club HD 2026.sqlite`, rechaza otra base, actualiza y luego
regenera la exportación compartida. Si falla la actualización no exporta datos.
Para exportar después de una modificación manual y con el escritor cerrado:

```powershell
python -B scripts/prepare_database.py
```

Recargue la pestaña para leer la nueva exportación. Los HTML nunca invocan el
actualizador. Java 21 solo se requiere para ejecutar ese proceso independiente;
Python se usa para exportar. Nada de esto se instala en el navegador.

## Esquema

Se conservan las 21 tablas y columnas de la base reducida, sin agregar tablas,
columnas ni auditorías. Contiene películas, enlaces, reparto, presentación,
categorías, colecciones, premios, vídeos y disponibilidad Jellyfin. Véase
[base compartida](docs/GUI_CATALOG.md).

Las actualizaciones guardan únicamente los campos utilizados por las interfaces.
Las operaciones antiguas de auditoría, títulos alternativos, migración de esquema
y reclasificación global están retiradas. Las categorías existentes se conservan;
la categoría TMDb se actualiza con el dato recibido del proveedor. No se recuperan
países, compañías, palabras clave, historial ni evidencias descartadas.

«Lo tengo» se calcula por película **y resolución**: tener 1080p no marca 4K.
Las dos interfaces usan las mismas relaciones `jellyfin_*`.

## Estructura y privacidad

- `data/Club HD 2026.sqlite`: única fuente editable, excluida de Git.
- `shared/catalog-embedded.js`: exportación derivada compartida, excluida de Git.
- `shared/`: lector SQLite WebAssembly y consultas comunes.
- `v1/` y `v2/`: interfaces web.
- `catalog-classifier/`: actualizador independiente.
- `scripts/`: exportación y mantenimiento del catálogo existente.

Las credenciales permanecen en `private/`. La carpeta llamada `github` no autoriza
publicar datos privados. No se deben añadir bases, exportaciones privadas,
credenciales ni respaldos al seguimiento de Git.
