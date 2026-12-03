"""Lossless evidence normalization: rehearse on a backup, then migrate in place.

The live file is never replaced by the pilot. All original tables and schema are
checked under an exclusive SQLite lock before live migration. No network access.
"""
import argparse
from contextlib import closing
import hashlib
import json
from pathlib import Path
import re
import sqlite3
import sys

from tools.python.common.protection import require_work_target
from tools.python.common.paths import ROOT
from tools.python.common import evidence_storage as storage


def require(condition, message):
    if not condition:
        raise RuntimeError(str(message))


def quote(value):
    return '"' + value.replace('"', '""') + '"'


def sha(path):
    h = hashlib.sha256()
    with Path(path).open('rb') as stream:
        for block in iter(lambda: stream.read(8 * 1024 * 1024), b''):
            h.update(block)
    return h.hexdigest()


def connect(path, readonly=False):
    path = Path(path).resolve() if readonly else require_work_target(path)
    c = sqlite3.connect(path.as_uri() + ('?mode=ro' if readonly else '?mode=rw'),
                        uri=True, timeout=60, isolation_level=None)
    c.execute('PRAGMA foreign_keys=ON')
    c.execute('PRAGMA temp_store=MEMORY')
    c.execute('PRAGMA cache_size=-262144')
    storage.register(c)
    return c


def schema(c, name='main'):
    return c.execute(f"SELECT type,name,tbl_name,sql FROM {name}.sqlite_master WHERE name NOT LIKE 'sqlite_%' ORDER BY type,name").fetchall()


def attach(c, baseline):
    c.execute('ATTACH DATABASE ? AS baseline', (Path(baseline).resolve().as_uri() + '?mode=ro',))


def verify_rows(c, exclude_tables=(), excluded_columns=None):
    """Indexed, typed, binary comparisons of every original column and row."""
    counts = {}
    excluded_columns = excluded_columns or {}
    for (name,) in c.execute("SELECT name FROM baseline.sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' ORDER BY name"):
        if name in exclude_tables:
            continue
        cols = c.execute(f'PRAGMA baseline.table_info({quote(name)})').fetchall()
        cols = [r for r in cols if r[1] not in excluded_columns.get(name, ())]
        current = c.execute(f'PRAGMA main.table_info({quote(name)})').fetchall()
        require([r[1] for r in cols] == [r[1] for r in current], ('Changed columns', name))
        keys = [r[1] for r in sorted(cols, key=lambda r: r[5]) if r[5]]
        require(keys, ('No preservation key', name))
        join = ' AND '.join(f'b.{quote(k)} IS n.{quote(k)} COLLATE BINARY' for k in keys)
        source = f'main.{quote(name)} n'
        targets = {r[1]: 'n.' + quote(r[1]) for r in cols}
        if name == 'enrichment_evidence' and storage.normalized(c):
            # Explicit PK joins avoid materializing the entire expanded view in
            # a temporary automatic index during the binary preservation check.
            source = 'main.enrichment_evidence_record n'
            targets.update(literal_json='literal.value', transformation='transformation.value')
            extra = (' LEFT JOIN main.enrichment_literal literal ON literal.id=n.literal_id'
                     ' LEFT JOIN main.enrichment_transformation transformation ON transformation.id=n.transformation_id')
        else:
            extra = ''
        same = ' AND '.join(f'(b.{quote(r[1])} IS {targets[r[1]]} COLLATE BINARY AND '
                            f'typeof(b.{quote(r[1])})=typeof({targets[r[1]]}))' for r in cols)
        bad = c.execute(f'SELECT b.{quote(keys[0])} FROM baseline.{quote(name)} b '
                        f'LEFT JOIN {source} ON {join}{extra} '
                        f'WHERE n.{quote(keys[0])} IS NULL OR NOT({same}) LIMIT 1').fetchone()
        require(bad is None, ('Original value changed or missing', name, bad))
        before = c.execute(f'SELECT count(*) FROM baseline.{quote(name)}').fetchone()[0]
        after = c.execute(f'SELECT count(*) FROM main.{quote(name)}').fetchone()[0]
        require(before == after, ('Row count changed', name, before, after))
        counts[name] = after
    return counts


def verify(c):
    counts = verify_rows(c)
    changed = {'enrichment_evidence', 'movie_merge_evidence_variant',
               'enrichment_evidence_fact', 'enrichment_evidence_snapshot'}
    old = schema(c, 'baseline')
    new = schema(c)
    for row in old:
        if row[1] not in changed:
            require(row in new, ('Unrelated schema changed', row[1]))
    # Rebuilt child preserves its complete contract except the physical FK target.
    for row in old:
        if row[1] == 'movie_merge_evidence_variant':
            expected = row[3].replace('REFERENCES enrichment_evidence(id)', 'REFERENCES enrichment_evidence_record(id)')
            actual = next(r[3] for r in new if r[1] == row[1])
            require(expected == actual, 'Evidence variant schema changed unexpectedly')
    foreign = c.execute('PRAGMA main.foreign_key_check').fetchall()
    require(not foreign, ('Foreign key errors', foreign[:10]))
    integrity = c.execute('PRAGMA main.integrity_check').fetchall()
    require(integrity == [('ok',)], ('Integrity failed', integrity[:10]))
    require(not c.execute('''SELECT 1 FROM enrichment_literal a JOIN enrichment_literal b
              ON a.digest=b.digest AND a.value=b.value COLLATE BINARY AND a.id<b.id LIMIT 1''').fetchone(),
            'Duplicated literal text')
    require(not c.execute('SELECT 1 FROM enrichment_literal WHERE digest IS NOT evidence_digest(value) LIMIT 1').fetchone(),
            'Invalid literal digest')
    return {'passed': True, 'originalTablesCompared': len(counts), 'originalRows': counts,
            'foreignKeyErrors': 0, 'integrityCheck': 'ok',
            'literalCount': c.execute('SELECT count(*) FROM enrichment_literal').fetchone()[0],
            'transformationCount': c.execute('SELECT count(*) FROM enrichment_transformation').fetchone()[0]}


def migrate(c):
    require(c.in_transaction, 'Migration requires a caller-owned transaction')
    require(not storage.normalized(c), 'Database is already normalized')
    # Fail safely if a new consumer with an unhandled FK/trigger has appeared.
    for (table,) in c.execute("SELECT name FROM sqlite_master WHERE type='table'").fetchall():
        for fk in c.execute(f'PRAGMA foreign_key_list({quote(table)})'):
            require(fk[2] != 'enrichment_evidence' or table == 'movie_merge_evidence_variant',
                    ('Unsupported evidence foreign key', table))
    require(not c.execute("SELECT name FROM sqlite_master WHERE type='trigger' AND (sql LIKE '%enrichment_evidence%' OR sql LIKE '%movie_merge_evidence_variant%')").fetchone(),
            'Unexpected evidence trigger')
    require(not c.execute("SELECT 1 FROM enrichment_evidence WHERE typeof(literal_json)!='text' OR typeof(transformation)!='text' LIMIT 1").fetchone(),
            'Unsupported evidence storage type')
    statements = storage.statements(legacy=True)
    # First create physical tables only. Build lookup index after the bulk load.
    for statement in statements:
        if re.search(r'CREATE TABLE', statement, re.I):
            c.execute(statement)
    print('Loading unique evidence texts', flush=True)
    c.execute('INSERT INTO enrichment_transformation(value) SELECT DISTINCT transformation FROM enrichment_evidence')
    c.execute('INSERT INTO enrichment_literal(digest,value) SELECT evidence_digest(literal_json),literal_json FROM (SELECT DISTINCT literal_json FROM enrichment_evidence)')
    c.execute('CREATE INDEX enrichment_literal_digest ON enrichment_literal(digest)')
    print('Rebuilding evidence relationships', flush=True)
    c.execute('''INSERT INTO enrichment_evidence_record
      SELECT e.id,e.fact_kind,e.fact_id,e.snapshot_id,e.source_path,l.id,t.id
      FROM enrichment_evidence e
      JOIN enrichment_literal l ON l.digest=evidence_digest(e.literal_json) AND l.value=e.literal_json COLLATE BINARY
      JOIN enrichment_transformation t ON t.value=e.transformation COLLATE BINARY''')
    require(c.execute('SELECT count(*) FROM enrichment_evidence_record').fetchone()[0] ==
            c.execute('SELECT count(*) FROM enrichment_evidence').fetchone()[0], 'Incomplete normalized relationships')
    variant = c.execute("SELECT sql FROM sqlite_master WHERE type='table' AND name='movie_merge_evidence_variant'").fetchone()
    variant_indexes = []
    if variant:
        variant_indexes = [r[0] for r in c.execute("SELECT sql FROM sqlite_master WHERE tbl_name='movie_merge_evidence_variant' AND type='index' AND sql IS NOT NULL")]
        sql = variant[0].replace('REFERENCES enrichment_evidence(id)', 'REFERENCES enrichment_evidence_record(id)')
        require(sql != variant[0], 'Unexpected evidence variant FK definition')
        # Recreate the child in this transaction; preserve its original SQL spelling.
        c.execute('CREATE TEMP TABLE evidence_variant_backup AS SELECT * FROM movie_merge_evidence_variant')
        c.execute('DROP TABLE movie_merge_evidence_variant')
        c.execute(sql)
        c.execute('INSERT INTO movie_merge_evidence_variant SELECT * FROM temp.evidence_variant_backup')
        c.execute('DROP TABLE temp.evidence_variant_backup')
        for index in variant_indexes:
            c.execute(index)
    c.execute('DROP TABLE enrichment_evidence')
    for statement in statements:
        c.execute(statement)


def write(path, value):
    Path(path).write_text(json.dumps(value, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')


def code_hashes():
    return {'schemaSha256': sha(storage.LEGACY_SCHEMA), 'migrationSha256': sha(__file__),
            'storageSha256': sha(storage.__file__)}


def rehearse(baseline, pilot, report, migrate_fn=None, verify_fn=None, hash_fn=None):
    migrate_fn, verify_fn, hash_fn = migrate_fn or migrate, verify_fn or verify, hash_fn or code_hashes
    code = hash_fn()
    require(not pilot.exists(), 'Refusing to overwrite pilot')
    with closing(connect(baseline, True)) as source, closing(sqlite3.connect(require_work_target(pilot))) as destination:
        source.backup(destination)
    with closing(connect(pilot)) as c:
        attach(c, baseline)
        c.execute('BEGIN IMMEDIATE')
        try:
            migrate_fn(c)
            result = verify_fn(c)
            c.commit()
        except BaseException:
            c.rollback()
            raise
        print('Compacting pilot', flush=True)
        c.execute('VACUUM main')
        result = verify_fn(c)
        result.update(beforeBytes=baseline.stat().st_size, afterBytes=pilot.stat().st_size,
                      baselineSha256=sha(baseline), pilotSha256=sha(pilot),
                      **code)
        require(code == hash_fn(), 'Migration code changed during rehearsal; repeat rehearsal')
        require(result['afterBytes'] < result['beforeBytes'], 'Rehearsal produced no physical savings')
    write(report, result)
    return result


def replay(database, baseline, pilot_report, report, migrate_fn=None, verify_fn=None, hash_fn=None):
    migrate_fn, verify_fn, hash_fn = migrate_fn or migrate, verify_fn or verify, hash_fn or code_hashes
    gate = json.loads(pilot_report.read_text(encoding='utf-8'))
    require(gate['passed'] and gate['baselineSha256'] == sha(baseline), 'Unverified backup')
    require(gate['afterBytes'] < gate['beforeBytes'], 'Rehearsal produced no physical savings')
    code = hash_fn()
    require(all(gate[k] == v for k, v in code.items()), 'Migration changed after rehearsal')
    with closing(connect(database)) as c:
        require(c.execute('PRAGMA journal_mode').fetchone()[0] == 'delete', 'Close WAL before migration')
        c.execute('PRAGMA locking_mode=EXCLUSIVE')
        attach(c, baseline)
        c.execute('BEGIN EXCLUSIVE')
        try:
            require(schema(c) == schema(c, 'baseline'), 'Concurrent schema modification')
            print('Checking all live data against backup under exclusive lock', flush=True)
            verify_rows(c)
            migrate_fn(c)
            result = verify_fn(c)
            require(code == hash_fn(), 'Migration code changed during replay')
            c.commit()
        except BaseException:
            c.rollback()
            raise
        compacted = False
        try:
            print('Compacting live database under retained exclusive lock', flush=True)
            c.execute('VACUUM main')
            compacted = True
            result = verify_fn(c)
            result.update(normalizationCommitted=True, compacted=True,
                          beforeBytes=baseline.stat().st_size, afterBytes=database.stat().st_size,
                          baselineSha256=gate['baselineSha256'],
                          **code)
        except BaseException as error:
            write(report, {'passed': False, 'normalizationCommitted': True,
                           'compacted': compacted, 'error': str(error), **code})
            raise RuntimeError('Normalization was committed; post-commit compaction/verification failed: ' + str(error)) from error
    # Windows rejects ordinary file reads across SQLite's lock-byte page while
    # this connection retains its exclusive lock. Hash only after closing it.
    try:
        result['databaseSha256'] = sha(database)
    except OSError as error:
        result.update(passed=False, error=str(error))
        write(report, result)
        raise RuntimeError('Normalization was committed and verified; final file hashing failed: ' + str(error)) from error
    write(report, result)
    return result


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('mode', choices=['rehearse', 'replay', 'verify'])
    p.add_argument('--database', type=Path, default=ROOT / 'data/Club HD 2026.sqlite')
    p.add_argument('--baseline', type=Path, required=True)
    p.add_argument('--pilot', type=Path)
    p.add_argument('--pilot-report', type=Path)
    p.add_argument('--report', type=Path, required=True)
    args = p.parse_args()
    if args.mode == 'rehearse':
        require(args.pilot is not None, '--pilot is required')
        result = rehearse(args.baseline.resolve(), args.pilot.resolve(), args.report.resolve())
    elif args.mode == 'replay':
        require(args.pilot_report is not None, '--pilot-report is required')
        result = replay(args.database.resolve(), args.baseline.resolve(), args.pilot_report.resolve(), args.report.resolve())
    else:
        with closing(connect(args.database, True)) as c:
            attach(c, args.baseline)
            result = verify(c)
        write(args.report, result)
    print(json.dumps({k: v for k, v in result.items() if k != 'originalRows'}), flush=True)


if __name__ == '__main__':
    raise SystemExit('Herramienta histórica retirada. Use Actualizar-Datos.bat y python -m tools.python.catalog.export_embedded_catalog; no se cambiará el esquema.')
