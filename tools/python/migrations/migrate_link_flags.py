"""Apply the reviewed link flags and selective TV-season removal transactionally.

Run against a consistent pilot first. This tool does not create a backup.
Classification is explicit: 0 means not tagged, not a certified feature film.
"""
import sys
sys.dont_write_bytecode = True
import argparse
import hashlib
import json
from pathlib import Path
import sqlite3

from tools.python.common.protection import require_work_target
from tools.python.common.paths import INTERFACE_DATABASE, LEGACY_INTERFACE_DATABASE

OLD_LINK_COLUMNS = 'id link extracted_title release_year variant quality method dual_audio movie_id'.split()
FLAGS = ('is_pack', 'is_corto')


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def snapshot(connection):
    result = {}
    for (table,) in connection.execute("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' ORDER BY name"):
        columns = [r[1] for r in connection.execute('PRAGMA table_info("' + table + '")')]
        rows = [dict(zip(columns, row)) for row in connection.execute('SELECT * FROM "' + table + '"')]
        result[table] = rows
    return result


def stable(rows):
    return sorted(json.dumps(row, ensure_ascii=False, sort_keys=True, separators=(',', ':')) for row in rows)


def migrate(database, manifest, expected_sha256=None):
    database = require_work_target(database).resolve(strict=True)
    before_hash = hashlib.sha256(database.read_bytes()).hexdigest()
    if expected_sha256:
        require(before_hash == expected_sha256.lower(), 'Database changed since the reviewed snapshot.')
    require(database.name in (INTERFACE_DATABASE.name, LEGACY_INTERFACE_DATABASE.name),
            'Select a same-named independent working copy.')
    connection = sqlite3.connect(database.as_uri() + '?mode=rw', uri=True)
    try:
        connection.execute('PRAGMA foreign_keys=ON')
        connection.execute('PRAGMA busy_timeout=5000')
        connection.execute('BEGIN IMMEDIATE')
        require(hashlib.sha256(database.read_bytes()).hexdigest() == before_hash, 'Database changed before acquiring the write lock.')
        before = snapshot(connection)
        require(len(before) == 21, 'Expected the 21 compact catalog tables.')
        columns = [r[1] for r in connection.execute('PRAGMA table_info(links)')]
        require(columns in (OLD_LINK_COLUMNS, OLD_LINK_COLUMNS + list(FLAGS)), 'Unexpected links schema.')
        for name in FLAGS:
            if name not in columns:
                connection.execute('ALTER TABLE links ADD COLUMN ' + name + ' INTEGER NOT NULL DEFAULT 0 CHECK (' + name + ' IN (0,1))')
        for field, entries in [('is_pack', manifest['pack_links']), ('is_corto', manifest['short_links'])]:
            for item in entries:
                row = connection.execute('SELECT link,movie_id FROM links WHERE id=?', (item['id'],)).fetchone()
                require(row is not None and row[0] == item['link'], 'Reviewed URL no longer matches link ' + str(item['id']))
                if 'movie_id' in item:
                    require(row[1] == item['movie_id'], 'Reviewed film association changed for link ' + str(item['id']))
                connection.execute('UPDATE links SET ' + field + '=1 WHERE id=? AND ' + field + '=0', (item['id'],))
        for item in manifest['remove_links']:
            row = connection.execute('SELECT link,movie_id FROM links WHERE id=?', (item['id'],)).fetchone()
            if row is not None:
                require(row == (item['link'], item['movie_id']), 'Excluded season link changed; aborting.')
                connection.execute('DELETE FROM links WHERE id=?', (item['id'],))
        for movie_id in manifest['remove_movies']:
            require(not connection.execute('SELECT 1 FROM links WHERE movie_id=?', (movie_id,)).fetchone(), 'Excluded season still has links.')
            row = connection.execute('SELECT * FROM movie WHERE id=?', (movie_id,)).fetchone()
            if row is not None:
                names = [r[1] for r in connection.execute('PRAGMA table_info(movie)')]
                expected = manifest['excluded_movie_records'][str(movie_id)]
                require(dict(zip(names, row)) == expected, 'Excluded season identity changed; aborting.')
            connection.execute('DELETE FROM movie WHERE id=?', (movie_id,))
        for item in manifest.get('metadata_additions', []):
            values = [item[k] for k in ('movie_id', 'original_language', 'genres', 'director_names')]
            existing = connection.execute('SELECT movie_id,original_language,genres,director_names FROM movie_metadata WHERE movie_id=?', (item['movie_id'],)).fetchone()
            if existing is None:
                connection.execute('INSERT INTO movie_metadata(movie_id,original_language,genres,director_names) VALUES(?,?,?,?)', values)
            else:
                require(existing == tuple(values), 'Reviewed documentary metadata changed; aborting.')

        after = snapshot(connection)
        removed_links = {r['id'] for r in manifest['remove_links']}
        removed_movies = set(manifest['remove_movies'])
        require(set(before) == set(after), 'Unexpected table changes.')
        for table, rows in before.items():
            if table == 'links':
                expected = [{k: r[k] for k in OLD_LINK_COLUMNS} for r in rows if r['id'] not in removed_links]
                actual = [{k: r[k] for k in OLD_LINK_COLUMNS} for r in after[table]]
            elif table == 'movie':
                expected = [r for r in rows if r['id'] not in removed_movies]
                actual = after[table]
            elif table == 'movie_metadata':
                expected = list(rows)
                existing_ids = {r['movie_id'] for r in rows}
                expected += [{k: item[k] for k in ('movie_id', 'original_language', 'genres', 'director_names')}
                             for item in manifest.get('metadata_additions', []) if item['movie_id'] not in existing_ids]
                actual = after[table]
            else:
                expected, actual = rows, after[table]
            require(stable(expected) == stable(actual), 'Unrelated data changed in ' + table)
        require(not connection.execute('SELECT 1 FROM links WHERE is_pack=1 AND is_corto=1 LIMIT 1').fetchone(), 'A multi-film pack cannot be one individual short.')
        require(not connection.execute('PRAGMA foreign_key_check').fetchall(), 'Foreign key failure.')
        require(connection.execute('PRAGMA quick_check').fetchone()[0] == 'ok', 'SQLite integrity failure.')
        counts = dict(zip(['links', 'packs', 'shortLinks'],
                          connection.execute('SELECT count(*),sum(is_pack),sum(is_corto) FROM links').fetchone()))
        counts['movies'] = connection.execute('SELECT count(*) FROM movie').fetchone()[0]
        connection.commit()
    except BaseException:
        connection.rollback()
        raise
    finally:
        connection.close()
    return {'database': str(database), 'beforeSha256': before_hash,
            'afterSha256': hashlib.sha256(database.read_bytes()).hexdigest(),
            'counts': counts, 'preservedOtherTables': 18,
            'reviewedMetadataAdditions': [m['movie_id'] for m in manifest.get('metadata_additions', [])], 'foreignKeyErrors': 0,
            'quickCheck': 'ok', 'deferredPackLinks': manifest.get('deferred_packs', [])}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--database', type=Path, required=True)
    parser.add_argument('--manifest', type=Path, default=Path(__file__).with_name('link-flag-classification.json'))
    parser.add_argument('--expected-sha256')
    parser.add_argument('--report', type=Path)
    args = parser.parse_args()
    report_path = require_work_target(args.report) if args.report else None
    manifest = json.loads(args.manifest.read_text(encoding='utf-8'))
    result = migrate(args.database, manifest, args.expected_sha256)
    output = json.dumps(result, ensure_ascii=False, indent=2)
    if args.report:
        report_path.write_text(output, encoding='utf-8')
    print(output)


if __name__ == '__main__':
    main()
