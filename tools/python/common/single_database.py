"""Canonical catalog path and its existing, fixed interface schema."""
from tools.python.common.paths import ROOT
DATABASE = ROOT / 'data/Club HD 2026.sqlite'
WORK_DATABASE = ROOT / 'private/identity-work/identity-work.sqlite'
FIELDS = {'movie': 'id canonical_title release_label release_year imdb_id tmdb_id match_status', 'movie_metadata': 'movie_id original_language genres director_names', 'movie_presentation': 'movie_id poster_url overview overview_language', 'imdb_rating_snapshot': 'movie_id rating snapshot_date', 'links': 'id link extracted_title release_year variant quality method dual_audio movie_id is_pack is_corto', 'jellyfin_movie': 'jellyfin_item_id', 'jellyfin_catalog_match': 'movie_id jellyfin_item_id', 'jellyfin_movie_quality': 'jellyfin_item_id quality', 'category': 'id code display_name sort_order', 'movie_category': 'movie_id category_id note', 'movie_cast': 'movie_id tmdb_person_id person_name character_name cast_order', 'actor_profile': 'tmdb_person_id profile_image_url', 'movie_collection': 'movie_id tmdb_collection_id collection_name', 'collection_snapshot': 'tmdb_collection_id poster_url', 'collection_member': 'tmdb_collection_id tmdb_movie_id title release_year', 'editorial_collection': 'collection_key display_name source_label source_url edition selection_kind', 'editorial_collection_member': 'collection_key position title release_year selection_year tmdb_id imdb_id source_url', 'editorial_pending_member': 'collection_key position title release_year source_url reason review_kind', 'director_profile': 'director_name profile_image_url', 'movie_award': 'movie_id awarding_body award_name result', 'movie_video': 'movie_id provider video_key video_type official language_code published_at'}

FIELDS['movie'] += ' original_title tmdb_rating tmdb_rating_date'
FIELDS['movie_metadata'] += ' writer_names'
FIELDS['movie_metadata'] += ' director_credits'
FIELDS['movie_award'] += ' award_year ceremony recipients_json source_name source_url'


def validate_schema(connection):
    tables = {r[0] for r in connection.execute("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'")}
    if tables != set(FIELDS):
        raise RuntimeError('Expected exactly the 21 existing catalog tables.')
    for table, names in FIELDS.items():
        columns = [r[1] for r in connection.execute('PRAGMA table_info("'+table+'")')]
        if columns != names.split():
            raise RuntimeError('Unexpected columns in '+table)
