"""Prepare IMDb heading titles for the personal, offline V2 catalog."""
import argparse
import gzip
import json
import re
import sqlite3
from collections import defaultdict
from pathlib import Path

from tools.python.common.paths import INTERFACE_DATABASE, ROOT

OUTPUT = ROOT / 'private' / 'imdb-titles.js'
ATTRIBUTION = 'Information courtesy of IMDb (https://www.imdb.com). Used with permission.'
SPANISH_REGIONS = (b'GT', b'MX', b'ES', b'AR', b'CO', b'CL', b'PE', b'VE', b'UY',
                   b'CR', b'EC', b'BO', b'PY', b'PA', b'DO', b'HN', b'SV', b'NI', b'CU', b'PR')
ENGLISH_REGIONS = (b'US', b'XWW', b'GB', b'CA', b'AU', b'NZ', b'IE')
MISSING = b'\\N'


def display_rank(language, region, regions, expected_language, types):
    if language != expected_language and (language != MISSING or region not in regions or region == b'XWW'):
        return None
    if b'imdbDisplay' in types:
        display_priority = 0
    elif types <= {MISSING, b'original'}:
        display_priority = 1
    else:
        return None
    return (regions.index(region) if region in regions else len(regions), display_priority)


def preferred(choices):
    for rank in sorted(choices):
        values = choices[rank]
        if len(values) == 1:
            return next(iter(values))
    return None


def read_titles(dataset, ids):
    candidates = {}
    columns = b'titleId\tordering\ttitle\tregion\tlanguage\ttypes\tattributes\tisOriginalTitle'
    with gzip.open(dataset, 'rb') as source:
        if source.readline().rstrip(b'\r\n') != columns:
            raise ValueError('Encabezado de title.akas.tsv.gz inesperado')
        for line in source:
            imdb_id, _, remainder = line.partition(b'\t')
            if imdb_id not in ids:
                continue
            _, _, rest = remainder.partition(b'\t')
            raw_title, region, language, raw_types, _, original = rest.rstrip(b'\r\n').rsplit(b'\t', 5)
            raw_title = raw_title.strip()
            if not raw_title or raw_title == MISSING:
                continue
            types = set(raw_types.split(b','))
            spanish, english, originals = candidates.setdefault(imdb_id, (defaultdict(set), defaultdict(set), set()))
            for choices, regions, code in ((spanish, SPANISH_REGIONS, b'es'), (english, ENGLISH_REGIONS, b'en')):
                rank = display_rank(language, region, regions, code, types)
                if rank is not None:
                    choices[rank].add(raw_title.decode('utf-8'))
            if original == b'1':
                originals.add(raw_title.decode('utf-8'))
    return {
        imdb_id.decode('ascii'): (preferred(spanish), preferred(english), next(iter(originals)) if len(originals) == 1 else None)
        for imdb_id, (spanish, english, originals) in candidates.items()
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('akas', type=Path, help='Archivo oficial title.akas.tsv.gz de IMDb')
    parser.add_argument('--database', type=Path, default=INTERFACE_DATABASE)
    args = parser.parse_args()
    with sqlite3.connect(args.database.resolve().as_uri() + '?mode=ro', uri=True) as connection:
        rows = connection.execute("""
            SELECT imdb_id FROM movie
            WHERE match_status IN ('MATCHED', 'IDENTIFIED_IMDB_ONLY') AND imdb_id IS NOT NULL
        """)
        ids = {value.encode('ascii') for (value,) in rows if re.fullmatch(r'tt[0-9]+', value)}
    titles = {key: value for key, value in read_titles(args.akas, ids).items() if any(value)}
    if not titles:
        raise ValueError('No hay títulos de IMDb para las identidades del catálogo')
    OUTPUT.parent.mkdir(parents=True, exist_ok=True)
    data = json.dumps(titles, ensure_ascii=True, separators=(',', ':'), sort_keys=True)
    OUTPUT.write_text(f'// {ATTRIBUTION}\nwindow.MediaBuscaImdbTitles = {data};\n', encoding='utf-8')
    spanish = sum(bool(values[0]) for values in titles.values())
    english = sum(bool(values[1]) for values in titles.values())
    both = sum(bool(values[0] and values[1]) for values in titles.values())
    print(f'IMDb IDs: {len(ids)}. Español: {spanish}. Inglés: {english}. Ambos: {both}.')
    print(OUTPUT)


if __name__ == '__main__':
    main()
