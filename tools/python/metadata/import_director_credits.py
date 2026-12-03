"""Recover director identities for internal, ID-based filmographies."""
import sys
sys.dont_write_bytecode = True
import argparse
import json
from pathlib import Path
import sqlite3

from tools.python.metadata.import_writing_credits import prepare, ensure_director_column
from tools.python.metadata.restore_movie_details import rows_digest
from tools.python.common.single_database import FIELDS, validate_schema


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
            if table == 'movie_metadata' and 'director_credits' not in columns[table]:
                expected.remove('director_credits')
            if columns[table] != expected:
                raise ValueError('Unexpected columns in ' + table)
        preserved = {table: rows_digest(c, table, fields) for table, fields in columns.items() if table != 'movie_metadata'}
        metadata_columns = [name for name in columns['movie_metadata'] if name != 'director_credits']
        fields = ','.join(metadata_columns)
        old_metadata = {row[0]: tuple(row) for row in c.execute('SELECT ' + fields + ' FROM movie_metadata')}
        old_credits = dict(c.execute('SELECT movie_id,director_credits FROM movie_metadata')) if 'director_credits' in columns['movie_metadata'] else {}
        ensure_director_column(c)
        report = dict(updated=0, withDirectors=0, withoutDirectors=0, createdMetadata=0, skippedStale=[])
        for row in staged['movies']:
            current = c.execute('SELECT tmdb_id,imdb_id FROM movie WHERE id=?', (row['movieId'],)).fetchone()
            if current != (row['tmdbId'], row['imdbId']):
                report['skippedStale'].append(row['movieId'])
                continue
            existing = c.execute('SELECT director_credits FROM movie_metadata WHERE movie_id=?', (row['movieId'],)).fetchone()
            if existing and existing[0] is not None and existing[0].strip():
                continue
            credits = row['directorCredits']
            if not isinstance(credits, list):
                raise ValueError('Invalid director credits.')
            seen = set()
            for credit in credits:
                if (type(credit.get('personId')) is not int or credit['personId'] <= 0 or credit['personId'] in seen
                        or not isinstance(credit.get('name'), str) or not credit['name'].strip()
                        or (credit.get('profileImageUrl') is not None and not credit['profileImageUrl'].startswith('https://image.tmdb.org/t/p/'))):
                    raise ValueError('Invalid director identity.')
                seen.add(credit['personId'])
            value = json.dumps(credits, ensure_ascii=False, separators=(',', ':'))
            if existing:
                c.execute('UPDATE movie_metadata SET director_credits=? WHERE movie_id=?', (value, row['movieId']))
            else:
                c.execute("INSERT INTO movie_metadata(movie_id,original_language,genres,director_names,director_credits) VALUES(?,NULL,'[]',?,?)",
                          (row['movieId'], json.dumps([credit['name'] for credit in credits], ensure_ascii=False), value))
                report['createdMetadata'] += 1
            report['updated'] += 1
            report['withDirectors' if credits else 'withoutDirectors'] += 1
        for table, digest in preserved.items():
            if rows_digest(c, table, columns[table]) != digest:
                raise ValueError('Existing data changed in ' + table)
        after_metadata = {row[0]: tuple(row) for row in c.execute('SELECT ' + fields + ' FROM movie_metadata')}
        if any(after_metadata.get(key) != value for key, value in old_metadata.items()):
            raise ValueError('Existing movie metadata changed.')
        after_credits = dict(c.execute('SELECT movie_id,director_credits FROM movie_metadata'))
        if any(value is not None and value.strip() and after_credits.get(key) != value for key, value in old_credits.items()):
            raise ValueError('Existing director identities changed.')
        validate_schema(c)
        if c.execute('PRAGMA foreign_key_check').fetchone() or c.execute('PRAGMA quick_check').fetchone()[0] != 'ok':
            raise ValueError('Catalog integrity validation failed.')
        report['unresolvedLegacyMovies'] = [row[0] for row in c.execute("SELECT movie_id FROM movie_metadata WHERE director_names NOT IN ('[]','') AND (director_credits IS NULL OR director_credits='[]')")]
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
