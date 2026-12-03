"""Resolve editorial members against TMDb without changing catalog identities.

API responses are cached, tokens are never printed or persisted. A result must
match a title or verified alternative title and a plausible release year.
"""
import argparse
import concurrent.futures
import hashlib
import json
import pathlib
import re
import sys
import time
import urllib.parse
import urllib.request

from tools.python.collections.prepare_editorial_collections import normalize


def resolve(args):
    token = args.token_file.read_text(encoding='utf-8').strip()
    args.cache.mkdir(parents=True, exist_ok=True)

    def get(endpoint, **params):
        params.setdefault('language', 'en-US')
        path = endpoint + '?' + urllib.parse.urlencode(params)
        cache = args.cache / (hashlib.sha256(path.encode()).hexdigest() + '.json')
        if cache.exists():
            return json.loads(cache.read_text(encoding='utf-8'))
        request = urllib.request.Request('https://api.themoviedb.org/3' + path,
                                        headers={'Authorization': 'Bearer ' + token, 'Accept': 'application/json'})
        for attempt in range(3):
            try:
                with urllib.request.urlopen(request, timeout=25) as response:
                    value = json.load(response)
                cache.write_text(json.dumps(value, ensure_ascii=False), encoding='utf-8')
                return value
            except Exception:
                if attempt == 2:
                    raise
                time.sleep(1 + attempt)

    def identity(member):
        if member.get('tmdbId'):
            return member
        queries = [member['title']]
        without_parenthesis = re.sub(r'[（(].*?[）)]', '', member['title']).strip()
        if without_parenthesis and without_parenthesis != member['title']:
            queries.append(without_parenthesis)
        if member.get('englishTitle'):
            queries.append(member['englishTitle'])
        if ' or:' in member['title']:
            queries.append(member['title'].split(' or:')[0])
        source_titles = {normalize(title) for title in queries}
        expected = member.get('releaseYear', member['selectionYear'] - 1)
        candidates = {}
        for query in queries:
            params = dict(query=query, include_adult='false')
            if member.get('releaseYear'):
                params['year'] = member['releaseYear']
            for result in get('/search/movie', **params)['results']:
                date = result.get('release_date', '')
                year = int(date[:4]) if date[:4].isdigit() else None
                tolerance = 0 if 'releaseYear' in member else 1
                if year is None or abs(year - expected) > tolerance:
                    continue
                titles = {normalize(result.get('title', '')), normalize(result.get('original_title', ''))}
                if not titles.intersection(source_titles):
                    alt = get('/movie/' + str(result['id']) + '/alternative_titles')
                    titles.update(normalize(x['title']) for x in alt.get('titles', []))
                if titles.intersection(source_titles):
                    candidates[result['id']] = result
        if len(candidates) != 1:
            member['identityMethod'] = 'UNRESOLVED'
            member['candidates'] = [{'tmdbId': x['id'], 'title': x['title'], 'releaseDate': x.get('release_date')}
                                    for x in candidates.values()]
            return member
        match = next(iter(candidates.values()))
        details = get('/movie/' + str(match['id']), append_to_response='external_ids')
        member.update(tmdbId=match['id'], imdbId=details.get('external_ids', {}).get('imdb_id'),
                      releaseYear=int(match['release_date'][:4]), identityMethod='TMDB_EXACT_TITLE_YEAR',
                      identitySource='https://www.themoviedb.org/movie/' + str(match['id']),
                      displayTitle=match['title'], originalTitle=match.get('original_title'))
        member.pop('candidates', None)
        return member

    snapshot = json.loads(args.input.read_text(encoding='utf-8'))
    members = [member for collection in snapshot['collections'] for member in collection['members']]
    with concurrent.futures.ThreadPoolExecutor(max_workers=3) as executor:
        for index, _ in enumerate(executor.map(identity, members), 1):
            if index % 25 == 0:
                print('Identities checked:', index, flush=True)
    args.output.write_text(json.dumps(snapshot, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    for collection in snapshot['collections']:
        unresolved = [m for m in collection['members'] if not m.get('tmdbId')]
        print(collection['name'], 'members:', len(collection['members']), 'unresolved:', len(unresolved))
        for member in unresolved:
            print(json.dumps(member, ensure_ascii=False))


if __name__ == '__main__':
    sys.stdout.reconfigure(encoding='utf-8')
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ('input', 'output', 'cache', 'token-file'):
        parser.add_argument('--' + name, type=pathlib.Path, required=True)
    resolve(parser.parse_args())
