"""Check lossless film merging against the complete pre-merge SQLite backup."""
import argparse
from contextlib import closing
import json
from pathlib import Path
from tools.python.collections import consolidate_collection_catalog as db
from tools.python.identity import deduplicate_catalog as merge
from tools.python.common import evidence_storage


def compare_unmodified(con,table,exclude_movie_ids=(),allow_growth=False):
    cols=db.columns(con,table,'baseline');keys=[c['name'] for c in cols if c['pk']]
    join=' AND '.join('b.'+db.quote(k)+' IS n.'+db.quote(k) for k in keys)
    equal=' AND '.join('(b.'+db.quote(c['name'])+' IS n.'+db.quote(c['name'])+' AND typeof(b.'+db.quote(c['name'])+')=typeof(n.'+db.quote(c['name'])+'))' for c in cols)
    scope='1'
    if exclude_movie_ids:
        scope='(b.movie_id IS NULL OR b.movie_id NOT IN ('+','.join(str(x) for x in sorted(exclude_movie_ids))+'))'
    sql='SELECT b.'+db.quote(keys[0])+' FROM baseline.'+db.quote(table)+' b LEFT JOIN main.'+db.quote(table)+' n ON '+join+' WHERE '+scope+' AND (n.'+db.quote(keys[0])+' IS NULL OR NOT('+equal+')) LIMIT 1'
    db.require(not con.execute(sql).fetchone(),('Unrelated/historical row modified',table))
    if not exclude_movie_ids and not allow_growth:
        db.require(con.execute('SELECT count(*) FROM main.'+db.quote(table)).fetchone()[0]==con.execute('SELECT count(*) FROM baseline.'+db.quote(table)).fetchone()[0],('Unmodified table count changed',table))


def audit(run,target):
    plan,groups=merge.read_plan(run)
    affected={m for g in groups for m in g['memberIds']}
    redirects={m:g['canonicalId'] for g in groups for m in g['memberIds']}
    retired={m for m,n in redirects.items() if m!=n}
    with closing(db.connect(target,True)) as con:
        evidence_storage.require_source_audit(con)
        db.attach(con,run/'collections-before.db','baseline')
        merge.verify_year_correction(con,run)
        before=[dict(r) for r in con.execute('SELECT * FROM baseline.movie ORDER BY id')]
        actual={r['id']:dict(r) for r in con.execute('SELECT * FROM movie')}
        db.require(set(actual)=={r['id'] for r in before}-retired,'Unexpected active movie IDs')
        db.require(con.execute('SELECT count(*) FROM movie_record_identity').fetchone()[0]==len(before),'Historical identity registry count changed')
        for row in before:
            old=row['id'];canonical=redirects.get(old,old)
            entry=con.execute('SELECT * FROM movie_record_identity WHERE record_id=?',(old,)).fetchone()
            db.require(entry['movie_id']==canonical and json.loads(entry['original_record_json'])==row and entry['original_sha256']==merge.digest(row),('Lost original movie record',old))
            if old not in retired:
                expected_core=dict(row)
                if old==5548:
                    expected_core.update(release_year=2003,release_label='2003',normalized_key='the league of extraordinary gentlemen|2003')
                for field,value in row.items():
                    if old==5548 and field in ('release_year','release_label','normalized_key'):
                        db.require(actual[old][field]==expected_core[field],('Incorrect verified year correction',field))
                        continue
                    if field in ('english_title','international_title','original_title') and value is None and old in affected:
                        options=[json.loads(r[0])[field] for r in con.execute('SELECT original_record_json FROM movie_record_identity WHERE movie_id=?',(old,))]
                        db.require(actual[old][field] in options,('Unsourced filled primary title',old,field))
                        expected_core[field]=actual[old][field]
                    else:
                        db.require(actual[old][field]==value,('Changed canonical/unrelated core value',old,field))
                db.require(merge.digest(actual[old])==merge.digest(expected_core),('Changed core SQLite type',old))
        # Source links retain original identifiers and every original literal;
        # only their owning film is allowed to resolve through the mapping.
        links=list(con.execute('SELECT * FROM baseline.source_link ORDER BY id'))
        db.require(con.execute('SELECT count(*) FROM source_link').fetchone()[0]==len(links),'Source link count changed')
        for old in links:
            new=con.execute('SELECT * FROM source_link WHERE id=?',(old['id'],)).fetchone()
            expected=dict(old);expected['movie_id']=redirects.get(old['movie_id'],old['movie_id'])
            db.require(new and merge.digest(dict(new))==merge.digest(expected),('Lost/changed source link',old['id']))
        changed=set(merge.SINGLES)|set(merge.KEYS)|{'movie','source_link','enrichment_credit','enrichment_award','enrichment_state','enrichment_evidence','enrichment_evidence_record','enrichment_award_recipient','movie_cast_snapshot','movie_title_snapshot'}
        unchanged=[]
        for table in db.tables(con,'baseline'):
            if table=='enrichment_literal' and not evidence_storage.retains_literals(con):
                continue
            if table not in changed:
                compare_unmodified(con,table,allow_growth=table=='catalog_field_evidence');unchanged.append(table)
            elif table not in {'movie','source_link','enrichment_evidence','enrichment_evidence_record','enrichment_award_recipient'}:
                compare_unmodified(con,table,affected)
        db.require(con.execute('SELECT count(*) FROM catalog_field_evidence').fetchone()[0]==con.execute('SELECT count(*) FROM baseline.catalog_field_evidence').fetchone()[0]+3,'Unexpected source-year evidence growth')
        # The archive is an exact, typed, hashed preimage of every changed
        # per-film projection, including fields that collide in a natural key.
        archive_count=0
        for entry in con.execute('SELECT * FROM movie_merge_archive ORDER BY id'):
            row=json.loads(entry['row_json']);table=entry['table_name']
            keys=json.loads(entry['row_key_json'])
            db.require(merge.digest(row)==entry['row_sha256'],('Changed archived literal',entry['id']))
            where=' AND '.join(db.quote(k)+' IS ?' for k in keys)
            original=con.execute('SELECT * FROM baseline.'+db.quote(table)+' WHERE '+where,tuple(keys.values())).fetchone()
            db.require(original and merge.digest(dict(original))==entry['row_sha256'],('Archive does not match typed original row',table,keys))
            archive_count+=1
        for table in db.tables(con,'baseline'):
            if table in merge.HISTORY or 'movie_id' not in {c['name'] for c in db.columns(con,table,'baseline')}:
                continue
            expected=con.execute('SELECT count(*) FROM baseline.'+db.quote(table)+' WHERE movie_id IN ('+','.join('?' for _ in affected)+')',tuple(sorted(affected))).fetchone()[0]
            got=con.execute('SELECT count(*) FROM movie_merge_archive WHERE table_name=?',(table,)).fetchone()[0]
            db.require(got==expected,('Incomplete source projection archive',table,expected,got))
        for table,keys in {**{t:() for t in merge.SINGLES},**merge.KEYS,'movie_cast_snapshot':(),'movie_title_snapshot':(),'enrichment_state':('provider',)}.items():
            natural=' AND '.join('b.'+db.quote(k)+' IS n.'+db.quote(k) for k in keys)
            sql='SELECT 1 FROM baseline.'+db.quote(table)+' b JOIN movie_record_identity r ON r.record_id=b.movie_id LEFT JOIN main.'+db.quote(table)+' n ON n.movie_id=r.movie_id'+(' AND '+natural if natural else '')+' WHERE n.movie_id IS NULL LIMIT 1'
            db.require(not con.execute(sql).fetchone(),('Lost operational relationship/name',table))
        fact_maps={kind:{r['old_id']:r['new_id'] for r in con.execute('SELECT * FROM movie_merge_fact_redirect WHERE fact_kind=?',(kind,))} for kind in ('CREDIT','AWARD','EVIDENCE')}
        for kind,table in (('CREDIT','enrichment_credit'),('AWARD','enrichment_award')):
            for old_id,new_id in fact_maps[kind].items():
                original=con.execute('SELECT * FROM baseline.'+table+' WHERE id=?',(old_id,)).fetchone()
                current=con.execute('SELECT * FROM main.'+table+' WHERE id=?',(new_id,)).fetchone()
                db.require(original and current,('Lost normalized provider fact',kind,old_id))
                expected=dict(original);expected['id']=new_id;expected['movie_id']=redirects[original['movie_id']]
                for field in expected:
                    if field not in ('event_key','reconciliation_status'):
                        db.require(expected[field]==current[field],('Changed provider assertion',kind,old_id,field))
            expected_count=con.execute('SELECT count(*) FROM baseline.'+table).fetchone()[0]-len(fact_maps[kind])+len(set(fact_maps[kind].values()))
            db.require(con.execute('SELECT count(*) FROM main.'+table).fetchone()[0]==expected_count,('Unexpected provider fact count',kind))
        evidence_checked=0
        for old_id,new_id in fact_maps['EVIDENCE'].items():
            old=con.execute('SELECT * FROM baseline.enrichment_evidence WHERE id=?',(old_id,)).fetchone()
            current=con.execute('SELECT * FROM enrichment_evidence WHERE id=?',(new_id,)).fetchone()
            db.require(current and current['fact_id']==fact_maps[old['fact_kind']][old['fact_id']] and current['fact_kind']==old['fact_kind'],'Incorrect polymorphic fact remap')
            exact=current['snapshot_id']==old['snapshot_id'] and current['source_path']==old['source_path'] and (current['literal_json'] is None or current['literal_json']==old['literal_json']) and current['transformation']==old['transformation']
            if not exact:
                variant=con.execute('SELECT * FROM movie_merge_evidence_variant WHERE original_evidence_id=?',(old_id,)).fetchone()
                db.require(variant and variant['evidence_id']==new_id and all(variant[f]==old[f] for f in ('snapshot_id','source_path','literal_json','transformation')),('Lost evidence interpretation',old_id))
                merge.validate_literal(con,dict(old))
            evidence_checked+=1
        untouched=con.execute("SELECT b.id FROM baseline.enrichment_evidence b LEFT JOIN main.enrichment_evidence n ON n.id=b.id WHERE NOT EXISTS(SELECT 1 FROM movie_merge_fact_redirect r WHERE r.run_id='movie-dedup-20261128' AND r.fact_kind='EVIDENCE' AND r.old_id=b.id) AND (n.id IS NULL OR n.fact_kind IS NOT b.fact_kind OR n.fact_id IS NOT b.fact_id OR n.snapshot_id IS NOT b.snapshot_id OR n.source_path IS NOT b.source_path OR (n.literal_json IS NOT NULL AND n.literal_json IS NOT b.literal_json) OR n.transformation IS NOT b.transformation) LIMIT 1").fetchone()
        db.require(not untouched,'Unrelated source evidence changed')
        expected_evidence=con.execute('SELECT count(*) FROM baseline.enrichment_evidence').fetchone()[0]-len(fact_maps['EVIDENCE'])+len(set(fact_maps['EVIDENCE'].values()))
        db.require(con.execute('SELECT count(*) FROM enrichment_evidence').fetchone()[0]==expected_evidence,'Unexpected source evidence count')
        for old_id,new_id in fact_maps['AWARD'].items():
            original={r[0] for r in con.execute('SELECT person_id FROM baseline.enrichment_award_recipient WHERE award_id=?',(old_id,))}
            current={r[0] for r in con.execute('SELECT person_id FROM enrichment_award_recipient WHERE award_id=?',(new_id,))}
            db.require(original==current,('Lost award recipients',old_id))
        unrelated=con.execute("SELECT b.award_id FROM baseline.enrichment_award_recipient b LEFT JOIN main.enrichment_award_recipient n ON n.award_id=b.award_id AND n.person_id=b.person_id WHERE NOT EXISTS(SELECT 1 FROM movie_merge_fact_redirect r WHERE r.run_id='movie-dedup-20261128' AND r.fact_kind='AWARD' AND r.old_id=b.award_id) AND n.award_id IS NULL LIMIT 1").fetchone()
        db.require(not unrelated,'Unrelated award recipients lost')
        old_recipients=0;new_recipients=set()
        for old_id,new_id in fact_maps['AWARD'].items():
            for r in con.execute('SELECT person_id FROM baseline.enrichment_award_recipient WHERE award_id=?',(old_id,)):
                old_recipients+=1;new_recipients.add((new_id,r[0]))
        expected_recipients=con.execute('SELECT count(*) FROM baseline.enrichment_award_recipient').fetchone()[0]-old_recipients+len(new_recipients)
        db.require(con.execute('SELECT count(*) FROM enrichment_award_recipient').fetchone()[0]==expected_recipients,'Unexpected award recipient count')
        merge.invariants(con,groups)
        counts={n:con.execute('SELECT count(*) FROM '+db.quote(n)).fetchone()[0] for n in db.tables(con)}
        result={'passed':True,'database':str(Path(target).resolve()),'planSha256':db.sha(run/'group-review-v2.json'),'mergedGroups':len(groups),'retiredRecords':len(retired),'movies':len(actual),'sourceLinks':len(links),'historicalIdentities':len(before),'archivedRowsVerified':archive_count,'polymorphicEvidenceVerified':evidence_checked,'originalRowsPreservedTables':unchanged,'counts':counts,'foreignKeyErrors':0,'quickCheck':'ok'}
        result['literalAuditAvailable']=evidence_storage.retains_literals(con)
    db.write(run/('live-audit.json' if Path(target).resolve()==Path(json.loads((run/'authorization.json').read_text(encoding='utf-8'))['target']).resolve() else 'copy-audit.json'),result)
    print(json.dumps({k:v for k,v in result.items() if k not in ('counts','originalRowsPreservedTables')}),flush=True)


if __name__=='__main__':
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--run',required=True,type=Path);p.add_argument('--db',required=True,type=Path)
    args=p.parse_args();audit(args.run,args.db)
