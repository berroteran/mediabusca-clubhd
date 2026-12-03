"""Negative transaction tests on the isolated replay-test.db, never on live."""
import argparse
import json
from pathlib import Path
import sqlite3
from tools.python.collections import consolidate_collection_catalog as db
from tools.python.identity import deduplicate_catalog as merge


def main():
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--run',required=True,type=Path)
    args=p.parse_args();run=args.run.resolve();target=run/'replay-test.db'
    report={'optimizationEnabled':not __debug__,'tests':[]}
    def rejected(name,expected,forced=False):
        try:merge.execute(run,target,fail_before_commit=forced)
        except RuntimeError as e:
            db.require(expected in str(e),(name,str(e)));report['tests'].append({'name':name,'passed':True,'rejection':str(e)})
        else:raise RuntimeError('Unsafe deduplication accepted: '+name)
    with sqlite3.connect(target) as c:
        original=c.execute('SELECT canonical_title FROM movie WHERE id=1').fetchone()[0]
        c.execute('UPDATE movie SET canonical_title=? WHERE id=1',(original+' [concurrent edit]',))
    rejected('concurrent_original_data','Original value lost/changed')
    with sqlite3.connect(target) as c:
        db.require(c.execute('SELECT canonical_title FROM movie WHERE id=1').fetchone()[0]==original+' [concurrent edit]','Concurrent data was overwritten')
        c.execute('UPDATE movie SET canonical_title=? WHERE id=1',(original,))
        c.execute('CREATE TABLE concurrent_dedup_probe(id INTEGER PRIMARY KEY,note TEXT)')
        c.execute("INSERT INTO concurrent_dedup_probe VALUES(1,'retain')")
    rejected('concurrent_schema','Concurrent schema modification')
    with sqlite3.connect(target) as c:
        db.require(c.execute('SELECT note FROM concurrent_dedup_probe').fetchone()[0]=='retain','Concurrent schema lost')
        c.execute('DROP TABLE concurrent_dedup_probe')
    # Two real source-verified groups exercise credits, awards, evidence variants,
    # registry/history DDL, link transfers, aliases and the corrected 2003 year.
    # The full 138-group run is independently tested by the positive rehearsal.
    read_plan=merge.read_plan
    plan,groups=read_plan(run)
    selected=[g for g in groups if g['canonicalId'] in (752,5548)]
    db.require(len(selected)==2,'Required rollback coverage groups missing')
    merge.read_plan=lambda unused:(plan,selected)
    rejected('rollback_after_history_and_fact_merge_and_year_correction','TEST_FORCED_BEFORE_COMMIT',True)
    merge.read_plan=read_plan
    with db.connect(target,True) as c:
        db.attach(c,run/'collections-before.db','baseline')
        db.require(db.schema_contract(c)==db.schema_contract(c,'baseline'),'Rollback changed schema')
        db.assert_preserved(c)
    report.update(passed=True,rollbackGroups=[752,5548],fullGroupCoverage='positive rehearsal covers all approved groups',codeSha256=db.sha(Path(merge.__file__)),helperSha256=db.sha(Path(db.__file__)),testCodeSha256=db.sha(__file__),planSha256=db.sha(run/'group-review-v2.json'))
    db.write(run/'negative-tests.json',report);print(json.dumps(report),flush=True)


if __name__=='__main__':main()
