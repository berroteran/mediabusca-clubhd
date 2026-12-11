"""Regression tests for catalog initialization and publication."""
import sqlite3
import tempfile
from contextlib import ExitStack, closing
from pathlib import Path
import unittest
from unittest.mock import patch

from tools.python.catalog import catalog_work as work
from tools.python.catalog.export_embedded_catalog import build_export, read_embedded, read_embedded_with_pending_index
from tools.python.common.paths import ROOT
from tools.python.common.single_database import LINK_AUDIT_FIELDS


class BootstrapCatalogTest(unittest.TestCase):
    def setUp(self):
        context = self.enterContext(ExitStack())
        home = Path(context.enter_context(tempfile.TemporaryDirectory()))
        self.database = home / 'data' / 'Club-HD 2026.sqlite'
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
            description = db.execute("SELECT description FROM column_descriptions "
                                     "WHERE table_name='links' AND column_name='check_1'").fetchone()[0]
            self.assertIn('año exacto', description)

    def test_rename_published_preserves_sqlite_bytes_and_updates_metadata(self):
        legacy = self.database.with_name('Club HD 2026.sqlite')
        legacy.parent.mkdir()
        legacy.write_bytes(self.seed.read_bytes())
        before = legacy.read_bytes()

        metadata = work.publish(self.intermediate, rename_only=True)

        self.assertEqual(metadata['name'], 'Catalogo Club-HD')
        self.assertEqual(metadata['fileName'], 'Club-HD 2026.sqlite')
        self.assertEqual(self.database.read_bytes(), before)
        self.assertEqual(read_embedded(self.asset), before)
        self.assertEqual(legacy.read_bytes(), before)
        self.assertFalse(self.intermediate.exists())

    def test_publication_refreshes_pending_imdb_index_from_movie_links(self):
        work.bootstrap(self.intermediate, seed=self.seed)
        with closing(sqlite3.connect(self.intermediate)) as db, db:
            columns = {row[1] for row in db.execute('PRAGMA table_info(links)')}
            for name, declaration in LINK_AUDIT_FIELDS.items():
                if name not in columns:
                    db.execute(f'ALTER TABLE links ADD COLUMN {name} {declaration}')
            db.executemany("""INSERT INTO links(id,link,extracted_title,release_year,content_type,is_pack,imdb_id)
                               VALUES(?,?,?,?,?,?,?)""", [
                (1, 'variant', 'Película - A', 2000, 'MOVIE', 0, None),
                (2, 'corroborated', 'Pelicula A', 2000, 'MOVIE', 0, None),
                (3, 'other-film', 'Película A', 2001, 'MOVIE', 0, 'invalid'),
                (4, 'series', 'Película A', 2001, 'SERIES', 0, 'tt1234567'),
                (5, 'pack', 'Colección', 2000, 'MOVIE', 1, None),
            ])
            db.execute("UPDATE links SET forum_imdb_id='tt1234567' WHERE id=2")
            db.execute('UPDATE links SET check_1=1 WHERE id=2')
        work.publish(self.intermediate)
        data, index = read_embedded_with_pending_index(self.asset)
        self.assertEqual(data, self.database.read_bytes())
        self.assertEqual(index, [
            dict(linkId=1, groupId=1, corroboratedVariant=True),
            dict(linkId=3, groupId=3, corroboratedVariant=False),
        ])

        with closing(sqlite3.connect(self.intermediate)) as db, db:
            db.execute("UPDATE links SET imdb_id='tt1234567' WHERE id=1")
            db.execute("UPDATE links SET content_type='SERIES' WHERE id=3")
            db.execute("""INSERT INTO links(id,link,extracted_title,release_year,content_type)
                          VALUES(6,'new','Película nueva',2001,'MOVIE')""")
        work.publish(self.intermediate)
        data, index = read_embedded_with_pending_index(self.asset)
        self.assertEqual(data, self.database.read_bytes())
        self.assertEqual(index, [dict(linkId=6, groupId=6, corroboratedVariant=False)])

    def publish_with_asset_failure(self):
        copy = work.shutil.copyfileobj
        failed = False

        def fail_in_asset(source, destination, *args, **kwargs):
            nonlocal failed
            if Path(destination.name) == self.asset and not failed:
                failed = True
                destination.write(b'partial')
                raise OSError('simulated failure')
            return copy(source, destination, *args, **kwargs)

        with patch.object(work.shutil, 'copyfileobj', side_effect=fail_in_asset):
            with self.assertRaisesRegex(OSError, 'simulated failure'):
                work.publish(self.intermediate)

    def test_first_publication_restores_blob_and_removes_new_projection_on_failure(self):
        work.bootstrap(self.intermediate, seed=self.seed)
        self.publish_with_asset_failure()
        self.assertFalse(self.database.exists())
        self.assertEqual(self.asset.read_text(encoding='ascii'), self.export)

    def test_republication_restores_existing_projection_and_embedded_catalog_on_failure(self):
        work.bootstrap(self.intermediate, seed=self.seed)
        work.publish(self.intermediate)
        original_database = self.database.read_bytes()
        original_asset = self.asset.read_bytes()

        with closing(sqlite3.connect(self.intermediate)) as db, db:
            db.execute("UPDATE movie SET canonical_title='Updated' WHERE id=1")

        self.publish_with_asset_failure()

        self.assertEqual(self.database.read_bytes(), original_database)
        self.assertEqual(self.asset.read_bytes(), original_asset)
        with closing(sqlite3.connect(self.intermediate)) as db:
            self.assertEqual(db.execute('SELECT canonical_title FROM movie WHERE id=1').fetchone(), ('Updated',))
