"""Reconcile and archive source-backed awards in the private maintenance catalog."""
import argparse
from collections import Counter, defaultdict
import gzip
import hashlib
import json
from pathlib import Path
import re
import sqlite3

from tools.python.common.protection import require_work_target
import unicodedata


DDL = '''CREATE TABLE movie_award(
    movie_id INTEGER NOT NULL REFERENCES movie(id) ON DELETE CASCADE,
    awarding_body TEXT NOT NULL, award_name TEXT NOT NULL,
    result TEXT NOT NULL CHECK(result IN ('WIN','NOMINATION')),
    event_key TEXT NOT NULL, award_year INTEGER, ceremony TEXT,
    recipients_json TEXT NOT NULL DEFAULT '[]' CHECK(json_valid(recipients_json) AND json_type(recipients_json)='array'),
    source_name TEXT NOT NULL, source_url TEXT, PRIMARY KEY(movie_id,event_key))'''
PRIORITY = {'official': 3, 'current': 2, 'historical': 1, 'editorial': 0}


def norm(value):
    ascii_text = unicodedata.normalize('NFKD', (value or '').casefold())
    return ' '.join(re.findall(r'[^\W_]+', ''.join(c for c in ascii_text if not unicodedata.combining(c))))


def category_identity(body, category):
    title = norm(category)
    if body in ('Óscar', 'BAFTA'):
        title = re.sub(r'^(academy award|bafta (?:film )?award) for ', '', title)
        family = {
            'motion picture': 'picture', 'outstanding picture': 'picture',
            'outstanding production': 'picture', 'outstanding motion picture': 'picture',
            'direction': 'directing', 'director': 'directing',
            'editing': 'film editing',
            'actor in a leading role': 'leading actor', 'actor': 'leading actor',
            'actress in a leading role': 'leading actress', 'actress': 'leading actress',
            'actor in a supporting role': 'supporting actor',
            'actress in a supporting role': 'supporting actress',
            'writing original screenplay': 'original screenplay',
            'writing adapted screenplay': 'adapted screenplay',
            'writing screenplay based on material from another medium': 'adapted screenplay',
            'writing screenplay based on material previously produced or published': 'adapted screenplay',
            'writing screenplay based on material previously produced or published for the screen': 'adapted screenplay',
            'writing screenplay written directly for the screen': 'original screenplay',
            'writing story and screenplay written directly for the screen': 'original screenplay',
            'music original score': 'original score', 'music original song': 'original song',
            'music scoring': 'original score',
            'sound recording': 'sound', 'sound mixing': 'sound',
            'make up hair': 'makeup and hairstyling', 'makeup': 'makeup and hairstyling',
            'art direction': 'production design',
            'documentary feature film': 'documentary feature',
            'documentary short film': 'documentary short', 'documentary short subject': 'documentary short',
            'short film animated': 'animated short film', 'short film live action': 'live action short film',
            'animated short': 'animated short film', 'live action short': 'live action short film',
        }
        if body=='Óscar':
            family.update({'foreign language film':'international feature film','film':'picture',
                           'animated feature':'animated feature film'})
        else:
            family.update({'foreign language film':'film not in the english language',
                           'film not in english language':'film not in the english language'})
        base = title.removeprefix('best ')
        if base.startswith('music original '):
            base = base.removeprefix('music ')
        semantic = family.get(base,base)
        return 'best picture' if semantic=='picture' else ('best film' if semantic=='film' else semantic)
    if body == 'Cannes':
        return {'award for best screenplay':'best screenplay', 'award for best director':'best director',
                'award for best actress':'best actress', 'award for best actor':'best actor'}.get(title, title)
    return title


def certamen(body, category):
    signals = norm(body + ' ' + category)
    if 'academy of motion picture arts and sciences' in signals or norm(body) in ('academy awards','oscar') or norm(category).startswith('academy award for'):
        return 'Óscar'
    if 'bafta' in signals or 'british academy of film and television arts' in signals:
        return 'BAFTA'
    if 'cannes' in signals or norm(category) in ('palme d or', 'palme d or short film'):
        return 'Cannes'
    if 'golden globe' in signals:
        return 'Globos de Oro'
    return body.strip() or category.strip()


def load_history(data, movies, report):
    history = sqlite3.connect(':memory:')
    history.deserialize(gzip.decompress(data))
    by_external = defaultdict(set)
    for movie_id, movie in movies.items():
        for field in ('imdb_id','tmdb_id'):
            if movie[field]:
                by_external[field, movie[field]].add(movie_id)
    mapping = {}
    for old_id, imdb, tmdb in history.execute('SELECT id,imdb_id,tmdb_id FROM movie'):
        matches = [by_external[field,value] for field,value in [('imdb_id',imdb),('tmdb_id',tmdb)] if by_external[field,value]]
        candidates = set.intersection(*matches) if matches else set()
        if len(candidates) == 1:
            candidate = next(iter(candidates))
            if all(not value or not movies[candidate][field] or movies[candidate][field] == value
                   for field,value in [('imdb_id',imdb),('tmdb_id',tmdb)]):
                mapping[old_id] = candidate
    recipients = defaultdict(list)
    for award, name in history.execute('''SELECT r.award_id,p.display_name FROM enrichment_award_recipient r
        JOIN enrichment_person p ON p.id=r.person_id WHERE p.display_name IS NOT NULL'''):
        if not re.fullmatch(r'Q\d+',name):
            recipients[award].append(name)
    result = []
    for row in history.execute('''SELECT id,movie_id,category_id,category,awarding_body,ceremony,award_date,
                                   result,source_key,issue,provider FROM enrichment_award WHERE active=1'''):
        award, old, category_id, category, body, ceremony, date, outcome, key, issue, provider = row
        if provider == 'EDITORIAL':
            continue
        movie = mapping.get(old)
        if movie is None:
            report['pending'].append({'historical_movie_id':old,'award_id':award,'reason':'identity'})
            continue
        year = re.match(r'^\+(\d{4})-',date or '')
        value = {'movie_id':movie,'category_id':category_id,'category':category,'body':body,'ceremony':ceremony,
                 'year':int(year[1]) if year else None,'recipients':recipients[award],'result':outcome,
                 'kind':'historical','source_name':'Wikidata (histórico)','source_key':str(award),
                 'url':'https://www.wikidata.org/wiki/' + (key.split('$',1)[0] if re.match(r'^Q\d+\$',key) else category_id or ''),
                 'issue':issue}
        result.append(value)
    history.close()
    return result


def title_index(movies):
    index = defaultdict(set)
    for movie_id, movie in movies.items():
        for title in [movie['canonical_title'], movie['original_title'] or '']:
            for alias in [title, re.sub(r'^the (.+)$',r'\1, the',title,flags=re.I), *re.split(r'[()]',title)]:
                if norm(alias):
                    index[norm(alias)].add(movie_id)
    return index


def link_official(records, movies, historical, report):
    titles = title_index(movies)
    history = defaultdict(set)
    for row in historical:
        category = row['category'] or ''
        body = certamen(row['body'] or '',category)
        history[body,row['year'],category_identity(body,category)].add(row['movie_id'])
    linked = []
    for record in records:
        year = record['year']
        body = record['body']
        category = category_identity(body,record['category'])
        candidates = set().union(*(titles[norm(title)] for title in record['aliases']))
        if record.get('imdb_id'):
            candidates = {i for i,movie in movies.items() if movie['imdb_id']==record['imdb_id']}
        compatible = {i for i in candidates if movies[i]['release_year'] is not None
                      and -1 <= year-movies[i]['release_year'] <= (2 if body=='Cannes' else 4)}
        corroborated = compatible & history[body,year,category]
        if record.get('director'):
            director = ''.join(sorted(norm(record['director']).split()))
            directed = {i for i in compatible if any(''.join(sorted(norm(name).split()))==director
                        for name in json.loads(movies[i]['director_names'] or '[]'))}
            compatible = {i for i in compatible if not json.loads(movies[i]['director_names'] or '[]') or i in directed}
            corroborated &= compatible
        else:
            directed = set()
        identified = {i for i in compatible if movies[i]['imdb_id'] or movies[i]['tmdb_id']}
        choice = compatible if record.get('imdb_id') else (corroborated or directed or identified)
        if len(choice) != 1:
            if candidates:
                report['official_unmatched'].append({'body':body,'year':year,'aliases':record['aliases'],'candidates':sorted(compatible)})
            continue
        if body=='Óscar' and category=='original song' and not record.get('candidate'):
            report['pending'].append({'movie_id':next(iter(choice)),'category':category,
                                      'year':year,'reason':'song_candidacy_unidentified'})
            continue
        linked.append({**record,'movie_id':next(iter(choice)),'kind':'official'})
    return linked


def people(row):
    result = {}
    for original in row.get('recipients',[]):
        name = re.sub(r'^(art direction|set decoration|production design|sound)\s*:\s*','',original,flags=re.I)
        parts = norm(name).split()
        if len(parts)>2:
            parts = [parts[0], *(p for p in parts[1:-1] if len(p)>1), parts[-1]]
        key = ''.join(parts)
        if key:
            result.setdefault(key,name)
    return result


def source_edition(row):
    category = row.get('category') or ''
    body = certamen(row.get('body') or '',category)
    return (row['movie_id'],body,category_identity(body,category),row.get('year') or row.get('ceremony'),
            row.get('source_name'),row.get('url'))


def song_candidates(rows, movie, report):
    named = defaultdict(list)
    unnamed = []
    for row in rows:
        if row.get('candidate'):
            named[norm(row['candidate'])].append(row)
        else:
            unnamed.append(row)
    if not named:
        matches,pending = candidates(rows)
        return [(None,people,claims) for people,claims in matches],pending
    for row in unnamed:
        known = {norm(name) for name in row.get('recipients', [])}
        matching = [name for name in named if name in known]
        if len(matching)==1:
            group = named[matching[0]]
            actual_people = [name for name in row['recipients'] if norm(name)!=matching[0]]
            group.append({**row,'recipients':actual_people})
        else:
            report['pending'].append({'movie_id':movie,'category':'original song','reason':'song_candidacy_unidentified'})
    result = []
    for rows in named.values():
        person_names = {}
        for row in sorted(rows,key=lambda r:-PRIORITY[r['kind']]):
            for key,name in people(row).items():
                person_names.setdefault(key,name)
        result.append((rows[0]['candidate'],person_names,rows))
    return result,0


def candidates(rows):
    specific, unknown = [], []
    for row in sorted(rows, key=lambda r:(-PRIORITY[r['kind']], -len(people(r)))):
        recipients = people(row)
        if not recipients:
            unknown.append(row)
            continue
        compatible = [group for group in specific if set(recipients) <= set(group[0]) or set(group[0]) <= set(recipients)
                      or (row['kind']!='official' and any(member['kind']=='official' for member in group[1])
                          and bool(set(recipients) & set(group[0])))]
        if len(compatible)==1:
            group_people, group_rows = compatible[0]
            for key,name in recipients.items():
                group_people.setdefault(key,name)
            group_rows.append(row)
        elif not compatible:
            specific.append((recipients,[row]))
        else:
            unknown.append(row)
    if len(specific)==1:
        specific[0][1].extend(unknown)
    elif not specific and unknown:
        specific.append(({},unknown))
    return specific, len(unknown) if len(specific)>1 else 0


def reconcile(rows, report):
    annual = defaultdict(list)
    editors = []
    for row in rows:
        category = row.get('category') or ''
        body = certamen(row.get('body') or '', category)
        if body in ('Óscar','BAFTA','Cannes') and not row.get('year') and row.get('ceremony') == 'Q47496499':
            row['year'] = 2020
        if row['kind']=='editorial':
            editors.append((body,category,row)); continue
        if not category or re.fullmatch(r'Q\d+',category) or (not row.get('year') and not row.get('ceremony')) or row.get('issue') in ('MULTIPLE_AWARD_EDITIONS','MULTIPLE_AWARD_DATES','CEREMONY_DATE_AMBIGUOUS') or 'submission to the academy awards' in norm(category):
            report['pending'].append({'movie_id':row['movie_id'],'category':category,'reason':row.get('issue') or 'edition_or_candidate'})
            continue
        if row['result'] not in ('WIN','NOMINATION'):
            continue
        annual[row['movie_id'],body,category_identity(body,category),row.get('year') or 0].append(row)
    buckets = defaultdict(list)
    for key, claims in annual.items():
        known_editions = {r['ceremony'] for r in claims if re.fullmatch(r'Q\d+',r.get('ceremony') or '')}
        for row in claims:
            if len(known_editions)>1 or not key[3]:
                edition = row.get('ceremony')
                if not edition or (len(known_editions)>1 and edition not in known_editions):
                    report['pending'].append({'movie_id':key[0],'category':key[2],'reason':'edition'})
                    continue
            else:
                edition = str(key[3])
            buckets[(*key[:3],edition)].append(row)
    reconciled = []
    for key, group in sorted(buckets.items()):
        movie,body,category,edition = key
        if body=='Óscar' and category=='original song':
            groups,pending = song_candidates(group,movie,report)
        else:
            matches,pending = candidates(group)
            groups = [(None,people,claims) for people,claims in matches]
        if pending:
            report['pending'].append({'movie_id':movie,'category':category,'reason':'candidate','records':pending})
        for candidate, recipients, claims in groups:
            official = [r for r in claims if r['kind']=='official']
            trusted = official or claims
            winners = [r for r in trusted if r['result']=='WIN']
            source = max(winners or trusted,key=lambda r:(PRIORITY[r['kind']],bool(r.get('url')),len(people(r))))
            identity = norm(candidate) if candidate else (sorted(recipients) if len(groups)>1 else [])
            event_key = hashlib.sha256(json.dumps([body,category,edition,identity],ensure_ascii=True).encode()).hexdigest()
            display_category = 'Best Picture' if body=='Óscar' and category=='best picture' else source['category']
            if candidate:
                display_category = f'Original Song · {candidate}'
            reconciled.append((movie,body,display_category,'WIN' if winners else 'NOMINATION',event_key,
                               source.get('year'),source.get('ceremony'),json.dumps(list(recipients.values()),ensure_ascii=False),
                               source['source_name'],source.get('url')))
    existing = {(r[0],r[1],category_identity(r[1],r[2]),r[3]) for r in reconciled}
    for body,category,row in editors:
        match = (row['movie_id'],body,category_identity(body,category),row['result'])
        if match in existing:
            continue
        existing.add(match)
        reconciled.append((row['movie_id'],body,category,row['result'],f'editorial:{body}:{category}:{row["result"]}',
                           None,None,'[]','Selección editorial Club-HD',None))
    return reconciled


def main():
    from tools.python.catalog.catalog_work import archive, latest_artifact, read_artifact, work_catalog
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('database',type=Path)
    parser.add_argument('history', type=Path, nargs='?')
    parser.add_argument('--replay', action='store_true', help='Usa los insumos archivados en la base intermedia.')
    parser.add_argument('--source',type=Path,action='append',default=[])
    parser.add_argument('--report',type=Path,required=True)
    parser.add_argument('--expect-sha256',help='Rechaza una base distinta de la que se validó.')
    args = parser.parse_args()
    if (args.history is None) == (not args.replay) or (args.replay and args.source):
        parser.error('Indica el respaldo y sus fuentes, o usa --replay.')
    target = require_work_target(args.database)
    report_path = require_work_target(args.report)
    with sqlite3.connect(target.as_uri()+'?mode=rw',uri=True) as connection:
        connection.row_factory=sqlite3.Row
        connection.execute('PRAGMA foreign_keys=ON')
        connection.execute('BEGIN IMMEDIATE')
        work_catalog(connection)
        if args.expect_sha256:
            if any(Path(str(args.database)+suffix).exists() for suffix in ('-wal','-journal')):
                raise RuntimeError('La base de destino tiene un diario abierto.')
            if hashlib.sha256(args.database.read_bytes()).hexdigest()!=args.expect_sha256:
                raise RuntimeError('La base cambió desde el piloto.')
        movies = {r['id']:dict(r) for r in connection.execute('''SELECT m.id,canonical_title,original_title,
                  release_year,imdb_id,tmdb_id,director_names FROM movie m LEFT JOIN movie_metadata d ON d.movie_id=m.id''')}
        schema = [row[1] for row in connection.execute('PRAGMA table_info(movie_award)')]
        baseline = [dict(r) for r in connection.execute('SELECT * FROM movie_award ORDER BY movie_id,award_name,result')]
        report = {'catalog_movies':len(movies),'pending':[],'official_unmatched':[],'coverage_sources':{}}
        if args.replay:
            recipe = json.loads(latest_artifact(connection, 'award-recipe', 'inputs.json'))
            history_data = read_artifact(connection, recipe['history'])
            sources = ((name, read_artifact(connection, sha)) for name, sha in recipe['sources'])
        else:
            history_data = args.history.read_bytes()
            history_sha = archive(connection, 'award-history', args.history.name, history_data)
            recipe = {'history': history_sha, 'sources': []}
            sources = ((path.name, path.read_bytes()) for path in args.source)
        historical = load_history(history_data, movies, report)
        editorials = [{'movie_id':r['movie_id'],'body':r['awarding_body'],'category':r['award_name'],
                       'result':r['result'],'kind':'editorial'} for r in baseline
                      if 'event_key' not in schema or r['event_key'].startswith('editorial:')]
        existing = []
        for row in baseline:
            if not row.get('event_key') or row['event_key'].startswith('editorial:'):
                continue
            source = row['source_name']
            category = row['award_name']
            candidate = None
            if category.startswith('Original Song · '):
                category, candidate = category.split(' · ',1)
            existing.append({'movie_id':row['movie_id'],'body':row['awarding_body'],'category':category,'candidate':candidate,
                'result':row['result'],'year':row['award_year'],'ceremony':row['ceremony'],
                'recipients':json.loads(row['recipients_json']),'source_name':source,'url':row['source_url'],
                'kind':'historical' if source.startswith('Wikidata (hist') else ('current' if source.startswith('Wikidata') else 'official')})
        imported, official = [], []
        for name, raw in sources:
            data = json.loads(raw)
            if not args.replay:
                sha = archive(connection, 'award-source', name, raw)
                recipe['sources'].append([name, sha])
            report['coverage_sources'][name] = data.get('coverage',data.get('editions',{}))
            for row in data['rows']:
                if row.get('kind')=='current':
                    if row['movie_id'] in movies and all(movies[row['movie_id']][f]==row.get(f) for f in ('imdb_id','tmdb_id')):
                        imported.append(row)
                    else:
                        report['pending'].append({'movie_id':row['movie_id'],'reason':'identity_changed'})
                else:
                    official.append(row)
        official = link_official(official,movies,historical+imported,report)
        authorities = {source_edition(row) for row in historical + imported + official}
        # A prior aggregate is not fresh evidence when its input has been read again.
        carried = [row for row in existing if source_edition(row) not in authorities]
        records = reconcile(historical + imported + editorials + official + carried,report)
        archive(connection, 'award-baseline', 'movie-award-before.json',
                json.dumps(baseline, ensure_ascii=False, sort_keys=True).encode('utf-8'))
        if 'event_key' not in schema:
            connection.execute('DROP TABLE movie_award')
            connection.execute(DDL)
        else:
            connection.execute('DELETE FROM movie_award')
        connection.executemany('''INSERT INTO movie_award VALUES(?,?,?,?,?,?,?,?,?,?)
           ON CONFLICT(movie_id,event_key) DO UPDATE SET awarding_body=excluded.awarding_body,award_name=excluded.award_name,
           result=excluded.result,award_year=excluded.award_year,ceremony=excluded.ceremony,recipients_json=excluded.recipients_json,
           source_name=excluded.source_name,source_url=excluded.source_url''',records)
        if connection.execute('PRAGMA foreign_key_check').fetchone() or connection.execute('PRAGMA quick_check').fetchone()[0]!='ok':
            raise RuntimeError('SQLite integrity check failed')
        report['result_counts'] = dict(connection.execute('SELECT result,count(*) FROM movie_award GROUP BY result'))
        report['sources'] = dict(connection.execute('SELECT source_name,count(*) FROM movie_award GROUP BY source_name'))
        report['movies_with_results'] = connection.execute('SELECT count(DISTINCT movie_id) FROM movie_award').fetchone()[0]
        report['extracted'] = dict(Counter(r['kind'] for r in historical + imported + editorials + official))
        published = defaultdict(Counter)
        for row in records:
            published[row[0]][row[3]] += 1
        historical_movies = {r['movie_id'] for r in historical}
        external_movies = {r['movie_id'] for r in imported + official}
        report['movies'] = [{'movie_id':movie,'title':titles['canonical_title'],
            'historical_input':movie in historical_movies,'supplemental_input':movie in external_movies,
            'wins':published[movie]['WIN'],'nominations':published[movie]['NOMINATION']}
            for movie,titles in movies.items()]
        archive(connection, 'award-recipe', 'inputs.json', json.dumps(recipe).encode('utf-8'))
        report_json = json.dumps(report, ensure_ascii=False, indent=2)
        archive(connection, 'award-reconciliation', 'coverage-report.json', report_json.encode('utf-8'))
    report_path.write_text(report_json, encoding='utf-8')
    print(json.dumps({k:v for k,v in report.items() if k not in ('pending','official_unmatched','coverage_sources','movies')}))


if __name__=='__main__':
    main()
