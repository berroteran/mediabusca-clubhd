"""Complete the documented original title of an already validated IMDb-only film."""
import argparse
import hashlib
import json
from pathlib import Path
from tools.python.collections import consolidate_collection_catalog as core


def execute(run, live):
    plan_path=run/'imdb-title-plan.json'
    plan=json.loads(plan_path.read_text(encoding='utf-8'))
    target=Path(plan['target']) if live else run/'imdb-title-copy.db'
    if live:
        gate=json.loads((run/'imdb-title-gate.json').read_text(encoding='utf-8'))
        core.require(gate['passed'] and gate['planSha256']==core.sha(plan_path),'Unapproved supplemental plan')
        core.require(gate['scriptSha256']==core.sha(__file__),'Changed supplemental code')
        core.require(gate['copySha256']==core.sha(run/'imdb-title-copy.db'),'Changed supplemental copy')
    core.require(target.resolve()!=Path(json.loads((run/'authorization.json').read_text(encoding='utf-8'))['protectedSource']).resolve(),'Protected source')
    core.require(plan['movieId']==1377 and plan['imdbId']=='tt32094375','Unexpected supplemental scope')
    source=plan['source']
    basics=source['rawRows'][0].split('\t')
    core.require(basics[0]==plan['imdbId'] and basics[1]=='movie' and basics[3]==plan['originalTitle'],'IMDb original-title proof mismatch')
    decision=plan['decision']
    core.require(hashlib.sha256(decision['json'].encode()).hexdigest()==decision['sha256'],'Changed decision proof')
    with core.connect(target) as con:
        core.attach(con,run/'imdb-title-before.db','before_supplement')
        con.execute('BEGIN IMMEDIATE')
        core.require(core.schema_contract(con)==core.schema_contract(con,'before_supplement'),'Concurrent supplemental schema change')
        core.require(con.execute("SELECT count(*) FROM sqlite_master WHERE type='trigger'").fetchone()[0]==0,'Unexpected write triggers')
        row=con.execute('SELECT * FROM movie WHERE id=?',(plan['movieId'],)).fetchone()
        core.require(dict(row)==plan['before'],'Supplemental preimage changed')
        core.require(row['imdb_id']==plan['imdbId'] and row['tmdb_id'] is None and row['original_title'] is None and row['match_status']=='IDENTIFIED_IMDB_ONLY','Supplemental identity changed')
        start=con.total_changes
        changed=con.execute("UPDATE movie SET original_title=?,title_updated_at=? WHERE id=? AND imdb_id=? AND match_status='IDENTIFIED_IMDB_ONLY' AND tmdb_id IS NULL AND original_title IS NULL",(plan['originalTitle'],plan['preparedAtUTC'],plan['movieId'],plan['imdbId'])).rowcount
        core.require(changed==1,'Supplemental title was not written exactly once')
        con.execute('INSERT INTO catalog_update_run VALUES(?,?,?,?)',(plan['runId'],plan['preparedAtUTC'],core.sha(plan_path),(run/'authorization.json').read_text(encoding='utf-8')))
        literal=json.dumps(source,ensure_ascii=False)
        con.execute('INSERT INTO catalog_field_evidence VALUES(?,?,?,?,?,?,?,?,?,?)',(plan['movieId'],'original_title',plan['originalTitle'],'IMDB',plan['sourceUrl'],plan['sourceReference'],plan['sourcePath'],None,hashlib.sha256(source['rawRows'][0].encode()).hexdigest(),literal))
        con.execute('INSERT INTO catalog_resolution_evidence VALUES(?,?,?,?,?)',(plan['runId'],plan['movieId'],decision['status'],decision['sha256'],decision['json']))
        core.require(con.total_changes-start==4,'Unexpected supplemental writes')
        expected=dict(plan['before']);expected.update(original_title=plan['originalTitle'],title_updated_at=plan['preparedAtUTC'])
        core.require(dict(con.execute('SELECT * FROM movie WHERE id=?',(plan['movieId'],)).fetchone())==expected,'Unexpected supplemental movie delta')
        core.require(not list(con.execute('PRAGMA foreign_key_check')),'Supplemental foreign key failure')
        core.require(con.execute('PRAGMA quick_check').fetchone()[0]=='ok','Supplemental integrity failure')
        con.commit()
    report={'passed':True,'committed':True,'target':str(target.resolve()),'movieId':plan['movieId'],'imdbId':plan['imdbId'],'originalTitle':plan['originalTitle'],'changedRows':4,'changedMovieFields':['original_title','title_updated_at'],'otherMovieFieldsPreserved':True,'otherMovieRecordsPreserved':True,'sourceEvidenceAdded':True,'identityStatusUnchanged':'IDENTIFIED_IMDB_ONLY','foreignKeyErrors':0,'quickCheck':'ok','planSha256':core.sha(plan_path),'scriptSha256':core.sha(__file__)}
    core.write(run/('imdb-title-live.json' if live else 'imdb-title-copy.json'),report)
    print(json.dumps(report),flush=True)


if __name__=='__main__':
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--run',required=True,type=Path)
    parser.add_argument('--live',action='store_true')
    args=parser.parse_args()
    execute(args.run,args.live)
