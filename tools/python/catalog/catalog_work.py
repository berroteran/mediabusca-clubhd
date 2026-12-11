"""Build the browser catalog from the private maintenance database."""
import argparse
from contextlib import closing
from collections import Counter, defaultdict
import gzip
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import sqlite3
import sys
import tempfile

sys.dont_write_bytecode = True
from tools.python.common.protection import require_work_target
from tools.python.common.paths import LEGACY_INTERFACE_DATABASE
from tools.python.catalog.export_embedded_catalog import build_export, read_embedded, read_embedded_with_pending_index
from tools.python.common.single_database import (
    DATABASE, FIELDS, LINK_AUDIT_FIELDS, LINK_AUDIT_TRIGGERS, LINK_BASE_FIELDS, LINK_CHECK_1, LINK_CHECK_1_TRIGGER,
    LINK_IDENTITY_TRIGGER, LINK_PUBLISHED_IDENTITY_FIELDS, LINK_TMDB_FIELDS, LINK_VARIANT_IMDB_FIELDS,
    LINK_VARIANT_IMDB_TRIGGERS, ROOT, RUNTIME_MINUTES, WORK_DATABASE, install_link_check_1_trigger, validate_schema,
)
from tools.python.common.titles import normalize_title

EMBEDDED = ROOT / 'shared/catalog-embedded.js'
COLUMN_DESCRIPTIONS = ROOT / 'docs/COLUMN_DESCRIPTIONS.sql'
AWARD_FIELDS = FIELDS['movie_award']
WORK_TABLES = {'work_item', 'candidate', 'attempt', 'catalog_work_meta',
               'work_artifact', 'work_artifact_ref'}


def identifier(name):
    return '"' + name.replace('"', '""') + '"'


def connect(path, mode='ro'):
    path = path.resolve() if mode == 'ro' else require_work_target(path)
    return sqlite3.connect(path.as_uri() + '?mode=' + mode, uri=True, timeout=15)


def verify(db):
    if [row[0] for row in db.execute('PRAGMA integrity_check')] != ['ok']:
        raise ValueError('SQLite integrity check failed.')
    if db.execute('PRAGMA foreign_key_check').fetchone():
        raise ValueError('SQLite foreign key check failed.')


def work_catalog(db):
    if not db.execute("SELECT 1 FROM sqlite_schema WHERE type='table' AND name='catalog_work_meta'").fetchone():
        raise ValueError('Se requiere una base intermedia inicializada.')
    marker = db.execute("SELECT source_catalog FROM catalog_work_meta WHERE version=1").fetchone()
    if not marker:
        raise ValueError('Se requiere una base intermedia inicializada.')
    return marker[0]


def validate_work_schema(db, *, optional=None):
    work_catalog(db)
    found = {r[0] for r in db.execute("SELECT name FROM sqlite_schema WHERE type='table' AND name NOT LIKE 'sqlite_%'")}
    if found != set(FIELDS) | WORK_TABLES:
        raise ValueError('Esquema de mantenimiento inesperado.')
    optional = optional or {}
    for table, fields in FIELDS.items():
        columns = {r[1] for r in db.execute(f'PRAGMA table_info({identifier(table)})')}
        expected = set(fields.split()) | ({'event_key'} if table == 'movie_award' else set())
        if table == 'movie_metadata' and 'runtime_minutes' not in columns:
            expected.remove('runtime_minutes')
        if table == 'links':
            expected.difference_update(LINK_PUBLISHED_IDENTITY_FIELDS)
            expected.update(columns & LINK_PUBLISHED_IDENTITY_FIELDS.keys())
            if 'check_1' not in columns:
                expected.remove('check_1')
            if columns & (LINK_AUDIT_FIELDS.keys() - {'forum_imdb_id'}):
                expected.update(LINK_AUDIT_FIELDS)
                if columns & LINK_VARIANT_IMDB_FIELDS.keys():
                    expected.update(LINK_VARIANT_IMDB_FIELDS)
        if columns - expected or expected - columns - set(optional.get(table, ())):
            raise ValueError(f'Columnas inesperadas en {table}.')


def catalog_objects(db):
    return db.execute("SELECT type,name,tbl_name,sql FROM sqlite_schema "
                      "WHERE name NOT LIKE 'sqlite_%' AND sql IS NOT NULL ORDER BY rowid").fetchall()


def project_links(src, dst, ddl, actual):
    base_fields = [field for field in LINK_BASE_FIELDS if field != 'check_1' or field in actual]
    if [field for field in actual if field in LINK_BASE_FIELDS] != base_fields:
        raise ValueError('Columnas públicas inesperadas en links.')
    dst.execute(ddl)
    for field in reversed([field for field in actual if field not in LINK_BASE_FIELDS]):
        dst.execute(f'ALTER TABLE links DROP COLUMN {identifier(field)}')
    if 'check_1' not in actual:
        dst.execute(f'ALTER TABLE links ADD COLUMN check_1 {LINK_CHECK_1}')
    for field, declaration in LINK_PUBLISHED_IDENTITY_FIELDS.items():
        dst.execute(f'ALTER TABLE links ADD COLUMN {identifier(field)} {declaration}')

    def value(field):
        return f'l.{identifier(field)}' if field in actual else 'NULL'

    fields = base_fields + list(LINK_PUBLISHED_IDENTITY_FIELDS)
    projection = [value(field) for field in fields]
    if {'check_1', 'forum_imdb_id'} <= set(actual):
        projection[fields.index('imdb_id')] = f"""
            COALESCE(CASE WHEN l.check_1=1 THEN NULLIF(l.forum_imdb_id,'') END, {value('imdb_id')})
        """
    if 'forum_evidence' in actual:
        projection[fields.index('forum_declared_imdb_id')] = f"""
            CASE WHEN l.forum_evidence IS NULL THEN {value('forum_declared_imdb_id')}
            ELSE (SELECT CASE WHEN count(DISTINCT p.value)=1 THEN min(p.value) END
                  FROM json_each(l.forum_evidence,'$.imdbIds') p
                  WHERE p.type='text') END
        """
        projection[fields.index('forum_imdb_source_link_id')] = f"""
            CASE WHEN l.forum_evidence IS NULL THEN
                      COALESCE({value('variant_imdb_source_link_id')}, {value('forum_imdb_source_link_id')})
                 ELSE {value('variant_imdb_source_link_id')} END
        """
    for field in LINK_TMDB_FIELDS:
        if field in actual and 'tmdb_id' in actual:
            projection[fields.index(field)] = f'CASE WHEN l.tmdb_id=m.tmdb_id THEN {value(field)} END'
    column_sql = ','.join(map(identifier, fields))
    marks = ','.join('?' for _ in fields)
    select_sql = ','.join(projection)
    rows = src.execute(f'SELECT {select_sql} FROM links l LEFT JOIN movie m ON m.id=l.movie_id')
    dst.executemany(f'INSERT INTO links ({column_sql}) VALUES ({marks})', rows)


def copy_catalog(src, dst, *, project):
    objects = catalog_objects(src)
    found = {name for kind, name, _, _ in objects if kind == 'table'}
    if found - WORK_TABLES != set(FIELDS):
        raise ValueError('El esquema de origen no contiene las 21 tablas esperadas.')
    for kind, name, _, ddl in objects:
        if kind != 'table' or name not in FIELDS:
            continue
        columns = FIELDS[name].split()
        actual = [r[1] for r in src.execute(f'PRAGMA table_info({identifier(name)})')]
        if name == 'links' and project:
            project_links(src, dst, ddl, actual)
            continue
        missing_check_1 = name == 'links' and 'check_1' not in actual
        missing_runtime = name == 'movie_metadata' and 'runtime_minutes' not in actual
        if missing_check_1:
            columns.remove('check_1')
        if missing_runtime:
            columns.remove('runtime_minutes')
        if name == 'movie_award' and project:
            if set(actual) != set(columns) | {'event_key'}:
                raise ValueError('El esquema intermedio de premios no está migrado.')
            # The event hash is only used to reconcile results in the work database.
            ddl = """CREATE TABLE movie_award (
                movie_id INTEGER NOT NULL REFERENCES movie(id) ON DELETE CASCADE,
                awarding_body TEXT NOT NULL, award_name TEXT NOT NULL,
                result TEXT NOT NULL CHECK(result IN ('WIN','NOMINATION')),
                award_year INTEGER, ceremony TEXT, recipients_json TEXT NOT NULL DEFAULT '[]'
                    CHECK(json_valid(recipients_json) AND json_type(recipients_json)='array'),
                source_name TEXT NOT NULL, source_url TEXT
            )"""
        elif name not in {'links', 'movie_award'} and actual != columns:
            raise ValueError(f'Columnas inesperadas en {name}.')
        else:
            columns = actual
        column_sql = ','.join(map(identifier, columns))
        marks = ','.join('?' for _ in columns)
        table = identifier(name)
        dst.execute(ddl)
        dst.executemany(f'INSERT INTO {table} ({column_sql}) VALUES ({marks})',
                        src.execute(f'SELECT {column_sql} FROM {table}'))
        if missing_check_1:
            dst.execute(f'ALTER TABLE links ADD COLUMN check_1 {LINK_CHECK_1}')
        if missing_runtime:
            dst.execute(f'ALTER TABLE movie_metadata ADD COLUMN runtime_minutes {RUNTIME_MINUTES}')
    for kind, name, table, ddl in objects:
        if project and name in LINK_AUDIT_TRIGGERS | LINK_VARIANT_IMDB_TRIGGERS | {LINK_CHECK_1_TRIGGER, LINK_IDENTITY_TRIGGER}:
            continue
        if kind in ('index', 'trigger') and table in FIELDS:
            if not (project and table == 'movie_award'):
                dst.execute(ddl)
    if project:
        dst.execute('CREATE INDEX movie_award_by_movie ON movie_award(movie_id)')
    else:
        install_link_check_1_trigger(dst)


def archive(db, role, name, data):
    sha = hashlib.sha256(data).hexdigest()
    codec = 'raw' if data.startswith(b'\x1f\x8b') else 'gzip'
    payload = data if codec == 'raw' else gzip.compress(data, mtime=0)
    db.execute('INSERT OR IGNORE INTO work_artifact VALUES(?,?,?,?)',
               (sha, codec, len(data), payload))
    latest = db.execute('SELECT sha256 FROM work_artifact_ref WHERE role=? AND name=? ORDER BY id DESC LIMIT 1',
                        (role, name)).fetchone()
    if latest is None or latest[0] != sha:
        db.execute('INSERT INTO work_artifact_ref(sha256,role,name) VALUES(?,?,?)', (sha, role, name))
    return sha


def read_artifact(db, sha):
    row = db.execute('SELECT codec,source_bytes,payload FROM work_artifact WHERE sha256=?', (sha,)).fetchone()
    if row is None:
        raise ValueError(f'Artefacto intermedio faltante: {sha}')
    codec, size, stored = row
    data = stored if codec == 'raw' else gzip.decompress(stored)
    if len(data) != size or hashlib.sha256(data).hexdigest() != sha:
        raise ValueError(f'Artefacto intermedio inválido: {sha}')
    return data


def latest_artifact(db, role, name):
    row = db.execute('SELECT sha256 FROM work_artifact_ref WHERE role=? AND name=? ORDER BY id DESC LIMIT 1',
                     (role, name)).fetchone()
    if row is None:
        raise ValueError(f'No hay un artefacto archivado: {role}/{name}')
    return read_artifact(db, row[0])


def initialize(work, seed, source_catalog):
    if work.resolve() in (seed.resolve(), DATABASE.resolve(), EMBEDDED.resolve()):
        raise ValueError('El destino intermedio debe ser independiente de la interfaz.')
    with closing(connect(work, 'rw')) as dst, closing(connect(seed)) as src, dst:
        dst.execute('BEGIN IMMEDIATE')
        if any(kind == 'table' and name == 'catalog_work_meta' for kind, name, _, _ in catalog_objects(dst)):
            work_catalog(dst)
            return
        required = {'work_item', 'candidate', 'attempt'}
        if {name for kind,name,_,_ in catalog_objects(dst) if kind == 'table'} != required:
            raise ValueError('Se requiere una copia de la auxiliar de identidades existente.')
        dst.execute('CREATE TABLE catalog_work_meta(version INTEGER PRIMARY KEY CHECK(version=1), source_catalog TEXT NOT NULL)')
        dst.execute('INSERT INTO catalog_work_meta VALUES(1,?)', (str(source_catalog.resolve()),))
        dst.execute('CREATE TABLE work_artifact(sha256 TEXT PRIMARY KEY, codec TEXT NOT NULL, source_bytes INTEGER NOT NULL, payload BLOB NOT NULL)')
        dst.execute("""CREATE TABLE work_artifact_ref(
            id INTEGER PRIMARY KEY,
            sha256 TEXT NOT NULL REFERENCES work_artifact(sha256),
            role TEXT NOT NULL, name TEXT NOT NULL, recorded_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)""")
        dst.execute('CREATE INDEX work_artifact_latest ON work_artifact_ref(role,name,id)')
        src.execute('BEGIN')
        copy_catalog(src, dst, project=False)
        verify(dst)


def bootstrap(work=WORK_DATABASE, seed=None):
    """Create a standalone intermediate catalog without modifying its seed."""
    from tools.python.metadata.import_movie_awards import DDL

    target = require_work_target(work)
    if target.exists():
        raise FileExistsError(f'La base intermedia ya existe: {target}')
    with tempfile.TemporaryDirectory(prefix='club-hd-bootstrap-', dir=scratch_root()) as folder:
        folder = Path(folder)
        if seed is None:
            if DATABASE.is_file():
                seed = DATABASE
            elif EMBEDDED.is_file():
                seed = folder / 'published.sqlite'
                seed.write_bytes(read_embedded(EMBEDDED))
            else:
                seed = DATABASE.with_name(LEGACY_INTERFACE_DATABASE.name)
        candidate = folder / 'work.sqlite'
        snapshot = folder / "source-snapshot.sqlite"
        with closing(connect(seed)) as source:
            source.execute('BEGIN')
            validate_schema(source, allow_legacy_check_1=True)
            verify(source)
            with closing(connect(snapshot, "rwc")) as copy:
                source.backup(copy)
            with closing(connect(candidate, 'rwc')) as destination:
                destination.executescript("""
                    CREATE TABLE work_item(
                      work_key TEXT PRIMARY KEY, source_json TEXT NOT NULL,
                      fingerprint TEXT NOT NULL, status TEXT NOT NULL, reason TEXT,
                      active INTEGER NOT NULL DEFAULT 1 CHECK(active IN(0,1)), updated_at TEXT NOT NULL);
                    CREATE TABLE candidate(
                      work_key TEXT NOT NULL, position INTEGER NOT NULL, candidate_json TEXT NOT NULL,
                      PRIMARY KEY(work_key,position), FOREIGN KEY(work_key) REFERENCES work_item(work_key));
                    CREATE TABLE attempt(
                      id INTEGER PRIMARY KEY, work_key TEXT NOT NULL, source TEXT NOT NULL,
                      query_text TEXT NOT NULL, status TEXT NOT NULL, body TEXT, created_at TEXT NOT NULL,
                      FOREIGN KEY(work_key) REFERENCES work_item(work_key));
                    CREATE INDEX attempt_lookup ON attempt(source,query_text,id);
                """)
        initialize(candidate, snapshot, DATABASE)
        with closing(connect(candidate, 'rw')) as destination, destination:
            # The browser catalog has no reconciliation keys. Preserve every visible row,
            # including indistinguishable rows, with deterministic private keys.
            destination.execute('BEGIN IMMEDIATE')
            columns = AWARD_FIELDS.split()
            visible = ','.join(map(identifier, columns))
            rows = destination.execute(f'SELECT {visible} FROM movie_award').fetchall()
            destination.execute(DDL.replace('CREATE TABLE movie_award', 'CREATE TABLE bootstrap_awards', 1))
            duplicates = Counter()
            source_column = columns.index("source_name")
            for row in sorted(rows, key=repr):
                duplicates[row] += 1
                payload = json.dumps([row,duplicates[row]], ensure_ascii=False, separators=(',', ':')).encode()
                role = 'editorial' if row[source_column] == 'Selección editorial Club-HD' else 'bootstrap'
                event = role + ':' + hashlib.sha256(payload).hexdigest()
                destination.execute(f'INSERT INTO bootstrap_awards ({visible},event_key) VALUES (?,?,?,?,?,?,?,?,?,?)',
                                    (*row,event))
            destination.execute('DROP TABLE movie_award')
            destination.execute('ALTER TABLE bootstrap_awards RENAME TO movie_award')
            validate_work_schema(destination)
            verify(destination)
        target.parent.mkdir(parents=True, exist_ok=True)
        with candidate.open('rb') as source:
            created = False
            try:
                with target.open('xb') as output:
                    created = True
                    shutil.copyfileobj(source, output)
            except BaseException:
                if created:
                    target.unlink(missing_ok=True)
                raise
    return target


def pending_imdb_index(source, projected):
    if 'content_type' not in {row[1] for row in source.execute('PRAGMA table_info(links)')}:
        return None
    movie_links = {row[0] for row in source.execute("SELECT id FROM links WHERE content_type='MOVIE'")}
    groups = defaultdict(list)
    for link_id, title, year, imdb in projected.execute(
        'SELECT id, extracted_title, release_year, imdb_id FROM links WHERE is_pack=0 ORDER BY id'
    ):
        if link_id in movie_links:
            title_key = normalize_title(title)
            group_key = (title_key, year) if title_key and isinstance(year, int) and year > 0 else (link_id,)
            groups[group_key].append((link_id, bool(re.fullmatch(r'tt[0-9]+', imdb or ''))))
    pending = []
    for group in groups.values():
        corroborated_variant = any(corroborated for _, corroborated in group)
        pending.extend(dict(linkId=link_id, groupId=group[0][0], corroboratedVariant=corroborated_variant)
                       for link_id, corroborated in group if not corroborated)
    return sorted(pending, key=lambda item: item['linkId'])


def project(work, output):
    if work.resolve() == output.resolve() or output.exists():
        raise ValueError('La proyección requiere una ruta nueva.')
    with closing(connect(work)) as src, closing(sqlite3.connect(require_work_target(output))) as dst:
        src.execute('BEGIN')
        validate_work_schema(src)
        dst.execute('BEGIN')
        copy_catalog(src, dst, project=True)
        validate_schema(dst)
        dst.execute(COLUMN_DESCRIPTIONS.read_text(encoding='utf-8'))
        expected = {(table, column) for table, fields in FIELDS.items() for column in fields.split()}
        expected.update(('column_descriptions', row[1]) for row in dst.execute('PRAGMA table_info(column_descriptions)'))
        descriptions = dst.execute('SELECT table_name, column_name, description FROM column_descriptions').fetchall()
        documented = {(table, column) for table, column, description in descriptions if description and description.strip()}
        if expected != documented or len(descriptions) != len(expected):
            raise ValueError('El diccionario de columnas contiene descripciones faltantes, sobrantes o duplicadas.')
        verify(dst)
        pending = pending_imdb_index(src, dst)
        dst.commit()
        dst.execute('VACUUM')
    return pending


def digest(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def scratch_root():
    location = Path(os.environ['LOCALAPPDATA']) / 'Codex/scratch'
    if location.resolve() != location.absolute():
        raise ValueError('La ruta temporal está redirigida.')
    location.mkdir(parents=True, exist_ok=True)
    return location


def check_publish_target(path):
    if path.resolve() != path.absolute() or path.is_symlink():
        raise ValueError(f'Destino de publicación redirigido: {path}')
    if path.exists() and (not path.is_file() or path.stat().st_nlink != 1):
        raise ValueError(f'Destino de publicación compartido o inválido: {path}')
    if any(Path(str(path) + suffix).exists() for suffix in ('-wal', '-journal', '-shm')):
        raise ValueError(f'Cierra el escritor de {path} antes de publicar.')


def publish(work, *, expected=None, rename_only=False):
    scratch = scratch_root().resolve()
    folder = Path(tempfile.mkdtemp(prefix='club-hd-projection-', dir=scratch))
    if folder.resolve().parent != scratch or folder.is_symlink():
        raise ValueError('La carpeta temporal de publicación está redirigida.')
    recoverable = True

    def current(path):
        return digest(path) if path.exists() else None

    try:
        projected = folder / DATABASE.name
        if rename_only:
            if DATABASE.exists():
                raise FileExistsError(f'La proyección con el nombre nuevo ya existe: {DATABASE}')
            check_publish_target(EMBEDDED)
            expected = (None, digest(EMBEDDED)) if expected is None else expected
            published, pending = read_embedded_with_pending_index(EMBEDDED)
            legacy = DATABASE.with_name(LEGACY_INTERFACE_DATABASE.name)
            if legacy.exists():
                check_publish_target(legacy)
                if digest(legacy) != hashlib.sha256(published).hexdigest():
                    raise ValueError('La base anterior y el catálogo embebido difieren.')
            projected.write_bytes(published)
        else:
            pending = project(work, projected)
        script, metadata = build_export(projected, file_name=DATABASE.name, pending_imdb=pending)
        asset = folder / EMBEDDED.name
        asset.write_text(script, encoding='ascii', newline='\n')
        pairs = [(projected, DATABASE), (asset, EMBEDDED)]
        backups = {}
        for _, target in pairs:
            check_publish_target(target)
            before = current(target)
            backup = folder / (target.name + '.previous')
            if before is not None:
                shutil.copyfile(target, backup)
                if digest(backup) != before:
                    raise ValueError(f'El destino cambió durante el respaldo: {target}')
            backups[target] = (before, backup)
        if expected is not None and tuple(before for before, _ in backups.values()) != expected:
            raise ValueError('La base o el embebido cambió desde el piloto.')
        attempted = []
        try:
            for source, target in pairs:
                check_publish_target(target)
                if current(target) != backups[target][0]:
                    raise ValueError(f'El destino cambió antes de publicar: {target}')
                target.parent.mkdir(parents=True, exist_ok=True)
                mode = 'xb' if backups[target][0] is None else 'wb'
                with source.open('rb') as input_stream, target.open(mode) as output:
                    attempted.append(target)
                    shutil.copyfileobj(input_stream, output)
                if digest(target) != digest(source):
                    raise OSError(f'La verificación de copia falló: {target}')
        except BaseException:
            try:
                for target in reversed(attempted):
                    before, backup = backups[target]
                    if before is None:
                        target.unlink()
                    else:
                        shutil.copyfile(backup, target)
                    if current(target) != before:
                        raise OSError(f'No se pudo restaurar {target}')
            except Exception as exc:
                recoverable = False
                raise RuntimeError(f'No se pudo restaurar la publicación; respaldo en {folder}') from exc
            raise
        return metadata
    finally:
        if recoverable:
            shutil.rmtree(folder)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--work-db', type=Path, default=WORK_DATABASE)
    parser.add_argument('--seed', type=Path, help='SQLite de lectura para inicializar una intermedia nueva.')
    action = parser.add_mutually_exclusive_group(required=True)
    action.add_argument('--initialize', action='store_true')
    action.add_argument('--project', type=Path, metavar='SQLITE')
    action.add_argument('--publish', action='store_true')
    action.add_argument('--rename-published', action='store_true', help='Reemite la proyección con el nombre actual y los mismos bytes SQLite.')
    args = parser.parse_args()
    if args.seed and not args.initialize:
        parser.error('--seed requiere --initialize.')
    try:
        if args.initialize:
            print(bootstrap(args.work_db, args.seed))
        elif args.project:
            project(args.work_db, args.project)
        else:
            print(json.dumps(publish(args.work_db, rename_only=args.rename_published), indent=2))
    except (OSError, ValueError, sqlite3.Error) as error:
        parser.exit(1, str(error) + '\n')


if __name__ == '__main__':
    main()
