"""Stage TMDB writing/directing credits, then apply missing writer names atomically."""
import sys
sys.dont_write_bytecode = True
import argparse
import concurrent.futures
from contextlib import closing
from datetime import datetime, timezone
import gzip
import hashlib
import json
from pathlib import Path
import sqlite3
import threading
import time
import urllib.error
import urllib.request

from tools.python.common.single_database import FIELDS, validate_schema
from tools.python.metadata.restore_movie_details import rows_digest

WRITING_JOBS = {'Writer', 'Screenplay', 'Teleplay', 'Co-Writer', 'Scenario Writer'}
WRITER_TRIGGER = """CREATE TRIGGER IF NOT EXISTS movie_writers_identity_change
AFTER UPDATE OF tmdb_id ON movie WHEN OLD.tmdb_id IS NOT NEW.tmdb_id
BEGIN
  UPDATE movie_metadata SET writer_names=NULL WHERE movie_id=NEW.id;
END"""
DIRECTOR_TRIGGER = """CREATE TRIGGER IF NOT EXISTS movie_directors_identity_change
AFTER UPDATE OF tmdb_id ON movie WHEN OLD.tmdb_id IS NOT NEW.tmdb_id
BEGIN
  UPDATE movie_metadata SET director_credits=NULL WHERE movie_id=NEW.id;
END"""


def director_credits(crew):
    people = {}
    for credit in crew:
        person_id = credit.get('id')
        name = (credit.get('name') or '').strip()
        if credit.get('job') != 'Director' or type(person_id) is not int or person_id <= 0 or not name:
            continue
        path = credit.get('profile_path') or ''
        people.setdefault(person_id, dict(personId=person_id, name=name,
                                         profileImageUrl='https://image.tmdb.org/t/p/w342' + path if path.startswith('/') else None))
    return list(people.values())


def ensure_director_column(connection):
    if 'director_credits' not in {row[1] for row in connection.execute('PRAGMA table_info(movie_metadata)')}:
        connection.execute('ALTER TABLE movie_metadata ADD COLUMN director_credits TEXT')
    connection.execute(DIRECTOR_TRIGGER)


def names(crew, jobs):
    people = {}
    for credit in crew:
        person = credit.get('id')
        name = (credit.get('name') or '').strip()
        if isinstance(person, int) and person > 0 and name and credit.get('job') in jobs:
            people.setdefault(person, name)
    return list(dict.fromkeys(people.values()))


def prepare(database, source, token_file, stage):
    with closing(sqlite3.connect(database.resolve().as_uri() + '?mode=ro', uri=True)) as c:
        movies = c.execute('SELECT id,tmdb_id,imdb_id FROM movie WHERE tmdb_id IS NOT NULL').fetchall()
    wanted = {row[1] for row in movies}
    credits = {}
    with closing(sqlite3.connect(source.resolve().as_uri() + '?mode=ro', uri=True)) as c:
        c.execute('BEGIN')
        for entity, digest, payload in c.execute("SELECT entity_id,sha256,payload_gzip FROM enrichment_snapshot WHERE provider='TMDB' ORDER BY fetched_at,id"):
            tmdb_id = int(entity)
            if tmdb_id not in wanted:
                continue
            raw = gzip.decompress(payload)
            if hashlib.sha256(raw).hexdigest() != digest:
                raise ValueError('Historical TMDB payload hash mismatch: ' + entity)
            data = json.loads(raw)
            if data.get('id') == tmdb_id and isinstance(data.get('crew'), list):
                credits[tmdb_id] = data
    cached = len(credits)
    missing = sorted(wanted - credits.keys())
    failures = []
    lock = threading.Lock()
    last_request = [0.0]
    token = token_file.read_text(encoding='utf-8').strip() if missing else ''
    if missing and not token:
        raise ValueError('A TMDB read token is required for the missing credits.')

    def fetch(tmdb_id):
        for attempt in range(4):
            with lock:
                time.sleep(max(0, .15 - (time.monotonic() - last_request[0])))
                last_request[0] = time.monotonic()
            url = 'https://api.themoviedb.org/3/movie/' + str(tmdb_id) + '/credits?language=en-US'
            request = urllib.request.Request(url, headers={'Authorization': 'Bearer ' + token, 'Accept': 'application/json'})
            try:
                with urllib.request.urlopen(request, timeout=25) as response:
                    data = json.load(response)
                if data.get('id') != tmdb_id or not isinstance(data.get('crew'), list):
                    raise ValueError('TMDB credits ID or structure mismatch.')
                return tmdb_id, data, None
            except urllib.error.HTTPError as error:
                if error.code == 429 or error.code >= 500:
                    time.sleep(float(error.headers.get('Retry-After', 2 ** attempt)))
                    continue
                return tmdb_id, None, 'HTTP ' + str(error.code)
            except (OSError, ValueError) as error:
                if attempt == 3:
                    return tmdb_id, None, type(error).__name__
                time.sleep(2 ** attempt)
        return tmdb_id, None, 'Retries exhausted'

    with concurrent.futures.ThreadPoolExecutor(max_workers=4) as pool:
        for tmdb_id, data, error in pool.map(fetch, missing):
            if error:
                failures.append({'tmdbId': tmdb_id, 'error': error})
            else:
                credits[tmdb_id] = data
    result = {
        'preparedAt': datetime.now(timezone.utc).isoformat(),
        'cachedMovies': cached, 'apiMovies': len(credits) - cached, 'failures': failures,
        'movies': [dict(movieId=movie_id, tmdbId=tmdb_id, imdbId=imdb_id,
                        writers=names(credits[tmdb_id]['crew'], WRITING_JOBS),
                        directors=names(credits[tmdb_id]['crew'], {'Director'}),
                        directorCredits=director_credits(credits[tmdb_id]['crew']))
                   for movie_id, tmdb_id, imdb_id in movies if tmdb_id in credits],
    }
    stage.write_text(json.dumps(result, ensure_ascii=True, indent=2), encoding='utf-8')
    return {key: value for key, value in result.items() if key != 'movies'}


def apply(database, stage):
    staged = json.loads(stage.read_text(encoding='utf-8'))
    c = sqlite3.connect(database.resolve().as_uri() + '?mode=rw', uri=True, timeout=30)
    try:
        c.execute('PRAGMA foreign_keys=ON')
        c.execute('BEGIN IMMEDIATE')
        tables = {r[0] for r in c.execute("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'")}
        if tables != set(FIELDS):
            raise ValueError('Unexpected catalog tables.')
        columns = {table: [row[1] for row in c.execute('PRAGMA table_info("' + table + '")')] for table in tables}
        for table in tables:
            expected = FIELDS[table].split()
            if table == 'movie_metadata':
                for field in ('writer_names', 'director_credits'):
                    if field not in columns[table]:
                        expected.remove(field)
            if columns[table] != expected:
                raise ValueError('Unexpected columns in ' + table)
        preserved = {table: rows_digest(c, table, fields) for table, fields in columns.items() if table != 'movie_metadata'}
        metadata_columns = [name for name in columns['movie_metadata'] if name != 'writer_names']
        fields = ','.join(metadata_columns)
        old_metadata = {row[0]: tuple(row) for row in c.execute('SELECT ' + fields + ' FROM movie_metadata')}
        old_writers = dict(c.execute('SELECT movie_id,writer_names FROM movie_metadata')) if 'writer_names' in columns['movie_metadata'] else {}
        if 'writer_names' not in columns['movie_metadata']:
            c.execute('ALTER TABLE movie_metadata ADD COLUMN writer_names TEXT')
        ensure_director_column(c)
        c.execute(WRITER_TRIGGER)
        report = dict(updated=0, withWriters=0, withoutWriters=0, createdMetadata=0, skippedStale=[])
        for row in staged['movies']:
            current = c.execute('SELECT tmdb_id,imdb_id FROM movie WHERE id=?', (row['movieId'],)).fetchone()
            if current != (row['tmdbId'], row['imdbId']):
                report['skippedStale'].append(row['movieId'])
                continue
            existing = c.execute('SELECT writer_names FROM movie_metadata WHERE movie_id=?', (row['movieId'],)).fetchone()
            if existing and existing[0] is not None and existing[0].strip():
                continue
            writers = row['writers']
            if not isinstance(writers, list) or any(not isinstance(name, str) or not name.strip() for name in writers):
                raise ValueError('Invalid staged screenwriting names.')
            value = json.dumps(writers, ensure_ascii=False, separators=(',', ':'))
            if existing:
                c.execute('UPDATE movie_metadata SET writer_names=? WHERE movie_id=?', (value, row['movieId']))
            else:
                c.execute("INSERT INTO movie_metadata(movie_id,original_language,genres,director_names,writer_names) VALUES(?,NULL,'[]',?,?)",
                          (row['movieId'], json.dumps(row['directors'], ensure_ascii=False), value))
                report['createdMetadata'] += 1
            report['updated'] += 1
            report['withWriters' if writers else 'withoutWriters'] += 1
        for table, digest in preserved.items():
            if rows_digest(c, table, columns[table]) != digest:
                raise ValueError('Existing data changed in ' + table)
        after_metadata = {row[0]: tuple(row) for row in c.execute('SELECT ' + fields + ' FROM movie_metadata')}
        if any(after_metadata.get(key) != value for key, value in old_metadata.items()):
            raise ValueError('Existing metadata changed.')
        after_writers = dict(c.execute('SELECT movie_id,writer_names FROM movie_metadata'))
        if any(value is not None and value.strip() and after_writers.get(key) != value for key, value in old_writers.items()):
            raise ValueError('Existing screenwriting credits changed.')
        validate_schema(c)
        if c.execute('PRAGMA foreign_key_check').fetchone() or c.execute('PRAGMA quick_check').fetchone()[0] != 'ok':
            raise ValueError('Catalog integrity validation failed.')
        c.commit()
        return report
    except Exception:
        c.rollback()
        raise
    finally:
        c.close()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', choices=['prepare', 'apply'])
    parser.add_argument('--database', type=Path, required=True)
    parser.add_argument('--stage', type=Path, required=True)
    parser.add_argument('--source', type=Path)
    parser.add_argument('--token-file', type=Path)
    parser.add_argument('--report', type=Path)
    args = parser.parse_args()
    if args.action == 'prepare' and (args.source is None or args.token_file is None):
        parser.error('prepare requires --source and --token-file.')
    result = prepare(args.database, args.source, args.token_file, args.stage) if args.action == 'prepare' else apply(args.database, args.stage)
    if args.report:
        args.report.write_text(json.dumps(result, ensure_ascii=True, indent=2), encoding='utf-8')
    print(json.dumps(result))


if __name__ == '__main__':
    main()
