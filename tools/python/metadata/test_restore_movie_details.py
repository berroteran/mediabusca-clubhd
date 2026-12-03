import sys
sys.dont_write_bytecode = True
import sqlite3
import tempfile
import unittest
from contextlib import closing
from pathlib import Path
from tools.python.common.paths import ROOT
from tools.python.metadata.restore_movie_details import restore


class RestoreMovieDetailsTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        root = Path(self.temporary.name)
        self.database, self.source = root / 'current.sqlite', root / 'history.sqlite'
        schema = ROOT / 'docs/SCHEMA_CURRENT.sql'
        with closing(sqlite3.connect(self.database)) as c, c:
            c.executescript(schema.read_text(encoding='utf-8'))
            c.execute("INSERT INTO movie(id,canonical_title,release_label,release_year,tmdb_id,imdb_id) VALUES(1,'Current','2020',2020,100,'tt1000001')")
            c.execute("INSERT INTO movie_cast VALUES(1,200,'Actor','Role',0)")
        with closing(sqlite3.connect(self.source)) as c, c:
            c.executescript('CREATE TABLE movie(id,tmdb_id,imdb_id,release_year,original_title);'
                            'CREATE TABLE tmdb_rating_snapshot(movie_id,rating,vote_count,snapshot_date);'
                            'CREATE TABLE actor_profile(tmdb_person_id,profile_image_url);')
            # The internal ID intentionally differs: external IDs identify the movie.
            c.execute("INSERT INTO movie VALUES(99,100,'tt1000001',2020,'原題')")
            c.execute("INSERT INTO tmdb_rating_snapshot VALUES(99,8.489,100,'2026-11-23')")
            c.execute("INSERT INTO actor_profile VALUES(200,'https://image.tmdb.org/t/p/w185/actor.jpg')")

    def test_recovers_by_external_ids_and_is_idempotent(self):
        first = restore(self.database, self.source)
        self.assertEqual((first['titles'], first['ratings'], first['actorImages']), (1, 1, 1))
        second = restore(self.database, self.source)
        self.assertEqual((second['titles'], second['ratings'], second['actorImages']), (0, 0, 0))
        with closing(sqlite3.connect(self.database)) as c, c:
            self.assertEqual(c.execute('SELECT canonical_title,original_title,tmdb_rating,tmdb_rating_date FROM movie').fetchone(),
                             ('Current', '原題', 8.489, '2026-11-23'))

    def test_contradictory_imdb_id_prevents_movie_recovery(self):
        with closing(sqlite3.connect(self.source)) as c, c:
            c.execute("UPDATE movie SET imdb_id='tt9999999'")
        result = restore(self.database, self.source)
        self.assertEqual((result['titles'], result['ratings']), (0, 0))

    def test_existing_details_and_actor_image_are_preserved(self):
        with closing(sqlite3.connect(self.database)) as c, c:
            c.execute("UPDATE movie SET original_title='Current original',tmdb_rating=9,tmdb_rating_date='2026-11-30'")
            c.execute("INSERT INTO actor_profile VALUES(200,'https://image.tmdb.org/t/p/w185/current.jpg')")
        result = restore(self.database, self.source)
        self.assertEqual((result['titles'], result['ratings'], result['actorImages']), (0, 0, 0))


if __name__ == '__main__':
    unittest.main()
