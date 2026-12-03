"""Export the canonical SQLite as the shared catalog included for file:// browsing."""
import sys
sys.dont_write_bytecode = True
import argparse
import base64
import gzip
import hashlib
import json
import os
from pathlib import Path
import tempfile
import sqlite3
from tools.python.common.single_database import DATABASE, ROOT, validate_schema



def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--source', type=Path, default=DATABASE)
    parser.add_argument('--output', type=Path, default=ROOT / 'shared/catalog-embedded.js')
    parser.add_argument('--scratch-dir', type=Path, help='Directorio local para el archivo temporal de exportación.')
    args = parser.parse_args()
    source, output = args.source.resolve(), args.output.resolve()
    if source != DATABASE.resolve():
        parser.error('La única fuente es data/Club HD 2026.sqlite.')
    if source == output:
        parser.error('Source and output must be different files.')
    if not source.is_file():
        parser.error(f'Source does not exist: {source}')
    connection = sqlite3.connect(source.as_uri()+'?mode=ro', uri=True)
    try:
        validate_schema(connection)
    finally:
        connection.close()
    if any(Path(str(source) + suffix).exists() for suffix in ('-wal', '-journal')):
        parser.error('Close the database writer before exporting; a journal is present.')
    database = source.read_bytes()
    if database[:16] != b'SQLite format 3\0' or database[18:20] != b'\x01\x01':
        parser.error('Expected a standalone SQLite database in DELETE journal mode.')
    digest = hashlib.sha256(database).hexdigest()
    compressed = gzip.compress(database, compresslevel=6, mtime=0)
    encoded = base64.b64encode(compressed).decode('ascii')
    chunks = [encoded[i:i + 1048576] for i in range(0, len(encoded), 1048576)]
    restored = gzip.decompress(base64.b64decode(''.join(chunks), validate=True))
    if hashlib.sha256(restored).hexdigest() != digest:
        raise RuntimeError('The exported bytes differ from the source database.')
    if hashlib.sha256(source.read_bytes()).hexdigest() != digest:
        raise RuntimeError('The source changed during export. Run again after closing its writer.')
    metadata = dict(format='sqlite-gzip-base64', name=source.stem,
                    fileName=source.name, databaseBytes=len(database),
                    gzipBytes=len(compressed), sha256=digest)
    script = ('/* Shared catalog export. Regenerate with python -m tools.python.catalog.export_embedded_catalog. */\n'
              'window.MediaBuscaEmbeddedCatalog=Object.freeze('
              + json.dumps(dict(**metadata, chunks=chunks), ensure_ascii=True, separators=(',', ':'))
              + ');\n')
    scratch = args.scratch_dir.absolute() if args.scratch_dir else Path(os.environ['LOCALAPPDATA']) / 'Codex/scratch/club-hd-embedded-catalog-20261130'
    if scratch.resolve() != scratch.absolute() or scratch.is_symlink():
        raise RuntimeError('The scratch path must not redirect to another directory.')
    scratch.mkdir(parents=True, exist_ok=True)
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(dir=scratch, suffix='.js', delete=False) as staged:
        temporary = Path(staged.name)
        staged.write(script.encode('ascii'))
    try:
        import shutil
        shutil.copyfile(temporary, output)
    finally:
        temporary.unlink(missing_ok=True)
    print(json.dumps(dict(**metadata, base64Bytes=len(encoded), scriptBytes=output.stat().st_size,
                          output=str(output), roundtripSha256=digest), indent=2))


if __name__ == '__main__':
    main()
