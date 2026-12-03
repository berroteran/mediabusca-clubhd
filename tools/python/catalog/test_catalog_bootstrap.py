"""Regression tests for the initial maintenance catalog and first publication."""
import sqlite3
import tempfile
from contextlib import ExitStack, closing
from pathlib import Path
import unittest
from unittest.mock import patch

from tools.python.catalog import catalog_work as work
from tools.python.catalog.export_embedded_catalog import build_export, read_embedded
from tools.python.common.paths import ROOT


class BootstrapCatalogTest(unittest.TestCase):
    def setUp(self):
        context = self.enterContext(ExitStack())
        home = Path(context.enter_context(tempfile.TemporaryDirectory()))
        self.database = home / 'data' / 'Club HD 2026.sqlite'
        self.asset = home / 'shared' / 'catalog-embedded.js'
        self.intermediate = home / 'private' / 'identity-work.sqlite'
        self.asset.parent.mkdir()
        self.seed = home / 'seed.sqlite'
        with closing(sqlite3.connect(self.seed)) as db, db:
            db.executescript((ROOT / 'docs/SCHEMA_CURRENT.sql').read_text(encoding='utf-8'))
            db.execute("INSERT INTO movie(id,canonical_title,release_label,release_year) VALUES(1,'Seed','2000',2000)")
            award = (1,'Fixture','Category','WIN',2001,'Gala','[]','Fixture',None)
            db.executemany('INSERT INTO movie_award VALUES(?,?,?,?,?,?,?,?,?)', [award, award])
        self.export, _ = build_export(self.seed)
        self.asset.write_text(self.export, encoding='ascii')
        context.enter_context(patch.object(work, 'DATABASE', self.database))
        context.enter_context(patch.object(work, 'EMBEDDED', self.asset))
        context.enter_context(patch.object(work, 'scratch_root', return_value=home))

    def test_initialize_from_embedded_preserves_rows_and_requires_explicit_publish(self):
        work.bootstrap(self.intermediate)
        self.assertFalse(self.database.exists())
        self.assertEqual(self.asset.read_text(encoding='ascii'), self.export)
        before = self.intermediate.read_bytes()
        with self.assertRaises(FileExistsError):
            work.bootstrap(self.intermediate)
        self.assertEqual(self.intermediate.read_bytes(), before)
        with closing(sqlite3.connect(self.intermediate)) as db, db:
            work.validate_work_schema(db)
            self.assertEqual(db.execute('SELECT count(DISTINCT event_key) FROM movie_award').fetchone()[0], 2)
            db.execute("INSERT INTO work_item(work_key,source_json,fingerprint,status,updated_at) "
                       "VALUES('test','{}','test','REVIEW','now')")
        work.publish(self.intermediate)
        self.assertEqual(read_embedded(self.asset), self.database.read_bytes())
        with closing(sqlite3.connect(self.database)) as db:
            self.assertEqual(db.execute('SELECT count(*) FROM movie_award').fetchone()[0], 2)
            self.assertIsNone(db.execute("SELECT name FROM sqlite_schema WHERE name='work_item'").fetchone())

    def test_first_publication_restores_blob_and_removes_new_projection_on_failure(self):
        work.bootstrap(self.intermediate, seed=self.seed)
        copy = work.shutil.copyfileobj

        def fail_in_asset(source, destination, *args, **kwargs):
            if Path(destination.name) == self.asset and not getattr(fail_in_asset, 'failed', False):
                fail_in_asset.failed = True
                destination.write(b'partial')
                raise OSError('simulated failure')
            return copy(source, destination, *args, **kwargs)

        with patch.object(work.shutil, 'copyfileobj', side_effect=fail_in_asset):
            with self.assertRaisesRegex(OSError, 'simulated failure'):
                work.publish(self.intermediate)
        self.assertFalse(self.database.exists())
        self.assertEqual(self.asset.read_text(encoding='ascii'), self.export)
