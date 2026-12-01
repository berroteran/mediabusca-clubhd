"""Copy only the fields consumed by V1/V2 into their shared GUI catalog.

The source is attached read-only and is never migrated or replaced. Existing
output files are refused. No ingestion engines or audit triggers are copied.
"""
import argparse
from contextlib import closing
import hashlib
import json
from pathlib import Path
import sqlite3

ROOT = Path(__file__).resolve().parents[1]
FIELDS = {
    'movie': 'id canonical_title release_label release_year imdb_id tmdb_id match_status',
    'movie_metadata': 'movie_id original_language genres director_names',
    'movie_presentation': 'movie_id poster_url overview overview_language',
    'imdb_rating_snapshot': 'movie_id rating snapshot_date',
    'links': 'id link extracted_title release_year variant quality method dual_audio movie_id',
    'jellyfin_movie': 'jellyfin_item_id',
    'jellyfin_catalog_match': 'movie_id jellyfin_item_id',
    'jellyfin_movie_quality': 'jellyfin_item_id quality',
    'category': 'id code display_name sort_order',
    'movie_category': 'movie_id category_id note',
    'movie_cast': 'movie_id tmdb_person_id person_name character_name cast_order',
    'actor_profile': 'tmdb_person_id profile_image_url',
    'movie_collection': 'movie_id tmdb_collection_id collection_name',
    'collection_snapshot': 'tmdb_collection_id poster_url',
    'collection_member': 'tmdb_collection_id tmdb_movie_id title release_year',
    'editorial_collection': 'collection_key display_name source_label source_url edition selection_kind',
    'editorial_collection_member': 'collection_key position title release_year selection_year tmdb_id imdb_id source_url',
    'editorial_pending_member': 'collection_key position title release_year source_url reason review_kind',
    'director_profile': 'director_name profile_image_url',
    'movie_award': 'movie_id awarding_body award_name result',
    'movie_video': 'movie_id provider video_key video_type official language_code published_at',
}
KEYS = {
    'movie_category': ('movie_id', 'category_id', 'note'),
    'movie_award': ('movie_id', 'awarding_body', 'award_name', 'result'),
}
FILTERS = {
    'imdb_rating_snapshot': 's.snapshot_date=(SELECT max(r.snapshot_date) FROM origin.imdb_rating_snapshot r WHERE r.movie_id=s.movie_id)',
    'actor_profile': 's.tmdb_person_id IN (SELECT tmdb_person_id FROM origin.movie_cast)',
    'director_profile': "s.director_name IN (SELECT mc.note FROM origin.movie_category mc JOIN origin.category c ON c.id=mc.category_id WHERE c.code='OBRAS_CUMBRE_DE_SUS_DIRECTORES')",
    'collection_snapshot': 's.tmdb_collection_id IN (SELECT tmdb_collection_id FROM origin.movie_collection)',
    'collection_member': 's.tmdb_collection_id IN (SELECT tmdb_collection_id FROM origin.movie_collection)',
    'movie_video': "s.provider='YouTube'",
}
VIDEO_ORDER = "s.official DESC,CASE s.video_type WHEN 'Trailer' THEN 0 ELSE 1 END,CASE s.language_code WHEN 'es' THEN 0 ELSE 1 END,s.published_at DESC,s.rowid"


def quote(value):
    return '"'+value.replace('"','""')+'"'


def sha(path):
    h = hashlib.sha256()
    with path.open('rb') as stream:
        for block in iter(lambda:stream.read(4*1024*1024),b''):
            h.update(block)
    return h.hexdigest()


def create_table(c, table, fields):
    info = c.execute('PRAGMA origin.table_info('+quote(table)+')').fetchall()
    by_name = {r[1]: r for r in info}
    missing = set(fields)-set(by_name)
    if missing:
        raise RuntimeError(f'Missing source columns in {table}: {sorted(missing)}')
    original_keys = tuple(r[1] for r in sorted(info,key=lambda r:r[5]) if r[5])
    keys = KEYS.get(table, original_keys)
    if not keys or not set(keys).issubset(fields):
        raise RuntimeError('Missing relation key: '+table)
    parts = []
    for name in fields:
        row = by_name[name]
        part = quote(name)+' '+row[2]
        if len(keys)==1 and name==keys[0]:
            part += ' PRIMARY KEY'
        if row[3]:
            part += ' NOT NULL'
        parts.append(part)
    if len(keys)>1:
        parts.append('PRIMARY KEY('+','.join(map(quote,keys))+')')
    if table=='links':
        parts.append('UNIQUE(link)')
    if table=='category':
        parts.append('UNIQUE(code)')
    for fk in c.execute('PRAGMA origin.foreign_key_list('+quote(table)+')'):
        if fk[3] not in fields:
            continue
        if fk[2] not in FIELDS or fk[4] not in FIELDS[fk[2]].split():
            raise RuntimeError('Missing GUI relationship: '+repr(fk))
        parts.append('FOREIGN KEY('+quote(fk[3])+') REFERENCES '+quote(fk[2])+'('+quote(fk[4])+')'
                     +' ON UPDATE '+fk[5]+' ON DELETE '+fk[6])
    c.execute('CREATE TABLE '+quote(table)+'('+','.join(parts)+')')


def copy_catalog(source, output):
    source,output = source.resolve(),output.resolve()
    if not source.is_file():
        raise RuntimeError('Source database does not exist')
    if source==output or output.exists():
        raise RuntimeError('Refusing to replace source or existing output: '+str(output))
    original_sha = sha(source)
    with closing(sqlite3.connect(output.as_uri()+'?mode=rwc',uri=True,isolation_level=None)) as c:
        c.execute('PRAGMA foreign_keys=ON')
        c.execute('PRAGMA temp_store=MEMORY')
        c.execute('PRAGMA journal_mode=DELETE')
        c.execute('ATTACH DATABASE ? AS origin',(source.as_uri()+'?mode=ro',))
        c.execute('BEGIN IMMEDIATE')
        try:
            for table, names in FIELDS.items():
                create_table(c,table,names.split())
            counts = {}
            for table,names in FIELDS.items():
                fields = names.split()
                columns = ','.join(map(quote,fields))
                projection = ','.join('s.'+quote(name) for name in fields)
                select = 'SELECT '+projection+' FROM origin.'+quote(table)+' s'
                if table in FILTERS:
                    select += ' WHERE '+FILTERS[table]
                if table=='movie_video':
                    select += ' ORDER BY '+VIDEO_ORDER
                else:
                    select += ' ORDER BY s.rowid'
                c.execute('INSERT INTO '+quote(table)+'('+columns+') '+select)
                counts[table] = c.execute('SELECT count(*) FROM '+quote(table)).fetchone()[0]
            errors = c.execute('PRAGMA main.foreign_key_check').fetchall()
            if errors:
                raise RuntimeError('GUI relationship errors: '+repr(errors[:5]))
            c.commit()
        except BaseException:
            c.rollback()
            raise
        c.execute('VACUUM main')
        integrity = c.execute('PRAGMA main.quick_check').fetchall()
        if integrity != [('ok',)]:
            raise RuntimeError('GUI database integrity: '+repr(integrity))
        forbidden = c.execute("SELECT name FROM main.sqlite_master WHERE type='trigger' OR name LIKE 'enrichment_%' OR name LIKE 'identity_%' OR name LIKE 'movie_merge_%'").fetchall()
        if forbidden:
            raise RuntimeError('Unexpected internal objects: '+repr(forbidden))
    unchanged = sha(source)==original_sha
    if not unchanged:
        raise RuntimeError('The source changed during the copy')
    return {'source':str(source),'database':str(output),'sourceUnchanged':unchanged,
            'sourceSha256':original_sha,'sourceBytes':source.stat().st_size,
            'databaseBytes':output.stat().st_size,'tableCount':len(counts),'rows':counts,
            'columns':{k:v.split() for k,v in FIELDS.items()},'foreignKeyErrors':0,
            'quickCheck':'ok','auditTriggersCopied':False}


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--source',type=Path,default=ROOT/'data/catalog.sqlite')
    p.add_argument('--output',type=Path,default=ROOT/'data/Club HD 2026.sqlite')
    p.add_argument('--report',type=Path)
    a = p.parse_args()
    result = copy_catalog(a.source,a.output)
    if a.report:
        a.report.write_text(json.dumps(result,ensure_ascii=False,indent=2)+'\n',encoding='utf-8')
    print(json.dumps({k:v for k,v in result.items() if k not in ('columns','sourceSha256')},ensure_ascii=False),flush=True)


if __name__=='__main__':
    main()
