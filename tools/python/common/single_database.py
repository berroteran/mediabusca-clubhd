"""Canonical catalog path and its existing, fixed interface schema."""
from tools.python.common.paths import INTERFACE_DATABASE as DATABASE, ROOT
WORK_DATABASE = ROOT / 'private/identity-work/identity-work.sqlite'
FIELDS = {'movie': 'id canonical_title release_label release_year imdb_id tmdb_id match_status', 'movie_metadata': 'movie_id original_language genres director_names', 'movie_presentation': 'movie_id poster_url overview overview_language', 'imdb_rating_snapshot': 'movie_id rating snapshot_date', 'links': 'id link extracted_title release_year variant quality method dual_audio movie_id is_pack is_corto', 'jellyfin_movie': 'jellyfin_item_id', 'jellyfin_catalog_match': 'movie_id jellyfin_item_id', 'jellyfin_movie_quality': 'jellyfin_item_id quality', 'category': 'id code display_name sort_order', 'movie_category': 'movie_id category_id note', 'movie_cast': 'movie_id tmdb_person_id person_name character_name cast_order', 'actor_profile': 'tmdb_person_id profile_image_url', 'movie_collection': 'movie_id tmdb_collection_id collection_name', 'collection_snapshot': 'tmdb_collection_id poster_url', 'collection_member': 'tmdb_collection_id tmdb_movie_id title release_year', 'editorial_collection': 'collection_key display_name source_label source_url edition selection_kind', 'editorial_collection_member': 'collection_key position title release_year selection_year tmdb_id imdb_id source_url', 'editorial_pending_member': 'collection_key position title release_year source_url reason review_kind', 'director_profile': 'director_name profile_image_url', 'movie_award': 'movie_id awarding_body award_name result', 'movie_video': 'movie_id provider video_key video_type official language_code published_at'}

FIELDS['movie'] += ' original_title tmdb_rating tmdb_rating_date'
FIELDS['movie_metadata'] += ' writer_names'
FIELDS['movie_metadata'] += ' director_credits runtime_minutes'
FIELDS['movie_award'] += ' award_year ceremony recipients_json source_name source_url'
FIELDS['links'] += ' check_1'

LINK_BASE_FIELDS = FIELDS['links'].split()
LINK_PUBLISHED_IDENTITY_FIELDS = {
    'forum_declared_imdb_id': 'TEXT',
    'forum_imdb_id': 'TEXT',
    'forum_imdb_source_link_id': 'INTEGER REFERENCES links(id) CHECK (forum_imdb_source_link_id IS NOT id)',
    'imdb_id': 'TEXT',
    'tmdb_id': 'INTEGER',
    'tmdb_imdb_id': 'TEXT',
    'tmdb_original_title': 'TEXT',
    'tmdb_international_title': 'TEXT',
}
LINK_TMDB_FIELDS = ('tmdb_id', 'tmdb_imdb_id', 'tmdb_original_title', 'tmdb_international_title')
FIELDS['links'] += ' ' + ' '.join(LINK_PUBLISHED_IDENTITY_FIELDS)

RUNTIME_MINUTES = "INTEGER CHECK (runtime_minutes IS NULL OR (typeof(runtime_minutes)='integer' AND runtime_minutes>0))"
LINK_CHECK_1 = 'INTEGER NOT NULL DEFAULT 0 CHECK (check_1 IN (0,1))'
LINK_CHECK_1_TRIGGER = 'links_check_1_source_changed'
LINK_IDENTITY_TRIGGER = 'links_identity_source_changed'


# The audit fields are optional in work databases. Only the effective IMDb is published.
LINK_AUDIT_FIELDS = {
    'content_type': "TEXT NOT NULL DEFAULT 'PENDING' CHECK (content_type IN "
                    "('PENDING','MOVIE','SHORT','DOCUMENTARY','SERIES','EPISODE','CONCERT','PACK','OTHER'))",
    'forum_imdb_id': 'TEXT',
    'forum_checked_at': 'TEXT',
    'forum_evidence': 'TEXT CHECK (forum_evidence IS NULL OR json_valid(forum_evidence))',
    'imdb_status': "TEXT NOT NULL DEFAULT 'PENDING' CHECK (imdb_status IN "
                   "('PENDING','EXCLUDED','UNREACHABLE','NO_DECLARED_ID','AMBIGUOUS_ID','IMDB_NOT_FOUND',"
                   "'DISCREPANCY','REVIEW','CATALOG_DISCREPANCY','CATALOG_MISSING','VARIANT_DISCREPANCY','VERIFIED'))",
    'imdb_verified': 'INTEGER NOT NULL DEFAULT 0 CHECK (imdb_verified IN (0,1))',
    'imdb_checked_at': 'TEXT',
    'imdb_evidence': 'TEXT CHECK (imdb_evidence IS NULL OR json_valid(imdb_evidence))',
}
LINK_AUDIT_TRIGGERS = {
    'links_audit_source_changed', 'links_audit_association_changed', 'links_audit_movie_changed',
}


# The variant declaration and its provenance are private to the work database.
LINK_VARIANT_IMDB_FIELDS = {
    'variant_imdb_id': 'TEXT',
    'variant_imdb_source_link_id': (
        'INTEGER REFERENCES links(id) CHECK ('
        '(variant_imdb_id IS NULL) = (variant_imdb_source_link_id IS NULL) '
        'AND variant_imdb_source_link_id IS NOT id)'
    ),
}
LINK_VARIANT_IMDB_TRIGGERS = {'links_variant_imdb_source_changed', 'links_variant_imdb_source_deleted'}


def install_link_check_1_trigger(connection):
    columns = {row[1] for row in connection.execute('PRAGMA table_info(links)')}
    if 'check_1' not in columns:
        return
    checked_fields = ('link', 'extracted_title', 'release_year', 'is_pack', 'is_corto', 'content_type', 'forum_imdb_id')
    fields = [field for field in checked_fields if field in columns]
    changed = ' OR '.join(f'OLD.{field} IS NOT NEW.{field}' for field in fields)
    connection.execute(f'DROP TRIGGER IF EXISTS main.{LINK_CHECK_1_TRIGGER}')
    connection.execute(f"""
        CREATE TRIGGER main.{LINK_CHECK_1_TRIGGER}
        AFTER UPDATE OF {','.join(fields)} ON links
        WHEN NEW.check_1 = 1 AND ({changed})
        BEGIN
            UPDATE links SET check_1=0 WHERE id=NEW.id;
        END
    """)
    connection.execute(f'DROP TRIGGER IF EXISTS main.{LINK_IDENTITY_TRIGGER}')
    identity_fields = (LINK_PUBLISHED_IDENTITY_FIELDS.keys() - {'forum_imdb_id'}) & columns
    if identity_fields:
        clear = ','.join(f'{field}=NULL' for field in sorted(identity_fields))
        connection.execute(f"""
            CREATE TRIGGER main.{LINK_IDENTITY_TRIGGER}
            AFTER UPDATE OF {','.join(fields)} ON links
            WHEN {changed}
            BEGIN
                UPDATE links SET {clear} WHERE id=NEW.id;
            END
        """)


def validate_schema(connection, *, allow_legacy_check_1=False):
    tables = {r[0] for r in connection.execute("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'")}
    if tables != set(FIELDS):
        raise RuntimeError('Expected exactly the 21 existing catalog tables.')
    for table, names in FIELDS.items():
        columns = [r[1] for r in connection.execute('PRAGMA table_info("'+table+'")')]
        expected = names.split()
        if table == 'movie_metadata' and 'runtime_minutes' not in columns:
            expected.remove('runtime_minutes')
        if allow_legacy_check_1 and table == 'links' and 'check_1' not in columns:
            expected.remove('check_1')
        if allow_legacy_check_1 and table == 'links' and not set(columns) & LINK_PUBLISHED_IDENTITY_FIELDS.keys():
            expected = [field for field in expected if field not in LINK_PUBLISHED_IDENTITY_FIELDS]
        if columns != expected:
            raise RuntimeError('Unexpected columns in '+table)
