"""Reconcile official Mosfilm records, retaining ambiguous works for review.

Membership is sourced only from Mosfilm. TMDb supplies identities and display
titles, not membership. Series and unknown formats remain in the coverage audit.
"""
import argparse
import collections
import concurrent.futures
import datetime
import hashlib
import json
import pathlib
import re
import sys
import time
import urllib.parse
import urllib.request

from tools.python.collections.prepare_editorial_collections import normalize


TRANSLIT = dict(zip('абвгдеёжзийклмнопрстуфхцчшщъыьэюя',
                    ['a','b','v','g','d','e','e','zh','z','i','i','k','l','m','n','o','p','r','s','t','u','f','kh','ts','ch','sh','shch','','y','','e','yu','ya']))


def name_key(text):
    value = ''.join(TRANSLIT.get(c, c) for c in text.casefold())
    return re.sub(r'c(?!h)', 'k', normalize(value)).replace('x', 'ks').replace('ya', 'ia').replace('yu', 'iu').replace('iy', 'y').replace('ii', 'y')


def director_matches(official, people):
    if not official:
        return False
    official_names = [part.strip() for part in official.split(',') if part.strip()]
    for name in official_names:
        surname = name_key(name.split()[0])
        for person in people:
            for version in (person.get('name', ''), person.get('original_name', '')):
                words = [name_key(x) for x in re.findall(r'\w+', version)]
                if surname in words:
                    return True
    return False


def title_key(title):
    title = title.replace('№', 'N').replace('N°', 'N').replace('Nº', 'N')
    return normalize(title)


def queries_for(title):
    queries = [title]
    stripped = re.sub(r'\([^)]*(?:верси|серийн)[^)]*\)', '', title, flags=re.I).strip()
    if stripped and stripped != title:
        queries.append(stripped)
    # Keep the subtitle of a separately named film part; do not collapse the cycle.
    part = re.sub(r'\bФильм\s+\d+(?:-?й)?\.?\s*', '', title, flags=re.I).strip()
    if part != title:
        queries.append(part)
    return list(dict.fromkeys(queries))


def source_format(row):
    props = row.get('properties', {})
    if re.search(r'\b(?:теле)?сериал\w*', row['title'], re.I):
        return 'EXCLUDED_SERIES', 'La ficha oficial identifica explícitamente una serie'
    kind = props.get('Вид', '').casefold()
    episode_text = props.get('Количество серий', '')
    episodes = int(episode_text) if episode_text.isdigit() else 0
    if kind in ('кинофильм', 'киноальманах'):
        return 'FILM', 'La ficha oficial la clasifica como película cinematográfica'
    if kind == 'телефильм' and episodes > 2:
        return 'REVIEW_TV_MULTIPART', 'Telefilme de más de dos partes; requiere comprobar el formato'
    if kind == 'телефильм':
        return 'REVIEW_TV', 'Telefilme; comprobar que corresponde a una película'
    return 'REVIEW_FORMAT', 'La ficha oficial no especifica el formato'


def resolve(args):
    source = json.loads(args.source.read_text(encoding='utf-8'))
    reviews = json.loads(args.reviews.read_text(encoding='utf-8')) if args.reviews else {}
    args.cache.mkdir(parents=True, exist_ok=True)
    token = args.token_file.read_text(encoding='utf-8').strip()

    def api(endpoint, **params):
        params.setdefault('language', 'en-US')
        path = endpoint + '?' + urllib.parse.urlencode(params)
        cache = args.cache / (hashlib.sha256(path.encode()).hexdigest() + '.json')
        if cache.exists():
            return json.loads(cache.read_text(encoding='utf-8'))
        request = urllib.request.Request('https://api.themoviedb.org/3' + path,
                                        headers={'Authorization': 'Bearer ' + token, 'Accept': 'application/json'})
        for attempt in range(4):
            try:
                with urllib.request.urlopen(request, timeout=25) as response:
                    value = json.load(response)
                import threading
                temporary = cache.with_suffix('.' + str(threading.get_ident()) + '.tmp')
                temporary.write_text(json.dumps(value, ensure_ascii=False), encoding='utf-8')
                temporary.replace(cache)
                return value
            except Exception:
                if attempt == 3:
                    raise
                time.sleep(2 ** attempt)

    def candidates(media, row):
        year = row.get('releaseYear')
        found = {}
        for query in queries_for(row['title']):
            response = api('/search/' + media, query=query, include_adult='false')
            results = list(response.get('results', []))
            # Common titles can hide older releases on later relevance pages.
            if response.get('total_pages', 1) > 1 and year:
                field = 'year' if media == 'movie' else 'first_air_date_year'
                results += api('/search/' + media, query=query, **{field: year}).get('results', [])
            allowed_titles = {title_key(x) for x in queries_for(row['title'])}
            for item in results:
                date = item.get('release_date' if media == 'movie' else 'first_air_date', '')
                item_year = int(date[:4]) if date[:4].isdigit() else None
                if year is None or item_year is None or abs(year - item_year) > 3:
                    continue
                fields = ('title', 'original_title') if media == 'movie' else ('name', 'original_name')
                item_titles = {title_key(item.get(field, '')) for field in fields}
                if not item_titles.intersection(allowed_titles) and media == 'movie':
                    alternatives = api('/movie/' + str(item['id']) + '/alternative_titles')
                    item_titles.update(title_key(x['title']) for x in alternatives.get('titles', []))
                    if not item_titles.intersection(allowed_titles):
                        translations = api('/movie/' + str(item['id']) + '/translations')
                        item_titles.update(title_key(x.get('data', {}).get('title', '')) for x in translations.get('translations', []))
                if item_titles.intersection(allowed_titles):
                    found[item['id']] = item
        return found

    def reconcile(row):
        result = dict(row)
        classification, reason = source_format(row)
        if row.get('fetchError'):
            result.update(classification='PENDING_FORMAT', reason='No se pudo consultar la ficha oficial')
            return result
        if classification == 'EXCLUDED_SERIES':
            result.update(classification=classification, reason=reason)
            return result
        try:
            movie_candidates = candidates('movie', row)
            verified = {}
            for tmdb_id, item in movie_candidates.items():
                details = api('/movie/' + str(tmdb_id), append_to_response='credits,external_ids')
                directors = [p for p in details.get('credits', {}).get('crew', []) if p.get('job') == 'Director']
                checked_director = director_matches(row.get('directors', ''), directors)
                if checked_director:
                    verified[tmdb_id] = (item, details)
            if classification != 'FILM':
                tv = candidates('tv', row)
                verified_tv = []
                for tv_id in tv:
                    details = api('/tv/' + str(tv_id), append_to_response='credits')
                    people = list(details.get('created_by', [])) + [p for p in details.get('credits', {}).get('crew', []) if p.get('job') == 'Director']
                    if not director_matches(row.get('directors', ''), people):
                        aggregate = api('/tv/' + str(tv_id) + '/aggregate_credits')
                        people += [p for p in aggregate.get('crew', []) if any(job.get('job') == 'Director' for job in p.get('jobs', []))]
                    if director_matches(row.get('directors', ''), people):
                        verified_tv.append(tv_id)
                if verified_tv and not verified:
                    result.update(classification='EXCLUDED_SERIES', reason='Título, año y dirección/creación contrastados con una obra televisiva',
                                  tvCandidates=sorted(tv), verifiedTvCandidates=sorted(verified_tv))
                    return result
                if verified_tv or not verified:
                    result.update(classification='PENDING_FORMAT', reason=reason, tvCandidates=sorted(tv), verifiedTvCandidates=sorted(verified_tv), movieCandidates=sorted(verified))
                    return result
            if len(verified) == 1:
                tmdb_id, (item, details) = next(iter(verified.items()))
                result.update(classification='FILM_IDENTIFIED', reason='Título y año compatibles; dirección contrastada con la ficha oficial',
                              tmdbId=tmdb_id, imdbId=details.get('external_ids', {}).get('imdb_id'),
                              displayTitle=details.get('title', row['title']), originalTitle=details.get('original_title'),
                              identityMethod='REVIEWED_OFFICIAL_DIRECTOR', tmdbReleaseDate=details.get('release_date'),
                              providerDirectors=[p['name'] for p in details['credits']['crew'] if p.get('job') == 'Director'])
            else:
                result.update(classification='FILM_PENDING_IDENTITY', reason='No se obtuvo una identidad única contrastada por título, año y dirección',
                              movieCandidates=sorted(movie_candidates), verifiedCandidates=sorted(verified))
        except Exception as error:
            result.update(classification='FILM_PENDING_IDENTITY' if classification == 'FILM' else 'PENDING_FORMAT',
                          reason='La comprobación de identidad no pudo completarse', error=type(error).__name__)
        return result

    resolved = []
    def cached(row):
        path = args.cache / ('resolved-' + hashlib.sha256(row['sourceUrl'].encode()).hexdigest() + '.json')
        if path.exists():
            previous = json.loads(path.read_text(encoding='utf-8'))
            if row['sourceUrl'] not in reviews and (previous.get('resolverVersion') == 3 or previous.get('classification') == 'FILM_IDENTIFIED'):
                return previous
        result = reconcile(row)
        result['resolverVersion'] = 3
        if row['sourceUrl'] in reviews:
            review = reviews[row['sourceUrl']]
            if row['title'] != review['title'] or row['releaseYear'] != review['sourceYear']:
                raise ValueError('Reviewed source identity changed: ' + row['sourceUrl'])
            details = api('/movie/' + str(review['tmdbId']), append_to_response='credits,external_ids')
            directors = [p for p in details.get('credits', {}).get('crew', []) if p.get('job') == 'Director']
            if title_key(details.get('original_title', '')) != title_key(row['title']) or not director_matches(row.get('directors', ''), directors):
                raise ValueError('Reviewed provider identity changed: ' + row['sourceUrl'])
            result.update(classification='FILM_IDENTIFIED', reason=review['reason'], tmdbId=review['tmdbId'],
                          imdbId=details.get('external_ids', {}).get('imdb_id'), displayTitle=details['title'],
                          originalTitle=details['original_title'], identityMethod='REVIEWED_OFFICIAL_DIRECTOR',
                          tmdbReleaseDate=details.get('release_date'), providerDirectors=[p['name'] for p in directors], review=review)
        path.write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding='utf-8')
        return result

    with concurrent.futures.ThreadPoolExecutor(max_workers=args.workers) as executor:
        for index, row in enumerate(executor.map(cached, source['entries']), 1):
            resolved.append(row)
            if index % 50 == 0:
                print('Reconciled', index, '/', source['sourceCount'], flush=True)

    # Merge only shared verified identities, preserving every official source URL.
    groups = collections.OrderedDict()
    for row in resolved:
        if row['classification'] == 'FILM_IDENTIFIED':
            group_key = ('TMDB', row['tmdbId'])
        elif row['classification'] == 'FILM_PENDING_IDENTITY':
            group_key = ('SOURCE', row['sourceUrl'])
        else:
            continue
        groups.setdefault(group_key, []).append(row)
    members, pending = [], []
    for position, rows in enumerate(groups.values(), 1):
        row = rows[0]
        entry = {k: row[k] for k in ('title', 'releaseYear', 'sourceUrl')}
        entry.update(position=position, selectionYear=2026,
                     sourceRecords=[{k: item.get(k) for k in ('sourceUrl','title','releaseYear','directors','properties','sourceSha256')} for item in rows])
        if row.get('tmdbId'):
            entry.update({k: row.get(k) for k in ('tmdbId','imdbId','displayTitle','originalTitle','identityMethod','tmdbReleaseDate','providerDirectors')})
            members.append(entry)
        else:
            entry.update(identityMethod='OFFICIAL_SOURCE_UNRESOLVED', reason=row['reason'])
            pending.append(entry)
    pending_identity_count = len(pending)
    for row in resolved:
        if row['classification'] != 'PENDING_FORMAT':
            continue
        pending.append(dict(position=len(members) + len(pending) + 1, title=row['title'], releaseYear=row.get('releaseYear'),
                            sourceUrl=row['sourceUrl'], identityMethod='OFFICIAL_SOURCE_UNRESOLVED', reviewKind='FORMAT',
                            reason=row['reason'], sourceRecords=[{k:row.get(k) for k in ('sourceUrl','title','releaseYear','directors','properties','sourceSha256')}]))
    collection = dict(key='mosfilm-catalog-2026', name='Mosfilm', sourceLabel='Mosfilm',
                      sourceUrl=source['sourceUrl'], edition='Catálogo 2026', kind='CATALOG', members=members, pendingMembers=pending)
    result = dict(cutoffYear=2026, capturedAt=source['capturedAt'], collections=[collection])
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(result, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    audit = {'sourceCount': source['sourceCount'], 'classificationCounts': dict(collections.Counter(r['classification'] for r in resolved)),
             'identifiedFilmGroups': len(members), 'pendingFilmGroups': pending_identity_count, 'pendingFormatRecords': len(pending) - pending_identity_count, 'records': resolved}
    args.audit.write_text(json.dumps(audit, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    assert len(resolved) == len({r['sourceUrl'] for r in resolved}) == source['sourceCount']
    print('Reconciliation complete:', {k:v for k,v in audit.items() if k != 'records'}, flush=True)


if __name__ == '__main__':
    sys.stdout.reconfigure(encoding='utf-8')
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ('source', 'cache', 'token-file', 'output', 'audit'):
        parser.add_argument('--' + name, type=pathlib.Path, required=True)
    parser.add_argument('--reviews', type=pathlib.Path)
    parser.add_argument('--workers', type=int, default=3, choices=range(1, 5))
    resolve(parser.parse_args())
