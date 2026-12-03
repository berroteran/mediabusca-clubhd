"""Exercise concurrency rejection and transaction rollback on replay-test.db only."""
import argparse
import importlib.util
import json
import sqlite3
from pathlib import Path


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--run',required=True,type=Path)
    args=parser.parse_args()
    run=args.run.resolve()
    file=run/'replay-test.db'
    code=Path(__file__).with_name('consolidate_collection_catalog.py')
    spec=importlib.util.spec_from_file_location('consolidation',code)
    mod=importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    plan=json.loads((run/'plan.json').read_text(encoding='utf-8'))
    report={'optimizationEnabled':not __debug__,'tests':[]}

    def rejected(label,expected):
        try:
            mod.replay_live(run,file,plan,rehearsal=True)
        except RuntimeError as e:
            mod.require(expected in str(e),(label,str(e)))
            report['tests'].append({'name':label,'passed':True,'rejection':str(e)})
        else:
            raise RuntimeError('Unsafe replay accepted: '+label)

    with sqlite3.connect(file) as con:
        original=con.execute('SELECT canonical_title FROM movie WHERE id=1').fetchone()[0]
        con.execute('UPDATE movie SET canonical_title=? WHERE id=1',(original+' [concurrent edit]',))
    rejected('concurrent_original_value','Original value lost/changed: movie')
    with sqlite3.connect(file) as con:
        mod.require(con.execute('SELECT canonical_title FROM movie WHERE id=1').fetchone()[0]==original+' [concurrent edit]','Concurrent edit overwritten')
        mod.require(con.execute("SELECT type FROM sqlite_master WHERE name='external_match'").fetchone()[0]=='table','DDL happened before concurrent-data rejection')
        con.execute('UPDATE movie SET canonical_title=? WHERE id=1',(original,))
        con.execute('CREATE TABLE concurrent_probe(id INTEGER PRIMARY KEY,note TEXT)')
        con.execute("INSERT INTO concurrent_probe VALUES(1,'preserve me')")
    rejected('concurrent_schema','Concurrent schema change')
    with sqlite3.connect(file) as con:
        mod.require(con.execute('SELECT note FROM concurrent_probe').fetchone()[0]=='preserve me','Concurrent table lost')
        con.execute('DROP TABLE concurrent_probe')

    real_connect=mod.connect
    class AbortCommit(sqlite3.Connection):
        def commit(self):
            if self.in_transaction:
                raise RuntimeError('FORCED_BEFORE_COMMIT')
            return super().commit()

    def fail_commit(path,readonly=False):
        mod.require(Path(path).resolve()==file,'Rollback test attempted another target')
        con=sqlite3.connect(file.resolve().as_uri()+'?mode=rw',uri=True,factory=AbortCommit)
        con.row_factory=sqlite3.Row
        con.execute('PRAGMA foreign_keys=ON')
        return con

    mod.connect=fail_commit
    rejected('rollback_after_complete_replay','FORCED_BEFORE_COMMIT')
    mod.connect=real_connect
    with mod.connect(file,True) as con:
        mod.attach(con,run/'collections-before.db','baseline')
        mod.require(mod.schema_contract(con)==mod.schema_contract(con,'baseline'),'Rollback did not restore schema')
        mod.assert_preserved(con)
        for name in ('external_match','movie_primary_title'):
            for schema,other in (('main','baseline'),('baseline','main')):
                mod.require(con.execute(f'SELECT * FROM {schema}.{name} EXCEPT SELECT * FROM {other}.{name} LIMIT 1').fetchone() is None,'Rollback changed '+name)
    report['passed']=True
    report['scriptSha256']=mod.sha(code)
    report['testScriptSha256']=mod.sha(__file__)
    report['planSha256']=mod.sha(run/'plan.json')
    mod.write(run/'negative-tests.json',report)
    print(json.dumps(report),flush=True)


if __name__=='__main__':
    main()
