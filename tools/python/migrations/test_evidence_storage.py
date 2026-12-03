"""Contracts and failure cases for the lossless evidence migration (small fixtures)."""
from contextlib import closing
import json
from pathlib import Path
import sqlite3
import tempfile
import unittest
from unittest.mock import patch

from tools.python.migrations import normalize_evidence as migration
from tools.python.common import evidence_storage as storage
from tools.python.identity import deduplicate_catalog as merge


class EvidenceStorageTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory(prefix='evidence-test-')
        self.root = Path(self.temporary.name)
        self.baseline = self.root / 'baseline.sqlite'
        self.pilot = self.root / 'pilot.sqlite'
        with closing(sqlite3.connect(self.baseline)) as c:
            c.executescript('''
              PRAGMA foreign_keys=ON;
              CREATE TABLE enrichment_snapshot(id INTEGER PRIMARY KEY);
              INSERT INTO enrichment_snapshot VALUES(1),(2);
              CREATE TABLE untouched(id INTEGER PRIMARY KEY,txt TEXT,raw BLOB,amount);
              INSERT INTO untouched VALUES(1,'Lo tengo',X'0001FF',1.0),(2,NULL,X'',42);
              CREATE TABLE enrichment_evidence(id INTEGER PRIMARY KEY,fact_kind TEXT NOT NULL,fact_id INTEGER NOT NULL,snapshot_id INTEGER NOT NULL REFERENCES enrichment_snapshot(id),source_path TEXT NOT NULL,literal_json TEXT NOT NULL,transformation TEXT NOT NULL,UNIQUE(fact_kind,fact_id,snapshot_id,source_path));
              CREATE INDEX enrichment_evidence_fact ON enrichment_evidence(fact_kind,fact_id);
              CREATE INDEX enrichment_evidence_snapshot ON enrichment_evidence(snapshot_id);
              CREATE TABLE movie_merge_run(run_id TEXT PRIMARY KEY);
              INSERT INTO movie_merge_run VALUES('test');
              CREATE TABLE movie_merge_evidence_variant(run_id TEXT NOT NULL REFERENCES movie_merge_run(run_id),original_evidence_id INTEGER NOT NULL,evidence_id INTEGER NOT NULL REFERENCES enrichment_evidence(id),snapshot_id INTEGER NOT NULL REFERENCES enrichment_snapshot(id),source_path TEXT NOT NULL,literal_json TEXT NOT NULL,transformation TEXT NOT NULL,PRIMARY KEY(run_id,original_evidence_id));
            ''')
            rows = [(11, 'CREDIT', 1, 1, '/a', '{"name":"ñ 🎬"}', 'same'),
                    (12, 'CREDIT', 2, 1, '/b', '{"name":"ñ 🎬"}', 'same'),
                    (13, 'AWARD', 3, 2, '/', '', ''),
                    (14, 'AWARD', 4, 2, '/x', '{ "a": 1 }', 'same'),
                    (15, 'AWARD', 5, 2, '/y', '{"a":1}', 'same')]
            c.executemany('INSERT INTO enrichment_evidence VALUES(?,?,?,?,?,?,?)', rows)
            c.execute('INSERT INTO movie_merge_evidence_variant VALUES(?,?,?,?,?,?,?)',
                      ('test', 99, 11, 1, '/original', '{"different":true}', 'historic'))
            c.commit()

    def tearDown(self):
        self.temporary.cleanup()

    def migrated(self, collision=False):
        with closing(migration.connect(self.baseline, True)) as a, closing(sqlite3.connect(self.pilot)) as b:
            a.backup(b)
        c = migration.connect(self.pilot)
        if collision:
            c.create_function('evidence_digest', 1, lambda _: b'collision'[:8], deterministic=True)
        migration.attach(c, self.baseline)
        c.execute('BEGIN IMMEDIATE')
        migration.migrate(c)
        return c

    def expandable_fixture(self):
        # A realistic repeated payload makes physical savings meaningful even
        # after adding normalized tables and indexes to this tiny fixture.
        with closing(sqlite3.connect(self.baseline)) as c:
            c.executemany('INSERT INTO enrichment_evidence VALUES(?,?,?,?,?,?,?)',
                          [(100+i, 'CREDIT', 100+i, 1, '/large', 'x'*4096, 't'*4096) for i in range(100)])
            c.commit()

    def live_copy(self):
        live = self.root / 'live.sqlite'
        with closing(migration.connect(self.baseline, True)) as a, closing(sqlite3.connect(live)) as b:
            a.backup(b)
        return live

    def test_exact_reconstruction_fk_types_and_bytes(self):
        with closing(self.migrated()) as c:
            report = migration.verify(c)
            self.assertEqual(4, report['literalCount'])
            self.assertEqual(2, report['transformationCount'])
            self.assertEqual(5, report['originalRows']['enrichment_evidence'])
            self.assertIn('enrichment_evidence_record', [r[2] for r in c.execute('PRAGMA foreign_key_list(movie_merge_evidence_variant)')])
            c.rollback()

    def test_digest_collision_does_not_merge_different_text(self):
        with closing(self.migrated(collision=True)) as c:
            migration.verify_rows(c)
            self.assertEqual(4, c.execute('SELECT count(*) FROM enrichment_literal').fetchone()[0])
            c.execute("INSERT INTO enrichment_evidence VALUES(20,'CREDIT',8,1,'/new','different','same')")
            self.assertEqual('different', c.execute('SELECT literal_json FROM enrichment_evidence WHERE id=20').fetchone()[0])
            self.assertEqual(5, c.execute('SELECT count(*) FROM enrichment_literal').fetchone()[0])
            c.rollback()

    def test_legacy_inserts_ignore_updates_deletes_and_no_regrowth(self):
        with closing(self.migrated()) as c:
            original = c.execute('SELECT * FROM enrichment_evidence WHERE id=11').fetchone()
            counts = c.execute('SELECT (SELECT count(*) FROM enrichment_literal),(SELECT count(*) FROM enrichment_transformation)').fetchone()
            for _ in range(3):
                c.execute('INSERT OR IGNORE INTO enrichment_evidence VALUES(?,?,?,?,?,?,?)', original)
            c.execute('INSERT OR IGNORE INTO enrichment_evidence VALUES(?,?,?,?,?,?,?)',
                      (90, *original[1:5], 'ignored literal', 'ignored transformation'))
            c.execute('UPDATE OR IGNORE enrichment_evidence SET id=11,literal_json=?,transformation=? WHERE id=12',
                      ('ignored update literal', 'ignored update transformation'))
            self.assertEqual(original, c.execute('SELECT * FROM enrichment_evidence WHERE id=11').fetchone())
            self.assertEqual(counts, c.execute('SELECT (SELECT count(*) FROM enrichment_literal),(SELECT count(*) FROM enrichment_transformation)').fetchone())
            c.execute('INSERT INTO enrichment_evidence(fact_kind,fact_id,snapshot_id,source_path,literal_json,transformation) VALUES(?,?,?,?,?,?)',
                      ('CREDIT', 9, 1, '/auto', original[5], original[6]))
            auto = c.execute("SELECT id FROM enrichment_evidence WHERE source_path='/auto'").fetchone()[0]
            self.assertGreater(auto, 15)
            self.assertEqual(counts, c.execute('SELECT (SELECT count(*) FROM enrichment_literal),(SELECT count(*) FROM enrichment_transformation)').fetchone())
            c.execute('UPDATE enrichment_evidence SET literal_json=?,transformation=? WHERE id=?', ('new ñ', 'new transform', auto))
            self.assertEqual(('new ñ', 'new transform'), c.execute('SELECT literal_json,transformation FROM enrichment_evidence WHERE id=?', (auto,)).fetchone())
            c.row_factory = sqlite3.Row
            row = dict(c.execute('SELECT * FROM enrichment_evidence WHERE id=?', (auto,)).fetchone())
            merge.delete_row(c, 'enrichment_evidence', row)
            with self.assertRaisesRegex(RuntimeError, 'target missing'):
                merge.delete_row(c, 'enrichment_evidence', row)
            with self.assertRaises(sqlite3.IntegrityError):
                c.execute('DELETE FROM enrichment_evidence WHERE id=11')
            with self.assertRaises(sqlite3.IntegrityError):
                c.execute("INSERT INTO enrichment_evidence VALUES(30,'CREDIT',8,999,'/bad','bad','bad')")
            c.rollback()

    def test_failure_rolls_back_original_schema_and_all_rows(self):
        with closing(self.migrated()) as c:
            c.rollback()
            self.assertEqual(migration.schema(c, 'baseline'), migration.schema(c))
            migration.verify_rows(c)

    def test_missing_writer_function_fails_safely(self):
        with closing(self.migrated()) as c:
            c.commit()
        with closing(sqlite3.connect(self.pilot)) as c:
            with self.assertRaisesRegex(sqlite3.OperationalError, 'evidence_digest'):
                c.execute("INSERT INTO enrichment_evidence VALUES(30,'CREDIT',8,1,'/bad','bad','bad')")
            self.assertEqual(5, c.execute('SELECT count(*) FROM enrichment_evidence').fetchone()[0])

    def test_replay_rejects_concurrent_data_and_schema(self):
        self.expandable_fixture()
        report = self.root / 'pilot.json'
        migration.rehearse(self.baseline, self.pilot, report)
        live = self.live_copy()
        with closing(sqlite3.connect(live)) as c:
            c.execute("UPDATE untouched SET txt='concurrent' WHERE id=1")
            c.commit()
        with self.assertRaisesRegex(RuntimeError, 'Original value changed'):
            migration.replay(live, self.baseline, report, self.root / 'live.json')
        with closing(sqlite3.connect(live)) as c:
            self.assertEqual('concurrent', c.execute('SELECT txt FROM untouched WHERE id=1').fetchone()[0])
            c.execute('CREATE TABLE concurrent_schema(id INTEGER PRIMARY KEY)')
            c.commit()
        with self.assertRaisesRegex(RuntimeError, 'Concurrent schema'):
            migration.replay(live, self.baseline, report, self.root / 'live.json')

    def test_successful_replay_and_positive_savings_gate(self):
        self.expandable_fixture()
        report = self.root / 'pilot.json'
        gate = migration.rehearse(self.baseline, self.pilot, report)
        live = self.live_copy()
        bad_gate = dict(gate, afterBytes=gate['beforeBytes'])
        report.write_text(json.dumps(bad_gate), encoding='utf-8')
        with self.assertRaisesRegex(RuntimeError, 'no physical savings'):
            migration.replay(live, self.baseline, report, self.root / 'live.json')
        report.write_text(json.dumps(gate), encoding='utf-8')
        sha = migration.sha
        def hash_after_close(path):
            if Path(path).resolve() == live.resolve():
                # This also catches the lock-byte-page problem on Windows
                # without allocating a >1 GiB database in every unit test.
                with closing(sqlite3.connect(live, timeout=0.1)) as other:
                    other.execute('BEGIN EXCLUSIVE')
                    other.rollback()
            return sha(path)
        with patch.object(migration, 'sha', side_effect=hash_after_close):
            result = migration.replay(live, self.baseline, report, self.root / 'live.json')
        self.assertTrue(result['normalizationCommitted'])
        self.assertTrue(result['compacted'])
        self.assertLess(result['afterBytes'], result['beforeBytes'])
        self.assertEqual(gate['originalRows'], result['originalRows'])

    def test_post_commit_failure_reports_applied_migration(self):
        self.expandable_fixture()
        report = self.root / 'pilot.json'
        migration.rehearse(self.baseline, self.pilot, report)
        live = self.live_copy()
        verify = migration.verify
        calls = []
        def fail_after_commit(c):
            calls.append(True)
            if len(calls) > 1:
                raise RuntimeError('forced post-commit verification failure')
            return verify(c)
        with patch.object(migration, 'verify', side_effect=fail_after_commit):
            with self.assertRaisesRegex(RuntimeError, 'Normalization was committed'):
                migration.replay(live, self.baseline, report, self.root / 'live.json')
        state = json.loads((self.root / 'live.json').read_text(encoding='utf-8'))
        self.assertTrue(state['normalizationCommitted'])
        self.assertFalse(state['passed'])
        with closing(migration.connect(live, True)) as c:
            migration.attach(c, self.baseline)
            migration.verify(c)


if __name__ == '__main__':
    unittest.main()
