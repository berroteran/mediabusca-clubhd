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
from tools.python.common.protection import require_work_target
from tools.python.common.paths import PROJECT_NAME
from tools.python.common.single_database import DATABASE, ROOT, validate_schema



def build_export(source, *, file_name=None):
    if not source.is_file():
        raise ValueError(f'Source does not exist: {source}')
    connection = sqlite3.connect(source.as_uri()+'?mode=ro', uri=True)
    try:
        validate_schema(connection)
    finally:
        connection.close()
    if any(Path(str(source) + suffix).exists() for suffix in ('-wal', '-journal')):
        raise ValueError('Close the database writer before exporting; a journal is present.')
    database = source.read_bytes()
    if database[:16] != b'SQLite format 3\0' or database[18:20] != b'\x01\x01':
        raise ValueError('Expected a standalone SQLite database in DELETE journal mode.')
    digest = hashlib.sha256(database).hexdigest()
    compressed = gzip.compress(database, compresslevel=6, mtime=0)
    encoded = base64.b64encode(compressed).decode('ascii')
    chunks = [encoded[i:i + 1048576] for i in range(0, len(encoded), 1048576)]
    restored = gzip.decompress(base64.b64decode(''.join(chunks), validate=True))
    if hashlib.sha256(restored).hexdigest() != digest:
        raise RuntimeError('The exported bytes differ from the source database.')
    if hashlib.sha256(source.read_bytes()).hexdigest() != digest:
        raise RuntimeError('The source changed during export. Run again after closing its writer.')
    name = Path(file_name or source.name)
    metadata = dict(format='sqlite-gzip-base64', name=PROJECT_NAME if name.name == DATABASE.name else name.stem,
                    fileName=name.name, databaseBytes=len(database),
                    gzipBytes=len(compressed), sha256=digest)
    script = ('/* Shared catalog export. Regenerate with python -m tools.python.catalog.export_embedded_catalog. */\n'
              'window.MediaBuscaEmbeddedCatalog=Object.freeze('
              + json.dumps(dict(**metadata, chunks=chunks), ensure_ascii=True, separators=(',', ':'))
              + ');\n')
    return script, dict(**metadata, base64Bytes=len(encoded), roundtripSha256=digest)


def read_embedded(source):
    prefix = 'window.MediaBuscaEmbeddedCatalog=Object.freeze('
    _, marker, content = source.read_text(encoding='ascii').partition(prefix)
    if not marker or not content.strip().endswith(');'):
        raise ValueError('Formato de catálogo embebido inválido.')
    data = json.loads(content.strip()[:-2])
    if data.get('format') != 'sqlite-gzip-base64':
        raise ValueError('Formato de catálogo embebido inválido.')
    packed = base64.b64decode(''.join(data['chunks']), validate=True)
    if len(packed) != data['gzipBytes']:
        raise ValueError('Longitud comprimida del catálogo incorrecta.')
    raw = gzip.decompress(packed)
    if len(raw) != data['databaseBytes'] or hashlib.sha256(raw).hexdigest() != data['sha256']:
        raise ValueError('El catálogo embebido no coincide con sus metadatos.')
    return raw


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--source', type=Path, default=DATABASE)
    parser.add_argument('--output', type=Path, required=True, help='Copia de exportación. Para publicar usa Preparar-Base.bat.')
    parser.add_argument('--scratch-dir', type=Path, help='Directorio local para el archivo temporal de exportación.')
    args = parser.parse_args()
    source = args.source.resolve()
    try:
        output = require_work_target(args.output)
    except ValueError as exc:
        parser.error(str(exc))
    if source != DATABASE.resolve():
        parser.error(f'La única fuente es {DATABASE.relative_to(ROOT).as_posix()}.')
    if source == output:
        parser.error('Source and output must be different files.')
    try:
        script, metadata = build_export(source)
    except ValueError as exc:
        parser.error(str(exc))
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
    print(json.dumps(dict(**metadata, scriptBytes=output.stat().st_size, output=str(output)), indent=2))


if __name__ == '__main__':
    main()
