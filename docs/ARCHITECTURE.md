# Arquitectura de MediaBusca ClubHD

MediaBusca ClubHD es un catálogo local. `index.html` abre V1 o V2. Ambas
interfaces se ejecutan desde `file://` con JavaScript y SQLite WebAssembly.
Java y Python se usan solo para preparar y mantener los datos.

## Flujo de datos

1. En una descarga nueva, `Actualizar-Datos.bat initialize-work` crea la
   intermedia desde la proyección local validada o desde el embebido incluido.
   El comando respeta cualquier intermedia que ya exista.
2. `Actualizar-Datos.bat` compila el actualizador Java con Maven. Los comandos
   de mantenimiento operan sobre `private/identity-work/identity-work.sqlite`.
   Allí se conservan el catálogo de trabajo y la evidencia disponible. Las
   herramientas Python de importación y conciliación usan esa misma intermedia.
3. Tras revisar los cambios, `Actualizar-Datos.bat publish-interface` o
   `Preparar-Base.bat` invocan el publicador Python. Este construye la
   proyección de 21 tablas en `data/Club HD 2026.sqlite` y genera su copia
   comprimida, `shared/catalog-embedded.js`.
4. V1 y V2 abren el embebido en memoria con `shared/database.js` y consultan
   los datos con `shared/catalog-data.js`. La proyección conserva los datos
   necesarios para «Lo tengo», premios y otras funciones visibles. Colas,
   capturas, evidencia técnica y claves internas de conciliación permanecen
   en la intermedia privada.

Las dos bases SQLite y las credenciales son locales. El embebido aprobado
forma parte de la distribución. Véanse [mantenimiento y publicación](CATALOG_WORK.md),
[datos de la interfaz](GUI_CATALOG.md) y [flujo de identificación](IDENTITY_WORKFLOW.md).

## Inventario de herramientas

Las rutas son relativas a la raíz del repositorio. Ejecuta los módulos Python
desde esa raíz mediante `python -B -m tools.python.<grupo>.<módulo>`.

| Ruta | Propósito |
|---|---|
| `tools/java/catalog-classifier/` | Actualizador Java 21. `pom.xml`, fuentes, recursos y pruebas Maven. |
| `tools/java/catalog-classifier/identity/`, `tools/java/catalog-classifier/enrichment/` | Proyectos Maven históricos independientes. El lanzador activo no los ejecuta. |
| `tools/python/catalog/` | `catalog_work.py` construye y publica la proyección; `prepare_database.py` es la entrada de los lanzadores. `export_embedded_catalog.py` empaqueta el SQLite; `verify_database.py` lo verifica. `build_gui_catalog.py` es el alias histórico del exportador; `vendor_sqlite.py` mantiene los recursos SQLite del navegador. |
| `tools/python/metadata/` | `import_movie_awards.py` concilia premios. `import_director_credits.py` e `import_writing_credits.py` preparan y aplican créditos; `restore_movie_details.py` recupera detalles. Incluye sus pruebas. |
| `tools/python/identity/` | Revisión de identidades, duplicados y correcciones históricas. Incluye preparación y aplicación de estados, informes de duplicados y contraste de fuentes IMDb. |
| `tools/python/collections/` | Preparación y consolidación de colecciones editoriales y Mosfilm. Los insumos de curación del repositorio están en `fixtures/`; las pruebas permanecen junto a los scripts. |
| `tools/python/migrations/` | Migraciones de enlaces, evidencia y auditoría; revisión de los resultados históricos y pruebas. Las herramientas retiradas conservan sus restricciones de ejecución. |
| `tools/python/common/` | Localización de la raíz y del módulo Java, contrato de la proyección SQLite y utilidades de evidencia compartidas. |
| `docs/catalog-classifier/` | Documentación de esquemas históricos del clasificador. |
| `assets/`, `v1/`, `v2/`, `shared/` | Recursos, interfaces y código compartido del navegador. |

La carpeta `D:\DevCode\club-hd\catalog-classifier` es externa al repositorio.
Los directorios de compilación existentes en la ruta anterior no se trasladaron.

## Reglas de mantenimiento

- Examina el estado de Git y separa los cambios del encargo de los cambios
  pendientes. La autorización para commit, push o merge se trata por separado.
- Antes de una escritura masiva, crea un respaldo consistente, ensaya en copia
  y verifica integridad, cambios esperados y conservación de datos.
- Distingue publicación, variante de enlace y obra canónica. Excluye packs y
  series del conteo individual y agrupa alias solo con evidencia. Contrasta
  título, tipo, año y, si hace falta, dirección o duración con las fuentes.
  Una búsqueda incompleta no demuestra ausencia. Deja las discrepancias en
  revisión y conserva enlaces, procedencia, criterio, fecha y resultado.
- Al cambiar rutas o código compartido, verifica Maven y Python según alcance
  y prueba ambas interfaces desde `file://`; consulta [validación](VALIDATION.md).
- Usa `%LOCALAPPDATA%/Codex/scratch/<tarea-id>/` para temporales, dependencias y
  compilaciones auxiliares. Mantén las pruebas y herramientas libres de Node.js.

Decisión del 02/12/2026: **SCHEMA-2026-01 descartada**. Su documentación previa
es histórica y no autoriza migraciones.
