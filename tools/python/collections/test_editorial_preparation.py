import contextlib
import hashlib
import io
import json
import os
from pathlib import Path
import shutil
import sqlite3
import tempfile
import unittest
from unittest.mock import patch

from tools.python.collections import prepare_editorial_collections as preparation
from tools.python.catalog.catalog_work import FIELDS, read_artifact, scratch_root


class EditorialPreparationTest(unittest.TestCase):
    def setUp(self):
        folder = os.environ.get('CODEX_TEST_SCRATCH')
        self.temporary = tempfile.TemporaryDirectory(prefix='editorial-test-', dir=folder or scratch_root())
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        self.sources = self.root / 'sources'
        self.sources.mkdir()
        self.work = self.root / 'work.sqlite'
        self.web = self.root / 'web.sqlite'
        self.embedded = self.root / 'catalog-embedded.js'
        self.embedded.write_text('browser data')
        self.output = self.root / 'prepared.json'
        self.make_work()
        shutil.copyfile(self.work, self.web)
        with contextlib.closing(sqlite3.connect(self.web)) as db, db:
            db.execute('DROP TABLE catalog_work_meta')
        self.make_sources()

    def make_work(self):
        with contextlib.closing(sqlite3.connect(self.work)) as db, db:
            for table, fields in FIELDS.items():
                columns = [f'"{name}" ' + ('INTEGER' if name in ('id', 'release_year', 'tmdb_id') else 'TEXT') for name in fields.split()]
                if table == 'movie_award':
                    columns.append('event_key TEXT')
                db.execute(f'CREATE TABLE "{table}" ({",".join(columns)})')
            db.executescript('''
                CREATE TABLE catalog_work_meta(version INTEGER PRIMARY KEY,source_catalog TEXT);
                CREATE TABLE work_item(work_key TEXT PRIMARY KEY);
                CREATE TABLE candidate(work_key TEXT);
                CREATE TABLE attempt(work_key TEXT);
                CREATE TABLE work_artifact(sha256 TEXT PRIMARY KEY,codec TEXT,source_bytes INTEGER,payload BLOB);
                CREATE TABLE work_artifact_ref(id INTEGER PRIMARY KEY,sha256 TEXT REFERENCES work_artifact(sha256),role TEXT,name TEXT,recorded_at TEXT DEFAULT CURRENT_TIMESTAMP);
            ''')
            db.execute('INSERT INTO catalog_work_meta VALUES(1,?)', (str(self.web),))
            db.executemany('INSERT INTO movie(id,canonical_title,original_title,release_year,tmdb_id,imdb_id,match_status) VALUES(?,?,?,?,?,?,?)', [
                (1, 'Inventory title', 'The Source Name', 2000, 10, 'tt0000010', 'MATCHED'),
                (2, 'Ambiguous', None, 2001, 20, 'tt0000020', 'MATCHED'),
                (3, 'Ambiguous', None, 2001, 30, 'tt0000030', 'MATCHED'),
                (4, 'Unreviewed', None, 2002, 40, 'tt0000040', 'REVIEW'),
                (5, 'Ceremony film', None, 1977, 50, 'tt0000050', 'MATCHED'),
            ])

    def make_sources(self):
        afi = [dict(position=index, title=f'AFI {index}', releaseYear=2000, selectionYear=2007) for index in range(1, 101)]
        afi[0]['title'] = 'The Source Name'
        afi[1].update(title='Ambiguous', releaseYear=2001)
        afi[2].update(title='Unreviewed', releaseYear=2002)
        (self.sources / 'afi-2007.json').write_text(json.dumps({'entries': afi}))
        years = {}
        for year in range(1976, 2027):
            winners = [dict(recompense=True, film=dict(titre=f'Winner {year}', slug=f'winner-{year}'))]
            if year == 1984:
                winners.append(dict(recompense=True, film=dict(titre='Other winner', slug='other-winner')))
            years[str(year)] = [dict(nomPrix="Meilleur Film de l'année" if year == 1987 else 'Meilleur Film', palmares=winners)]
        (self.sources / 'cesar.html').write_text('var palmares_year_list = ' + json.dumps(years, ensure_ascii=True) + ';')
        japan = [dict(title='Ceremony film' if year == 1978 else f'Japan {year}', selectionYear=year) for year in range(1978, 2027)]
        (self.sources / 'japan-winners.json').write_text(json.dumps(japan))

    def prepare(self, database=None, output=None):
        with patch.object(preparation, 'DATABASE', self.web), patch.object(preparation, 'EMBEDDED', self.embedded), contextlib.redirect_stdout(io.StringIO()):
            return preparation.prepare(self.sources, database or self.work, output)

    def rows(self, table):
        with contextlib.closing(sqlite3.connect(self.work)) as db:
            return db.execute(f'SELECT * FROM "{table}"').fetchall()

    def test_current_ids_original_title_ambiguity_and_ceremony_year(self):
        movies = self.rows('movie')
        web_hash = hashlib.sha256(self.web.read_bytes()).hexdigest()
        embedded_hash = hashlib.sha256(self.embedded.read_bytes()).hexdigest()
        result = self.prepare(output=self.output)
        afi, cesar, japan = result['collections']
        self.assertEqual([100, 52, 49], [len(x['members']) for x in (afi, cesar, japan)])
        self.assertEqual(10, afi['members'][0]['tmdbId'])
        self.assertEqual('UNRESOLVED', afi['members'][1]['identityMethod'])
        self.assertEqual([20, 30], afi['members'][1]['candidates'])
        self.assertNotIn('tmdbId', afi['members'][2])
        self.assertEqual(1977, japan['members'][0]['releaseYear'])
        self.assertEqual(1978, japan['members'][0]['selectionYear'])
        self.assertEqual(movies, self.rows('movie'))
        self.assertEqual(4, len(self.rows('work_artifact_ref')))
        self.assertEqual(web_hash, hashlib.sha256(self.web.read_bytes()).hexdigest())
        self.assertEqual(embedded_hash, hashlib.sha256(self.embedded.read_bytes()).hexdigest())
        with contextlib.closing(sqlite3.connect(self.work)) as db:
            sha = db.execute("SELECT sha256 FROM work_artifact_ref WHERE role='editorial-prepared'").fetchone()[0]
            self.assertEqual(self.output.read_bytes(), read_artifact(db, sha))

    def test_rejects_interface_and_its_hardlink_before_writing(self):
        original = self.web.read_bytes()
        with self.assertRaisesRegex(ValueError, 'interfaces'):
            self.prepare(database=self.web)
        alias = self.root / 'web-alias.sqlite'
        os.link(self.web, alias)
        with self.assertRaisesRegex(ValueError, 'interfaces'):
            self.prepare(database=alias)
        self.assertEqual(original, self.web.read_bytes())

    def test_rejects_unmarked_or_missing_database_without_creating_one(self):
        unmarked = self.root / 'unmarked.sqlite'
        shutil.copyfile(self.web, unmarked)
        before = unmarked.read_bytes()
        with self.assertRaisesRegex(ValueError, 'intermedia'):
            self.prepare(database=unmarked)
        self.assertEqual(before, unmarked.read_bytes())
        missing = self.root / 'missing.sqlite'
        with self.assertRaisesRegex(ValueError, 'existente'):
            self.prepare(database=missing)
        self.assertFalse(missing.exists())

    def test_output_cannot_replace_work_interface_alias_or_source(self):
        alias = self.root / 'web-alias.json'
        os.link(self.web, alias)
        work_alias = self.root / 'work-alias.json'
        os.link(self.work, work_alias)
        for output in (alias, work_alias, self.sources / 'afi-2007.json', self.web, self.embedded):
            with self.subTest(output=output), self.assertRaises(ValueError):
                self.prepare(output=output)
        self.assertEqual([], self.rows('work_artifact_ref'))

    def test_archive_failure_rolls_back_sources_and_result(self):
        original_archive = preparation.archive
        calls = 0
        def failing_archive(*args):
            nonlocal calls
            calls += 1
            if calls == 2:
                raise RuntimeError('simulated archive failure')
            return original_archive(*args)
        with patch.object(preparation, 'archive', side_effect=failing_archive), self.assertRaisesRegex(RuntimeError, 'simulated'):
            self.prepare(output=self.output)
        self.assertEqual([], self.rows('work_artifact'))
        self.assertEqual([], self.rows('work_artifact_ref'))
        self.assertFalse(self.output.exists())

    def test_cli_defaults_to_common_work_database(self):
        parsed = preparation.parser().parse_args(['--sources', str(self.sources)])
        self.assertEqual(preparation.WORK_DATABASE, parsed.work_db)
        self.assertIsNone(parsed.output)


if __name__ == '__main__':
    unittest.main()
