import sys
sys.dont_write_bytecode = True
from contextlib import closing
import json
from pathlib import Path
import sqlite3
import tempfile
import unittest

from tools.python.common.paths import ROOT
from tools.python.metadata.import_director_credits import apply
from tools.python.metadata.import_writing_credits import director_credits


class DirectorCreditsImportTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        root = Path(self.temporary.name)
        self.database, self.stage = root / 'catalog.sqlite', root / 'stage.json'
        schema = (ROOT / 'docs/SCHEMA_CURRENT.sql').read_text(encoding='utf-8')
        with closing(sqlite3.connect(self.database)) as c, c:
            c.executescript(schema)
            c.execute("INSERT INTO movie(id,canonical_title,release_label,release_year,tmdb_id,imdb_id) VALUES(1,'Inventory','2020',2020,7,'tt1000001')")
            c.execute("INSERT INTO movie_metadata(movie_id,original_language,genres,director_names,writer_names) VALUES(1,'en','[\"Drama\"]','[\"Current name\"]','[\"Writer\"]')")
        self.stage.write_text(json.dumps({'movies': [dict(movieId=1, tmdbId=7, imdbId='tt1000001', directorCredits=[dict(personId=10, name='Director', profileImageUrl=None)])]}), encoding='utf-8')

    def test_import_preserves_existing_metadata_and_is_idempotent(self):
        self.assertEqual(apply(self.database, self.stage)['withDirectors'], 1)
        self.assertEqual(apply(self.database, self.stage)['updated'], 0)
        with closing(sqlite3.connect(self.database)) as c:
            self.assertEqual(c.execute('SELECT original_language,genres,director_names,writer_names,json_extract(director_credits,\'$[0].personId\') FROM movie_metadata').fetchone(),
                             ('en', '["Drama"]', '["Current name"]', '["Writer"]', 10))

    def test_changed_identity_is_skipped(self):
        with closing(sqlite3.connect(self.database)) as c, c:
            c.execute('UPDATE movie SET tmdb_id=8 WHERE id=1')
        self.assertEqual(apply(self.database, self.stage)['skippedStale'], [1])

    def test_extracts_codirectors_without_merging_homonyms(self):
        crew = [{'id': 1, 'name': 'Same name', 'job': 'Director'}, {'id': 2, 'name': 'Same name', 'job': 'Director'},
                {'id': 1, 'name': 'Alias', 'job': 'Director'}, {'id': 3, 'name': 'Other', 'job': 'Writer'}]
        self.assertEqual([d['personId'] for d in director_credits(crew)], [1, 2])


if __name__ == '__main__':
    unittest.main()
