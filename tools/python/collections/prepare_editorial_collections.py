"""Prepare auditable editorial selections from captured official sources.

Uses the shared maintenance database, never the browser projection. Source
captures and prepared JSON are archived there; catalog rows are not changed.
Unresolved identities remain explicit and must be reviewed before import.
"""
import argparse
import collections
from contextlib import closing
import datetime
import json
import pathlib
import re
import sqlite3
import sys
import unicodedata

sys.dont_write_bytecode = True
from tools.python.catalog.catalog_work import archive, validate_work_schema
from tools.python.common.single_database import DATABASE, WORK_DATABASE, ROOT

SOURCE_FILES = ('afi-2007.json', 'cesar.html', 'japan-winners.json')
EMBEDDED = ROOT / 'shared/catalog-embedded.js'


def require(condition, message):
    if not condition:
        raise ValueError(message)


def same_file(left, right):
    left, right = pathlib.Path(left), pathlib.Path(right)
    return left.resolve() == right.resolve() or (left.exists() and right.exists() and left.samefile(right))


def validate_paths(source_dir, database, output):
    require(database.is_file(), 'Se requiere la base intermedia existente; no se crea otra SQLite.')
    require(not any(same_file(database, path) for path in (DATABASE, EMBEDDED)),
            'La base de las interfaces no se admite como base de trabajo.')
    require(source_dir.is_dir(), 'No existe la carpeta de capturas oficiales.')
    if output is not None:
        require(output.suffix.lower() == '.json', 'La exportación opcional debe ser JSON.')
        protected = (database, DATABASE, EMBEDDED, *(source_dir / name for name in SOURCE_FILES))
        require(not any(same_file(output, path) for path in protected),
                'La salida no puede sobrescribir una base, la interfaz ni las capturas de entrada.')


def normalize(title):
    title = title.replace('œ', 'oe').replace('Œ', 'Oe').replace('æ', 'ae').replace('Æ', 'Ae')
    return ''.join(c for c in unicodedata.normalize('NFKD', title).casefold()
                   if c.isalnum())


def definitions(captures):
    afi = json.loads(captures['afi-2007.json'].decode('utf-8'))['entries']
    require(len(afi) == 100 and {x['position'] for x in afi} == set(range(1, 101)), 'Captura AFI incompleta.')
    html = captures['cesar.html'].decode('utf-8')
    years = json.JSONDecoder().raw_decode(html.split('var palmares_year_list = ', 1)[1])[0]
    cesar = []
    for year, groups in sorted(years.items()):
        if not 1976 <= int(year) <= 2026:
            continue
        for group in groups:
            if group['nomPrix'] not in ('Meilleur Film', "Meilleur Film de l'année"):
                continue
            for row in group['palmares']:
                if row.get('recompense') is True:
                    film = row['film']
                    cesar.append(dict(title=film['titre'].strip(), selectionYear=int(year),
                                      sourceUrl='https://www.academie-cinema.org/films/' + film['slug'] + '/'))
    # 1984 has two co-winners; 1987 uses the historic award name.
    require(len(cesar) == 52 and {x['selectionYear'] for x in cesar} == set(range(1976, 2027)), 'Captura César incompleta.')
    require(collections.Counter(x['selectionYear'] for x in cesar)[1984] == 2, 'Falta el empate César de 1984.')
    japan = json.loads(captures['japan-winners.json'].decode('utf-8'))
    require(len(japan) == 49 and {x['selectionYear'] for x in japan} == set(range(1978, 2027)), 'Captura Japan Academy incompleta.')
    return [
        dict(key='afi-100-2007', name='AFI 100', sourceLabel='AFI',
             sourceUrl='https://www.afi.com/afis-100-years-100-movies-10th-anniversary-edition/',
             edition='2007', members=afi),
        dict(key='cesar-best-film-2026', name='César · Mejor película', sourceLabel='Académie des César',
             sourceUrl='https://www.academie-cinema.org/palmares/', edition='1976–2026', members=cesar),
        dict(key='japan-academy-best-film-2026', name='Japón · Mejor película', sourceLabel='Japan Academy',
             sourceUrl='https://www.japan-academy-prize.jp/prizes', edition='1978–2026', members=japan),
    ]


def resolve_members(selections, connection):
    identities = {}
    aliases = collections.defaultdict(set)
    for movie, year, title, original, tmdb, imdb in connection.execute('''
            SELECT id,release_year,canonical_title,original_title,tmdb_id,imdb_id
            FROM movie WHERE match_status='MATCHED' AND tmdb_id IS NOT NULL ORDER BY id'''):
        identities[movie] = (year, tmdb, imdb)
        for value in (title, original):
            if value:
                aliases[normalize(value)].add(movie)
    for collection in selections:
        for position, member in enumerate(sorted(collection['members'], key=lambda x: x.get('position') or x['selectionYear']), 1):
            member['position'] = position
            candidates = set()
            for title in (member['title'], member.get('englishTitle')):
                if title:
                    candidates.update(aliases[normalize(title)])
            if member.get('releaseYear'):
                candidates = {x for x in candidates if identities[x][0] == member['releaseYear']}
            else:
                # Ceremony year is not the release year; it only bounds plausible candidates.
                candidates = {x for x in candidates if member['selectionYear'] - 2 <= identities[x][0] < member['selectionYear']}
            tmdb_ids = {identities[x][1] for x in candidates}
            if len(tmdb_ids) == 1:
                chosen = min(candidates)
                year, tmdb, imdb = identities[chosen]
                member.update(releaseYear=year, tmdbId=tmdb, imdbId=imdb, identityMethod='LOCAL_EXACT_ALIAS_YEAR')
            else:
                member.update(identityMethod='UNRESOLVED', candidates=sorted(tmdb_ids))
        collection['members'].sort(key=lambda x: x['position'])
    return selections


def prepare(source_dir, database=WORK_DATABASE, output=None):
    source_dir, database = pathlib.Path(source_dir), pathlib.Path(database)
    output = None if output is None else pathlib.Path(output)
    validate_paths(source_dir, database, output)
    captures = {name: (source_dir / name).read_bytes() for name in SOURCE_FILES}
    selections = definitions(captures)
    # rw requires an existing file. Validate its maintenance marker and current
    # schema before any write; the browser catalog cannot pass this check.
    with closing(sqlite3.connect(database.resolve().as_uri() + '?mode=rw', uri=True, timeout=15)) as connection, connection:
        connection.execute('PRAGMA foreign_keys=ON')
        validate_work_schema(connection)
        connection.execute('BEGIN IMMEDIATE')
        validate_work_schema(connection)
        resolve_members(selections, connection)
        result = dict(capturedAt=datetime.datetime.now(datetime.timezone.utc).isoformat(), cutoffYear=2026, collections=selections)
        payload = (json.dumps(result, ensure_ascii=False, indent=2) + '\n').encode('utf-8')
        for name, data in captures.items():
            archive(connection, 'editorial-source', name, data)
        archive(connection, 'editorial-prepared', 'editorial-collections-2026.json', payload)
    if output is not None:
        output.parent.mkdir(parents=True, exist_ok=True)
        output.write_bytes(payload)
    for collection in selections:
        unresolved = [x for x in collection['members'] if x['identityMethod'] == 'UNRESOLVED']
        print(collection['name'], len(collection['members']), 'unresolved:', len(unresolved))
        for member in unresolved:
            print(' ', member['position'], member['title'], member.get('releaseYear'), member['selectionYear'], member.get('candidates'))
    return result


def parser():
    arguments = argparse.ArgumentParser(description=__doc__)
    arguments.add_argument('--sources', type=pathlib.Path, required=True)
    arguments.add_argument('--work-db', '--db', dest='work_db', type=pathlib.Path, default=WORK_DATABASE,
                           help='Base intermedia común existente; --db se conserva como alias.')
    arguments.add_argument('--output', type=pathlib.Path, help='Copia JSON opcional del resultado archivado en la intermedia.')
    return arguments


if __name__ == '__main__':
    sys.stdout.reconfigure(encoding='utf-8')
    args = parser().parse_args()
    prepare(args.sources, args.work_db, args.output)
