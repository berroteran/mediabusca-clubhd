"""Restore missing UI details from a historical catalog with matching external IDs.

Only adds movie.original_title/tmdb_rating/tmdb_rating_date and missing actor
image URLs. Existing data and the historical source remain untouched.
"""
import sys
sys.dont_write_bytecode = True
import argparse
import hashlib
import json
import sqlite3
from collections import defaultdict
from contextlib import closing
from datetime import date
from pathlib import Path

from tools.python.common.single_database import FIELDS, validate_schema

DETAIL_COLUMNS = {
    'original_title': 'TEXT',
    'tmdb_rating': 'REAL CHECK (tmdb_rating BETWEEN 0 AND 10)',
    'tmdb_rating_date': 'TEXT',
}
IDENTITY_TRIGGER = """CREATE TRIGGER IF NOT EXISTS movie_details_identity_change
AFTER UPDATE OF tmdb_id ON movie WHEN OLD.tmdb_id IS NOT NEW.tmdb_id
BEGIN
  UPDATE movie SET original_title=NULL,tmdb_rating=NULL,tmdb_rating_date=NULL WHERE id=NEW.id;
END"""


def rows_digest(connection, table, columns):
    digest = hashlib.sha256()
    fields = ','.join('"' + name + '"' for name in columns)
    for row in connection.execute('SELECT ' + fields + ' FROM "' + table + '" ORDER BY ' + fields):
        digest.update(json.dumps(tuple(row), ensure_ascii=True, separators=(',', ':')).encode('ascii') + b'\n')
    return digest.hexdigest()


def restore(database, source):
    database, source = database.resolve(), source.resolve()
    if database == source:
        raise ValueError('The historical source must be separate from the destination.')
    # mode=rw prevents silently creating a database after a path typo.
    with closing(sqlite3.connect(source.as_uri() + '?mode=ro', uri=True)) as history:
        history.execute('BEGIN')
        history.row_factory = sqlite3.Row
        candidates = defaultdict(list)
        for row in history.execute('SELECT id,tmdb_id,imdb_id,release_year,original_title FROM movie WHERE tmdb_id IS NOT NULL'):
            candidates[row['tmdb_id']].append(dict(row))
        ratings = {}
        for row in history.execute('SELECT movie_id,rating,vote_count,snapshot_date FROM tmdb_rating_snapshot ORDER BY snapshot_date'):
            if row['vote_count'] > 0 and 0 <= row['rating'] <= 10:
                date.fromisoformat(row['snapshot_date'])
                ratings[row['movie_id']] = dict(row)
        profiles = {row[0]: row[1] for row in history.execute('SELECT tmdb_person_id,profile_image_url FROM actor_profile')
                    if row[1] and row[1].startswith('https://image.tmdb.org/t/p/')}

    connection = sqlite3.connect(database.as_uri() + '?mode=rw', uri=True, timeout=30)
    connection.row_factory = sqlite3.Row
    try:
        connection.execute('PRAGMA foreign_keys=ON')
        connection.execute('BEGIN IMMEDIATE')
        tables = {r[0] for r in connection.execute("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'")}
        if tables != set(FIELDS):
            raise ValueError('Destination must contain only the compact catalog tables.')
        old_columns = {table: [row[1] for row in connection.execute('PRAGMA table_info("' + table + '")')] for table in tables}
        for table, fields in FIELDS.items():
            expected = fields.split()
            actual = old_columns[table]
            if table == 'movie':
                expected = [name for name in expected if name not in DETAIL_COLUMNS]
                if [name for name in actual if name not in DETAIL_COLUMNS] != expected:
                    raise ValueError('Unexpected movie columns.')
            elif actual != expected:
                raise ValueError('Unexpected columns in ' + table)
        preserved_columns = {table: [name for name in columns if table != 'movie' or name not in DETAIL_COLUMNS]
                             for table, columns in old_columns.items()}
        preserved = {table: rows_digest(connection, table, columns)
                     for table, columns in preserved_columns.items() if table != 'actor_profile'}
        old_details = {row['id']: dict(row) for row in connection.execute('SELECT * FROM movie')}
        old_profiles = dict(connection.execute('SELECT tmdb_person_id,profile_image_url FROM actor_profile'))
        for name, definition in DETAIL_COLUMNS.items():
            if name not in old_columns['movie']:
                connection.execute('ALTER TABLE movie ADD COLUMN ' + name + ' ' + definition)
        connection.execute(IDENTITY_TRIGGER)
        report = dict(titles=0, ratings=0, actorImages=0, skippedMovies=[], source=str(source), destination=str(database))
        for movie in connection.execute('SELECT id,tmdb_id,imdb_id,release_year,original_title,tmdb_rating,tmdb_rating_date FROM movie').fetchall():
            matches = [row for row in candidates.get(movie['tmdb_id'], [])
                       if row['release_year'] == movie['release_year']
                       and (not movie['imdb_id'] or row['imdb_id'] == movie['imdb_id'])]
            if not matches:
                report['skippedMovies'].append(movie['id'])
                continue
            titles = {row['original_title'].strip() for row in matches if row['original_title'] and row['original_title'].strip()}
            if not (movie['original_title'] or '').strip() and len(titles) == 1:
                connection.execute('UPDATE movie SET original_title=? WHERE id=?', (titles.pop(), movie['id']))
                report['titles'] += 1
            snapshots = [ratings[row['id']] for row in matches if row['id'] in ratings]
            if movie['tmdb_rating'] is None and snapshots:
                newest = max(row['snapshot_date'] for row in snapshots)
                values = {row['rating'] for row in snapshots if row['snapshot_date'] == newest}
                if len(values) == 1:
                    connection.execute('UPDATE movie SET tmdb_rating=?,tmdb_rating_date=? WHERE id=?', (values.pop(), newest, movie['id']))
                    report['ratings'] += 1
        for (person_id,) in connection.execute('SELECT DISTINCT tmdb_person_id FROM movie_cast').fetchall():
            if not old_profiles.get(person_id) and person_id in profiles:
                connection.execute('INSERT INTO actor_profile(tmdb_person_id,profile_image_url) VALUES(?,?) '
                                   'ON CONFLICT(tmdb_person_id) DO UPDATE SET profile_image_url=excluded.profile_image_url',
                                   (person_id, profiles[person_id]))
                report['actorImages'] += 1
        # Verify every pre-existing nonempty value, link, credit, library match,
        # category and award in the same transaction before committing.
        for table, digest in preserved.items():
            if rows_digest(connection, table, preserved_columns[table]) != digest:
                raise ValueError('Existing data changed in ' + table)
        for row in connection.execute('SELECT id,original_title,tmdb_rating,tmdb_rating_date FROM movie'):
            if any(old_details[row['id']].get(name) not in (None, '') and old_details[row['id']][name] != row[name]
                   for name in DETAIL_COLUMNS):
                raise ValueError('An existing movie detail changed.')
        new_profiles = dict(connection.execute('SELECT tmdb_person_id,profile_image_url FROM actor_profile'))
        if any(person_id not in new_profiles or (url and new_profiles[person_id] != url) for person_id, url in old_profiles.items()):
            raise ValueError('An existing actor profile changed.')
        validate_schema(connection)
        if connection.execute('PRAGMA foreign_key_check').fetchone():
            raise ValueError('Foreign key validation failed.')
        if connection.execute('PRAGMA quick_check').fetchone()[0] != 'ok':
            raise ValueError('SQLite integrity validation failed.')
        connection.commit()
        return report
    except Exception:
        connection.rollback()
        raise
    finally:
        connection.close()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--database', type=Path, required=True)
    parser.add_argument('--source', type=Path, required=True)
    parser.add_argument('--report', type=Path, required=True)
    args = parser.parse_args()
    result = restore(args.database, args.source)
    args.report.write_text(json.dumps(result, ensure_ascii=True, indent=2), encoding='utf-8')
    print(json.dumps({key: value for key, value in result.items() if key != 'skippedMovies'}))


if __name__ == '__main__':
    main()
