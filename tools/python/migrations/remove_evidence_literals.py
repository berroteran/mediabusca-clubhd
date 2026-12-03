"""Remove the explicitly retired literal audit, preserving all other stored data.

Uses the tested backup/pilot/exclusive replay engine. Never replaces live with a
pilot. Original source snapshots and historical merge variants remain intact.
"""
import argparse
from contextlib import closing
from pathlib import Path
import re

from tools.python.migrations import normalize_evidence as base
from tools.python.common import evidence_storage as storage

require, quote = base.require, base.quote


def migrate(c):
    require(c.in_transaction, 'Caller-owned transaction required')
    require(storage.retains_literals(c) and storage.normalized(c), 'Expected normalized literal storage')
    for (table,) in c.execute("SELECT name FROM sqlite_master WHERE type='table'").fetchall():
        for fk in c.execute(f'PRAGMA foreign_key_list({quote(table)})'):
            require(fk[2] != 'enrichment_literal' or table == 'enrichment_evidence_record', ('Unexpected literal FK', table))
            require(fk[2] != 'enrichment_evidence_record' or table == 'movie_merge_evidence_variant', ('Unexpected evidence FK', table))
    allowed = {'enrichment_evidence', 'enrichment_evidence_insert', 'enrichment_evidence_update', 'enrichment_evidence_delete'}
    for kind, name, _, sql in base.schema(c):
        if kind in ('view', 'trigger') and sql and re.search(r'\benrichment_(?:literal|evidence_record)\b', sql):
            require(name in allowed, ('Unsupported evidence dependency', name))
    variant = c.execute("SELECT sql FROM sqlite_master WHERE name='movie_merge_evidence_variant' AND type='table'").fetchone()
    indexes = []
    if variant:
        indexes = [r[0] for r in c.execute("SELECT sql FROM sqlite_master WHERE tbl_name='movie_merge_evidence_variant' AND type='index' AND sql IS NOT NULL")]
        c.execute('CREATE TEMP TABLE retained_evidence_variants AS SELECT * FROM movie_merge_evidence_variant')
        c.execute('DROP TABLE movie_merge_evidence_variant')
    for name in ('enrichment_evidence_insert', 'enrichment_evidence_update', 'enrichment_evidence_delete'):
        c.execute('DROP TRIGGER '+quote(name))
    c.execute('DROP VIEW enrichment_evidence')
    statement = next(s for s in storage.statements() if re.search(r'CREATE TABLE IF NOT EXISTS enrichment_evidence_record\b', s))
    c.execute(statement.replace('enrichment_evidence_record(', '_evidence_without_literals(', 1))
    columns = 'id,fact_kind,fact_id,snapshot_id,source_path,transformation_id'
    c.execute(f'INSERT INTO _evidence_without_literals({columns}) SELECT {columns} FROM enrichment_evidence_record')
    c.execute('DROP TABLE enrichment_evidence_record')
    c.execute('ALTER TABLE _evidence_without_literals RENAME TO enrichment_evidence_record')
    c.execute('DROP TABLE enrichment_literal')
    if variant:
        sql, changed = re.subn(r'\bliteral_json\s+TEXT\s+NOT\s+NULL\b', 'literal_json TEXT', variant[0], count=1, flags=re.I)
        require(changed == 1, 'Unexpected historical variant schema')
        c.execute(sql)
        c.execute('INSERT INTO movie_merge_evidence_variant SELECT * FROM temp.retained_evidence_variants')
        c.execute('DROP TABLE temp.retained_evidence_variants')
        for index in indexes:
            c.execute(index)
    for statement in storage.statements():
        c.execute(statement)


def verify(c):
    counts = base.verify_rows(c, exclude_tables=('enrichment_literal',),
                              excluded_columns={'enrichment_evidence_record': ('literal_id',)})
    require(not c.execute("SELECT 1 FROM sqlite_master WHERE name='enrichment_literal'").fetchone(), 'Literal table remains')
    require('literal_id' not in [r[1] for r in c.execute('PRAGMA table_info(enrichment_evidence_record)')], 'Literal FK remains')
    require(not c.execute('SELECT 1 FROM enrichment_evidence WHERE literal_json IS NOT NULL LIMIT 1').fetchone(), 'Unexpected retained literal')
    require(c.execute('SELECT count(*) FROM enrichment_evidence').fetchone()[0] == counts['enrichment_evidence_record'], 'Evidence view lost rows')
    changed = {'enrichment_literal', 'enrichment_literal_digest', 'enrichment_evidence_record', 'movie_merge_evidence_variant',
               'enrichment_evidence', 'enrichment_evidence_fact', 'enrichment_evidence_snapshot',
               'enrichment_evidence_insert', 'enrichment_evidence_update', 'enrichment_evidence_delete'}
    new = base.schema(c)
    for row in base.schema(c, 'baseline'):
        if row[1] not in changed:
            require(row in new, ('Unrelated schema changed', row[1]))
        elif row[1] == 'movie_merge_evidence_variant':
            expected = re.sub(r'\bliteral_json\s+TEXT\s+NOT\s+NULL\b', 'literal_json TEXT', row[3], count=1, flags=re.I)
            require(expected == next(r[3] for r in new if r[1] == row[1]), 'Unexpected historical schema change')
    for source, target in [('baseline', 'main'), ('main', 'baseline')]:
        if c.execute("SELECT 1 FROM baseline.sqlite_master WHERE name='personal_link_availability'").fetchone():
            require(not c.execute(f'SELECT * FROM {source}.personal_link_availability EXCEPT SELECT * FROM {target}.personal_link_availability LIMIT 1').fetchone(), 'Personal availability changed')
    foreign = c.execute('PRAGMA main.foreign_key_check').fetchall()
    require(not foreign, ('Foreign key errors', foreign[:10]))
    integrity = c.execute('PRAGMA main.integrity_check').fetchall()
    require(integrity == [('ok',)], ('Integrity failed', integrity[:10]))
    return {'passed': True, 'literalAuditAvailable': False, 'originalTablesCompared': len(counts),
            'originalRows': counts, 'evidenceRows': counts['enrichment_evidence_record'],
            'personalAvailabilityExact': True, 'integrityCheck': 'ok', 'foreignKeyErrors': 0}


def code_hashes():
    return {'migrationSha256': base.sha(__file__), 'replayEngineSha256': base.sha(base.__file__),
            'schemaSha256': base.sha(storage.SCHEMA), 'storageSha256': base.sha(storage.__file__)}


def rehearse(baseline, pilot, report):
    return base.rehearse(baseline, pilot, report, migrate, verify, code_hashes)


def replay(database, baseline, gate, report):
    return base.replay(database, baseline, gate, report, migrate, verify, code_hashes)


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('mode', choices=['rehearse', 'replay', 'verify'])
    p.add_argument('--database', type=Path, default=base.ROOT/'data/Club HD 2026.sqlite')
    p.add_argument('--baseline', type=Path, required=True)
    p.add_argument('--pilot', type=Path)
    p.add_argument('--pilot-report', type=Path)
    p.add_argument('--report', type=Path, required=True)
    a = p.parse_args()
    if a.mode == 'rehearse':
        require(a.pilot is not None, 'Missing --pilot')
        result = rehearse(a.baseline.resolve(), a.pilot.resolve(), a.report.resolve())
    elif a.mode == 'replay':
        require(a.pilot_report is not None, 'Missing --pilot-report')
        result = replay(a.database.resolve(), a.baseline.resolve(), a.pilot_report.resolve(), a.report.resolve())
    else:
        with closing(base.connect(a.database, True)) as c:
            base.attach(c, a.baseline)
            result = verify(c)
        base.write(a.report, result)
    print({k: v for k, v in result.items() if k != 'originalRows'}, flush=True)


if __name__ == '__main__':
    raise SystemExit('Herramienta histórica retirada. Use Actualizar-Datos.bat y python -m tools.python.catalog.export_embedded_catalog; no se cambiará el esquema.')
