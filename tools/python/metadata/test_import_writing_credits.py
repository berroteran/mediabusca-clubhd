import sys
sys.dont_write_bytecode = True
from contextlib import closing
import json
from pathlib import Path
import sqlite3
import tempfile
import unittest

from tools.python.common.paths import ROOT
from tools.python.metadata.import_writing_credits import apply, names, WRITING_JOBS


class WritingCreditsImportTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        root = Path(self.temporary.name)
        self.database, self.stage = root / 'catalog.sqlite', root / 'stage.json'
        schema = (ROOT / 'docs/SCHEMA_CURRENT.sql').read_text(encoding='utf-8')
        with closing(sqlite3.connect(self.database)) as c, c:
            c.executescript(schema)
            c.execute("INSERT INTO movie(id,canonical_title,release_label,release_year,tmdb_id,imdb_id) VALUES(1,'Inventory','2020',2020,7,'tt1000001')")
            c.execute("INSERT INTO movie_metadata(movie_id,original_language,genres,director_names) VALUES(1,'en','[\"Drama\"]','[\"Director\"]')")
        self.stage.write_text(json.dumps({'movies': [dict(movieId=1, tmdbId=7, imdbId='tt1000001', writers=['Writer A'], directors=['Director'])]}), encoding='utf-8')

    def test_import_preserves_metadata_and_is_idempotent(self):
        self.assertEqual(apply(self.database, self.stage)['withWriters'], 1)
        self.assertEqual(apply(self.database, self.stage)['updated'], 0)
        with closing(sqlite3.connect(self.database)) as c:
            self.assertEqual(c.execute('SELECT original_language,genres,director_names,writer_names FROM movie_metadata').fetchone(),
                             ('en', '["Drama"]', '["Director"]', '["Writer A"]'))

    def test_changed_identity_is_skipped(self):
        with closing(sqlite3.connect(self.database)) as c, c:
            c.execute('UPDATE movie SET tmdb_id=8 WHERE id=1')
        result = apply(self.database, self.stage)
        self.assertEqual(result['updated'], 0)
        self.assertEqual(result['skippedStale'], [1])

    def test_existing_writer_is_preserved(self):
        with closing(sqlite3.connect(self.database)) as c, c:
            c.execute('UPDATE movie_metadata SET writer_names=? WHERE movie_id=1', ('["Current writer"]',))
        self.assertEqual(apply(self.database, self.stage)['updated'], 0)

    def test_source_authors_are_not_screenwriters(self):
        crew = [{'id': 1, 'name': 'Writer', 'job': 'Screenplay'}, {'id': 1, 'name': 'Writer', 'job': 'Writer'},
                {'id': 2, 'name': 'Author', 'job': 'Novel'}, {'id': 3, 'name': 'Story', 'job': 'Story'}]
        self.assertEqual(names(crew, WRITING_JOBS), ['Writer'])


if __name__ == '__main__':
    unittest.main()
