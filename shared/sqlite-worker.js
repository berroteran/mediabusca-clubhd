/* Shared read-only SQLite reader. The embedded export is decompressed into a
 * Blob, then read by pages through the same VFS. No server or OPFS is needed. */
window.MediaBuscaSQLiteWorker = function sqliteWorkerMain() {
  let sqlite, db, file;
  let pageReads = 0, bytesRead = 0, lastReadError = '';
  const blocks = new Map();
  const blockSize = 262144;
  const reader = new FileReaderSync();
  async function decodeCatalog(dataset) {
    if (dataset?.format !== 'sqlite-gzip-base64' || !Array.isArray(dataset.chunks)
        || !dataset.chunks.length || !Number.isSafeInteger(dataset.databaseBytes)
        || !Number.isSafeInteger(dataset.gzipBytes) || !/^[a-f0-9]{64}$/.test(dataset.sha256)) {
      throw new Error('La exportación del catálogo no es válida.');
    }
    if (typeof DecompressionStream !== 'function' || !crypto.subtle) {
      throw new Error('Este navegador no puede abrir el catálogo. Usa una versión reciente de Chrome, Edge o Firefox.');
    }
    const compressed = new Blob(dataset.chunks.map(chunk => Uint8Array.from(atob(chunk), c => c.charCodeAt(0))));
    if (compressed.size !== dataset.gzipBytes) throw new Error('La exportación está incompleta.');
    const decoded = await new Response(compressed.stream().pipeThrough(new DecompressionStream('gzip'))).blob();
    if (decoded.size !== dataset.databaseBytes) throw new Error('El tamaño del catálogo no coincide con la exportación.');
    const hash = new Uint8Array(await crypto.subtle.digest('SHA-256', await decoded.arrayBuffer()));
    const actual = Array.from(hash, b => b.toString(16).padStart(2, '0')).join('');
    if (actual !== dataset.sha256) throw new Error('El catálogo está dañado: su SHA-256 no coincide.');
    return decoded;
  }
  const ready = sqlite3InitModule({
    instantiateWasm(imports, success) {
      const bytes = Uint8Array.from(atob(embeddedWasm), c => c.charCodeAt(0));
      WebAssembly.instantiate(bytes, imports).then(result => success(result.instance, result.module));
      return {};
    },
    print: (...args) => console.info('[SQLite]', ...args),
    printErr: (...args) => console.error('[SQLite]', ...args),
  }).then(api => {
    sqlite = api;
    const {capi, wasm} = api;
    const io = new capi.sqlite3_io_methods();
    io.$iVersion = 1;
    const vfs = new capi.sqlite3_vfs();
    vfs.$iVersion = 1;
    vfs.$szOsFile = capi.sqlite3_file.structInfo.sizeof;
    vfs.$mxPathname = 1024;
    api.vfs.installVfs({
      io: {struct: io, methods: {
        xClose: () => 0,
        xRead(pFile, pDest, amount, offset64) {
          try {
            const offset = Number(offset64);
            const heap = wasm.heap8u();
            heap.fill(0, pDest, pDest + amount);
            let copied = 0;
            while (copied < amount && offset + copied < file.size) {
              const position = offset + copied;
              const blockOffset = Math.floor(position / blockSize) * blockSize;
              let block = blocks.get(blockOffset);
              if (!block) {
                block = new Uint8Array(reader.readAsArrayBuffer(file.slice(blockOffset, blockOffset + blockSize)));
                blocks.set(blockOffset, block);
                if (blocks.size > 32) blocks.delete(blocks.keys().next().value);
                ++pageReads; bytesRead += block.length;
              } else { blocks.delete(blockOffset); blocks.set(blockOffset, block); }
              const local = position - blockOffset;
              const count = Math.min(amount - copied, block.length - local);
              heap.set(block.subarray(local, local + count), pDest + copied);
              copied += count;
            }
            return copied === amount ? 0 : capi.SQLITE_IOERR_SHORT_READ;
          } catch (error) {
            lastReadError = 'El archivo cambió o no se puede leer. Vuelve a abrir la base. ' + error.message;
            return capi.SQLITE_IOERR_READ;
          }
        },
        xWrite: () => capi.SQLITE_READONLY,
        xTruncate: () => capi.SQLITE_READONLY,
        xSync: () => 0,
        xFileSize(pFile, pSize) { wasm.poke(pSize, BigInt(file.size), 'i64'); return 0; },
        xLock: () => 0,
        xUnlock: () => 0,
        xCheckReservedLock(pFile, output) { wasm.poke(output, 0, 'i32'); return 0; },
        xFileControl: () => capi.SQLITE_NOTFOUND,
        xSectorSize: () => 4096,
        xDeviceCharacteristics: () => capi.SQLITE_IOCAP_IMMUTABLE,
      }},
      vfs: {struct: vfs, name: 'mediabusca-file', methods: {
        xOpen(pVfs, name, pFile, flags, output) {
          if (flags & (capi.SQLITE_OPEN_READWRITE | capi.SQLITE_OPEN_CREATE)) return capi.SQLITE_READONLY;
          const f = new capi.sqlite3_file(pFile);
          f.$pMethods = io.pointer;
          f.dispose();
          if (output) wasm.poke(output, capi.SQLITE_OPEN_READONLY, 'i32');
          return 0;
        },
        xDelete: () => capi.SQLITE_READONLY,
        xAccess(pVfs, name, flags, output) { wasm.poke(output, 0, 'i32'); return 0; },
        xFullPathname(pVfs, name, size, output) {
          const bytes = new TextEncoder().encode(wasm.cstrToJs(name) + '\0');
          if (bytes.length > size) return capi.SQLITE_CANTOPEN;
          wasm.heap8u().set(bytes, output); return 0;
        },
        xRandomness(pVfs, size, output) { crypto.getRandomValues(wasm.heap8u().subarray(output, output + size)); return size; },
        xSleep: () => 0,
        xCurrentTime(pVfs, output) { wasm.poke(output, Date.now() / 86400000 + 2440587.5, 'double'); return 0; },
        xGetLastError: () => 0,
      }},
    });
    // Keep WASM structs alive for the lifetime of this worker.
    api.mediaBuscaVfs = {io, vfs};
  });
  self.onmessage = async ({data}) => {
    const {id, operation} = data;
    try {
      await ready;
      let result;
      if (operation === 'open' || operation === 'openEmbedded') {
        const embedded = operation === 'openEmbedded';
        const nextFile = embedded ? await decodeCatalog(data.dataset) : data.file;
        if (db) { db.close(); db = null; }
        file = nextFile;
        pageReads = bytesRead = 0; lastReadError = ''; blocks.clear();
        if (!(file instanceof Blob) || file.size < 100) throw new Error('No se encontró una base de catálogo válida.');
        const header = new Uint8Array(reader.readAsArrayBuffer(file.slice(0, 100)));
        if (new TextDecoder().decode(header.subarray(0, 16)) !== 'SQLite format 3\0') throw new Error('El archivo no es SQLite.');
        // A read-only File does not include its WAL. Never silently read a stale WAL snapshot.
        if (header[18] !== 1 || header[19] !== 1) throw new Error('La base requiere su archivo WAL. Exporta una copia cerrada y consolidada.');
        db = new sqlite.oo1.DB('catalog.sqlite', 'r', 'mediabusca-file');
        db.exec('PRAGMA query_only=ON; PRAGMA trusted_schema=OFF; PRAGMA temp_store=MEMORY; PRAGMA cache_size=-8192;');
        const required = ['movie', 'links', 'jellyfin_movie', 'jellyfin_catalog_match', 'jellyfin_movie_quality'];
        const names = new Set(db.exec({sql: 'SELECT name FROM sqlite_master', rowMode: 0, returnValue: 'resultRows'}));
        // rowMode 0 returns the first column.
        for (const name of required) if (!names.has(name)) throw new Error('Base incompatible: falta ' + name);
        const columns = new Set(db.exec({sql:'PRAGMA table_info(links)',rowMode:'object',returnValue:'resultRows'}).map(c=>c.name));
        for(const name of ['movie_id','quality','method','variant']) if(!columns.has(name)) throw new Error('Base incompatible: falta links.'+name);
        result = {name: embedded ? data.dataset.name : file.name, size: file.size,
          source: embedded ? 'embedded' : 'file', sha256: embedded ? data.dataset.sha256 : null,
          sqliteVersion: sqlite.version.libVersion};
      } else if (operation === 'query') {
        if (!db) throw new Error('El catálogo todavía no está disponible.');
        if (!/^\s*(SELECT|WITH|PRAGMA\s+(?:table_info|query_only|data_version)\b)/i.test(data.sql)) throw new Error('Solo se permiten consultas.');
        result = db.exec({sql: data.sql, bind: data.bind || [], rowMode: 'object', returnValue: 'resultRows'});
      } else if (operation === 'stats') {
        result = {pageReads, bytesRead, databaseBytes: file?.size, wasmBytes: sqlite.wasm.heap8u().length};
      } else throw new Error('Operación desconocida.');
      self.postMessage({id, result});
    } catch (error) {
      self.postMessage({id, error: lastReadError || error.message || String(error)});
    }
  };
};
