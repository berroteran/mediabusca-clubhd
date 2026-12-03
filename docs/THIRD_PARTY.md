# Dependencias del acceso local

Paquete oficial `@sqlite.org/sqlite-wasm`, versión `3.54.1-build1` (SQLite 3.54.1).
Origen: https://github.com/sqlite/sqlite-wasm y https://sqlite.org/wasm/.

`tools/python/catalog/vendor_sqlite.py` descarga esa versión y verifica el tarball con
SHA-512 antes de construir `shared/vendor/sqlite-runtime.js`. Conserva el
código y las cabeceras de licencia. La adaptación elimina la exportación ESM
y sustituye `import.meta.url` por un marcador sin red; se proporcionan los bytes WASM.

SQLite y su API JavaScript se ofrecen en dominio público:
https://sqlite.org/copyright.html. El enlace generado por Emscripten está sujeto
a MIT y University of Illinois/NCSA según la cabecera original incluida:
https://emscripten.org/docs/introducing_emscripten/emscripten_license.html.
El texto íntegro de ambas licencias se conserva en `licenses/emscripten.txt`.
La licencia del código propio sigue pendiente de decisión del propietario.
Este cambio no concede derechos sobre los datos de terceros.

Lectura mediante `FileReaderSync` dentro de un Web Worker y un VFS SQLite:
https://developer.mozilla.org/en-US/docs/Web/API/FileReaderSync/readAsArrayBuffer
y https://sqlite.org/wasm/doc/trunk/api-vfs.md.

El archivo seleccionado no se envía a un servidor. No hay OPFS, telemetría,
cuentas, cookies ni sincronización automática. Las imágenes externas conservan
el comportamiento de las interfaces existentes.
