"""Audited copy-first consolidation. Never replace a live SQLite file.

Schema migration is supplied by the tested Java repository on the pilot only.
The live transaction replays the validated schema/row delta after checking that
every original table still equals the complete SQLite backup.
"""
import argparse
import datetime as dt
import hashlib
import json
import re
import sqlite3
from pathlib import Path
from tools.python.common.protection import require_work_target
from tools.python.common import evidence_storage


def quote(name):
    return '"' + name.replace('"', '""') + '"'


def require(condition, message):
    if not condition:
        raise RuntimeError(str(message))


def schema_contract(con, schema='main', semantic=False):
    result = []
    tokens = re.compile(r"'(?:''|[^'])*'|\"(?:\"\"|[^\"])*\"|`(?:``|[^`])*`|\[[^\]]*\]|\w+|[^\s]", re.UNICODE)
    for row in con.execute(f"SELECT type,name,tbl_name,sql FROM {schema}.sqlite_master WHERE name NOT LIKE 'sqlite_%' ORDER BY type,name"):
        sql = row['sql']
        if semantic and sql:
            normalized = []
            for token in tokens.findall(sql):
                if token.startswith("'"):
                    normalized.append(token)
                elif token.startswith(('"','`','[')):
                    normalized.append(token[1:-1].replace('""','"').lower())
                else:
                    normalized.append(token.lower())
            sql = tuple(normalized)
        result.append((row['type'],row['name'],row['tbl_name'],sql))
    return result


def connect(path, readonly=False):
    path = Path(path).resolve() if readonly else require_work_target(path)
    con = sqlite3.connect(path.as_uri() + ('?mode=ro' if readonly else '?mode=rw'), uri=True)
    con.row_factory = sqlite3.Row
    evidence_storage.register(con)
    con.execute('PRAGMA foreign_keys=ON')
    con.execute('PRAGMA busy_timeout=30000')
    return con


def sha(path):
    h = hashlib.sha256()
    with Path(path).open('rb') as f:
        for data in iter(lambda: f.read(8 * 1024 * 1024), b''):
            h.update(data)
    return h.hexdigest()


def write(path, value):
    Path(path).write_text(json.dumps(value, ensure_ascii=False, indent=2), encoding='utf-8')


def tables(con, schema='main'):
    return {r['name']: r['sql'] for r in con.execute(f"SELECT name,sql FROM {schema}.sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'")}


def columns(con, name, schema='main'):
    return list(con.execute(f'PRAGMA {schema}.table_info({quote(name)})'))


def attach(con, file, name):
    con.execute(f'ATTACH DATABASE ? AS {quote(name)}', (Path(file).resolve().as_uri() + '?mode=ro',))


def assert_preserved(con, old_schema='baseline', allow_growth=()):
    """Compare original values, including blobs, via indexed primary keys."""
    results = {}
    for name in tables(con, old_schema):
        if name in ('external_match', 'movie_primary_title'):
            continue
        cols = columns(con, name, old_schema)
        keys = [c['name'] for c in sorted(cols, key=lambda x: x['pk']) if c['pk']]
        if not keys:
            raise RuntimeError('No preservation key: ' + name)
        join = ' AND '.join(f'b.{quote(k)} IS n.{quote(k)}' for k in keys)
        equal = ' AND '.join(f'(b.{quote(c["name"])} IS n.{quote(c["name"])} AND typeof(b.{quote(c["name"])})=typeof(n.{quote(c["name"])}))' for c in cols)
        mismatch = con.execute(f'SELECT b.{quote(keys[0])} FROM {old_schema}.{quote(name)} b LEFT JOIN main.{quote(name)} n ON {join} WHERE n.{quote(keys[0])} IS NULL OR NOT ({equal}) LIMIT 1').fetchone()
        if mismatch:
            raise RuntimeError(f'Original value lost/changed: {name}:{tuple(mismatch)}')
        before = con.execute(f'SELECT count(*) FROM {old_schema}.{quote(name)}').fetchone()[0]
        after = con.execute(f'SELECT count(*) FROM main.{quote(name)}').fetchone()[0]
        if name not in allow_growth and before != after:
            raise RuntimeError(f'Unexpected rows: {name}: {before}->{after}')
        results[name] = {'before': before, 'after': after, 'originalValuesPreserved': True}
        print('PRESERVED', name, before, after, flush=True)
    return results


def merge_verified_history(con, source):
    attach(con, source, 'history')
    src_tables = tables(con, 'history')
    names = {n for n in src_tables if n.startswith(('enrichment_', 'identity_'))}
    ordered = []
    while names:
        ready = sorted(n for n in names if not ({r['table'] for r in con.execute(f'PRAGMA history.foreign_key_list({quote(n)})')} & names))
        if not ready:
            raise RuntimeError('History foreign-key cycle: ' + repr(names))
        ordered.extend(ready)
        names.difference_update(ready)
    added = {}
    for name in ordered:
        if name not in tables(con):
            con.execute(src_tables[name])
        cols = columns(con, name, 'history')
        if [tuple(x) for x in cols] != [tuple(x) for x in columns(con, name)]:
            raise RuntimeError('History schema conflict: ' + name)
        keys = [c['name'] for c in sorted(cols, key=lambda x: x['pk']) if c['pk']]
        if not keys:
            raise RuntimeError('History without primary key: ' + name)
        join = ' AND '.join(f's.{quote(k)} IS d.{quote(k)}' for k in keys)
        equal = ' AND '.join(f'(s.{quote(c["name"])} IS d.{quote(c["name"])} AND typeof(s.{quote(c["name"])})=typeof(d.{quote(c["name"])}))' for c in cols)
        conflict = con.execute(f'SELECT s.{quote(keys[0])} FROM history.{quote(name)} s JOIN main.{quote(name)} d ON {join} WHERE NOT({equal}) LIMIT 1').fetchone()
        if conflict:
            raise RuntimeError(f'History row conflict: {name}:{tuple(conflict)}')
        before = con.total_changes
        con.execute(f'INSERT INTO main.{quote(name)} SELECT s.* FROM history.{quote(name)} s WHERE NOT EXISTS(SELECT 1 FROM main.{quote(name)} d WHERE {join})')
        added[name] = con.total_changes - before
        print('HISTORY', name, added[name], flush=True)
    return added


def audit(con, run, plan):
    attach(con, run / 'collections-before.db', 'baseline')
    growth = [n for n in tables(con) if n.startswith(('enrichment_', 'identity_'))]
    preservation = assert_preserved(con, allow_growth=growth)
    for name in ('external_match', 'movie_primary_title'):
        obj = con.execute('SELECT type FROM sqlite_master WHERE name=?', (name,)).fetchone()
        require(obj and obj[0] == 'view', name + ' must be a compatibility view')
    updates = {u['movieId']: u for u in plan['updates']}
    old_matches = list(con.execute('SELECT * FROM baseline.external_match'))
    for old in old_matches:
        actual = con.execute('SELECT * FROM external_match WHERE movie_id=?', (old['movie_id'],)).fetchone()
        if old['movie_id'] not in updates:
            require(dict(old) == dict(actual), ('Original match changed', old['movie_id']))
    for old in con.execute('SELECT * FROM baseline.movie_primary_title'):
        actual = con.execute('SELECT * FROM movie_primary_title WHERE movie_id=?', (old['movie_id'],)).fetchone()
        for field in ('inventory_title', 'international_title', 'original_title'):
            if old[field] is not None:
                require(old[field] == actual[field], ('Original title changed', old['movie_id'], field))
    for u in plan['updates']:
        row = con.execute('SELECT * FROM movie WHERE id=?', (u['movieId'],)).fetchone()
        require(row['imdb_id'] == u['imdbId'] and row['tmdb_id'] == u['tmdbId'], ('Desired ID missing', u['movieId']))
        for field, value in u.get('titles', {}).items():
            require(row[field] == value, ('Desired title missing', u['movieId'], field))
    require(con.execute('SELECT count(*) FROM movie WHERE normalized_title IS NULL OR trim(normalized_title)=\'\'').fetchone()[0] == 0,'Missing normalized title')
    fk = list(con.execute('PRAGMA foreign_key_check'))
    if fk:
        raise RuntimeError('Foreign key failure: ' + repr([tuple(r) for r in fk[:5]]))
    check = con.execute('PRAGMA quick_check').fetchone()[0]
    require(check == 'ok', check)
    return {'passed': True, 'originalTables': preservation,
            'counts': {n: con.execute(f'SELECT count(*) FROM {quote(n)}').fetchone()[0] for n in tables(con)},
            'matches': {r[0]: r[1] for r in con.execute('SELECT match_status,count(*) FROM movie GROUP BY match_status')},
            'titles': {f: con.execute(f'SELECT count(*) FROM movie WHERE {f} IS NOT NULL AND trim({f})<>\'\'').fetchone()[0] for f in ('normalized_title', 'english_title', 'international_title', 'original_title')},
            'foreignKeyErrors': 0, 'quickCheck': check}


def fill_pilot(run, plan):
    with connect(run / 'pilot.db') as con:
        con.execute('BEGIN IMMEDIATE')
        history = merge_verified_history(con, run / 'identities-source.db')
        con.execute('''CREATE TABLE catalog_update_run(run_id TEXT PRIMARY KEY,created_at TEXT NOT NULL,plan_sha256 TEXT NOT NULL,authorization_json TEXT NOT NULL)''')
        con.execute('''CREATE TABLE catalog_field_evidence(movie_id INTEGER NOT NULL REFERENCES movie(id),field_name TEXT NOT NULL,value TEXT,provider TEXT NOT NULL,source_url TEXT,source_reference TEXT NOT NULL,source_path TEXT,captured_at TEXT,payload_sha256 TEXT,literal_json TEXT NOT NULL,PRIMARY KEY(movie_id,field_name,source_reference))''')
        con.execute('''CREATE TABLE catalog_resolution_evidence(run_id TEXT NOT NULL REFERENCES catalog_update_run(run_id),movie_id INTEGER NOT NULL REFERENCES movie(id),status TEXT NOT NULL,decision_sha256 TEXT NOT NULL,evidence_json TEXT NOT NULL,PRIMARY KEY(run_id,movie_id))''')
        con.execute('INSERT INTO catalog_update_run VALUES(?,?,?,?)', ('consolidation-20261128', plan['preparedAtUTC'], sha(run / 'plan.json'), (run / 'authorization.json').read_text(encoding='utf-8')))
        for u in plan['updates']:
            row = con.execute('SELECT * FROM movie WHERE id=?', (u['movieId'],)).fetchone()
            if row['match_status'] == 'MATCHED':
                raise RuntimeError('Refusing to overwrite matched film: ' + str(u['movieId']))
            values = {'tmdb_id': u['tmdbId'], 'imdb_id': u['imdbId'], 'matched_title': u.get('title'),
                      'match_status': 'MATCHED' if u['tmdbId'] is not None else 'IDENTIFIED_IMDB_ONLY',
                      'match_confidence': 1.0 if u['tmdbId'] is not None else None,
                      'match_updated_at': plan['preparedAtUTC']}
            for field, value in u.get('titles', {}).items():
                if row[field] is not None and row[field] != value:
                    raise RuntimeError('Refusing to overwrite title: ' + str(u['movieId']) + ':' + field)
                values[field] = value
            if u.get('titles'):
                values['title_updated_at'] = plan['preparedAtUTC']
            con.execute('UPDATE movie SET ' + ','.join(quote(k) + '=?' for k in values) + ' WHERE id=?', (*values.values(), u['movieId']))
        for d in plan['decisions']:
            con.execute('INSERT INTO catalog_resolution_evidence VALUES(?,?,?,?,?)', ('consolidation-20261128', d['movieId'], d['status'], d['sha256'], d['json']))
        for e in plan['fieldEvidence']:
            con.execute('INSERT INTO catalog_field_evidence VALUES(?,?,?,?,?,?,?,?,?,?)', tuple(e.get(k) for k in ('movieId','field','value','provider','url','reference','path','capturedAt','sha256','literal')))
        backup_sha = sha(run / 'collections-before.db')
        with connect(run / 'collections-before.db',True) as origin:
            links = {}
            for link in origin.execute('SELECT * FROM source_link ORDER BY id'):
                links.setdefault(link['movie_id'],[]).append(dict(link))
            for old in origin.execute('SELECT * FROM movie ORDER BY id'):
                source = {'movie':dict(old),'links':links.get(old['id'],[])}
                current = con.execute('SELECT * FROM movie WHERE id=?',(old['id'],)).fetchone()
                for field in ('canonical_title','normalized_title','release_year'):
                    normalized = field == 'normalized_title'
                    payload = dict(source)
                    if normalized:
                        payload['transformation'] = {'version':'movie-search-normalization-v1','implementation':'MovieIdentitySchema.normalizeTitle','inputField':'movie.canonical_title','outputField':field,'outputValue':current[field]}
                    literal = json.dumps(payload,ensure_ascii=False)
                    con.execute('INSERT INTO catalog_field_evidence VALUES(?,?,?,?,?,?,?,?,?,?)', (old['id'],field,str(current[field]),'DERIVED_FROM_INVENTORY' if normalized else 'PRESERVED_INVENTORY',None,f'backup:{backup_sha}:movie:{old["id"]}','movie.canonical_title' if normalized else f'movie.{field}',plan['preparedAtUTC'],hashlib.sha256(literal.encode()).hexdigest(),literal))
        # Every previously stored title remains traceable to its original variant
        # and to the complete backup; no synthetic translations are generated.
        for row in list(con.execute('SELECT id,english_title,international_title,original_title FROM movie')):
            for field, kind in (('english_title', None), ('international_title','INTERNATIONAL'), ('original_title','ORIGINAL')):
                value = row[field]
                if not value:
                    continue
                if kind:
                    variant = con.execute('SELECT * FROM movie_title_variant WHERE movie_id=? AND title=? AND title_kind=? ORDER BY source_kind LIMIT 1', (row['id'],value,kind)).fetchone()
                else:
                    variant = con.execute("SELECT * FROM movie_title_variant WHERE movie_id=? AND title=? AND language_code='en' AND source_kind='TMDB' AND title_kind IN ('LOCALIZED','ORIGINAL','ENGLISH') LIMIT 1", (row['id'],value)).fetchone()
                if variant:
                    literal = json.dumps(dict(variant), ensure_ascii=False)
                    entity = con.execute('SELECT tmdb_id FROM movie WHERE id=?',(row['id'],)).fetchone()[0]
                    ref = 'legacy-variant:' + hashlib.sha256(literal.encode()).hexdigest()
                    con.execute('INSERT INTO catalog_field_evidence VALUES(?,?,?,?,?,?,?,?,?,?)', (row['id'],field,value,variant['source_kind'],f'https://www.themoviedb.org/movie/{entity}' if entity else None,ref,'movie_title_variant',variant['updated_at'],hashlib.sha256(literal.encode()).hexdigest(),literal))
        con.commit()
    write(run / 'history-merge.json', history)


def replay_live(run, live, plan, rehearsal=False):
    approval = json.loads((run / 'independent-copy-gate.json').read_text(encoding='utf-8'))
    require(approval['passed'] and approval['planSha256'] == sha(run / 'plan.json'),'Unapproved plan')
    require(approval['pilotSha256'] == sha(run / 'pilot.db'),'Changed pilot')
    require(approval['orchestratorSha256'] == sha(Path(__file__)),'Changed replay implementation')
    require(approval['authorizationSha256'] == sha(run / 'authorization.json'),'Changed authorization')
    require(approval['baselineSha256'] == sha(run / 'collections-before.db'),'Changed backup')
    if not rehearsal:
        require(approval.get('productionReady') is True,'Rehearsal and independent production gate required')
        require(approval['rehearsalSha256'] == sha(run / 'rehearsal-transaction.json'),'Changed rehearsal evidence')
        require(approval['negativeTestsSha256'] == sha(run / 'negative-tests.json'),'Changed concurrency/rollback evidence')
    auth = json.loads((run / 'authorization.json').read_text(encoding='utf-8'))
    require(Path(live).resolve() == ((run/'replay-test.db').resolve() if rehearsal else Path(auth['target']).resolve()),'Wrong target path')
    require(Path(live).resolve() not in {Path(auth['protectedSource']).resolve(), (run/'pilot.db').resolve(), (run/'collections-before.db').resolve()},'Protected target')
    with connect(live) as con:
        attach(con, run / 'collections-before.db', 'baseline')
        attach(con, run / 'pilot.db', 'validated')
        con.execute('BEGIN IMMEDIATE')
        require(schema_contract(con)==schema_contract(con,'baseline'),'Concurrent schema change')
        # Unlike the post-migration audit, preflight checks all original tables,
        # including matches and title tables, before any DDL or data mutation.
        assert_preserved(con)
        for name in ('external_match','movie_primary_title'):
            for direction in ('baseline','main'):
                other = 'main' if direction == 'baseline' else 'baseline'
                diff = con.execute(f'SELECT * FROM {direction}.{name} EXCEPT SELECT * FROM {other}.{name} LIMIT 1').fetchone()
                require(diff is None, 'Concurrent change: ' + name)
        baseline_tables = tables(con, 'baseline')
        validated_tables = tables(con, 'validated')
        # Add columns exactly as exercised by Java on the pilot. Original
        # columns and constraints are retained, never rebuilt from a dump.
        for name in baseline_tables:
            if name not in validated_tables:
                continue
            oldcols = {c['name'] for c in columns(con,name)}
            for c in columns(con,name,'validated'):
                if c['name'] in oldcols:
                    continue
                ddl = f'ALTER TABLE main.{quote(name)} ADD COLUMN {quote(c["name"])} {c["type"]}'
                if c['notnull']:
                    ddl += ' NOT NULL'
                if c['dflt_value'] is not None:
                    ddl += ' DEFAULT ' + c['dflt_value']
                con.execute(ddl)
            newcols = [c['name'] for c in columns(con,name,'validated') if c['name'] not in oldcols]
            if newcols:
                pk = [c['name'] for c in columns(con,name) if c['pk']]
                where = ' AND '.join(f'p.{quote(k)} IS {quote(name)}.{quote(k)}' for k in pk)
                con.execute(f'UPDATE main.{quote(name)} SET ' + ','.join(f'{quote(c)}=(SELECT p.{quote(c)} FROM validated.{quote(name)} p WHERE {where})' for c in newcols))
        # Populate new/history rows in FK order, with no replacement/deletion.
        missing = set(validated_tables) - set(baseline_tables)
        while missing:
            ready = sorted(n for n in missing if not ({r['table'] for r in con.execute(f'PRAGMA validated.foreign_key_list({quote(n)})')} & missing))
            if not ready:
                raise RuntimeError('New table dependency cycle')
            for n in ready:
                con.execute(validated_tables[n])
            missing.difference_update(ready)
        additions = {n for n in validated_tables if n.startswith(('enrichment_','identity_','catalog_'))}
        while additions:
            ready = sorted(n for n in additions if not ({r['table'] for r in con.execute(f'PRAGMA validated.foreign_key_list({quote(n)})')} & additions))
            if not ready:
                raise RuntimeError('Data dependency cycle')
            for n in ready:
                pk = [c['name'] for c in columns(con,n) if c['pk']]
                condition = ' AND '.join(f'p.{quote(k)} IS d.{quote(k)}' for k in pk)
                con.execute(f'INSERT INTO main.{quote(n)} SELECT p.* FROM validated.{quote(n)} p WHERE NOT EXISTS(SELECT 1 FROM main.{quote(n)} d WHERE {condition})')
            additions.difference_update(ready)
        # The two legacy objects become read-compatible projections, not copies.
        for n in ('external_match','movie_primary_title'):
            con.execute('DROP TABLE main.' + quote(n))
            view_sql = con.execute("SELECT sql FROM validated.sqlite_master WHERE type='view' AND name=?",(n,)).fetchone()[0]
            con.execute(view_sql)
        for row in con.execute("SELECT name,sql FROM validated.sqlite_master WHERE type='index' AND sql IS NOT NULL"):
            if not con.execute("SELECT 1 FROM main.sqlite_master WHERE name=?",(row['name'],)).fetchone():
                con.execute(row['sql'])
        if list(con.execute('PRAGMA foreign_key_check')):
            raise RuntimeError('Live foreign key check failed')
        # An exact post-replay comparison to the reviewed pilot includes ALL
        # columns, blobs, views and new evidence, inside the same transaction.
        for n in validated_tables:
            cols = columns(con,n,'validated')
            pk = [c['name'] for c in cols if c['pk']]
            on = ' AND '.join(f'p.{quote(k)} IS d.{quote(k)}' for k in pk)
            equal = ' AND '.join(f'(p.{quote(c["name"])} IS d.{quote(c["name"])} AND typeof(p.{quote(c["name"])})=typeof(d.{quote(c["name"])}))' for c in cols)
            require(not con.execute(f'SELECT 1 FROM validated.{quote(n)} p LEFT JOIN main.{quote(n)} d ON {on} WHERE d.{quote(pk[0])} IS NULL OR NOT({equal}) LIMIT 1').fetchone(), n)
            require(con.execute(f'SELECT count(*) FROM main.{quote(n)}').fetchone()[0] == con.execute(f'SELECT count(*) FROM validated.{quote(n)}').fetchone()[0], n)
            print('LIVE_EQUALS_PILOT', n, flush=True)
        require(schema_contract(con,semantic=True)==schema_contract(con,'validated',semantic=True),'Replayed schema differs from pilot')
        require(con.execute('PRAGMA quick_check').fetchone()[0] == 'ok','Post-replay integrity failure')
        con.commit()
    write(run / ('rehearsal-transaction.json' if rehearsal else 'live-transaction.json'), {'committed': True, 'target':str(Path(live).resolve()),'planSha256':sha(run/'plan.json'),'pilotSha256':sha(run/'pilot.db'),'allTablesEqualPilot':True,'atomic':True,'completedAtUTC':dt.datetime.now(dt.timezone.utc).isoformat()})


def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('command', choices=('fill-pilot','audit','apply-live'))
    p.add_argument('--run',type=Path,required=True)
    p.add_argument('--db',type=Path)
    p.add_argument('--rehearse',action='store_true',help='Only allow the isolated run/replay-test.db target')
    a=p.parse_args()
    plan=json.loads((a.run/'plan.json').read_text(encoding='utf-8'))
    require(plan['readyForApply'], 'Preparation did not pass its source gates')
    if a.command=='fill-pilot':
        fill_pilot(a.run,plan)
    elif a.command=='audit':
        with connect(a.db or a.run/'pilot.db',True) as c:
            report=audit(c,a.run,plan)
        write(a.run/('live-audit.json' if a.db else 'pilot-audit.json'),report)
        print(json.dumps({k:v for k,v in report.items() if k not in ('originalTables','counts')}),flush=True)
    else:
        if not a.db:
            p.error('--db required')
        replay_live(a.run,a.db,plan,a.rehearse)


if __name__=='__main__':
    main()
