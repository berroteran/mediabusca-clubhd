"""Import runtimes for the shorts in a private catalog from IMDb title.basics."""
import argparse
import gzip
import json
import re
import sqlite3
from contextlib import closing
from pathlib import Path

from tools.python.catalog.catalog_work import archive, connect, digest, validate_work_schema
from tools.python.common.protection import require_work_target
from tools.python.common.single_database import RUNTIME_MINUTES, WORK_DATABASE


def short_movies(db):
    return db.execute("""
        SELECT DISTINCT m.id, m.imdb_id, m.canonical_title, m.release_year
        FROM links l LEFT JOIN movie m ON m.id=l.movie_id
        WHERE l.is_corto=1 AND l.is_pack=0
        ORDER BY m.id
    """).fetchall()


def read_runtimes(dataset, movies):
    remaining = {imdb_id.encode('ascii') for _, imdb_id, _, _ in movies}
    runtimes = {}
    with gzip.open(dataset, 'rb') as source:
        fields = source.readline().decode('utf-8').rstrip('\r\n').split('\t')
        expected = {'tconst', 'titleType', 'startYear', 'runtimeMinutes'}
        if not expected.issubset(fields) or fields[0] != 'tconst':
            raise ValueError('El archivo no tiene el formato IMDb title.basics.')
        for row in source:
            key = row.partition(b'\t')[0]
            if key not in remaining:
                continue
            record = dict(zip(fields, row.decode('utf-8').rstrip('\r\n').split('\t'), strict=True))
            runtimes[record['tconst']] = record
            remaining.remove(key)
            if not remaining:
                break

    result, unresolved = [], []
    for movie_id, imdb_id, title, year in movies:
        record = runtimes.get(imdb_id, {})
        kind = record.get('titleType')
        imdb_year = record.get('startYear')
        minutes = record.get('runtimeMinutes', '')
        if kind not in ('short', 'tvShort') or imdb_year != str(year) or not minutes.isdigit() or int(minutes) < 1:
            unresolved.append(f'{imdb_id} ({title})')
        else:
            result.append(dict(movieId=movie_id, imdbId=imdb_id, title=title,
                               year=year, titleType=kind, runtimeMinutes=int(minutes)))
    if unresolved:
        raise ValueError('Sin duración IMDb compatible: ' + ', '.join(unresolved))
    return result


def import_runtimes(work, dataset):
    work = require_work_target(work)
    with closing(connect(work)) as db:
        validate_work_schema(db)
        movies = short_movies(db)
    if not movies or any(not imdb_id or not re.fullmatch(r'tt[0-9]+', imdb_id) for _, imdb_id, _, _ in movies):
        raise ValueError('Se requieren fichas con IMDb identificado para todos los cortos.')

    source_stat = dataset.stat()
    rows = read_runtimes(dataset, movies)
    source_hash = digest(dataset)
    current_stat = dataset.stat()
    if (current_stat.st_size, current_stat.st_mtime_ns) != (source_stat.st_size, source_stat.st_mtime_ns):
        raise ValueError('El archivo IMDb cambió durante la importación.')
    evidence = dict(source='IMDb title.basics', dataset=dataset.name, sha256=source_hash, records=rows)

    with closing(connect(work, 'rw')) as db, db:
        db.execute('PRAGMA foreign_keys=ON')
        db.execute('BEGIN IMMEDIATE')
        validate_work_schema(db)
        if short_movies(db) != movies:
            raise ValueError('El catálogo de cortos cambió durante la importación.')
        if 'runtime_minutes' not in {row[1] for row in db.execute('PRAGMA table_info(movie_metadata)')}:
            db.execute(f'ALTER TABLE movie_metadata ADD COLUMN runtime_minutes {RUNTIME_MINUTES}')
        db.execute('''
            CREATE TRIGGER IF NOT EXISTS movie_runtime_identity_change
            AFTER UPDATE OF imdb_id ON movie WHEN OLD.imdb_id IS NOT NEW.imdb_id
            BEGIN
                UPDATE movie_metadata SET runtime_minutes=NULL WHERE movie_id=NEW.id;
            END
        ''')
        db.executemany('''
            INSERT INTO movie_metadata(movie_id,genres,director_names,runtime_minutes) VALUES(?,'[]','[]',?)
            ON CONFLICT(movie_id) DO UPDATE SET runtime_minutes=excluded.runtime_minutes
            WHERE runtime_minutes IS NOT excluded.runtime_minutes
        ''', ((row['movieId'], row['runtimeMinutes']) for row in rows))
        archive(db, 'short-runtime', 'imdb-title-basics.json', json.dumps(evidence, ensure_ascii=False).encode('utf-8'))
    return evidence


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('dataset', type=Path, help='Archivo IMDb title.basics.tsv.gz')
    parser.add_argument('--work-db', type=Path, default=WORK_DATABASE)
    args = parser.parse_args()
    try:
        report = import_runtimes(args.work_db, args.dataset)
    except (OSError, ValueError, RuntimeError, sqlite3.Error) as error:
        parser.exit(1, str(error) + '\n')
    print(f"Duración verificada en {len(report['records'])} cortos.")


if __name__ == '__main__':
    main()
