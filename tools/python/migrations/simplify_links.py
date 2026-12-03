"""Pilot and transactional replay for the approved flat link schema.

Backups and pilots must be outside the consolidated project. The only active
database is data/Club HD 2026.sqlite; neither HTML owns another database.
"""
import argparse
import json
import pathlib
import re
import subprocess
import sys
from contextlib import closing

from tools.python.common.paths import JAVA_CLASSIFIER, LEGACY_CLASSIFIER, ROOT
from tools.python.migrations.migrate_original_links import connect, backup, fingerprint, sha, all_digests, digest_table, require, write

DATABASE = ROOT / 'data/Club HD 2026.sqlite'
JAR = LEGACY_CLASSIFIER / 'target/catalog-classifier-1.0.0.jar'
SQL = JAVA_CLASSIFIER / 'src/main/resources/flat-links-schema.sql'
HELPER = pathlib.Path(__file__).with_name('migrate_original_links.py')
CHANGED = ('links', 'link_details', 'link_movie_match')
COLUMNS = {'id','link','extracted_title','release_year','variant','quality','method','dual_audio','movie_id'}


def java(path):
    subprocess.run(['java','-Dstdout.encoding=UTF-8','-Dstderr.encoding=UTF-8','-jar',str(JAR),'migrate-links','--db',str(path)],check=True)


def verify(c, work, preserved):
    require({r[1] for r in c.execute('pragma table_info(links)')} == COLUMNS, 'Wrong physical link columns')
    require(not c.execute("select 1 from sqlite_master where type='table' and name in('link_details','link_movie_match')").fetchone(), 'Redundant physical tables remain')
    require(all_digests(c,exclude=CHANGED) == preserved, 'Unrelated data changed')
    c.execute('ATTACH DATABASE ? AS baseline', ((work/'before.db').as_uri()+'?mode=ro',))
    require(not c.execute('''SELECT id,link,extracted_title,release_year,dual_audio FROM baseline.links
        EXCEPT SELECT id,link,extracted_title,release_year,dual_audio FROM main.links''').fetchone(), 'Original links changed')
    require(not c.execute('''SELECT id,link,extracted_title,release_year,dual_audio FROM main.links
        EXCEPT SELECT id,link,extracted_title,release_year,dual_audio FROM baseline.links''').fetchone(), 'Unexpected links')
    require(not c.execute('''SELECT link_id,movie_id FROM baseline.link_movie_match
        EXCEPT SELECT id,movie_id FROM main.links''').fetchone(), 'Canonical mapping changed')
    require(not c.execute('SELECT * FROM baseline.source_link EXCEPT SELECT * FROM main.source_link').fetchone(), 'Published title or legacy projection changed')
    require(not c.execute('''SELECT link_id,movie_id,owned FROM baseline.personal_link_availability
        EXCEPT SELECT link_id,movie_id,owned FROM main.personal_link_availability''').fetchone(), 'Personal availability changed')
    require(not c.execute('''SELECT l.id FROM main.links l JOIN baseline.link_details d ON d.link_id=l.id
        WHERE l.variant IS NOT NULLIF(COALESCE(d.version,'')||CASE WHEN d.version IS NOT NULL AND d.edition IS NOT NULL THEN ' / ' ELSE '' END||COALESCE(d.edition,''),'')''').fetchone(),'Variant includes wrong fields')
    require(not c.execute('PRAGMA foreign_key_check').fetchall(), 'Foreign key errors')
    require(c.execute('PRAGMA quick_check').fetchone()[0]=='ok', 'SQLite integrity failed')
    if not c.in_transaction:c.execute('DETACH DATABASE baseline')
    return {'passed':True,'links':c.execute('select count(*) from links').fetchone()[0],
        'movies':c.execute('select count(*) from movie').fetchone()[0],
        'pending':c.execute('select count(*) from links where movie_id is null').fetchone()[0],
        'ownedLinks':c.execute('select count(*) from personal_link_availability where owned=1').fetchone()[0],
        'preservedTables':len(preserved),'foreignKeyErrors':[],'quickCheck':'ok',
        'quality':c.execute('select quality,count(*) from links group by quality').fetchall(),
        'method':c.execute('select method,count(*) from links group by method').fetchall()}


def prepare(work):
    require(not work.is_relative_to(ROOT), 'Backups must be outside the consolidated project')
    work.mkdir(parents=True,exist_ok=False)
    initial=fingerprint(DATABASE)
    backup(DATABASE,work/'before.db')
    require(fingerprint(DATABASE)==initial,'Active database changed during backup')
    with closing(connect(work/'before.db',True)) as c:preserved=all_digests(c,exclude=CHANGED)
    manifest={'database':str(DATABASE),'fingerprint':initial,'preserved':preserved,'sqlSha256':sha(SQL),
        'jarSha256':sha(JAR),'runnerSha256':sha(pathlib.Path(__file__)), 'helperSha256':sha(HELPER),
        'authorization':'User: bien, continua; consolidated project with two HTML versions and one database.'}
    write(work/'manifest.json',manifest)
    backup(work/'before.db',work/'pilot.db')
    java(work/'pilot.db')
    with closing(connect(work/'pilot.db',True)) as c:
        result=verify(c,work,preserved);expected=digest_table(c,'links')
    java(work/'pilot.db')
    with closing(connect(work/'pilot.db',True)) as c:require(digest_table(c,'links')==expected,'Schema initialization changed link data on repeat')
    write(work/'pilot-audit.json',result);write(work/'expected-links.json',expected)
    print(json.dumps(result,ensure_ascii=True),flush=True)


def replay(work,target,gate):
    manifest=json.loads((work/'manifest.json').read_text(encoding='utf8'))
    require(sha(SQL)==manifest['sqlSha256'] and sha(JAR)==manifest['jarSha256'] and sha(pathlib.Path(__file__))==manifest['runnerSha256']
        and sha(HELPER)==manifest['helperSha256'],'Reviewed implementation changed')
    live=target==DATABASE
    if live:
        require(gate is not None,'Independent review required')
        g=json.loads(gate.read_text(encoding='utf8'))
        require(g.get('passed') and g['manifestSha256']==sha(work/'manifest.json')
            and g['auditSha256']==sha(work/'pilot-audit.json') and g['rehearsalSha256']==sha(work/'rehearsal.json')
            and g['expectedLinksSha256']==sha(work/'expected-links.json'),'Invalid gate')
    expected=json.loads((work/'expected-links.json').read_text(encoding='utf8'))
    expected_fp=manifest['fingerprint'] if live else fingerprint(target)
    with closing(connect(target)) as c:
        version=c.execute('pragma data_version').fetchone()[0]
        require(fingerprint(target)==expected_fp,'Stale database fingerprint')
        c.execute('BEGIN IMMEDIATE')
        try:
            require(c.execute('pragma data_version').fetchone()[0]==version,'Concurrent change before lock')
            require(all_digests(c,exclude=CHANGED)==manifest['preserved'],'Baseline changed')
            c.execute('ATTACH DATABASE ? AS approved',((work/'pilot.db').as_uri()+'?mode=ro',))
            for block in re.split(r'^-- @statement\s*$',SQL.read_text(encoding='utf8'),flags=re.M):
                if block.strip() and not block.startswith('-- '):c.execute(block.strip())
            c.execute('UPDATE main.links SET method=(SELECT method FROM approved.links a WHERE a.id=main.links.id)')
            require(digest_table(c,'links')==expected,'Replay differs from pilot')
            result=verify(c,work,manifest['preserved'])
            c.commit()
        except BaseException:
            c.rollback();raise
    result.update(target=str(target),transactionCommitted=True,fingerprintAfter=fingerprint(target))
    write(work/('live-result.json' if live else 'rehearsal.json'),result)
    print(json.dumps(result,ensure_ascii=True),flush=True)


if __name__ == '__main__':
    raise SystemExit('Herramienta histórica retirada. Use Actualizar-Datos.bat y python -m tools.python.catalog.export_embedded_catalog; no se cambiará el esquema.')
