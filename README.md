# MediaBusca ClubHD

La copia de consulta para V1 y V2 es **`data/Club HD 2026.sqlite`**: 28,1 MB,
con solo los datos que consumen las interfaces. Ambas cargan automáticamente
su única exportación compartida, `shared/catalog-embedded.js`.
La [estructura y comprobación de la copia](docs/GUI_CATALOG.md) describe su alcance.

La base de origen de los procesos de carga
es `data/catalog.sqlite`: catálogo, enlaces, metadatos, identidades,
colecciones, procedencia y disponibilidad Jellyfin. V1 y V2 no tienen bases propias.

`links` tiene una fila por URL y nueve campos: `id`, `link`, `extracted_title`,
`release_year`, `variant`, `quality`, `method`, `dual_audio` y `movie_id`.
Calidad, método y edición están separados; no se guardan idiomas por enlace.
Véase el [diagrama entidad-relación](docs/DATABASE_ERD.md).

Se retiraron las capturas y referencias técnicas de auditoría de fuentes.
El catálogo estructurado, Jellyfin y «Lo tengo» se conservan. Véase
[almacenamiento y mantenimiento](docs/EVIDENCE_STORAGE.md).

La [propuesta del siguiente esquema](docs/SCHEMA_PROPOSAL.md) documenta la
decisión de usar `links` para auditoría, `movie` como catálogo central,
`movie_variant` como tabla propia y colecciones relacionadas con el catálogo.
Está **pendiente de aprobación para migrar**; no describe una estructura ya aplicada.

## Consultar el catálogo

1. Abra `index.html` con doble clic y elija V1 o V2.
2. El catálogo carga automáticamente. No hay que seleccionar una base de datos.

JavaScript carga `shared/catalog-embedded.js`, decodifica Base64, descomprime gzip
y comprueba el SHA-256. SQLite WebAssembly consulta el resultado de solo lectura
por páginas. Cada pestaña mantiene su propia copia en memoria de esa misma
exportación; los cambios posteriores en SQLite requieren volver a exportar.
La consulta funciona sin servidor ni instalaciones. Los pósteres y retratos
utilizan sus URLs externas cuando hay conexión. Se requiere un navegador actual
con WebAssembly, DecompressionStream y Web Crypto; se comprobó Chrome en Windows
abriendo directamente los HTML con `file://`.

## Actualizar datos: proceso independiente

Java 21/Maven está en `catalog-classifier/` y se ejecuta desde consola o
`Actualizar-Datos.bat`. Ninguna interfaz HTML lo inicia, invoca ni necesita.

```powershell
.\Actualizar-Datos.bat sync-jellyfin --url <URL> --parent-id <ID> --token-file private\Jellyfin-token.txt
```

El launcher fija `data/catalog.sqlite` y no admite otra base. Las credenciales
se configuran aparte en `private/`, nunca en HTML. Los módulos de enriquecimiento
e identidad también son procesos independientes: su `--db` debe apuntar a esta base.

Después de actualizar el origen, prepare una nueva copia de consulta con
`scripts/build_gui_catalog.py` (elija otra salida si ya existe) y exporte esa copia
con `python scripts/export_embedded_catalog.py --source "ruta-a-la-nueva-copia.sqlite"`.
Pulse **Recargar catálogo** en las interfaces para leer la nueva exportación.
Estos comandos son de mantenimiento; el usuario que consulta solo abre el HTML.

## Estructura

- `data/catalog.sqlite`: única base operativa, excluida de Git.
- `shared/`: lector SQLite, consultas comunes y exportación local privada excluida de Git.
- `v1/`: interfaz clásica.
- `v2/`: interfaz moderna.
- `catalog-classifier/`: fuentes y herramientas del motor Java independiente.
- `scripts/`: mantenimiento y verificación.
- `docs/`: arquitectura, dependencias y validación.

La disponibilidad de un enlace exige coincidencia de película y resolución:
tener 1080p no marca automáticamente el enlace 4K. Ambas interfaces la calculan
desde las mismas tablas `jellyfin_*`.

## Desarrollo

```powershell
mvn -f catalog-classifier/pom.xml test package
python scripts/vendor_sqlite.py
```

El segundo comando reconstruye el asset SQLite oficial con versión fijada y
SHA-512 verificado. No es necesario para consultar. Véase `docs/THIRD_PARTY.md`.

## Datos privados y Git

La base completa, credenciales e informes personales son locales y están
excluidos del versionado. La ruta llamada `github` no autoriza publicarlos.
`.gitignore` no elimina archivos de commits anteriores. No publique HTML
antiguos con datos privados incrustados ni los respaldos.
