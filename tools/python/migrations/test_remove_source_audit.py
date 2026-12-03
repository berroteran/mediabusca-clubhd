"""Retired-source capabilities, history preservation and transactional replay."""
from contextlib import closing
import importlib.util
from pathlib import Path
import sqlite3
import unittest
from tools.python.migrations import normalize_evidence as base
from tools.python.migrations import remove_source_audit as removal
from tools.python.common import evidence_storage as storage
from tools.python.identity import deduplicate_catalog as merge
from tools.python.migrations import test_remove_evidence_literals as previous


class RemoveSourceAuditTest(unittest.TestCase):
    def setUp(self):
        self.fixture=previous.RemoveEvidenceLiteralsTest();self.fixture.setUp()
        c=self.fixture.migrated();c.commit();c.close()
        self.baseline=self.fixture.pilot;self.root=self.fixture.root
        self.pilot=self.root/'without-sources.sqlite'

    def tearDown(self):self.fixture.tearDown()

    def migrated(self):
        with closing(base.connect(self.baseline,True)) as a,closing(sqlite3.connect(self.pilot)) as b:a.backup(b)
        c=base.connect(self.pilot);base.attach(c,self.baseline);c.execute('BEGIN IMMEDIATE');removal.migrate(c)
        return c

    def test_retained_data_history_and_foreign_keys(self):
        with closing(self.migrated()) as c:
            result=removal.verify(c);self.assertFalse(result['sourceAuditAvailable'])
            self.assertEqual('{"different":true}',c.execute('SELECT literal_json FROM movie_merge_evidence_variant').fetchone()[0])
            self.assertEqual(['movie_merge_run'],[r[2] for r in c.execute('PRAGMA foreign_key_list(movie_merge_evidence_variant)')])
            self.assertEqual('Lo tengo',c.execute('SELECT txt FROM untouched WHERE id=1').fetchone()[0])
            merge.rewrite_evidence(c,'CREDIT',{1:1},'test')
            with self.assertRaisesRegex(storage.SourceAuditUnavailable,'CAPTURED_SOURCES_REMOVED'):merge.snapshot_payload(c,1)
            c.rollback()

    def test_missing_source_capability_is_rejected_not_reported_empty(self):
        with closing(self.migrated()) as c:
            c.commit()
            self.assertFalse(storage.has_source_audit(c))
            with self.assertRaisesRegex(storage.SourceAuditUnavailable,'CAPTURED_SOURCES_REMOVED'):storage.require_source_audit(c)
            with self.assertRaises(sqlite3.OperationalError):c.execute("SELECT evidence_source_json(1,'/')").fetchone()
        path=Path(__file__).with_name('normalization_candidates.py')
        spec=importlib.util.spec_from_file_location('retired_candidate_test',path);module=importlib.util.module_from_spec(spec);spec.loader.exec_module(module)
        with self.assertRaisesRegex(storage.SourceAuditUnavailable,'CAPTURED_SOURCES_REMOVED'):module.candidates(self.pilot)

    def test_rollback_restores_complete_original(self):
        with closing(self.migrated()) as c:
            c.rollback();self.assertEqual(base.schema(c,'baseline'),base.schema(c));base.verify_rows(c)

    def test_replay_success_and_concurrency_rejection(self):
        gate=self.root/'gate.json';removal.rehearse(self.baseline,self.pilot,gate)
        live=self.root/'live.sqlite'
        with closing(base.connect(self.baseline,True)) as a,closing(sqlite3.connect(live)) as b:a.backup(b)
        with closing(base.connect(live)) as c:c.execute("UPDATE untouched SET txt='retain edit' WHERE id=1")
        with self.assertRaisesRegex(RuntimeError,'Original value changed'):removal.replay(live,self.baseline,gate,self.root/'live.json')
        with closing(base.connect(live)) as c:
            self.assertEqual('retain edit',c.execute('SELECT txt FROM untouched WHERE id=1').fetchone()[0]);c.execute("UPDATE untouched SET txt='Lo tengo' WHERE id=1")
        result=removal.replay(live,self.baseline,gate,self.root/'live.json')
        self.assertTrue(result['passed']);self.assertTrue(result['compacted']);self.assertLess(result['afterBytes'],result['beforeBytes'])


if __name__=='__main__':unittest.main()
