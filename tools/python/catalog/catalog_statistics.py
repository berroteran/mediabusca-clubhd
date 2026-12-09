"""Capture local statistics without changing either catalog."""
import hashlib
import json
import re
import sqlite3
from collections import Counter, defaultdict
from contextlib import closing
from datetime import datetime, timezone

from tools.python.catalog.catalog_work import EMBEDDED, connect, latest_artifact
from tools.python.catalog.consistency_details import finding, imdb_discrepancy, saved_object
from tools.python.catalog.export_embedded_catalog import read_embedded
from tools.python.common.paths import ROOT
from tools.python.common.protection import require_work_target
from tools.python.common.single_database import WORK_DATABASE
from tools.python.common.titles import normalize_title


PRIVATE = ROOT / 'private'
HISTORY = PRIVATE / 'estadisticas-historial.sqlite'
COMPARISON = PRIVATE / 'estadisticas.js'
QUERY = ROOT / 'assets/statistics/catalog-query.js'
IMDB = re.compile(r'tt[0-9]+\Z')
MOVIE_REQUEST = re.compile(r'/movie/([0-9]+)(?:\?.*)?\Z')
ONE_YEAR_REPORT = re.compile(r'imdb-diferencia-un-ano-([0-9]{8})\.md\Z')
ONE_YEAR_SECTIONS = {
    'Fecha de estreno documentada': 'documented',
    'Identidad respaldada y año pendiente': 'yearPending',
    'Conflictos o evidencia insuficiente': 'review',
}
LINK_IDENTITY_COLUMNS = (
    'imdb_id', 'check_1', 'tmdb_id', 'tmdb_imdb_id', 'forum_declared_imdb_id',
    'forum_imdb_id', 'forum_imdb_source_link_id',
)


def identity_rows(db):
    movies = {
        movie_id: (str(imdb or '').strip(' '), tmdb)
        for movie_id, imdb, tmdb in db.execute('SELECT id, imdb_id, tmdb_id FROM movie')
    }
    links = {(url, movie_id) for url, movie_id in db.execute(
        'SELECT link, movie_id FROM links WHERE is_pack = 0 AND movie_id IS NOT NULL'
    )}
    return movies, links


def tmdb_responses(db):
    observed = {}
    rows = db.execute("""
        SELECT query_text, body FROM attempt
        WHERE source='TMDB' AND status='HTTP_200' AND query_text LIKE '/movie/%' AND json_valid(body)
        ORDER BY created_at DESC, id DESC
    """)
    for request, body in rows:
        path = MOVIE_REQUEST.fullmatch(request)
        if not path:
            continue
        tmdb_id = int(path[1])
        if tmdb_id in observed:
            continue
        raw = json.loads(body)
        if isinstance(raw, dict) and raw.get('id') == tmdb_id:
            # A newer response without an IMDb ID also supersedes an older response.
            external = raw.get('external_ids')
            fallback = external.get('imdb_id') if isinstance(external, dict) else None
            imdb = raw.get('imdb_id') or fallback
            observed[tmdb_id] = imdb if isinstance(imdb, str) else ''
    return observed


def diagnosed_conflicts(db):
    names = db.execute("""
        SELECT name FROM work_artifact_ref
        WHERE role='identity-gap-audit' AND name GLOB '*/diagnostico-*.json'
        GROUP BY name ORDER BY max(id)
    """).fetchall()
    if not names:
        return None
    return {
        (item['id'], item['storedTmdb'], post['url']): item
        for name, in names
        for item in json.loads(latest_artifact(db, 'identity-gap-audit', name))['records']
        if item['group'] == 'Conflicto con el TMDb guardado'
        for post in item['posts']
    }


def contrasted_tmdb_pairs(movies, responses):
    return {
        movie_id: imdb != responses[tmdb]
        for movie_id, (imdb, tmdb) in movies.items()
        if IMDB.fullmatch(imdb) and IMDB.fullmatch(responses.get(tmdb, ''))
    }


def active_tmdb_conflicts(movies, links, diagnosed):
    return {
        (movie_id, tmdb, url) for movie_id, tmdb, url in diagnosed
        if (url, movie_id) in links and movies.get(movie_id, (None, None))[1] == tmdb
    }


def audit_totals(identities, link_evidence, tmdb_evidence, incompatible):
    movies, links = identities
    verified = None
    if link_evidence is not None:
        supported = set()
        blocked = set()
        for url, movie_id, declared, confirms, status in link_evidence:
            if (url, movie_id) not in links or movie_id not in movies:
                continue
            imdb = movies[movie_id][0]
            if status == 'VARIANT_DISCREPANCY' or (confirms and declared != imdb):
                blocked.add(movie_id)
            elif confirms and IMDB.fullmatch(imdb):
                supported.add(movie_id)
        verified = len(supported - blocked)

    comparable = None
    disagreements = None
    if tmdb_evidence is not None:
        reviewed = contrasted_tmdb_pairs(movies, tmdb_evidence)
        comparable = len(reviewed)
        disagreements = sum(reviewed.values())

    conflicts = None if incompatible is None else len({
        movie_id for movie_id, _, _ in active_tmdb_conflicts(movies, links, incompatible)
    })
    return dict(imdbVerified=verified, tmdbReviewed=comparable, tmdbPairConflicts=disagreements,
                tmdbPostConflicts=conflicts)


def forum_posts(work):
    posts = {}
    for url, raw in work.execute('SELECT link, forum_evidence FROM links WHERE json_valid(forum_evidence)'):
        evidence = json.loads(raw)
        if not isinstance(evidence, dict) or evidence.get('sourceUrl') not in (None, url):
            continue
        status = evidence.get('status')
        if isinstance(status, str) and status.strip():
            posts[url] = (status, evidence.get('imdbIds'))
    return posts


def forum_coverage(work, published_urls, posts):
    counts = dict(read=0, failed=0, pending=0, markedPacks=0, noImdb=0)
    work_packs = {url for url, in work.execute('SELECT link FROM links WHERE is_pack=1')}
    for url, (_, published_pack) in published_urls.items():
        status, ids = posts.get(url, (None, None))
        if status == 'PARSED':
            counts['read'] += 1
            counts['noImdb'] += ids == []
        elif status == 'REVIEWED_FLAG' and published_pack and url in work_packs:
            counts['markedPacks'] += 1
        elif status and status != 'REVIEWED_FLAG':
            counts['failed'] += 1
        else:
            counts['pending'] += 1
    return counts


def linked_imdb_totals(work, published_urls, columns):
    has_provenance = {'variant_imdb_id', 'variant_imdb_source_link_id'} <= columns
    variant_columns = 'variant_imdb_id, variant_imdb_source_link_id' if has_provenance else 'NULL, NULL'
    associated = recovered = 0
    for url, imdb, variant, origin in work.execute(f'SELECT link, forum_imdb_id, {variant_columns} FROM links'):
        if url not in published_urls:
            continue
        derived = origin is not None and IMDB.fullmatch((variant or '').strip(' ')) is not None
        recovered += derived
        associated += derived or IMDB.fullmatch((imdb or '').strip(' ')) is not None
    return dict(associated=associated, recovered=recovered if has_provenance else None)


def movie_consistency(work, movies, links, classified, posts, columns, responses, reviewed, diagnosed):
    findings = defaultdict(list)
    if reviewed is not None:
        for movie_id, disagrees in reviewed.items():
            if disagrees:
                imdb, tmdb = movies[movie_id]
                findings[movie_id].append(finding('El par IMDb–TMDb difiere', [
                    f'IMDb publicado · {imdb}', f'IMDb devuelto por TMDb {tmdb} · {responses[tmdb]}',
                ]))
    if diagnosed is not None:
        sources = defaultdict(set)
        for movie_id, tmdb, url in sorted(active_tmdb_conflicts(movies, links, diagnosed)):
            item = diagnosed[(movie_id, tmdb, url)]
            sources[(movie_id, tmdb, item.get('tmdb'), item.get('imdb'), item.get('reason'))].add(url)
        for (movie_id, tmdb, alternate, imdb, reason), urls in sorted(sources.items(), key=lambda entry: entry[0][0]):
            reasons = [f'TMDb publicado · {tmdb}']
            if reason:
                reasons.append(reason)
            if alternate:
                reasons.append(f'TMDb identificado en el diagnóstico · {alternate}')
            if imdb:
                reasons.append(f'IMDb identificado en el diagnóstico · {imdb}')
            findings[movie_id].append(finding('TMDb incompatible con la publicación original', reasons, urls))

    if not {'forum_imdb_id', 'imdb_status', 'imdb_verified'} <= columns:
        return findings, None
    audit_column = 'imdb_evidence' if 'imdb_evidence' in columns else 'NULL'
    post_column = 'forum_evidence' if 'forum_evidence' in columns else 'NULL'
    evidence = work.execute(f"""
        SELECT link, extracted_title, forum_imdb_id, imdb_verified, imdb_status, {audit_column}, {post_column}
        FROM links WHERE imdb_verified=1 OR imdb_status IN ('DISCREPANCY', 'VARIANT_DISCREPANCY')
        ORDER BY link
    """)
    for url, title, declared, verified, status, audit_raw, post_raw in evidence:
        movie_id = classified.get(url)
        if (url, movie_id) not in links:
            continue
        imdb = movies[movie_id][0]
        if status == 'DISCREPANCY':
            reasons = imdb_discrepancy(saved_object(audit_raw), saved_object(post_raw), title, declared)
            findings[movie_id].append(finding('Discrepancia en el cotejo con IMDb', reasons, [url], documented=False))
        elif status == 'VARIANT_DISCREPANCY':
            variants = saved_object(audit_raw).get('variantIds')
            ids = {item for item in (variants if isinstance(variants, list) else [])
                   if isinstance(item, str) and IMDB.fullmatch(item)}
            reasons = [f'IMDb declarados por las variantes · {", ".join(sorted(ids))}' if ids
                       else 'IDs de las variantes sin detalle en la evidencia guardada']
            sources = {url}
            for variant_url, variant_id in links:
                if not posts or variant_id != movie_id or classified.get(variant_url) != movie_id:
                    continue
                post_status, post_ids = posts.get(variant_url, (None, None))
                if post_status == 'PARSED' and isinstance(post_ids, list) and any(id_ in post_ids for id_ in ids):
                    sources.add(variant_url)
            findings[movie_id].append(finding('Las variantes declaran IMDb distintos', reasons, sources))
        elif verified and IMDB.fullmatch(imdb) and IMDB.fullmatch(declared or '') and declared != imdb:
            findings[movie_id].append(finding('El IMDb publicado difiere del corroborado', [
                f'IMDb publicado · {imdb}', f'IMDb corroborado para la publicación de Club-HD · {declared}',
            ], [url]))
    documented = sum(any(reason['documented'] for reason in reasons) for reasons in findings.values())
    return findings, len(findings) - documented


def movie_statistics(published, work, published_movies, published_urls, posts, columns, responses, diagnosed):
    classified = {url: work_id for url, work_id in work.execute(
        "SELECT link, movie_id FROM links WHERE is_pack=0 AND content_type='MOVIE'"
    ) if url in published_urls and not published_urls[url][1]}
    links = {(url, published_urls[url][0]) for url in classified if published_urls[url][0] in published_movies}
    movies = {movie_id: published_movies[movie_id] for _, movie_id in links}
    with_imdb = {movie_id for movie_id, (imdb, _) in movies.items() if IMDB.fullmatch(imdb)}
    with_tmdb = {movie_id for movie_id, (_, tmdb) in movies.items() if tmdb and tmdb > 0}

    forum_imdb = None
    if posts is not None:
        declared = set()
        for url, movie_id in links:
            status, ids = posts.get(url, (None, None))
            if status == 'PARSED' and isinstance(ids, list) and any(
                isinstance(value, str) and IMDB.fullmatch(value) for value in ids
            ):
                declared.add(movie_id)
        forum_imdb = len(declared)

    reviewed = contrasted_tmdb_pairs(movies, responses) if responses is not None else None
    findings, pending = movie_consistency(work, movies, links, classified, posts, columns, responses, reviewed, diagnosed)
    details = None
    if pending is not None:
        details = []
        for movie_id, title, year in published.execute('SELECT id, canonical_title, release_year FROM movie'):
            if movie_id not in findings:
                continue
            reasons = sorted(findings[movie_id], key=lambda item: not item['documented'])
            imdb, tmdb = movies[movie_id]
            details.append(dict(id=movie_id, title=title or f'Registro {movie_id}', year=year, imdb=imdb, tmdb=tmdb, findings=reasons,
                                documented=any(item['documented'] for item in reasons)))
        details.sort(key=lambda item: (not item['documented'], item['title'].casefold(), item['id']))

    totals = dict(
        publications=len(classified), works=len(movies), variants=len(links) - len(movies),
        forumImdb=forum_imdb, catalogImdb=len(with_imdb), catalogTmdb=len(with_tmdb),
        paired=len(with_imdb & with_tmdb), tmdbReviewed=len(reviewed) if reviewed is not None else None,
        tmdbPairConflicts=sum(reviewed.values()) if reviewed is not None else None,
        consistencyIssues=len(details) if details is not None else None,
        documentedConflicts=len(findings) - (pending or 0), pendingConsistency=pending,
    )
    return totals, details


def movie_identity_statistics(published, work, work_columns):
    if not {'link', 'content_type', 'extracted_title', 'release_year'} <= work_columns:
        return None
    classification = {
        url: (title, year, kind)
        for url, title, year, kind in work.execute(
            'SELECT link, extracted_title, release_year, content_type FROM links'
        )
    }
    public_columns = {row[1] for row in published.execute('PRAGMA table_info(links)')}
    fields = ', '.join(
        f'l.{field}' if field in public_columns else 'NULL' for field in LINK_IDENTITY_COLUMNS
    )
    rows = published.execute(f"""
        SELECT l.link, l.extracted_title, l.release_year, l.is_pack, {fields}, m.imdb_id
        FROM links l LEFT JOIN movie m ON m.id = l.movie_id ORDER BY l.id
    """)
    counts = Counter()
    kinds = Counter()
    groups = defaultdict(set)
    conflicts = []
    for url, title, year, pack, imdb, check_1, tmdb, tmdb_imdb, declared, forum_id, variant, movie_imdb in rows:
        if isinstance(tmdb, int) and tmdb > 0:
            counts['catalogTmdbLinks'] += 1
        if url not in classification:
            counts['unclassifiedLinks'] += 1
            continue
        saved_title, saved_year, kind = classification[url]
        if (saved_title, saved_year) != (title, year):
            counts['titleYearMismatches'] += 1
            continue
        if pack:
            kinds['PACK'] += 1
            continue
        kinds[kind or 'PENDING'] += 1
        if kind != 'MOVIE':
            continue
        counts['publications'] += 1
        counted = set()
        if imdb and IMDB.fullmatch(imdb):
            counts['imdbLinks'] += 1
            counted.add('imdb')
            movie_imdb = (movie_imdb or '').strip()
            tmdb_imdb = (tmdb_imdb or '').strip()
            different = bool(movie_imdb and movie_imdb != imdb)
            missing = not movie_imdb
            tmdb_different = bool(IMDB.fullmatch(tmdb_imdb) and tmdb_imdb != imdb)
            counts['imdbDifferent'] += different
            counts['imdbMissingInMovie'] += missing
            counts['imdbTmdbDifferent'] += tmdb_different
            if different or missing or tmdb_different:
                conflicts.append(dict(link=url, title=title, year=year, linkImdb=imdb,
                                      movieImdb=movie_imdb or None, tmdbImdb=tmdb_imdb or None))
        if check_1 == 1:
            counts['check1Links'] += 1
            counted.add('check1')
        if isinstance(tmdb, int) and tmdb > 0:
            counts['tmdbLinks'] += 1
            counted.add('tmdb')
        counts['forumDeclaredLinks'] += bool(declared and IMDB.fullmatch(declared))
        counts['forumImdbLinks'] += bool(forum_id and IMDB.fullmatch(forum_id))
        counts['forumVariantLinks'] += variant is not None
        key = normalize_title(title)
        if key and isinstance(year, int) and year > 0:
            groups[key, year].update(counted)
        else:
            counts['ungrouped'] += 1

    required = ('publications', 'ungrouped', 'titleYearMismatches', 'unclassifiedLinks')
    optional = {
        'imdb_id': ('imdbLinks', 'imdbDifferent', 'imdbMissingInMovie'),
        'check_1': ('check1Links',),
        'tmdb_id': ('tmdbLinks', 'catalogTmdbLinks'),
        'tmdb_imdb_id': ('imdbTmdbDifferent',),
        'forum_declared_imdb_id': ('forumDeclaredLinks',),
        'forum_imdb_id': ('forumImdbLinks',),
        'forum_imdb_source_link_id': ('forumVariantLinks',),
    }
    totals = {key: counts[key] for key in required}
    for field, names in optional.items():
        for name in names:
            totals[name] = counts[name] if field in public_columns else None
    if 'imdb_id' not in public_columns:
        totals['imdbTmdbDifferent'] = None
    for name, field in (('imdb', 'imdb_id'), ('check1', 'check_1'), ('tmdb', 'tmdb_id')):
        totals[name + 'Groups'] = sum(name in values for values in groups.values()) if field in public_columns else None
    totals.update(groups=len(groups), variants=counts['publications'] - counts['ungrouped'] - len(groups),
                  imdbPendingGroups=(len(groups) - totals['imdbGroups'] if totals['imdbGroups'] is not None else None),
                  conflicts=conflicts, typeCounts=dict(kinds))
    return totals


def artifact_review(work, pattern):
    row = work.execute("""
        SELECT name FROM work_artifact_ref WHERE role='link-identity' AND name GLOB ?
        ORDER BY id DESC LIMIT 1
    """, (pattern,)).fetchone()
    if row is None:
        return None
    name = row[0]
    date = datetime.strptime(name[:8], '%Y%m%d').date().isoformat()
    return date, json.loads(latest_artifact(work, 'link-identity', name))


def one_year_review():
    reports = sorted((PRIVATE / 'identity-work').glob('imdb-diferencia-un-ano-*.md'), reverse=True)
    for path in reports:
        match = ONE_YEAR_REPORT.fullmatch(path.name)
        if match is None:
            continue
        section = None
        counts = Counter()
        headers = {}
        seen = set()
        for line in path.read_text(encoding='utf-8').splitlines():
            if line.startswith('## '):
                heading = re.fullmatch(r'## (.+) \(([0-9]+)\)', line)
                section = ONE_YEAR_SECTIONS.get(heading[1]) if heading else None
                if section:
                    headers[section] = int(heading[2])
            elif section and (link := re.match(r'\| \[([0-9]+) · ', line)):
                if link[1] in seen:
                    return None
                seen.add(link[1])
                counts[section] += 1
        names = set(ONE_YEAR_SECTIONS.values())
        if set(headers) != names or any(counts[name] != headers[name] for name in names):
            return None
        return dict(date=datetime.strptime(match[1], '%Y%m%d').date().isoformat(),
                    total=len(seen), report=path.relative_to(ROOT).as_posix(), **headers)
    return None


def review_statistics(work, tables):
    result = dict(exact=None, oneYear=one_year_review(), documentedReleases=None,
                  priorConfirmations=None, alternateTitles=None, remainingYearDifferences=None, tmdb=None)
    if not {'work_artifact_ref', 'work_artifact'} <= tables:
        return result
    if exact := artifact_review(work, '????????-segundo-cotejo-exacto.json'):
        date, evidence = exact
        rows = evidence['records']
        grouped = {(normalize_title(row['title']), row['year']) for row in rows}
        confirmed = [row for row in rows if row['confirmed']]
        confirmed_groups = {(normalize_title(row['title']), row['year']) for row in confirmed}
        result['exact'] = dict(date=date, links=len(rows), groups=len(grouped), confirmed=len(confirmed),
                               confirmedGroups=len(confirmed_groups), pending=len(rows) - len(confirmed),
                               wrongCandidates=sum('CANDIDATO_DE_OTRA_OBRA' in row['pending_reasons'] for row in rows))
    if documented := artifact_review(work, '????????-aplicacion-estrenos.json'):
        date, evidence = documented
        rows = evidence['records']
        applied = [row for row in rows if row['confirmed']]
        result['documentedReleases'] = dict(
            date=date, links=len(rows), applied=len(applied), pending=len(rows) - len(applied),
            groups=len({(normalize_title(row['title']), row['forum_year']) for row in applied}),
            moviesFixed=len(evidence['repairedMovies']),
        )
    if confirmed := artifact_review(work, '????????-aplicacion-imdb-calidad.json'):
        date, evidence = confirmed
        rows = evidence['records']
        groups = defaultdict(set)
        for row in rows:
            groups[row['basis']].add((normalize_title(row['title']), row['forum_year']))
        result['priorConfirmations'] = dict(
            date=date, links=len(rows), groups=len(set().union(*groups.values())),
            previouslyVerified=len(groups['previously-verified']), oneYear=len(groups['one-year']),
        )
    if alternates := artifact_review(work, '????????-aplicacion-titulos-alternativos.json'):
        date, evidence = alternates
        rows = evidence['records']
        groups = {(normalize_title(row['title']), row['forum_year']) for row in rows}
        applied = [row for row in rows if row['confirmed']]
        confirmed_groups = {(normalize_title(row['title']), row['forum_year']) for row in applied}
        result['alternateTitles'] = dict(
            date=date, links=len(rows), applied=len(applied), pendingLinks=len(rows) - len(applied),
            groups=len(groups), appliedGroups=len(confirmed_groups), pendingGroups=len(groups - confirmed_groups),
        )
    if annual := artifact_review(work, '????????-aplicacion-diferencia-anual.json'):
        date, evidence = annual
        rows = evidence['records']
        groups = {(normalize_title(row['title']), row['forum_year']) for row in rows}
        matching_titles = {(normalize_title(row['title']), row['forum_year']) for row in rows if row['titleMatches']}
        eligible = {(normalize_title(row['title']), row['forum_year']) for row in rows if row['withinOneYear']}
        applied = [row for row in rows if row['confirmed']]
        confirmed_groups = {(normalize_title(row['title']), row['forum_year']) for row in applied}
        result['remainingYearDifferences'] = dict(
            date=date, groups=len(groups), links=len(rows), titleMatches=len(matching_titles), withinOneYear=len(eligible),
            exceedsOneYear=len(matching_titles - eligible), applied=len(applied), appliedGroups=len(confirmed_groups),
            pendingWithinOneYear=len(eligible - confirmed_groups),
        )
    if tmdb := artifact_review(work, '????????-tmdb-audit.json'):
        date, rows = tmdb
        movies = [row for row in rows if row['type'] == 'MOVIE']
        outcomes = Counter(row['result'] for row in movies)
        primary, alias = outcomes['EXACT_PRIMARY'], outcomes['EXACT_ALIAS']
        other = sum(outcomes[name] for name in ('YEAR_DIFFERS', 'TITLE_DIFFERS', 'TITLE_AND_YEAR_DIFFER',
                                                 'SOURCE_MEDIA_REVIEW'))
        result['tmdb'] = dict(date=date, totalLinks=len(rows), movieLinks=len(movies),
                              distinctTmdb=len({id_ for row in rows if (id_ := row.get('tmdb_response_id'))}),
                              withTmdb=sum(bool(row.get('tmdb_id')) for row in rows),
                              exact=primary + alias, primary=primary, alias=alias,
                              verifiedImdb=outcomes['IDENTITY_BY_IMDB'], alternateDate=outcomes['ALTERNATE_RELEASE_DATE'],
                              wrongTmdb=outcomes['CONFIRMED_WRONG_TMDB'], imdbConflict=outcomes['IMDB_CONFLICT'],
                              otherDifferences=other, missingTmdb=outcomes['NO_TMDB_ID'])
    return result


def compare(query, published, work):
    tables = {name for name, in work.execute("SELECT name FROM sqlite_schema WHERE type='table'")}
    columns = {row[1] for row in work.execute('PRAGMA table_info(links)')}
    evidence = None
    if {'forum_imdb_id', 'imdb_status', 'imdb_verified'} <= columns:
        evidence = work.execute("""
            SELECT link, movie_id, forum_imdb_id, imdb_verified, imdb_status FROM links
            WHERE is_pack=0 AND (imdb_verified=1 OR imdb_status='VARIANT_DISCREPANCY')
        """).fetchall()
    responses = tmdb_responses(work) if 'attempt' in tables else None
    incompatible = diagnosed_conflicts(work) if {'work_artifact_ref', 'work_artifact'} <= tables else None
    published_identities = identity_rows(published)
    published_urls = {url: (movie_id, pack) for url, movie_id, pack in published.execute(
        'SELECT link, movie_id, is_pack FROM links'
    )}
    posts = forum_posts(work) if 'forum_evidence' in columns else None

    classification = None
    films = None
    details = None
    if 'content_type' in columns:
        row = work.execute("""
            SELECT count(DISTINCT link), count(DISTINCT CASE WHEN movie_id IS NOT NULL THEN link END),
                   count(DISTINCT movie_id)
            FROM links WHERE is_pack=0 AND content_type='MOVIE'
        """).fetchone()
        classification = dict(publications=row[0], works=row[2], variants=row[1] - row[2])
        films, details = movie_statistics(published, work, published_identities[0], published_urls, posts, columns,
                                          responses, incompatible)

    return dict(
        published=dict(published.execute(query).fetchone()),
        private=dict(work.execute(query).fetchone()),
        publishedAudit=audit_totals(published_identities, evidence, responses, incompatible),
        privateAudit=audit_totals(identity_rows(work), evidence, responses, incompatible),
        publishedForum=forum_coverage(work, published_urls, posts) if posts is not None else None,
        publishedLinkImdb=linked_imdb_totals(work, published_urls, columns) if 'forum_imdb_id' in columns else None,
        publishedMovies=films,
        movieConsistencyDetails=details,
        classification=classification,
        movieIdentity=movie_identity_statistics(published, work, columns),
        reviews=review_statistics(work, tables),
    )


def statistics_target(path):
    target = require_work_target(path)
    if target.parent != PRIVATE.resolve() or target == WORK_DATABASE.resolve() or (
        target.exists() and target.samefile(WORK_DATABASE)
    ):
        raise ValueError('La salida de estadísticas debe estar separada de las bases de catálogo.')
    return target


def save_cut(snapshot, details=None):
    history_file = statistics_target(HISTORY)
    export_file = statistics_target(COMPARISON)
    if history_file == export_file or (history_file.exists() and export_file.exists()
                                       and history_file.samefile(export_file)):
        raise ValueError('El historial y la salida para el navegador deben ser independientes.')
    now = datetime.now(timezone.utc).isoformat(timespec='seconds')
    payload = json.dumps(snapshot, separators=(',', ':'), sort_keys=True)
    with closing(sqlite3.connect(history_file, timeout=10)) as history, history:
        history.execute('BEGIN IMMEDIATE')
        history.execute('CREATE TABLE IF NOT EXISTS cut (captured_at TEXT NOT NULL, payload TEXT NOT NULL)')
        last = history.execute('SELECT payload FROM cut ORDER BY rowid DESC LIMIT 1').fetchone()
        if last is None or last[0] != payload:
            history.execute('INSERT INTO cut VALUES (?, ?)', (now, payload))
        cuts = [dict(capturedAt=date, **json.loads(data)) for date, data in history.execute(
            'SELECT captured_at, payload FROM cut ORDER BY rowid DESC LIMIT 12'
        )]
        export = dict(updatedAt=now, current=snapshot, cuts=cuts, movieConsistencyDetails=details)
        # The browser copy is regenerated from the durable cuts on the next run.
        export_file.write_text('window.MediaBuscaPrivateStatistics = ' + json.dumps(export) + ';\n', encoding='utf-8')


def main():
    if not WORK_DATABASE.is_file():
        print('La base privada de trabajo no está disponible. Se abrirá el catálogo publicado.')
        return
    query = QUERY.read_text(encoding='utf-8').split('`')[1]
    raw = read_embedded(EMBEDDED)
    with closing(sqlite3.connect(':memory:')) as published, closing(connect(WORK_DATABASE)) as work:
        published.deserialize(raw)
        published.execute('PRAGMA query_only=ON')
        published.row_factory = sqlite3.Row
        work.row_factory = sqlite3.Row
        work.execute('BEGIN')
        snapshot = compare(query, published, work)
    snapshot['publishedSha256'] = hashlib.sha256(raw).hexdigest()
    details = snapshot.pop('movieConsistencyDetails')
    save_cut(snapshot, details)
    print('Comparativo privado actualizado.')


if __name__ == '__main__':
    main()
