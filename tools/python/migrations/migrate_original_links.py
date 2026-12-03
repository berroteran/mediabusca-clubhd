"""Prepare, audit and replay the authorized single-database link inventory.

The live file is never replaced. Replay uses BEGIN IMMEDIATE, checks its original
fingerprint and installs only the reviewed link schema and personal tables.
"""
import argparse
import hashlib
import json
import pathlib
import re
import sqlite3
import subprocess
from contextlib import closing
from datetime import datetime, timezone

from tools.python.common.protection import require_work_target
from tools.python.common.paths import JAVA_CLASSIFIER as CLASSIFIER, LEGACY_CLASSIFIER, ROOT
SCHEMA = CLASSIFIER / 'src/main/resources/links-schema.sql'
JAR = LEGACY_CLASSIFIER / 'target/catalog-classifier-1.0.0.jar'
PERSONAL = ('jellyfin_movie', 'jellyfin_movie_quality', 'jellyfin_catalog_match')
NEW = ('links', 'link_details', 'link_movie_match', 'link_source_occurrence')
LEGACY = ('source_link', 'source_link_metadata')
THREAD = re.compile(r'https://club-hd\.com/threads/(?:[^/?#]+\.)?(\d+)/?$')


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def write(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')


def sha(path):
    h = hashlib.sha256()
    with path.open('rb') as stream:
        for block in iter(lambda: stream.read(4 * 1024 * 1024), b''):
            h.update(block)
    return h.hexdigest()


def fingerprint(path):
    return {p.name: sha(p) for p in (path, pathlib.Path(str(path) + '-wal')) if p.exists()}


def connect(path, readonly=False):
    path = path.resolve() if readonly else require_work_target(path)
    c = sqlite3.connect(path.as_uri() + ('?mode=ro' if readonly else '?mode=rwc'), uri=True, timeout=15)
    c.execute('PRAGMA foreign_keys=ON')
    if readonly:
        c.execute('PRAGMA query_only=ON')
    return c


def tables(c):
    return [r[0] for r in c.execute("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' ORDER BY name")]


def digest_table(c, name):
    columns = c.execute(f'PRAGMA table_info("{name}")').fetchall()
    primary = [r[1] for r in sorted(columns, key=lambda r: r[5]) if r[5]]
    order = ','.join('"' + k + '"' for k in primary) if primary else 'rowid'
    h = hashlib.sha256()
    count = 0
    for row in c.execute(f'SELECT * FROM "{name}" ORDER BY {order}'):
        h.update(repr(row).encode('utf-8'))
        h.update(b'\n')
        count += 1
    return {'count': count, 'sha256': h.hexdigest()}


def all_digests(c, exclude=()):
    result = {}
    for name in tables(c):
        if name not in exclude:
            result[name] = digest_table(c, name)
    return result


def backup(source, target):
    require(not target.exists(), 'Refusing to overwrite backup: ' + str(target))
    with closing(connect(source, True)) as src, closing(connect(target)) as dst:
        src.backup(dst)


def sources():
    original = sorted(ROOT.glob('(1)*Lista de Películas *.html'))
    updates = sorted(p for p in ROOT.glob('2026-nov-22*.html') if 'series' not in p.name.lower())
    require(len(original) == 5 and len(updates) == 3, 'Unexpected original movie source set')
    return original + updates + [ROOT / 'lista-peliculas--limpia.html']


def java(*args):
    output = subprocess.run(['java', '-Dstdout.encoding=UTF-8', '-Dstderr.encoding=UTF-8', '-Dfile.encoding=UTF-8', '-jar', str(JAR), *map(str, args)], cwd=CLASSIFIER,
                            check=True, text=True, capture_output=True, encoding='utf-8')
    print(output.stdout.strip(), flush=True)


def capture_personal(source, baseline):
    with closing(connect(source, True)) as src, closing(connect(baseline, True)) as dst:
        src.execute('BEGIN')
        # IDs have meaning only after the complete inventory correspondence is proved.
        require(src.execute('SELECT id,source_url FROM source_link ORDER BY id').fetchall() ==
                dst.execute('SELECT id,source_url FROM source_link ORDER BY id').fetchall(), 'Personal source inventory differs')
        mapping = dict(dst.execute('SELECT record_id,movie_id FROM movie_record_identity'))
        expected = dict(dst.execute('SELECT id,movie_id FROM source_link'))
        for link, old in src.execute('SELECT id,movie_id FROM source_link'):
            require(mapping.get(old) == expected[link], 'Historical personal movie mapping differs')
        result = {name: src.execute(f'SELECT * FROM {name}').fetchall() for name in PERSONAL}
        old_items = {r[0] for r in dst.execute('SELECT jellyfin_item_id FROM jellyfin_movie')}
        require(old_items <= {r[0] for r in result['jellyfin_movie']}, 'Latest personal source would lose existing items')
        matches = {}
        for old, item, method, confidence in result['jellyfin_catalog_match']:
            require(old in mapping, 'Unmapped personal movie')
            row = (mapping[old], item, method, confidence)
            key = (mapping[old], item)
            require(key not in matches or matches[key] == row, 'Conflicting collapsed personal matches')
            matches[key] = row
        result['jellyfin_catalog_match'] = list(matches.values())
        # The snapshot is pinned here, even if another process later refreshes catalog-final.db.
        return result


def install_personal(c, rows):
    for name in reversed(PERSONAL):
        c.execute('DELETE FROM ' + name)
    for name in PERSONAL:
        data = rows[name]
        if data:
            c.executemany('INSERT INTO ' + name + ' VALUES(' + ','.join('?' for _ in data[0]) + ')', data)


def audit(c, baseline_path, reports, preservation):
    actual = all_digests(c, exclude=NEW + PERSONAL)
    require(actual == preservation, 'Existing non-link, non-personal data changed')
    c.execute('ATTACH DATABASE ? AS original', (baseline_path.resolve().as_uri() + '?mode=ro',))
    try:
        for name, key in [('source_link', 'id'), ('source_link_metadata', 'source_link_id')]:
            require(not c.execute(f'SELECT * FROM original.{name} EXCEPT SELECT * FROM main.{name}').fetchone(), 'Legacy rows changed: ' + name)
            require(not c.execute(f'SELECT * FROM main.{name} WHERE {key} IN(SELECT {key} FROM original.{name}) EXCEPT SELECT * FROM original.{name}').fetchone(), 'Legacy values changed: ' + name)
    finally:
        if not c.in_transaction:
            c.execute('DETACH DATABASE original')
    accepted, rejected, occurrences = set(), set(), 0
    for rows in reports.values():
        for r in rows:
            (accepted if r['accepted'] else rejected).add(r['url'])
            if r['accepted']:
                occurrences += 1
    stored = {r[0] for r in c.execute('SELECT link FROM links')}
    require(stored == accepted, 'Source coverage differs from physical links inventory')
    require(not (stored & rejected), 'Rejected URL entered the inventory')
    require(all(THREAD.fullmatch(url) for url in stored), 'Non-thread URL entered the inventory')
    require(c.execute('SELECT count(*) FROM link_source_occurrence').fetchone()[0] == occurrences, 'Source occurrences differ')
    require(not c.execute('''SELECT x.id FROM link_movie_match x LEFT JOIN movie m ON m.id=x.movie_id
        WHERE x.imdb_id IS NOT m.imdb_id OR x.tmdb_id IS NOT m.tmdb_id''').fetchone(), 'Link IDs differ from recorded canonical identity')
    require(not c.execute('PRAGMA foreign_key_check').fetchall(), 'Foreign key errors')
    require(c.execute('PRAGMA quick_check').fetchone()[0] == 'ok', 'SQLite quick_check failed')
    return dict(passed=True, links=len(stored), occurrences=occurrences,
                movies=c.execute('SELECT count(*) FROM movie').fetchone()[0],
                pending=c.execute('SELECT count(*) FROM link_movie_match WHERE movie_id IS NULL').fetchone()[0],
                matched=c.execute('SELECT count(*) FROM link_movie_match WHERE movie_id IS NOT NULL').fetchone()[0],
                personal={name: c.execute('SELECT count(*) FROM ' + name).fetchone()[0] for name in PERSONAL},
                ownedLinks=c.execute('SELECT count(*) FROM personal_link_availability WHERE owned=1').fetchone()[0],
                ownedMovies=c.execute('SELECT count(DISTINCT movie_id) FROM jellyfin_catalog_match').fetchone()[0],
                preservedTables=len(preservation), foreign_key_check=[], quick_check='ok')


def prepare(args):
    work = args.work.resolve()
    before = work / 'before.db'
    pilot = work / 'pilot.db'
    if args.resume:
        manifest = json.loads((work / 'manifest.json').read_text(encoding='utf-8'))
        require(manifest['schemaSha256'] == sha(SCHEMA) and manifest['jarSha256'] == sha(JAR), 'Cannot resume with changed schema or jar')
        require(all(sha(pathlib.Path(p)) == h for p,h in manifest['sources'].items()), 'Sources changed since preparation')
        preservation = manifest['preservation']
        personal = json.loads((work / 'personal-snapshot.json').read_text(encoding='utf-8'))
    else:
        work.mkdir(parents=True, exist_ok=False)
        initial = fingerprint(args.database)
        backup(args.database, before)
        require(initial == fingerprint(args.database), 'Live database changed while taking backup; retry from a new directory')
        with closing(connect(before, True)) as c:
            preservation = all_digests(c, exclude=LEGACY + PERSONAL)
        personal = capture_personal(args.personal_source, before)
        write(work / 'personal-snapshot.json', personal)
        manifest = dict(database=str(args.database.resolve()), personalSource=str(args.personal_source.resolve()),
                        authorizedBy='User: Bien, confirmo... Procede. Cotejar los archivos. Una sola base SQLite con tablas personales separadas.',
                        createdAt=datetime.now(timezone.utc).isoformat(), liveFingerprint=initial,
                        schemaSha256=sha(SCHEMA), jarSha256=sha(JAR), runnerSha256=sha(pathlib.Path(__file__)), preservation=preservation,
                        sources={str(p): sha(p) for p in sources()})
        write(work / 'manifest.json', manifest)
        backup(before, pilot)
    java('migrate-links', '--db', pilot)
    reports = {}
    for index, source in enumerate(sources()):
        report = work / f'source-{index:02}.json'
        java('import-original-links', '--db', pilot, '--source', source, '--report', report)
        reports[str(source)] = json.loads(report.read_text(encoding='utf-8'))
        require(any(r['accepted'] for r in reports[str(source)]), 'No movie entries extracted from ' + str(source))
    with closing(connect(pilot)) as c:
        with c:
            install_personal(c, personal)
        result = audit(c, before, reports, preservation)
        expected = all_digests(c, exclude=tuple(name for name in tables(c) if name not in NEW + PERSONAL))
        write(work / 'expected-tables.json', expected)
    write(work / 'source-reports.json', reports)
    write(work / 'pilot-audit.json', result)
    # Reimport all sources once: neither IDs, parser dates, nor source counts may change.
    for source in sources():
        java('import-original-links', '--db', pilot, '--source', source)
    with closing(connect(pilot, True)) as c:
        actual = {name: digest_table(c, name) for name in expected}
        require(actual == expected, 'Repeated import changed inventory, relationships or dates')
        require(all_digests(c, exclude=NEW + PERSONAL) == preservation, 'Idempotence changed existing catalog data')
    write(work / 'idempotence.json', dict(passed=True, tables=expected))
    print(json.dumps(result, ensure_ascii=False), flush=True)


def schema_migrate(c):
    dependents = []
    for table in tables(c):
        if table == 'source_link_metadata':
            continue
        if any(r[2] in LEGACY for r in c.execute(f'PRAGMA foreign_key_list("{table}")')):
            dependents.append(table)
    require(not dependents, 'Unreviewed legacy link foreign keys: ' + repr(dependents))
    for block in re.split(r'^-- @statement\s*$', SCHEMA.read_text(encoding='utf-8'), flags=re.M):
        if block.strip() and not block.startswith('-- Each'):
            c.execute(block.strip())


def replay(args):
    work = args.work.resolve()
    manifest = json.loads((work / 'manifest.json').read_text(encoding='utf-8'))
    require(sha(SCHEMA) == manifest['schemaSha256'] and sha(JAR) == manifest['jarSha256'], 'Reviewed implementation changed')
    require(sha(pathlib.Path(__file__)) == manifest['runnerSha256'], 'Reviewed migration runner changed')
    require(all(sha(pathlib.Path(p)) == h for p, h in manifest['sources'].items()), 'Original source changed')
    target = args.target.resolve()
    if target == pathlib.Path(manifest['database']):
        require(args.gate is not None, 'Live replay requires independent reviewed pilot gate')
        gate = json.loads(args.gate.read_text(encoding='utf-8'))
        require(gate.get('passed') is True and gate.get('pilotAuditSha256') == sha(work / 'pilot-audit.json')
                and gate.get('expectedTablesSha256') == sha(work / 'expected-tables.json')
                and gate.get('rehearsalSha256') == sha(work / 'rehearsal.json')
                and gate.get('manifestSha256') == sha(work / 'manifest.json'), 'Independent gate does not bind reviewed pilot')
        require(json.loads((work / 'rehearsal.json').read_text(encoding='utf-8'))['passed'], 'No successful rehearsal')
    reports = json.loads((work / 'source-reports.json').read_text(encoding='utf-8'))
    expected = json.loads((work / 'expected-tables.json').read_text(encoding='utf-8'))
    with closing(connect(target)) as c:
        version = c.execute('PRAGMA data_version').fetchone()[0]
        if target == pathlib.Path(manifest['database']):
            # Windows byte-range locks prevent raw hashing after BEGIN IMMEDIATE.
            # Hash before locking; data_version on this same connection closes
            # the race between that read and acquiring the write reservation.
            require(fingerprint(target) == manifest['liveFingerprint'], 'Live database changed since backup; refusing stale replay')
        c.execute('BEGIN IMMEDIATE')
        try:
            if target == pathlib.Path(manifest['database']):
                require(c.execute('PRAGMA data_version').fetchone()[0] == version, 'Concurrent commit before replay lock; retry required')
            require(all_digests(c, exclude=LEGACY + PERSONAL) == manifest['preservation'], 'Replay baseline differs')
            c.execute('ATTACH DATABASE ? AS approved', ((work / 'pilot.db').resolve().as_uri() + '?mode=ro',))
            schema_migrate(c)
            for name in NEW:
                key = 'id' if name in ('links','link_movie_match') else 'link_id'
                if name == 'link_source_occurrence':
                    c.execute(f'INSERT INTO main.{name} SELECT * FROM approved.{name}')
                else:
                    c.execute(f'INSERT INTO main.{name} SELECT p.* FROM approved.{name} p WHERE NOT EXISTS(SELECT 1 FROM main.{name} m WHERE m.{key}=p.{key})')
            for name in reversed(PERSONAL):
                c.execute('DELETE FROM main.' + name)
            for name in PERSONAL:
                c.execute(f'INSERT INTO main.{name} SELECT * FROM approved.{name}')
            require({name: digest_table(c, name) for name in expected} == expected, 'Replay differs from reviewed pilot')
            # Run the same checks before committing, including preserved legacy projections.
            result = audit(c, work / 'before.db', reports, manifest['preservation'])
            c.commit()
        except BaseException:
            c.rollback()
            raise
    result['target'] = str(target)
    result['transactionCommitted'] = True
    result['fingerprintAfter'] = fingerprint(target)
    write(work / ('live-result.json' if target == pathlib.Path(manifest['database']) else 'rehearsal.json'), result)
    print(json.dumps(result, ensure_ascii=False), flush=True)


if __name__ == '__main__':
    raise SystemExit('Migración histórica retirada. No se crearán bases ni tablas; use el actualizador compacto.')
