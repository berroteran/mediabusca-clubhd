"""Merge source-verified duplicate films, retaining identities and complete originals.

The same transaction is exercised on a complete copy before the authorized live
database. Historical signed rows retain their original IDs through an identity
registry; all changed source assertions are archived verbatim with typed hashes.
"""
import argparse
from collections import defaultdict
import datetime as dt
import hashlib
import gzip
from functools import lru_cache
import json
import re
import unicodedata
from pathlib import Path
import sqlite3
from tools.python.collections import consolidate_collection_catalog as db
from tools.python.common import evidence_storage

HISTORY = {'identity_change','identity_decision','identity_rollback',
           'catalog_resolution_evidence','catalog_field_evidence'}
SINGLES = {'movie_metadata','movie_presentation','movie_collection','match_override'}
KEYS = {
    'movie_cast':('tmdb_person_id',),
    'movie_title_variant':('title','title_kind','language_code','country_code'),
    'movie_category':('category_id','origin'),
    'movie_video':('provider','video_key'),
    'imdb_rating_snapshot':('snapshot_date',),
    'tmdb_rating_snapshot':('snapshot_date',),
    'jellyfin_catalog_match':('jellyfin_item_id',),
    'community_collection_member':('collection_id',),
    'movie_award':('awarding_body','award_name','result'),
    'enrichment_issue':('provider','issue','detail'),
}


def encode(value):
    def fallback(v):
        if isinstance(v,bytes):
            return {'__sqlite_blob_hex__':v.hex()}
        raise TypeError(type(v).__name__)
    return json.dumps(value,ensure_ascii=False,sort_keys=True,separators=(',',':'),default=fallback)


def digest(value):
    return hashlib.sha256(encode(value).encode()).hexdigest()


def read_plan(run):
    plan=json.loads((run/'group-review-v2.json').read_text(encoding='utf-8'))
    groups=[g for g in plan['groups'] if g['decision']=='MERGE']
    seen=set()
    for g in groups:
        members=g['memberIds'];canonical=g['canonicalId']
        db.require(len(members)>1 and canonical in members,'Invalid duplicate group')
        db.require(not (seen & set(members)),'Overlapping duplicate groups')
        seen.update(members)
    db.require(bool(groups),'No source-verified duplicate groups')
    return plan,groups


def rows_for(con,table,members):
    sql='SELECT * FROM '+db.quote(table)+' WHERE movie_id IN ('+','.join('?' for _ in members)+') ORDER BY '+','.join(db.quote(k) for k in key_columns(con,table))
    return [dict(r) for r in con.execute(sql,tuple(members))]


@lru_cache(maxsize=256)
def key_columns(con,table):
    if table=='enrichment_evidence' and evidence_storage.normalized(con):
        return ('id',)
    return tuple(r['name'] for r in sorted(db.columns(con,table),key=lambda r:r['pk']) if r['pk'])


def delete_row(con,table,row):
    keys=key_columns(con,table)
    db.require(keys,'Row deletion without primary key')
    where=' AND '.join(db.quote(k)+' IS ?' for k in keys)
    if table=='enrichment_evidence' and evidence_storage.normalized(con):
        db.require(con.execute('SELECT 1 FROM enrichment_evidence WHERE '+where,tuple(row[k] for k in keys)).fetchone(),
                   ('Evidence deletion target missing',row['id']))
    n=con.execute('DELETE FROM '+db.quote(table)+' WHERE '+where,tuple(row[k] for k in keys)).rowcount
    if table=='enrichment_evidence' and evidence_storage.normalized(con):
        # INSTEAD OF triggers report zero affected view rows in sqlite3.
        db.require(not con.execute('SELECT 1 FROM enrichment_evidence WHERE '+where,tuple(row[k] for k in keys)).fetchone(),
                   ('Evidence deletion failed',row['id']))
    else:
        db.require(n==1,('Unexpected deletion',table,tuple(row[k] for k in keys)))


def insert_row(con,table,row):
    con.execute('INSERT INTO '+db.quote(table)+'('+','.join(db.quote(k) for k in row)+') VALUES('+','.join('?' for _ in row)+')',tuple(row.values()))


def initialize(con,run_id,plan_sha,auth):
    con.execute('''CREATE TABLE movie_merge_run(run_id TEXT PRIMARY KEY,created_at TEXT NOT NULL,plan_sha256 TEXT NOT NULL,authorization_json TEXT NOT NULL)''')
    con.execute('''CREATE TABLE movie_record_identity(record_id INTEGER PRIMARY KEY,movie_id INTEGER NOT NULL REFERENCES movie(id),normalized_key TEXT NOT NULL UNIQUE,inventory_title TEXT NOT NULL,release_label TEXT NOT NULL,release_year INTEGER NOT NULL,original_record_json TEXT NOT NULL,original_sha256 TEXT,merged_at TEXT,merge_run_id TEXT REFERENCES movie_merge_run(run_id))''')
    con.execute('''CREATE TABLE movie_merge_archive(id INTEGER PRIMARY KEY,run_id TEXT NOT NULL REFERENCES movie_merge_run(run_id),table_name TEXT NOT NULL,origin_record_id INTEGER REFERENCES movie_record_identity(record_id),canonical_record_id INTEGER NOT NULL REFERENCES movie_record_identity(record_id),row_key_json TEXT NOT NULL,row_sha256 TEXT NOT NULL,row_json TEXT NOT NULL,UNIQUE(run_id,table_name,row_key_json))''')
    con.execute('''CREATE TABLE movie_merge_fact_redirect(run_id TEXT NOT NULL REFERENCES movie_merge_run(run_id),fact_kind TEXT NOT NULL,old_id INTEGER NOT NULL,new_id INTEGER NOT NULL,PRIMARY KEY(run_id,fact_kind,old_id))''')
    literal_nullability=' NOT NULL' if evidence_storage.retains_literals(con) else ''
    evidence_fk=' REFERENCES '+evidence_storage.evidence_table(con)+'(id)' if evidence_storage.has_source_audit(con) else ''
    snapshot_fk=' REFERENCES enrichment_snapshot(id)' if evidence_storage.has_source_audit(con) else ''
    con.execute('''CREATE TABLE movie_merge_evidence_variant(run_id TEXT NOT NULL REFERENCES movie_merge_run(run_id),original_evidence_id INTEGER NOT NULL,evidence_id INTEGER NOT NULL'''+evidence_fk+''',snapshot_id INTEGER NOT NULL'''+snapshot_fk+''',source_path TEXT NOT NULL,literal_json TEXT'''+literal_nullability+''',transformation TEXT NOT NULL,PRIMARY KEY(run_id,original_evidence_id))''')
    con.execute('''CREATE TABLE movie_merge_year_correction(run_id TEXT NOT NULL REFERENCES movie_merge_run(run_id),record_id INTEGER NOT NULL REFERENCES movie_record_identity(record_id),published_year INTEGER NOT NULL,verified_year INTEGER NOT NULL,proof_sha256 TEXT NOT NULL,proof_json TEXT NOT NULL,PRIMARY KEY(run_id,record_id))''')
    con.execute('INSERT INTO movie_merge_run VALUES(?,?,?,?)',(run_id,auth['recordedAtUTC'],plan_sha,encode(auth)))
    originals=[dict(r) for r in con.execute('SELECT * FROM movie ORDER BY id')]
    for row in originals:
        con.execute('INSERT INTO movie_record_identity VALUES(?,?,?,?,?,?,?,?,?,?)',(row['id'],row['id'],row['normalized_key'],row['canonical_title'],row['release_label'],row['release_year'],encode(row),digest(row),None,None))
    # These are historical record identities, not mutable active-film rows.
    # Keep every PK, literal JSON and source hash intact; only the FK changes.
    master=db.tables(con)
    for table in sorted(HISTORY):
        if table not in master:
            continue
        sql=master[table]
        db.require(not list(con.execute("SELECT name FROM sqlite_master WHERE tbl_name=? AND type IN ('index','trigger') AND sql IS NOT NULL",(table,))),('Unsupported historical index/trigger',table))
        modified=re.sub(r'REFERENCES\s+movie\s*\(\s*id\s*\)',
                        'REFERENCES movie_record_identity(record_id)',sql,flags=re.I)
        db.require(modified!=sql,('Historical movie FK not found',table))
        temporary='_merge_history_'+table
        modified=re.sub(r'CREATE\s+TABLE\s+(?:IF\s+NOT\s+EXISTS\s+)?'+re.escape(table)+r'\b',
                        'CREATE TABLE '+temporary,modified,count=1,flags=re.I)
        con.execute(modified)
        con.execute('INSERT INTO '+db.quote(temporary)+' SELECT * FROM '+db.quote(table))
        con.execute('DROP TABLE '+db.quote(table))
        con.execute('ALTER TABLE '+db.quote(temporary)+' RENAME TO '+db.quote(table))
    con.execute('CREATE INDEX movie_record_canonical_idx ON movie_record_identity(movie_id)')
    con.execute('''CREATE VIEW movie_field_evidence AS
      SELECT r.movie_id AS canonical_movie_id,e.movie_id AS source_record_id,e.*
      FROM catalog_field_evidence e JOIN movie_record_identity r ON r.record_id=e.movie_id''')
    con.execute('''CREATE TRIGGER movie_record_identity_after_insert AFTER INSERT ON movie BEGIN
      SELECT CASE WHEN EXISTS(SELECT 1 FROM movie_record_identity WHERE record_id=NEW.id)
        THEN RAISE(ABORT,'RETIRED_MOVIE_ID_REUSE') END;
      INSERT INTO movie_record_identity(record_id,movie_id,normalized_key,inventory_title,release_label,release_year,original_record_json)
      VALUES(NEW.id,NEW.id,NEW.normalized_key,NEW.canonical_title,NEW.release_label,NEW.release_year,
             json_object('id',NEW.id,'canonical_title',NEW.canonical_title,'release_label',NEW.release_label,'release_year',NEW.release_year,'normalized_key',NEW.normalized_key,'created_at',NEW.created_at,'normalized_title',NEW.normalized_title,'english_title',NEW.english_title,'international_title',NEW.international_title,'original_title',NEW.original_title,'imdb_id',NEW.imdb_id,'tmdb_id',NEW.tmdb_id,'matched_title',NEW.matched_title,'match_confidence',NEW.match_confidence,'match_status',NEW.match_status,'match_updated_at',NEW.match_updated_at,'title_updated_at',NEW.title_updated_at));
    END''')


def archive(con,run_id,table,rows,canonical,owners=None):
    keys=key_columns(con,table)
    for row in rows:
        origin=row.get('movie_id')
        if origin is None and owners:
            origin=owners.get(row.get('fact_id',row.get('award_id',row.get('source_link_id'))))
        key=encode({k:row[k] for k in keys})
        con.execute('INSERT INTO movie_merge_archive(run_id,table_name,origin_record_id,canonical_record_id,row_key_json,row_sha256,row_json) VALUES(?,?,?,?,?,?,?)',(run_id,table,origin,canonical,key,digest(row),encode(row)))


def collapse_table(con,table,members,canonical,keys,strict=False,ignore=()):
    groups=defaultdict(list)
    for row in rows_for(con,table,members):
        groups[tuple(row[k] for k in keys)].append(row)
    collisions=0
    for same in groups.values():
        selected=min(same,key=lambda r:(r['movie_id']!=canonical,r['movie_id'],r.get('id',0)))
        if strict:
            compare=[k for k in selected if k not in {'movie_id','id',*ignore}]
            for row in same:
                db.require(all(row[k]==selected[k] for k in compare),('Fact conflict',table,selected,row))
        for row in same:
            delete_row(con,table,row)
        selected=dict(selected);selected['movie_id']=canonical
        insert_row(con,table,selected)
        collisions+=len(same)-1
    return collisions


def fact_groups(con,table,members,canonical,ignore):
    same=defaultdict(list);mapping={};selected=[]
    for row in rows_for(con,table,members):
        same[(row['provider'],row['source_key'])].append(row)
    for values in same.values():
        survivor=min(values,key=lambda r:(r['movie_id']!=canonical,r['id']))
        factual=[k for k in survivor if k not in {'id','movie_id',*ignore}]
        for row in values:
            db.require(all(row[k]==survivor[k] for k in factual),('Provider fact conflict',table,row['id']))
            mapping[row['id']]=survivor['id']
        survivor=dict(survivor);survivor['movie_id']=canonical;selected.append(survivor)
    return mapping,selected


@lru_cache(maxsize=64)
def snapshot_payload(con,snapshot_id):
    evidence_storage.require_source_audit(con)
    row=con.execute('SELECT sha256,payload_gzip FROM enrichment_snapshot WHERE id=?',(snapshot_id,)).fetchone()
    db.require(row is not None,('Missing immutable snapshot',snapshot_id))
    raw=gzip.decompress(row['payload_gzip'])
    db.require(hashlib.sha256(raw).hexdigest()==row['sha256'],('Changed immutable snapshot',snapshot_id))
    return json.loads(raw)


def validate_literal(con,row):
    node=snapshot_payload(con,row['snapshot_id'])
    path=row['source_path']
    if path not in ('','/'):
        db.require(path.startswith('/'),('Unsupported evidence path',row['id']))
        for part in path[1:].split('/'):
            part=part.replace('~1','/').replace('~0','~')
            node=node[int(part)] if isinstance(node,list) else node[part]
    if row['literal_json'] is not None:
        db.require(encode(node)==encode(json.loads(row['literal_json'])),('Literal differs from immutable source path',row['id'],row['snapshot_id'],path))


def rewrite_evidence(con,kind,mapping,run_id):
    if not mapping or not evidence_storage.has_source_audit(con):
        return
    ids=tuple(mapping)
    evidence=[dict(r) for r in con.execute('SELECT * FROM enrichment_evidence WHERE fact_kind=? AND fact_id IN ('+','.join('?' for _ in ids)+') ORDER BY id',(kind,*ids))]
    by_key=defaultdict(list)
    for row in evidence:
        validate_literal(con,row)
        by_key[(mapping[row['fact_id']],row['snapshot_id'],row['source_path'])].append(row)
    for same in by_key.values():
        winner=min(same,key=lambda r:(mapping[r['fact_id']]!=r['fact_id'],r['id']))
        variants=[]
        for row in same:
            # Source credit/assertion fields were already required equal. A
            # different historical transformation is still valuable evidence,
            # even when it points to the same immutable source/path.
            if row['literal_json'] is not None and winner['literal_json'] is not None:
                db.require(encode(json.loads(row['literal_json']))==encode(json.loads(winner['literal_json'])),('Contradictory source literal',kind,row['id']))
            if row['literal_json']!=winner['literal_json'] or row['transformation']!=winner['transformation']:
                variants.append(dict(row))
            delete_row(con,'enrichment_evidence',row)
            con.execute('INSERT INTO movie_merge_fact_redirect VALUES(?,?,?,?)',(run_id,'EVIDENCE',row['id'],winner['id']))
        winner=dict(winner);winner['fact_id']=mapping[winner['fact_id']]
        insert_row(con,'enrichment_evidence',winner)
        for row in variants:
            con.execute('INSERT INTO movie_merge_evidence_variant VALUES(?,?,?,?,?,?,?)',(run_id,row['id'],winner['id'],row['snapshot_id'],row['source_path'],row['literal_json'],row['transformation']))


def reconcile_awards(con,canonical):
    """Same category/edition/recipient reconciliation as EnrichmentRepository."""
    values=[]
    for raw in con.execute('SELECT * FROM enrichment_award WHERE movie_id=? AND active=1 ORDER BY id',(canonical,)):
        row=dict(raw)
        row['cat']=row['category_id'] if row['category_id'] is not None else (row['awarding_body'] or '')+':'+(row['category'] or '')
        year=re.match(r'^\+?([0-9]{4})-',row['award_date'] or '')
        row['year']=year.group(1) if year else None
        row['people']=set(r[0] for r in con.execute('SELECT person_id FROM enrichment_award_recipient WHERE award_id=?',(row['id'],)))
        values.append(row)
    editions={};pending=set()
    for row in values:
        if row['ceremony'] is not None:
            editions[row['id']]='CEREMONY:'+row['ceremony']
            if any(x['ceremony']==row['ceremony'] and row['year'] is not None and x['year'] is not None and row['year']!=x['year'] for x in values):
                pending.add(row['id'])
        elif row['year'] is not None:
            ceremonies={x['ceremony'] for x in values if x['cat']==row['cat'] and x['year']==row['year'] and x['ceremony'] is not None}
            editions[row['id']]='CEREMONY:'+next(iter(ceremonies)) if len(ceremonies)==1 else 'YEAR:'+row['year']
            if len(ceremonies)>1:pending.add(row['id'])
        else:
            editions[row['id']]='UNKNOWN:'+str(row['id']);pending.add(row['id'])
    for row in values:
        status='PENDING' if row['id'] in pending or (row['category_id'] is None and not (row['category'] or '').strip()) else 'CONFIRMED'
        for other in values:
            if other['id']==row['id'] or other['cat']!=row['cat'] or editions[other['id']]!=editions[row['id']] or other['people']==row['people']:
                continue
            if other['people'].issuperset(row['people']) or (other['people'] & row['people'] and not row['people'].issuperset(other['people'])):
                status='PENDING'
        event=f"{canonical}|{row['cat']}|{editions[row['id']]}|{sorted(row['people'])}"
        con.execute('UPDATE enrichment_award SET event_key=?,reconciliation_status=? WHERE id=?',(hashlib.sha256(event.encode()).hexdigest(),status,row['id']))


def merge_group(con,group,run_id,now):
    members=group['memberIds'];canonical=group['canonicalId'];retired=[n for n in members if n!=canonical]
    films=[dict(con.execute('SELECT * FROM movie WHERE id=?',(m,)).fetchone()) for m in members]
    db.require(len({(r['tmdb_id'],r['imdb_id']) for r in films})==1,'Conflicting provider IDs')
    db.require(all(r['match_status']=='MATCHED' and re.fullmatch(r'tt\d+',r['imdb_id'] or '') and isinstance(r['tmdb_id'],int) and r['tmdb_id']>0 for r in films),'Invalid merge identity')
    for table in sorted(db.tables(con)):
        if table in HISTORY or table.startswith('movie_merge_') or table=='movie_record_identity':
            continue
        if 'movie_id' in {c['name'] for c in db.columns(con,table)}:
            archive(con,run_id,table,rows_for(con,table,members),canonical)
    credit_map,credits=fact_groups(con,'enrichment_credit',members,canonical,())
    award_map,awards=fact_groups(con,'enrichment_award',members,canonical,('event_key','reconciliation_status'))
    beneficiary_sets=defaultdict(list)
    for old,new in award_map.items():
        beneficiary_sets[new].append(frozenset(r[0] for r in con.execute('SELECT person_id FROM enrichment_award_recipient WHERE award_id=?',(old,))))
    for new,sets in beneficiary_sets.items():
        db.require(len(set(sets))==1,('Conflicting award beneficiaries',new))
    owners={kind:{r['id']:r['movie_id'] for r in rows_for(con,table,members)} for kind,table in (('CREDIT','enrichment_credit'),('AWARD','enrichment_award'))}
    for kind,mapping in (('CREDIT',credit_map),('AWARD',award_map)):
        evidence=[dict(r) for r in con.execute('SELECT * FROM enrichment_evidence WHERE fact_kind=? AND fact_id IN ('+','.join('?' for _ in mapping)+') ORDER BY id',(kind,*mapping))] if mapping and evidence_storage.has_source_audit(con) else []
        archive(con,run_id,'enrichment_evidence',evidence,canonical,owners[kind])
        rewrite_evidence(con,kind,mapping,run_id)
        for before,after in mapping.items():
            con.execute('INSERT INTO movie_merge_fact_redirect VALUES(?,?,?,?)',(run_id,kind,before,after))
    recipients=[dict(r) for r in con.execute('SELECT * FROM enrichment_award_recipient WHERE award_id IN ('+','.join('?' for _ in award_map)+') ORDER BY award_id,person_id',tuple(award_map))] if award_map else []
    archive(con,run_id,'enrichment_award_recipient',recipients,canonical,owners['AWARD'])
    for r in recipients:delete_row(con,'enrichment_award_recipient',r)
    for table,mapping,keep in (('enrichment_credit',credit_map,credits),('enrichment_award',award_map,awards)):
        for old in rows_for(con,table,members):delete_row(con,table,old)
        for row in keep:insert_row(con,table,row)
    for pair in sorted({(award_map[r['award_id']],r['person_id']) for r in recipients}):
        con.execute('INSERT INTO enrichment_award_recipient VALUES(?,?)',pair)
    for table in SINGLES:
        if table=='match_override':
            overrides=rows_for(con,table,members)
            db.require(all(r['tmdb_id']==films[0]['tmdb_id'] for r in overrides),'Contradictory override')
        collapse_table(con,table,members,canonical,())
    for table,keys in KEYS.items():
        collapse_table(con,table,members,canonical,keys)
    # Preserve every previously chosen name as a queryable alias, not just an
    # archived string, even when primary titles differ between source editions.
    for film in films:
        for field,kind,language in (('canonical_title','MERGED_INVENTORY',''),('english_title','MERGED_ENGLISH','en'),('international_title','MERGED_INTERNATIONAL',''),('original_title','MERGED_ORIGINAL','')):
            title=film[field]
            if not title:continue
            exists=con.execute('SELECT 1 FROM movie_title_variant WHERE movie_id=? AND title=? AND title_kind=? AND language_code=? AND country_code=?',(canonical,title,kind,language,'')).fetchone()
            if not exists:
                con.execute('INSERT INTO movie_title_variant VALUES(?,?,?,?,?,?,?)',(canonical,title,kind,language,'','CATALOG_MERGE',now))
    for table,count_table,count_col in (('movie_cast_snapshot','movie_cast','credit_count'),('movie_title_snapshot','movie_title_variant','variant_count')):
        originals=rows_for(con,table,members)
        if originals:
            chosen=min(originals,key=lambda r:(r['movie_id']!=canonical,r['movie_id']))
            for row in originals:delete_row(con,table,row)
            chosen=dict(chosen);chosen['movie_id']=canonical
            chosen[count_col]=con.execute('SELECT count(*) FROM '+count_table+' WHERE movie_id=?',(canonical,)).fetchone()[0]
            insert_row(con,table,chosen)
    states=rows_for(con,'enrichment_state',members)
    for row in states:delete_row(con,'enrichment_state',row)
    for provider in sorted({r['provider'] for r in states}):
        chosen=dict(max((r for r in states if r['provider']==provider),key=lambda r:(r['last_success'] or '',r['last_attempt'],r['movie_id']==canonical)))
        chosen['movie_id']=canonical
        for key,table in (('credits','enrichment_credit'),('awards','enrichment_award')):
            count=con.execute('SELECT count(*) FROM '+table+' WHERE movie_id=? AND provider=? AND active=1',(canonical,provider)).fetchone()[0]
            db.require(chosen['received_'+key]==count,('Historical provider count differs from merged fact union',canonical,provider,key,chosen['received_'+key],count))
            chosen['imported_'+key]=count
        insert_row(con,'enrichment_state',chosen)
    reconcile_awards(con,canonical)
    for old in retired:
        con.execute('UPDATE source_link SET movie_id=? WHERE movie_id=?',(canonical,old))
        con.execute('UPDATE movie_record_identity SET movie_id=?,merged_at=?,merge_run_id=? WHERE movie_id=?',(canonical,now,run_id,old))
    # Fill missing central fields only; all alternative non-null values remain
    # visible as aliases and in their original signed/source evidence.
    survivor=next(r for r in films if r['id']==canonical)
    for field in ('english_title','international_title','original_title'):
        if survivor[field] is None:
            options=[r for r in films if r[field] is not None]
            if options:
                source=min(options,key=lambda r:r['id'])
                con.execute('UPDATE movie SET '+field+'=? WHERE id=?',(source[field],canonical))
    for old in retired:
        db.require(con.execute('DELETE FROM movie WHERE id=?',(old,)).rowcount==1,('Failed movie retirement',old))
    return {'canonicalId':canonical,'retiredIds':retired,'oldCredits':len(credit_map),'credits':len(credits),'oldAwards':len(award_map),'awards':len(awards)}


def invariants(con,groups):
    for group in groups:
        canonical=group['canonicalId']
        db.require(con.execute('SELECT 1 FROM movie WHERE id=?',(canonical,)).fetchone(),('Missing canonical movie',canonical))
        for old in group['memberIds']:
            registry=con.execute('SELECT * FROM movie_record_identity WHERE record_id=?',(old,)).fetchone()
            db.require(registry and registry['movie_id']==canonical,('Incomplete identity redirect',old))
            original=json.loads(registry['original_record_json'])
            db.require(digest(original)==registry['original_sha256'],('Changed original record archive',old))
            if old!=canonical:
                db.require(not con.execute('SELECT 1 FROM movie WHERE id=?',(old,)).fetchone(),('Retired movie still active',old))
            for field in ('canonical_title','english_title','international_title','original_title'):
                if original[field]:
                    db.require(con.execute('SELECT 1 FROM movie_title_variant WHERE movie_id=? AND title=?',(canonical,original[field])).fetchone(),('Lost original name',old,field))
    db.require(not list(con.execute('PRAGMA foreign_key_check')),'Post-merge foreign key failure')
    if evidence_storage.has_source_audit(con):
        db.require(not con.execute("SELECT 1 FROM enrichment_evidence e WHERE (fact_kind='CREDIT' AND NOT EXISTS(SELECT 1 FROM enrichment_credit c WHERE c.id=e.fact_id)) OR (fact_kind='AWARD' AND NOT EXISTS(SELECT 1 FROM enrichment_award a WHERE a.id=e.fact_id)) LIMIT 1").fetchone(),'Orphan polymorphic evidence')
    db.require(not con.execute("SELECT 1 FROM enrichment_state s WHERE last_success IS NOT NULL AND (received_credits<>imported_credits OR received_awards<>imported_awards OR imported_credits<>(SELECT count(*) FROM enrichment_credit c WHERE c.movie_id=s.movie_id AND c.provider=s.provider AND c.active=1) OR imported_awards<>(SELECT count(*) FROM enrichment_award a WHERE a.movie_id=s.movie_id AND a.provider=s.provider AND a.active=1)) LIMIT 1").fetchone(),'Provider state count mismatch')
    db.require(con.execute('PRAGMA quick_check').fetchone()[0]=='ok','Post-merge integrity failure')


def correct_verified_year(con,run,run_id):
    path=run/'year-exception-5548-v2.json'
    proof=json.loads(path.read_text(encoding='utf-8'))
    db.require(proof['decision']=='MERGE_WITH_PRESERVED_ERRONEOUS_SOURCE_YEAR' and proof['canonicalId']==5548 and proof['groupReviewSha256']==db.sha(run/'group-review-v2.json'),'Wrong source-year exception')
    db.require(proof['assessment']['sameFilmIdentityConfirmed'] and proof['assessment']['bodyYearMatchesBothProviders'] and proof['assessment']['year1995IsNotReleaseEvidence'],'Uncorroborated source-year exception')
    basics=proof['officialImdbBasics']
    year=int(basics['row']['startYear'])
    db.require(year==2003 and str(proof['sourceFacts']['bodyYearLiteral']).strip()=='2003' and proof['tmdbFacts']['release_date'].startswith('2003-'),'Conflicting verified release year')
    row=con.execute('SELECT * FROM movie WHERE id=5548').fetchone()
    db.require(row['release_year']==1995 and row['release_label']=='1995' and row['imdb_id']==basics['row']['tconst'] and row['tmdb_id']==8698,'Unexpected pre-correction film identity')
    key=re.sub(r'\s+',' ',unicodedata.normalize('NFKC',row['canonical_title'])).strip().lower()+'|2003'
    db.require(not con.execute('SELECT 1 FROM movie WHERE normalized_key=? AND id<>5548',(key,)).fetchone(),'Corrected inventory key collision')
    con.execute('UPDATE movie SET release_year=2003,release_label=?,normalized_key=? WHERE id=5548',('2003',key))
    con.execute('INSERT INTO movie_merge_year_correction VALUES(?,?,?,?,?,?)',(run_id,5548,1995,2003,db.sha(path),encode(proof)))
    for field,value,provider in (('release_year','2003','IMDB'),('release_label','2003','DERIVED_FROM_VERIFIED_YEAR'),('normalized_key',key,'DERIVED_FROM_VERIFIED_YEAR')):
        literal={'source':basics,'sourceYearError':1995,'verifiedYear':2003,'outputField':field,'outputValue':value,'proofReference':str(path.resolve()),'transformation':'source-year-correction-v1: source header retained; official work year plus independent main-post/director/cast corroboration; inventory key regenerated preserving original redirects'}
        con.execute('INSERT INTO catalog_field_evidence VALUES(?,?,?,?,?,?,?,?,?,?)',(5548,field,value,provider,'https://www.imdb.com/title/tt0311429/',f'dedup-year-correction:{db.sha(path)}:{field}',f'title.basics.tsv:line={basics["line"]}/startYear',proof['officialImdbDataset'].get('fetchedAt'),basics['rowSha256'],encode(literal)))


def verify_year_correction(con,run):
    row=con.execute('SELECT * FROM movie_merge_year_correction WHERE record_id=5548').fetchone()
    db.require(row and row['proof_sha256']==db.sha(run/'year-exception-5548-v2.json'),'Missing source-year proof')
    film=con.execute('SELECT * FROM movie WHERE id=5548').fetchone()
    db.require(film['release_year']==2003 and film['release_label']=='2003' and film['normalized_key']=='the league of extraordinary gentlemen|2003','Verified year or key changed')
    for key in ('the league of extraordinary gentlemen|1995','the league of extraordinary gentlemen (lxg)|2003'):
        db.require(con.execute('SELECT movie_id FROM movie_record_identity WHERE normalized_key=?',(key,)).fetchone()[0]==5548,'Source-year key redirect lost')


def compare_copy(con,schema='validated'):
    db.require(db.schema_contract(con,semantic=True)==db.schema_contract(con,schema,semantic=True),'Merged schema differs from approved copy')
    for table in db.tables(con,schema):
        cols=db.columns(con,table,schema)
        keys=[c['name'] for c in cols if c['pk']]
        db.require(keys,('Missing comparison key',table))
        join=' AND '.join('p.'+db.quote(k)+' IS n.'+db.quote(k) for k in keys)
        equal=' AND '.join('(p.'+db.quote(c['name'])+' IS n.'+db.quote(c['name'])+' AND typeof(p.'+db.quote(c['name'])+')=typeof(n.'+db.quote(c['name'])+'))' for c in cols)
        db.require(not con.execute('SELECT 1 FROM '+schema+'.'+db.quote(table)+' p LEFT JOIN main.'+db.quote(table)+' n ON '+join+' WHERE n.'+db.quote(keys[0])+' IS NULL OR NOT('+equal+') LIMIT 1').fetchone(),('Copy data mismatch',table))
        db.require(con.execute('SELECT count(*) FROM '+schema+'.'+db.quote(table)).fetchone()[0]==con.execute('SELECT count(*) FROM main.'+db.quote(table)).fetchone()[0],('Copy count mismatch',table))
        print('COPY_EQUIVALENT',table,flush=True)


def execute(run,target,live=False,fail_before_commit=False):
    plan,groups=read_plan(run)
    auth=json.loads((run/'authorization.json').read_text(encoding='utf-8'))
    run_id='movie-dedup-20261128'
    report_path=run/('live-apply.json' if live else 'copy-apply.json' if Path(target).name=='pilot.db' else 'rehearsal-apply.json')
    if live:
        gate=json.loads((run/'independent-copy-gate.json').read_text(encoding='utf-8'))
        db.require(gate['passed'] and gate['planSha256']==db.sha(run/'group-review-v2.json'),'Unapproved merge plan')
        db.require(gate['codeSha256']==db.sha(__file__),'Changed deduplication code')
        db.require(gate['copySha256']==db.sha(run/'pilot.db'),'Changed deduplication copy')
        db.require(gate.get('productionReady') is True,'Production review gate required')
        db.require(gate['authorizationSha256']==db.sha(run/'authorization.json'),'Changed authorization')
        db.require(gate['baselineSha256']==db.sha(run/'collections-before.db'),'Changed baseline backup')
        db.require(gate['helperSha256']==db.sha(Path(db.__file__)),'Changed SQL helper')
        db.require(gate['negativeTestsSha256']==db.sha(run/'negative-tests.json'),'Changed negative tests')
        db.require(gate['rehearsalSha256']==db.sha(run/'rehearsal-apply.json'),'Changed rehearsal')
        db.require(gate['yearExceptionSha256']==db.sha(run/'year-exception-5548-v2.json'),'Changed source-year evidence')
        db.require(Path(target).resolve()==Path(auth['target']).resolve(),'Wrong live target')
    else:
        db.require(Path(target).resolve().parent==run.resolve() and Path(target).name in ('pilot.db','replay-test.db'),'Copy-only target')
    with db.connect(target) as con:
        db.require(con.execute('PRAGMA journal_mode').fetchone()[0].lower() in ('delete','truncate','persist'),'A rollback-journal database is required for the pinned file postimage')
        con.execute('PRAGMA cache_size=-65536')
        version_before=con.execute('PRAGMA data_version').fetchone()[0]
        already=con.execute("SELECT 1 FROM sqlite_master WHERE name='movie_merge_run'").fetchone()
        # Windows denies an ordinary file read over SQLite's reserved byte
        # while BEGIN IMMEDIATE holds it. Hash first, then close the race with
        # the same connection's data_version under the acquired write lock.
        postimage_before_lock=db.sha(target) if already else None
        con.execute('BEGIN IMMEDIATE')
        db.require(con.execute('PRAGMA data_version').fetchone()[0]==version_before,'Database changed before write lock')
        if already:
            old=con.execute('SELECT plan_sha256 FROM movie_merge_run WHERE run_id=?',(run_id,)).fetchone()
            db.require(old and old[0]==db.sha(run/'group-review-v2.json'),'Conflicting previous merge run')
            report=json.loads(report_path.read_text(encoding='utf-8'))
            db.require(report['databaseSha256']==postimage_before_lock,'Changed post-merge database')
            db.require(report['codeSha256']==db.sha(__file__),'Changed idempotent execution code')
            invariants(con,groups)
            verify_year_correction(con,run)
            con.rollback()
            print('ALREADY_APPLIED',flush=True)
            return
        db.attach(con,run/'collections-before.db','baseline')
        if live:db.attach(con,run/'pilot.db','validated')
        db.require(db.schema_contract(con)==db.schema_contract(con,'baseline'),'Concurrent schema modification')
        db.assert_preserved(con)
        initialize(con,run_id,db.sha(run/'group-review-v2.json'),auth)
        stats=[]
        for group in groups:
            stats.append(merge_group(con,group,run_id,auth['recordedAtUTC']))
            print('MERGED',stats[-1],flush=True)
        correct_verified_year(con,run,run_id)
        invariants(con,groups)
        verify_year_correction(con,run)
        if live:compare_copy(con)
        if fail_before_commit:
            raise RuntimeError('TEST_FORCED_BEFORE_COMMIT')
        con.commit()
    report={'passed':True,'committed':True,'target':str(Path(target).resolve()),'planSha256':db.sha(run/'group-review-v2.json'),'codeSha256':db.sha(__file__),'databaseSha256':db.sha(target),'groups':stats,'mergedGroups':len(stats),'retiredRecords':sum(len(s['retiredIds']) for s in stats),'completedAtUTC':dt.datetime.now(dt.timezone.utc).isoformat()}
    db.write(report_path,report)


def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--run',required=True,type=Path)
    p.add_argument('--db',required=True,type=Path)
    p.add_argument('--live',action='store_true')
    p.add_argument('--test-fail-before-commit',action='store_true')
    a=p.parse_args()
    db.require(not (a.live and a.test_fail_before_commit),'Fault injection is copy-only')
    execute(a.run,a.db,a.live,a.test_fail_before_commit)


if __name__ == '__main__':
    raise SystemExit('Migración histórica retirada. No se crearán bases ni tablas; use el actualizador compacto.')
