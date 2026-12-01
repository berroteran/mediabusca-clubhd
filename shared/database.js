/* Common file:// database client for both web interfaces. */
(() => {
  const pending = new Map();
  let sequence = 0, worker, currentFile, currentExport;
  function request(operation, data = {}) {
    if (!worker) {
      const runtime = window.MediaBuscaSQLiteRuntime;
      if (!runtime || !window.MediaBuscaSQLiteWorker) throw new Error('Falta el lector SQLite del catálogo.');
      const source = 'const embeddedWasm=' + JSON.stringify(runtime.wasm) + ';\n' + runtime.source
        + '\n(' + window.MediaBuscaSQLiteWorker.toString() + ')();';
      const url = URL.createObjectURL(new Blob([source], {type: 'text/javascript'}));
      worker = new Worker(url);
      URL.revokeObjectURL(url);
      worker.onmessage = ({data: response}) => {
        const waiter = pending.get(response.id);
        if (!waiter) return;
        pending.delete(response.id);
        response.error ? waiter.reject(new Error(response.error)) : waiter.resolve(response.result);
      };
      worker.onerror = event => {
        for (const waiter of pending.values()) waiter.reject(new Error(event.message || 'No se pudo iniciar SQLite.'));
        pending.clear(); worker.terminate(); worker = null;
      };
    }
    const id = ++sequence;
    return new Promise((resolve, reject) => { pending.set(id, {resolve, reject}); worker.postMessage({id, operation, ...data}); });
  }
  window.MediaBuscaDatabase = {
    query: (sql, bind) => request('query', {sql, bind}),
    stats: () => request('stats'),
    async open(file) {
      const metadata = await request('open', {file});
      currentFile = file;
      currentExport = null;
      return metadata;
    },
    async openEmbedded(dataset = window.MediaBuscaEmbeddedCatalog) {
      if (!dataset) throw new Error('Falta shared/catalog-embedded.js. Genera la exportación del catálogo.');
      const metadata = await request('openEmbedded', {dataset});
      currentExport = dataset;
      currentFile = null;
      return metadata;
    },
    async refresh() {
      return currentFile ? this.open(currentFile) : this.openEmbedded(currentExport || window.MediaBuscaEmbeddedCatalog);
    },
    get file() { return currentFile; },
  };
})();
