"""Copy-first checked backfill and exact, atomic live delta replay.

No provider searches and no changes to existing movie identity or source data.
"""
import argparse
import datetime as dt
import json
from pathlib import Path
import sqlite3
from tools.python.collections import consolidate_collection_catalog as db


RUN_ID = 'checked-backfill-20261129'
OWN_TRIGGERS = ('movie_checked_birth_guard', 'movie_checked_proof_guard',
                'movie_checked_identity_reset', 'movie_record_identity_after_insert',
                'movie_identity_check_no_update', 'movie_identity_check_no_delete',
                'movie_identity_check_reject_reset')


def read(path):
    return json.loads(Path(path).read_text(encoding='utf-8'))


def gate_files(run):
    paths = [run/'authorization.json', run/'before.db', run/'pilot.db',
             run/'backfill-plan.json', run/'catalog-classifier.jar',
             run/'identity.jar', run/'runtime.json', run/'pilot-audit.json',
             run/'negative-tests.json', run/'queue-audit.json',
             run/'main-test-summary.json', run/'identity-test-summary.json', Path(__file__),
             Path(__file__).with_name('prepare_checked_backfill.py'),
             Path(__file__).with_name('prepare_consolidated_identities.py'),
             Path(db.__file__)]
    return {str(p.resolve()): db.sha(p) for p in paths}


def check_state(con, plan):
    positive = {x['movieId']: x for x in plan['positives']}
    rows = list(con.execute('SELECT * FROM movie ORDER BY id'))
    db.require(len(rows) == plan['positiveCount'] + plan['defaultUncheckedCount'], 'Catalog count changed')
    for row in rows:
        db.require(row['checked'] == int(row['id'] in positive), ('Wrong flag', row['id']))
    checks = list(con.execute('SELECT * FROM movie_identity_check ORDER BY movie_id'))
    db.require(len(checks) == len(positive), 'Unexpected audit count')
    for check in checks:
        p = positive[check['movie_id']]
        identity = con.execute('SELECT identity_json FROM movie_identity_input WHERE movie_id=?', (check['movie_id'],)).fetchone()[0]
        db.require(check['run_id'] == RUN_ID and check['result'] == 'PASS', 'Unexpected audit result')
        db.require(check['identity_json'] == identity, ('Stale audit', check['movie_id']))
        db.require(json.loads(identity) == p['identityFields'], 'Identity differs from reviewed historical postimage')
        db.require(check['verified_imdb_id'] == p['imdbId'] and check['verified_tmdb_id'] == p['tmdbId'], 'Uncovered current ID')
        db.require(json.loads(check['evidence_json']) == p['evidence'], 'Evidence altered')
        latest=con.execute("SELECT result FROM movie_identity_check WHERE movie_id=? AND identity_json=? AND result IN('PASS','REJECT') ORDER BY id DESC LIMIT 1",(check['movie_id'],identity)).fetchone()
        db.require(latest and latest[0]=='PASS','A later substantive rejection superseded the proof')
        current = con.execute('SELECT imdb_id,tmdb_id FROM movie WHERE id=?', (p['movieId'],)).fetchone()
        db.require(tuple(current) == (p['imdbId'], p['tmdbId']), 'Current mapping altered')
    pending = con.execute("SELECT count(*) FROM movie WHERE checked=0 OR imdb_id IS NULL OR trim(imdb_id)='' OR tmdb_id IS NULL OR tmdb_id<=0").fetchone()[0]
    imdb_only = con.execute("SELECT count(*) FROM movie WHERE checked=1 AND imdb_id IS NOT NULL AND tmdb_id IS NULL").fetchone()[0]
    db.require(not list(con.execute('PRAGMA foreign_key_check')), 'Foreign key violation')
    db.require(con.execute('PRAGMA quick_check').fetchone()[0] == 'ok', 'SQLite integrity failure')
    return {'movies': len(rows), 'checked': len(positive), 'unchecked': len(rows)-len(positive),
            'checkedImdbOnlyStillQueued': imdb_only, 'pendingForVerificationOrMissingId': pending,
            'knownConflictsUnchecked': all(con.execute('SELECT checked FROM movie WHERE id=?', (i,)).fetchone()[0] == 0 for i in plan['excludedKnownConflicts']),
            'foreignKeyErrors': 0, 'quickCheck': 'ok'}


def audit(run, plan):
    with db.connect(run/'pilot.db', True) as con:
        db.attach(con, run/'before.db', 'baseline')
        preservation = db.assert_preserved(con)
        result = check_state(con, plan)
        result.update(passed=True, originalTables=preservation,
                      compatibilityViewsPreserved=True, checkedFromRetainedAuditedSources=True,
                      freshCatalogWideProviderSearch=False)
        for name in ('external_match', 'movie_primary_title'):
            for left, right in (('main','baseline'), ('baseline','main')):
                db.require(not con.execute(f'SELECT * FROM {left}.{name} EXCEPT SELECT * FROM {right}.{name} LIMIT 1').fetchone(), 'Compatibility view changed')
    db.write(run/'pilot-audit.json', result)


def fill(run, plan):
    with db.connect(run/'pilot.db') as con:
        con.execute('BEGIN IMMEDIATE')
        db.require(con.execute('SELECT count(*) FROM movie_identity_check').fetchone()[0] == 0, 'Pilot already filled')
        now = dt.datetime.now(dt.timezone.utc).isoformat()
        for p in plan['positives']:
            row = con.execute('SELECT imdb_id,tmdb_id FROM movie WHERE id=?', (p['movieId'],)).fetchone()
            db.require(tuple(row) == (p['imdbId'], p['tmdbId']), 'Changed ID')
            identity = con.execute('SELECT identity_json FROM movie_identity_input WHERE movie_id=?', (p['movieId'],)).fetchone()[0]
            db.require(json.loads(identity) == p['identityFields'], 'Changed name/year or other identity field')
            con.execute('''INSERT INTO movie_identity_check(movie_id,run_id,checked_at,result,rule,identity_json,verified_imdb_id,verified_tmdb_id,evidence_json)
                VALUES(?,?,?,'PASS',?,?,?,?,?)''', (p['movieId'], RUN_ID, now, p['rule'], identity, p['imdbId'], p['tmdbId'], json.dumps(p['evidence'], ensure_ascii=False, separators=(',',':'))))
            con.execute('UPDATE movie SET checked=1 WHERE id=?', (p['movieId'],))
        check_state(con, plan)
        con.commit()
    audit(run, plan)


def exercises(run, plan):
    """Rollback-only exercises on the copy; never leave fabricated evidence."""
    result = {}
    before_hash = db.sha(run/'pilot.db')
    with db.connect(run/'pilot.db') as con:
        con.execute('BEGIN IMMEDIATE')
        checked = plan['positives'][0]['movieId']
        unchecked = con.execute('SELECT id FROM movie WHERE checked=0 LIMIT 1').fetchone()[0]
        def attempt(name, action):
            con.execute('SAVEPOINT exercise')
            try:
                action()
                result[name] = True
            finally:
                con.execute('ROLLBACK TO exercise'); con.execute('RELEASE exercise')
        def refused(sql, args):
            try:
                con.execute(sql, args)
            except sqlite3.IntegrityError:
                return
            raise RuntimeError('Guard accepted an invalid check')
        attempt('noPassCannotCheck', lambda: refused('UPDATE movie SET checked=1 WHERE id=?', (unchecked,)))
        def change(field, value):
            con.execute(f'UPDATE movie SET {db.quote(field)}=? WHERE id=?', (value, checked))
            db.require(con.execute('SELECT checked FROM movie WHERE id=?', (checked,)).fetchone()[0] == 0, field+' did not invalidate')
            refused('UPDATE movie SET checked=1 WHERE id=?', (checked,))
        for field, value in (('canonical_title','CHANGED FOR ROLLBACK TEST'), ('release_year',1901), ('imdb_id','tt999999999999'), ('tmdb_id',999999999)):
            attempt(field+'ResetsAndOldProofCannotBeReused', lambda f=field,v=value: change(f,v))
        attempt('sameStatementChangeAndCheckRefused', lambda: refused("UPDATE movie SET canonical_title='DIFFERENT',checked=1 WHERE id=?", (checked,)))
        def harmless():
            con.execute("UPDATE movie SET match_updated_at='test-only',title_updated_at='test-only' WHERE id=?", (checked,))
            link = con.execute('SELECT id FROM source_link WHERE movie_id=? LIMIT 1', (checked,)).fetchone()
            if link:
                con.execute("UPDATE source_link SET source_url=source_url||'#test-only' WHERE id=?", (link[0],))
            db.require(con.execute('SELECT checked FROM movie WHERE id=?', (checked,)).fetchone()[0] == 1, 'Unrelated edit invalidated')
        attempt('datesAndLinkUrlDoNotInvalidate', harmless)
        def wrong_id_proof():
            identity=con.execute('SELECT identity_json FROM movie_identity_input WHERE movie_id=?',(unchecked,)).fetchone()[0]
            con.execute("INSERT INTO movie_identity_check(movie_id,run_id,checked_at,result,rule,identity_json,verified_imdb_id,verified_tmdb_id,evidence_json) VALUES(?,'exercise','test','PASS','test',?,'tt999999999999',999999999,'{}')", (unchecked,identity))
            refused('UPDATE movie SET checked=1 WHERE id=?',(unchecked,))
        attempt('proofForDifferentIdsRefused', wrong_id_proof)
        def immutable_proof():
            refused("UPDATE movie_identity_check SET result='REJECT' WHERE movie_id=?",(checked,))
            refused('DELETE FROM movie_identity_check WHERE movie_id=?',(checked,))
        attempt('auditCannotBeRewrittenOrDeleted',immutable_proof)
        def rejection_supersedes():
            identity=con.execute('SELECT identity_json FROM movie_identity_input WHERE movie_id=?',(checked,)).fetchone()[0]
            def add(run_id,result):
                con.execute('INSERT INTO movie_identity_check(movie_id,run_id,checked_at,result,rule,identity_json,evidence_json) VALUES(?,?,?,?,?,?,?)',(checked,run_id,'test',result,'test',identity,'{}'))
            add('exercise-error','ERROR')
            db.require(con.execute('SELECT checked FROM movie WHERE id=?',(checked,)).fetchone()[0]==1,'ERROR invalidated a valid check')
            con.execute('UPDATE movie SET checked=1 WHERE id=?',(checked,))
            add('exercise-reject','REJECT')
            db.require(con.execute('SELECT checked FROM movie WHERE id=?',(checked,)).fetchone()[0]==0,'REJECT did not invalidate')
            refused('UPDATE movie SET checked=1 WHERE id=?',(checked,))
        attempt('errorPreservesButRejectionSupersedesPriorPass',rejection_supersedes)
        db.require(con.execute('SELECT count(*) FROM movie_identity_check WHERE run_id=\'exercise\'').fetchone()[0] == 0, 'Fabricated evidence survived')
        check_state(con, plan)
        con.rollback()
    db.require(db.sha(run/'pilot.db') == before_hash, 'Rollback exercises changed pilot bytes')
    db.write(run/'negative-tests.json', {'passed': True, 'rollbackOnly': True, 'pilotBytesUnchanged': True, 'tests': result})


def replay(run, target, plan, rehearsal):
    approval=read(run/'independent-copy-gate.json')
    db.require(approval.get('passed') is True and approval['files'] == gate_files(run), 'Missing/stale independent gate')
    if not rehearsal:
        db.require(approval.get('productionReady') is True, 'Independent production gate required')
        db.require(approval['rehearsalSha256'] == db.sha(run/'rehearsal-transaction.json'), 'Changed rehearsal')
    auth=read(run/'authorization.json')
    expected=run/'replay-test.db' if rehearsal else Path(auth['target'])
    db.require(target.resolve() == expected.resolve(), 'Wrong target')
    db.require(target.resolve() != Path(auth['protectedSource']).resolve(), 'Protected database')
    with db.connect(target) as con:
        db.attach(con, run/'before.db', 'baseline'); db.attach(con, run/'pilot.db', 'validated')
        con.execute('BEGIN IMMEDIATE')
        db.require(db.schema_contract(con) == db.schema_contract(con,'baseline'), 'Concurrent schema change')
        db.assert_preserved(con)
        # Preserve CHECK, DEFAULT and NOT NULL exactly as exercised by Java.
        con.execute('ALTER TABLE movie ADD COLUMN checked INTEGER NOT NULL DEFAULT 0 CHECK(checked IN(0,1))')
        for kind, name in [('table','movie_identity_check'),('view','movie_identity_input')]:
            row=con.execute('SELECT sql FROM validated.sqlite_master WHERE type=? AND name=?',(kind,name)).fetchone()
            db.require(row is not None, 'Missing validated object'); con.execute(row[0])
        for name in OWN_TRIGGERS:
            con.execute('DROP TRIGGER IF EXISTS main.'+db.quote(name))
            row=con.execute("SELECT sql FROM validated.sqlite_master WHERE type='trigger' AND name=?",(name,)).fetchone()
            db.require(row is not None, 'Missing validated trigger'); con.execute(row[0])
        con.execute('INSERT INTO movie_identity_check SELECT * FROM validated.movie_identity_check')
        con.execute('UPDATE movie SET checked=1 WHERE id IN(SELECT id FROM validated.movie WHERE checked=1)')
        db.assert_preserved(con, 'validated')
        db.require(db.schema_contract(con,semantic=True) == db.schema_contract(con,'validated',semantic=True), 'Replayed schema differs')
        summary=check_state(con,plan)
        con.commit()
    report={'committed':True,'atomic':True,'allTablesEqualPilot':True,'target':str(target.resolve()),
            'completedAtUTC':dt.datetime.now(dt.timezone.utc).isoformat(),'summary':summary,
            'planSha256':db.sha(run/'backfill-plan.json')}
    db.write(run/('rehearsal-transaction.json' if rehearsal else 'live-transaction.json'),report)


def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('command',choices=('fill-pilot','audit','exercises','replay'))
    p.add_argument('--run',required=True,type=Path);p.add_argument('--db',type=Path)
    p.add_argument('--rehearse',action='store_true')
    a=p.parse_args();plan=read(a.run/'backfill-plan.json')
    if a.command=='fill-pilot':fill(a.run,plan)
    elif a.command=='audit':audit(a.run,plan)
    elif a.command=='exercises':exercises(a.run,plan)
    else:
        db.require(a.db is not None,'Explicit target required');replay(a.run,a.db,plan,a.rehearse)


if __name__=='__main__':main()
