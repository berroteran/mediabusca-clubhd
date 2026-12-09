"""Regression checks for the published movie and review indicators."""
import json
import sqlite3
import tempfile
import unittest
from contextlib import closing
from pathlib import Path
from unittest.mock import patch

from tools.python.catalog import catalog_statistics as stats
from tools.python.catalog.catalog_work import archive


class CatalogStatisticsTest(unittest.TestCase):
    def setUp(self):
        self.published = self.enterContext(closing(sqlite3.connect(':memory:')))
        self.work = self.enterContext(closing(sqlite3.connect(':memory:')))
        self.published.executescript("""
            CREATE TABLE movie(id INTEGER PRIMARY KEY, imdb_id TEXT);
            INSERT INTO movie VALUES (1, 'tt1000001'), (2, 'tt1000002'), (3, NULL);
            CREATE TABLE links(id INTEGER PRIMARY KEY, link TEXT UNIQUE, extracted_title TEXT,
                               release_year INTEGER, is_pack INTEGER, movie_id INTEGER);
        """)
        self.work.execute("""
            CREATE TABLE links(link TEXT PRIMARY KEY, extracted_title TEXT, release_year INTEGER, content_type TEXT)
        """)

    def identities(self):
        columns = {row[1] for row in self.work.execute('PRAGMA table_info(links)')}
        return stats.movie_identity_statistics(self.published, self.work, columns)

    def test_unique_movies_use_title_and_year_rather_than_movie_id(self):
        for field in stats.LINK_IDENTITY_COLUMNS:
            self.published.execute(f'ALTER TABLE links ADD COLUMN {field}')
        rows = [
            (1, 'a', 'Águila: Roja', 2010, 0, 1),
            (2, 'b', 'AGUILA-ROJA', 2010, 0, 2),
            (3, 'c', 'Aguila Roja', 2011, 0, 3),
            (4, 'doc', 'Águila Roja', 2010, 0, 1),
            (5, 'unidentified', 'Otra película', 2010, 0, 1),
            (6, 'changed', 'Título cambiado', 2010, 0, 1),
            (7, 'outside', 'Enlace sin clasificación', 2010, 0, 1),
            (8, 'pack', 'Águila: Roja', 2010, 1, 1),
            (9, 'no-title', '', 2010, 0, 1),
        ]
        self.published.executemany('INSERT INTO links(id,link,extracted_title,release_year,is_pack,movie_id) '
                                   'VALUES (?,?,?,?,?,?)', rows)
        self.work.executemany('INSERT INTO links VALUES(?,?,?,?)', [
            ('a', 'Águila: Roja', 2010, 'MOVIE'),
            ('b', 'AGUILA-ROJA', 2010, 'MOVIE'),
            ('c', 'Aguila Roja', 2011, 'MOVIE'),
            ('doc', 'Águila Roja', 2010, 'DOCUMENTARY'),
            ('unidentified', 'Otra película', 2010, 'MOVIE'),
            ('changed', 'Título anterior', 2010, 'MOVIE'),
            ('pack', 'Águila: Roja', 2010, 'PACK'),
            ('no-title', '', 2010, 'MOVIE'),
        ])
        self.published.execute("UPDATE links SET imdb_id='tt1000001', check_1=1 WHERE link='a'")
        self.published.execute("UPDATE links SET imdb_id='tt1000003', tmdb_imdb_id='tt1000004' WHERE link='c'")
        self.published.execute("UPDATE links SET tmdb_id=10 WHERE link IN ('a','b','doc')")

        report = self.identities()
        self.assertEqual((report['publications'], report['groups'], report['variants']), (5, 3, 1))
        self.assertEqual((report['imdbLinks'], report['imdbGroups'], report['imdbPendingGroups']), (2, 2, 1))
        self.assertEqual((report['check1Links'], report['check1Groups']), (1, 1))
        self.assertEqual((report['tmdbLinks'], report['tmdbGroups'], report['catalogTmdbLinks']), (2, 1, 3))
        self.assertEqual((report['ungrouped'], report['titleYearMismatches'], report['unclassifiedLinks']), (1, 1, 1))
        self.assertEqual((report['imdbDifferent'], report['imdbMissingInMovie'], report['imdbTmdbDifferent']),
                         (0, 1, 1))
        self.assertEqual([item['link'] for item in report['conflicts']], ['c'])

    def test_legacy_schema_keeps_unknown_coverage_distinct_from_zero(self):
        self.published.execute("INSERT INTO links VALUES(1,'a','Película',2010,0,1)")
        self.work.execute("INSERT INTO links VALUES('a','Película',2010,'MOVIE')")
        report = self.identities()
        self.assertEqual((report['publications'], report['groups']), (1, 1))
        for key in ('imdbLinks', 'imdbGroups', 'imdbPendingGroups', 'check1Links', 'tmdbLinks'):
            self.assertIsNone(report[key])

    def test_one_year_totals_come_from_report_rows(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            private = root / 'private'
            folder = private / 'identity-work'
            folder.mkdir(parents=True)
            filename = folder / 'imdb-diferencia-un-ano-20261208.md'
            report = (
                '## Fecha de estreno documentada (1)\n| [21 · A](https://example.com/a) |\n'
                '## Identidad respaldada y año pendiente (1)\n| [32 · B](https://example.com/b) |\n'
                '## Conflictos o evidencia insuficiente (0)\n'
            )
            with patch.object(stats, 'PRIVATE', private), patch.object(stats, 'ROOT', root):
                filename.write_text(report, encoding='utf-8')
                self.assertEqual(stats.one_year_review(), dict(
                    date='2026-12-08', total=2, documented=1, yearPending=1, review=0,
                    report='private/identity-work/imdb-diferencia-un-ano-20261208.md',
                ))
                filename.write_text(report.replace('32 ·', '21 ·'), encoding='utf-8')
                self.assertIsNone(stats.one_year_review())


    def test_applied_releases_are_reported_separately_from_the_date_review(self):
        self.work.executescript("""
            CREATE TABLE work_artifact(sha256 TEXT PRIMARY KEY, codec TEXT, source_bytes INTEGER, payload BLOB);
            CREATE TABLE work_artifact_ref(id INTEGER PRIMARY KEY, sha256 TEXT, role TEXT, name TEXT);
        """)
        evidence = dict(records=[
            dict(title='La película', forum_year=2026, confirmed=True),
            dict(title='LA PELICULA', forum_year=2026, confirmed=True),
            dict(title='Otra película', forum_year=2026, confirmed=False),
        ], repairedMovies=[dict(movieId=123)])
        archive(self.work, 'link-identity', '20261208-aplicacion-estrenos.json',
                json.dumps(evidence).encode('utf-8'))
        prior_confirmations = dict(records=[
            dict(title='La película', forum_year=2026, basis='previously-verified'),
            dict(title='LA PELICULA', forum_year=2026, basis='previously-verified'),
            dict(title='Otra película', forum_year=2026, basis='one-year'),
        ])
        archive(self.work, 'link-identity', '20261208-aplicacion-imdb-calidad.json',
                json.dumps(prior_confirmations).encode('utf-8'))
        earlier_review = dict(total=97, documented=77, yearPending=17, review=3)
        with patch.object(stats, 'one_year_review', return_value=earlier_review):
            report = stats.review_statistics(self.work, {'work_artifact_ref', 'work_artifact'})
        self.assertEqual(report['oneYear'], earlier_review)
        self.assertEqual(report['documentedReleases'], dict(
            date='2026-12-08', links=3, applied=2, pending=1, groups=1, moviesFixed=1,
        ))
        self.assertEqual(report['priorConfirmations'], dict(
            date='2026-12-08', links=3, groups=2, previouslyVerified=1, oneYear=1,
        ))

    def test_alternate_title_review_counts_pending_variants_and_groups(self):
        self.work.executescript("""
            CREATE TABLE work_artifact(sha256 TEXT PRIMARY KEY, codec TEXT, source_bytes INTEGER, payload BLOB);
            CREATE TABLE work_artifact_ref(id INTEGER PRIMARY KEY, sha256 TEXT, role TEXT, name TEXT);
        """)
        evidence = dict(records=[
            dict(title='La película', forum_year=2026, confirmed=True),
            dict(title='LA PELICULA', forum_year=2026, confirmed=False),
            dict(title='La película', forum_year=2025, confirmed=False),
        ])
        archive(self.work, 'link-identity', '20261208-aplicacion-titulos-alternativos.json',
                json.dumps(evidence).encode('utf-8'))
        report = stats.review_statistics(self.work, {'work_artifact_ref', 'work_artifact'})
        self.assertEqual(report['alternateTitles'], dict(
            date='2026-12-08', links=3, applied=1, pendingLinks=2, groups=2, appliedGroups=1, pendingGroups=1,
        ))

    def test_remaining_year_differences_count_title_matches_and_their_variants(self):
        self.work.executescript("""
            CREATE TABLE work_artifact(sha256 TEXT PRIMARY KEY, codec TEXT, source_bytes INTEGER, payload BLOB);
            CREATE TABLE work_artifact_ref(id INTEGER PRIMARY KEY, sha256 TEXT, role TEXT, name TEXT);
        """)
        evidence = dict(records=[
            dict(title='La película', forum_year=2026, titleMatches=True, withinOneYear=True, confirmed=True),
            dict(title='LA PELICULA', forum_year=2026, titleMatches=True, withinOneYear=True, confirmed=True),
            dict(title='Otra', forum_year=2026, titleMatches=True, withinOneYear=False, confirmed=False),
            dict(title='Homónimo', forum_year=2026, titleMatches=True, withinOneYear=True, confirmed=False),
            dict(title='Título distinto', forum_year=2026, titleMatches=False, withinOneYear=False, confirmed=False),
        ])
        archive(self.work, 'link-identity', '20261208-aplicacion-diferencia-anual.json',
                json.dumps(evidence).encode('utf-8'))
        report = stats.review_statistics(self.work, {'work_artifact_ref', 'work_artifact'})
        self.assertEqual(report['remainingYearDifferences'], dict(
            date='2026-12-08', groups=4, links=5, titleMatches=3, withinOneYear=2, exceedsOneYear=1,
            applied=2, appliedGroups=1, pendingWithinOneYear=1,
        ))


if __name__ == '__main__':
    unittest.main()
