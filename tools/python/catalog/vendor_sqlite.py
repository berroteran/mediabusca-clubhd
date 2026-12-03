"""Build an offline browser asset from the pinned official SQLite WASM package."""
import base64
import hashlib
import io
import json
import pathlib

import tarfile
import urllib.request

from tools.python.common.paths import ROOT

VERSION = '3.54.1-build1'
URL = f'https://registry.npmjs.org/@sqlite.org/sqlite-wasm/-/sqlite-wasm-{VERSION}.tgz'
INTEGRITY = 'foW427VBLJ3G87bsnvQTZCc9zYe0Fq1wH0pz1I6BlKLKXcArIAyTkHtq0iT2llmhcMQt9T/p6l5PpQQh+6O8uQ=='


def main():
    package = urllib.request.urlopen(URL, timeout=60).read()
    if base64.b64encode(hashlib.sha512(package).digest()).decode() != INTEGRITY:
        raise ValueError('SQLite package integrity mismatch')
    with tarfile.open(fileobj=io.BytesIO(package)) as archive:
        source = archive.extractfile('package/dist/index.mjs').read().decode()
        wasm = archive.extractfile('package/dist/sqlite3.wasm').read()
    ending = 'export { sqlite3InitModule as default, sqlite3Worker1Promiser$1 as sqlite3Worker1Promiser };'
    if source.count(ending) != 1:
        raise ValueError('Unreviewed upstream module layout')
    # Classic Blob workers work from file://; all WASM bytes are supplied in memory.
    source = source.replace(ending, '').replace('import.meta.url', '"https://offline.invalid/sqlite3.mjs"')
    output = ROOT / 'shared/vendor/sqlite-runtime.js'
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text('// Official SQLite WASM; licenses: ../../docs/THIRD_PARTY.md\n'
                      'window.MediaBuscaSQLiteRuntime=' + json.dumps({
                          'version': VERSION, 'source': source,
                          'wasm': base64.b64encode(wasm).decode()}, ensure_ascii=True) + ';\n', encoding='utf-8')
    print(f'SQLite {VERSION}: {output.stat().st_size:,} bytes, SHA-512 verified')


if __name__ == '__main__':
    main()
