"""Retire captured sources and evidence references; preserve structured catalog."""
import argparse
from contextlib import closing
from pathlib import Path
import re
from tools.python.migrations import normalize_evidence as base
from tools.python.common import evidence_storage as storage

REMOVED = ('enrichment_snapshot', 'enrichment_evidence_record')
VIEWS = ('enrichment_evidence',)
TRIGGERS = ('enrichment_evidence_insert', 'enrichment_evidence_update', 'enrichment_evidence_delete')


def historical_schema(sql):
    for table in REMOVED:
        sql = re.sub(r'\s+REFERENCES\s+'+table+r'\s*\(\s*id\s*\)', '', sql, flags=re.I)
    return sql


def migrate(c):
    base.require(c.in_transaction, 'Caller-owned transaction required')
    base.require(storage.has_source_audit(c), 'Expected retained captured sources')
    for (table,) in c.execute("SELECT name FROM sqlite_master WHERE type='table'").fetchall():
        for fk in c.execute(f'PRAGMA foreign_key_list({base.quote(table)})'):
            if fk[2] in REMOVED:
                base.require(table in ('enrichment_evidence_record', 'movie_merge_evidence_variant'), ('Unsupported source FK', table))
    for kind, name, _, sql in base.schema(c):
        if kind in ('view', 'trigger') and sql and re.search(r'\benrichment_(?:snapshot|evidence_record|evidence)\b', sql):
            base.require(name in VIEWS+TRIGGERS, ('Unsupported source dependency', name))
    variant = c.execute("SELECT sql FROM sqlite_master WHERE type='table' AND name='movie_merge_evidence_variant'").fetchone()
    indexes = []
    if variant:
        indexes = [r[0] for r in c.execute("SELECT sql FROM sqlite_master WHERE tbl_name='movie_merge_evidence_variant' AND type='index' AND sql IS NOT NULL")]
        c.execute('CREATE TEMP TABLE retained_source_variants AS SELECT * FROM movie_merge_evidence_variant')
        c.execute('DROP TABLE movie_merge_evidence_variant')
    for name in TRIGGERS:
        c.execute('DROP TRIGGER '+base.quote(name))
    c.execute('DROP VIEW enrichment_evidence')
    c.execute('DROP TABLE enrichment_evidence_record')
    c.execute('DROP TABLE enrichment_snapshot')
    if variant:
        c.execute(historical_schema(variant[0]))
        c.execute('INSERT INTO movie_merge_evidence_variant SELECT * FROM temp.retained_source_variants')
        c.execute('DROP TABLE temp.retained_source_variants')
        for index in indexes:
            c.execute(index)


def verify(c):
    counts = base.verify_rows(c, exclude_tables=REMOVED)
    new = base.schema(c)
    removed_objects = set(REMOVED+VIEWS+TRIGGERS+('enrichment_evidence_fact','enrichment_evidence_snapshot'))
    base.require(not any(r[1] in removed_objects for r in new), 'Retired source objects remain')
    for row in base.schema(c, 'baseline'):
        if row[1] in removed_objects:
            continue
        if row[1] == 'movie_merge_evidence_variant':
            base.require(historical_schema(row[3]) == next(r[3] for r in new if r[1] == row[1]), 'Historical schema changed unexpectedly')
        else:
            base.require(row in new, ('Unrelated schema changed', row[1]))
    for _, name, _, sql in new:
        base.require(not sql or not re.search(r'\benrichment_(?:snapshot|evidence_record|evidence)\b', sql), ('Dangling SQL dependency', name))
    availability = c.execute("SELECT 1 FROM baseline.sqlite_master WHERE name='personal_link_availability'").fetchone() is not None
    if availability:
        for a,b in [('main','baseline'),('baseline','main')]:
            base.require(not c.execute(f'SELECT * FROM {a}.personal_link_availability EXCEPT SELECT * FROM {b}.personal_link_availability LIMIT 1').fetchone(), 'Personal availability changed')
    foreign = c.execute('PRAGMA main.foreign_key_check').fetchall()
    base.require(not foreign, ('Foreign key errors', foreign[:10]))
    integrity = c.execute('PRAGMA main.integrity_check').fetchall()
    base.require(integrity == [('ok',)], ('Integrity failed', integrity[:10]))
    return {'passed': True, 'sourceAuditAvailable': False, 'literalAuditAvailable': False,
            'originalTablesCompared': len(counts), 'originalRows': counts,
            'personalAvailabilityExact': True if availability else None,
            'foreignKeyErrors': 0, 'integrityCheck': 'ok'}


def code_hashes():
    return {'migrationSha256': base.sha(__file__), 'replayEngineSha256': base.sha(base.__file__),
            'storageSha256': base.sha(storage.__file__)}


def rehearse(baseline, pilot, report):
    return base.rehearse(baseline,pilot,report,migrate,verify,code_hashes)


def replay(database,baseline,gate,report):
    return base.replay(database,baseline,gate,report,migrate,verify,code_hashes)


def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('mode',choices=['rehearse','replay','verify'])
    p.add_argument('--database',type=Path,default=base.ROOT/'data/Club HD 2026.sqlite')
    p.add_argument('--baseline',type=Path,required=True)
    p.add_argument('--pilot',type=Path)
    p.add_argument('--pilot-report',type=Path)
    p.add_argument('--report',type=Path,required=True)
    a=p.parse_args()
    if a.mode=='rehearse':
        base.require(a.pilot is not None,'Missing --pilot')
        result=rehearse(a.baseline.resolve(),a.pilot.resolve(),a.report.resolve())
    elif a.mode=='replay':
        base.require(a.pilot_report is not None,'Missing --pilot-report')
        result=replay(a.database.resolve(),a.baseline.resolve(),a.pilot_report.resolve(),a.report.resolve())
    else:
        with closing(base.connect(a.database,True)) as c:
            base.attach(c,a.baseline);result=verify(c)
        base.write(a.report,result)
    print({k:v for k,v in result.items() if k!='originalRows'},flush=True)


if __name__ == '__main__':
    raise SystemExit('Herramienta histórica retirada. Use Actualizar-Datos.bat y python -m tools.python.catalog.export_embedded_catalog; no se cambiará el esquema.')
