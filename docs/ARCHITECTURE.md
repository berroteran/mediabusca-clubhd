# Una base y dos interfaces

La fuente editable única es `data/Club HD 2026.sqlite`, con sus 21 tablas actuales.
El actualizador independiente usa `CompactCatalogRepository`, que no ejecuta
migraciones ni crea tablas o columnas. Sus vistas TEMP solo existen durante la
conexión; no se almacenan en el archivo SQLite. Los datos técnicos descartados
no se vuelven a guardar.

El flujo es:

1. Actualizar `Club HD 2026.sqlite` con el proceso independiente.
2. Cerrar el escritor; `prepare_database.py` termina WAL si es necesario.
3. Exportar esa misma base a `shared/catalog-embedded.js` con gzip/Base64 y SHA-256.
4. Recargar V1 y V2. Cada pestaña decodifica la misma exportación en memoria.

Ambas páginas incluyen el mismo script compartido y utilizan
`shared/catalog-data.js`. No tienen bases editables independientes. La
exportación es derivada y requiere regeneración al cambiar la fuente.
`shared/catalog-embedded.js` se publica junto con las interfaces, incluidos los
datos Jellyfin y «Lo tengo». La SQLite original y las credenciales permanecen
locales y excluidas de Git. La descarga del repositorio contiene lo necesario
para consultar ambas versiones abriendo `index.html`.

El esquema y las relaciones son los de la base reducida. Jellyfin guarda solo
identificadores, resoluciones y coincidencias; los datos necesarios para realizar
nuevas coincidencias se toman de la respuesta completa de la biblioteca y se
procesan en memoria. La sincronización reemplaza la única biblioteca configurada
en una transacción; no incorpora columnas de rutas o auditoría.

Los módulos antiguos de auditoría de identidad y enriquecimiento no son parte
del flujo activo y rechazan la base canónica. Los comandos antiguos de migración,
reclasificación global y exportación HTML se bloquean. Las categorías actuales
se conservan. `build_gui_catalog.py` ahora es un alias del exportador compartido
y no crea otra base de datos.

## Herramientas

Los lanzadores `Actualizar-Datos.bat` y `Preparar-Base.bat` están en la raíz.
Ejecuta los módulos Python desde allí con
`python -B -m tools.python.<grupo>.<módulo>`.

| Ruta | Propósito |
|---|---|
| `tools/java/catalog-classifier/` | Actualizador Java 21, proyecto Maven, recursos y pruebas. |
| `tools/python/catalog/` | Preparación, exportación y verificación de la base de la interfaz; mantenimiento de SQLite WASM. |
| `tools/python/metadata/` | Importación de créditos, recuperación de detalles y pruebas. |
| `tools/python/common/` | Localización de la raíz y contrato SQLite que comparten las herramientas. |

Los documentos de propuestas o revisiones anteriores son históricos; no autorizan
cambios de esquema ni describen el flujo actual.
