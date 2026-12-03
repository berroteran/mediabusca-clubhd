"""Preservation and writer contracts after the authorized literal removal."""
from contextlib import closing
import gzip
import hashlib
import json
from pathlib import Path
import sqlite3
import unittest

from tools.python.migrations import normalize_evidence as base
from tools.python.migrations import remove_evidence_literals as removal
from tools.python.common import evidence_storage as storage
from tools.python.identity import deduplicate_catalog as merge
from tools.python.migrations import test_evidence_storage as legacy_tests


class RemoveEvidenceLiteralsTest(unittest.TestCase):
    def setUp(self):
        self.fixture = legacy_tests.EvidenceStorageTest()
        self.fixture.setUp()
        self.root = self.fixture.root
        statement = {'qualifiers': {'P4633': [{'datavalue': {'value': 'role ñ'}}]}}
        payload = {'a': {'name': 'ñ 🎬'}, 'b': {'name': 'ñ 🎬'}, 'large': 'z'*65536,
                   'claims': {'P161': [statement]}, 'null': None, 'a/b': {'~': [1, 2]}}
        raw = json.dumps(payload, ensure_ascii=False).encode()
        with closing(base.connect(self.fixture.baseline)) as c:
            c.execute('ALTER TABLE enrichment_snapshot ADD COLUMN sha256 TEXT')
            c.execute('ALTER TABLE enrichment_snapshot ADD COLUMN payload_gzip BLOB')
            c.execute('UPDATE enrichment_snapshot SET sha256=?,payload_gzip=?', (hashlib.sha256(raw).hexdigest(), gzip.compress(raw)))
            c.execute('INSERT INTO enrichment_evidence VALUES(?,?,?,?,?,?,?)', (100, 'CREDIT', 100, 1, '/large', json.dumps(payload['large']), 'same'))
            c.execute('INSERT INTO enrichment_evidence VALUES(?,?,?,?,?,?,?)', (101, 'CREDIT', 101, 1, '/claims/P161/0', json.dumps(statement), 'same'))
        c = self.fixture.migrated()
        c.commit()
        c.close()
        self.baseline = self.fixture.pilot
        self.pilot = self.root / 'compact.sqlite'

    def tearDown(self):
        self.fixture.tearDown()

    def migrated(self):
        with closing(base.connect(self.baseline, True)) as a, closing(sqlite3.connect(self.pilot)) as b:
            a.backup(b)
        c = base.connect(self.pilot)
        base.attach(c, self.baseline)
        c.execute('BEGIN IMMEDIATE')
        removal.migrate(c)
        return c

    def test_preserves_all_retained_values_and_historical_literals(self):
        with closing(self.migrated()) as c:
            result = removal.verify(c)
            self.assertFalse(result['literalAuditAvailable'])
            self.assertEqual(7, result['evidenceRows'])
            self.assertEqual('{"different":true}', c.execute('SELECT literal_json FROM movie_merge_evidence_variant').fetchone()[0])
            self.assertEqual(0, c.execute('SELECT count(*) FROM enrichment_evidence WHERE literal_json IS NOT NULL').fetchone()[0])
            c.rollback()

    def test_legacy_and_new_writes_do_not_recreate_literals(self):
        with closing(self.migrated()) as c:
            c.execute("INSERT INTO enrichment_evidence VALUES(200,'CREDIT',200,1,'/a','discard this JSON','same')")
            c.execute("INSERT INTO enrichment_evidence(fact_kind,fact_id,snapshot_id,source_path,transformation) VALUES('CREDIT',201,1,'/a','same')")
            c.execute("UPDATE enrichment_evidence SET literal_json='discard update' WHERE id=200")
            c.execute("INSERT OR IGNORE INTO enrichment_evidence VALUES(200,'CREDIT',200,1,'/a','ignored','ignored transform')")
            self.assertIsNone(c.execute('SELECT literal_json FROM enrichment_evidence WHERE id=200').fetchone()[0])
            self.assertFalse(storage.retains_literals(c))
            self.assertFalse(c.execute("SELECT 1 FROM enrichment_transformation WHERE value='ignored transform'").fetchone())
            with self.assertRaises(sqlite3.IntegrityError):
                c.execute("INSERT INTO enrichment_evidence VALUES(202,'CREDIT',202,999,'/a',NULL,'same')")
            c.execute("INSERT INTO movie_merge_evidence_variant VALUES('test',1000,11,1,'/a',NULL,'new interpretation')")
            c.row_factory = sqlite3.Row
            row = dict(c.execute('SELECT * FROM enrichment_evidence WHERE id=11').fetchone())
            merge.validate_literal(c, row)
            c.rollback()

    def test_source_reconstruction_handles_qualifiers_escaping_null_and_missing(self):
        with closing(self.migrated()) as c:
            old = c.execute('SELECT literal_json FROM baseline.enrichment_evidence WHERE id=101').fetchone()[0]
            rebuilt = c.execute("SELECT evidence_source_json(1,'/claims/P161/0')").fetchone()[0]
            self.assertEqual(json.loads(old), json.loads(rebuilt))
            self.assertEqual('2', c.execute("SELECT evidence_source_json(1,'/a~1b/~0/1')").fetchone()[0])
            self.assertEqual('null', c.execute("SELECT evidence_source_json(1,'/null')").fetchone()[0])
            self.assertIn('claims', json.loads(c.execute("SELECT evidence_source_json(1,'/')").fetchone()[0]))
            with self.assertRaises(sqlite3.OperationalError):
                c.execute("SELECT evidence_source_json(1,'/missing')").fetchone()
            c.rollback()

    def test_plain_sqlite_writer_needs_no_custom_function(self):
        with closing(self.migrated()) as c:
            c.commit()
        with closing(sqlite3.connect(self.pilot)) as c:
            c.execute('PRAGMA foreign_keys=ON')
            c.execute("INSERT INTO enrichment_evidence VALUES(200,'CREDIT',200,1,'/a',NULL,'same')")
            self.assertIsNone(c.execute('SELECT literal_json FROM enrichment_evidence WHERE id=200').fetchone()[0])
            c.rollback()

    def test_rollback_restores_original_data_and_schema(self):
        with closing(self.migrated()) as c:
            c.rollback()
            self.assertEqual(base.schema(c, 'baseline'), base.schema(c))
            base.verify_rows(c)

    def test_replay_success_and_concurrent_edit_rejection(self):
        gate = self.root / 'gate.json'
        removal.rehearse(self.baseline, self.pilot, gate)
        live = self.root / 'live.sqlite'
        with closing(base.connect(self.baseline, True)) as a, closing(sqlite3.connect(live)) as b:
            a.backup(b)
        with closing(base.connect(live)) as c:
            c.execute("UPDATE untouched SET txt='keep concurrent edit' WHERE id=1")
        with self.assertRaisesRegex(RuntimeError, 'Original value changed'):
            removal.replay(live, self.baseline, gate, self.root/'live.json')
        with closing(base.connect(live)) as c:
            self.assertEqual('keep concurrent edit', c.execute('SELECT txt FROM untouched WHERE id=1').fetchone()[0])
            c.execute("UPDATE untouched SET txt='Lo tengo' WHERE id=1")
        result = removal.replay(live, self.baseline, gate, self.root/'live.json')
        self.assertTrue(result['passed'])
        self.assertTrue(result['normalizationCommitted'])
        self.assertLess(result['afterBytes'], result['beforeBytes'])


if __name__ == '__main__':
    unittest.main()
