"""Readable reasons derived from saved identity evidence, without exporting raw responses."""
import json


# The saved link audit treats these IMDb title types as films for the MOVIE group.
FILM_TYPES = {'movie', 'tvMovie', 'video'}
OTHER_TYPES = {
    'short': 'cortometraje', 'tvShort': 'cortometraje televisivo',
    'tvEpisode': 'episodio', 'tvMiniSeries': 'miniserie', 'tvSeries': 'serie',
    'tvSpecial': 'especial televisivo',
}


def saved_object(raw):
    if not raw:
        return {}
    try:
        value = json.loads(raw)
    except (TypeError, ValueError):
        return {}
    return value if isinstance(value, dict) else {}


def comparison(label, published, external):
    if not (published and external and external != '?'):
        return label
    return f'{label} · Club-HD «{published}» e IMDb «{external}»'


def joined_values(values):
    if not isinstance(values, list):
        return ''
    return ', '.join(str(item) for item in values if isinstance(item, (int, str)))


def imdb_discrepancy(audit, post, title, imdb_id):
    record = audit.get('imdb')
    if not isinstance(record, dict):
        record = {}
    reasons = []
    if audit.get('titleMatch') is False:
        reasons.append(comparison('Título sin coincidencia', post.get('title') or title, record.get('primaryTitle')))
    years = audit.get('publicationYears')
    if years and audit.get('yearMatch') is False:
        reasons.append(comparison('Año sin coincidencia', joined_values(years), record.get('startYear')))
    kind = record.get('titleType')
    if isinstance(kind, str) and kind and kind not in FILM_TYPES:
        reasons.append(f'Tipo de obra distinto · IMDb clasifica el ID como {OTHER_TYPES.get(kind, kind)}')
    if audit.get('directorMatch') is False:
        directors = joined_values(post.get('directors'))
        imdb_directors = joined_values(audit.get('imdbDirectors'))
        reasons.append(comparison('Dirección sin coincidencia', directors, imdb_directors))
    if audit.get('runtimeConflict') is True:
        post_minutes = post.get('runtimeMinutes')
        imdb_minutes = record.get('runtimeMinutes')
        reasons.append(comparison('Duración discrepante', f'{post_minutes} min' if post_minutes else None,
                                  f'{imdb_minutes} min' if imdb_minutes and imdb_minutes != '?' else None))
    if not reasons:
        reasons.append('Motivo sin detalle en la evidencia guardada')
    if imdb_id:
        reasons.append(f'IMDb consultado · {imdb_id}')
    return reasons


def finding(label, reasons, urls=(), documented=True):
    return dict(label=label, reasons=reasons, urls=sorted(set(urls)), documented=documented)
