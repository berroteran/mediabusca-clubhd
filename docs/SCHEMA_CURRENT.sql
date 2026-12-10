-- Existing schema: data/Club-HD 2026.sqlite. Documentation only; no data.
-- El publicador agrega la vista definida en COLUMN_DESCRIPTIONS.sql.
CREATE TABLE "actor_profile"("tmdb_person_id" INTEGER PRIMARY KEY,"profile_image_url" TEXT);

CREATE TABLE "category"("id" INTEGER PRIMARY KEY,"code" TEXT NOT NULL,"display_name" TEXT NOT NULL,"sort_order" INTEGER NOT NULL,UNIQUE(code));

CREATE TABLE "collection_member"("tmdb_collection_id" INTEGER NOT NULL,"tmdb_movie_id" INTEGER NOT NULL,"title" TEXT NOT NULL,"release_year" INTEGER,PRIMARY KEY("tmdb_collection_id","tmdb_movie_id"));

CREATE TABLE "collection_snapshot"("tmdb_collection_id" INTEGER PRIMARY KEY,"poster_url" TEXT);

CREATE TABLE "director_profile"("director_name" TEXT PRIMARY KEY,"profile_image_url" TEXT);

CREATE TABLE "editorial_collection"("collection_key" TEXT PRIMARY KEY,"display_name" TEXT NOT NULL,"source_label" TEXT NOT NULL,"source_url" TEXT NOT NULL,"edition" TEXT NOT NULL,"selection_kind" TEXT);

CREATE TABLE "editorial_collection_member"("collection_key" TEXT NOT NULL,"position" INTEGER NOT NULL,"title" TEXT NOT NULL,"release_year" INTEGER NOT NULL,"selection_year" INTEGER NOT NULL,"tmdb_id" INTEGER NOT NULL,"imdb_id" TEXT,"source_url" TEXT NOT NULL,PRIMARY KEY("collection_key","position"),FOREIGN KEY("collection_key") REFERENCES "editorial_collection"("collection_key") ON UPDATE NO ACTION ON DELETE CASCADE);

CREATE TABLE "editorial_pending_member"("collection_key" TEXT NOT NULL,"position" INTEGER NOT NULL,"title" TEXT NOT NULL,"release_year" INTEGER,"source_url" TEXT NOT NULL,"reason" TEXT NOT NULL,"review_kind" TEXT NOT NULL,PRIMARY KEY("collection_key","position"),FOREIGN KEY("collection_key") REFERENCES "editorial_collection"("collection_key") ON UPDATE NO ACTION ON DELETE CASCADE);

CREATE TABLE "imdb_rating_snapshot"("movie_id" INTEGER NOT NULL,"rating" REAL NOT NULL,"snapshot_date" TEXT NOT NULL,PRIMARY KEY("movie_id","snapshot_date"),FOREIGN KEY("movie_id") REFERENCES "movie"("id") ON UPDATE NO ACTION ON DELETE NO ACTION);

CREATE TABLE "jellyfin_catalog_match"("movie_id" INTEGER NOT NULL,"jellyfin_item_id" TEXT NOT NULL,PRIMARY KEY("movie_id","jellyfin_item_id"),FOREIGN KEY("jellyfin_item_id") REFERENCES "jellyfin_movie"("jellyfin_item_id") ON UPDATE NO ACTION ON DELETE CASCADE,FOREIGN KEY("movie_id") REFERENCES "movie"("id") ON UPDATE NO ACTION ON DELETE CASCADE);

CREATE TABLE "jellyfin_movie"("jellyfin_item_id" TEXT PRIMARY KEY);

CREATE TABLE "jellyfin_movie_quality"("jellyfin_item_id" TEXT NOT NULL,"quality" TEXT NOT NULL,PRIMARY KEY("jellyfin_item_id","quality"),FOREIGN KEY("jellyfin_item_id") REFERENCES "jellyfin_movie"("jellyfin_item_id") ON UPDATE NO ACTION ON DELETE CASCADE);

-- Cada fila de links representa una publicación del foro.
-- check_1 vale 1 cuando el título saneado o una variante explícita y el año
-- exacto del enlace coinciden con su ficha de IMDb. 0 indica falta de confirmación.
CREATE TABLE "links" (
    id INTEGER PRIMARY KEY,
    link TEXT NOT NULL UNIQUE,
    extracted_title TEXT,
    release_year INTEGER,
    variant TEXT,
    quality TEXT,
    method TEXT,
    dual_audio INTEGER,
    movie_id INTEGER REFERENCES movie(id),
    is_pack INTEGER NOT NULL DEFAULT 0 CHECK (is_pack IN (0,1)),
    is_corto INTEGER NOT NULL DEFAULT 0 CHECK (is_corto IN (0,1)),
    check_1 INTEGER NOT NULL DEFAULT 0 CHECK (check_1 IN (0,1)),
    forum_declared_imdb_id TEXT,
    forum_imdb_id TEXT,
    forum_imdb_source_link_id INTEGER REFERENCES links(id) CHECK (forum_imdb_source_link_id IS NOT id),
    imdb_id TEXT,
    tmdb_id INTEGER,
    tmdb_imdb_id TEXT,
    tmdb_original_title TEXT,
    tmdb_international_title TEXT
);

CREATE TABLE "movie"("id" INTEGER PRIMARY KEY,"canonical_title" TEXT NOT NULL,"release_label" TEXT NOT NULL,"release_year" INTEGER NOT NULL,"imdb_id" TEXT,"tmdb_id" INTEGER,"match_status" TEXT,original_title TEXT,tmdb_rating REAL CHECK (tmdb_rating BETWEEN 0 AND 10),tmdb_rating_date TEXT);

CREATE TABLE "movie_award"("movie_id" INTEGER NOT NULL,"awarding_body" TEXT NOT NULL,"award_name" TEXT NOT NULL,"result" TEXT NOT NULL CHECK(result IN ('WIN','NOMINATION')),"award_year" INTEGER,"ceremony" TEXT,"recipients_json" TEXT NOT NULL DEFAULT '[]' CHECK(json_valid(recipients_json) AND json_type(recipients_json)='array'),"source_name" TEXT NOT NULL,"source_url" TEXT,FOREIGN KEY("movie_id") REFERENCES "movie"("id") ON DELETE CASCADE);

CREATE TABLE "movie_cast"("movie_id" INTEGER NOT NULL,"tmdb_person_id" INTEGER NOT NULL,"person_name" TEXT NOT NULL,"character_name" TEXT NOT NULL,"cast_order" INTEGER NOT NULL,PRIMARY KEY("movie_id","tmdb_person_id"),FOREIGN KEY("movie_id") REFERENCES "movie"("id") ON UPDATE NO ACTION ON DELETE CASCADE);

CREATE TABLE "movie_category"("movie_id" INTEGER NOT NULL,"category_id" INTEGER NOT NULL,"note" TEXT,PRIMARY KEY("movie_id","category_id","note"),FOREIGN KEY("category_id") REFERENCES "category"("id") ON UPDATE NO ACTION ON DELETE NO ACTION,FOREIGN KEY("movie_id") REFERENCES "movie"("id") ON UPDATE NO ACTION ON DELETE NO ACTION);

CREATE TABLE "movie_collection"("movie_id" INTEGER PRIMARY KEY,"tmdb_collection_id" INTEGER NOT NULL,"collection_name" TEXT NOT NULL,FOREIGN KEY("movie_id") REFERENCES "movie"("id") ON UPDATE NO ACTION ON DELETE NO ACTION);

CREATE TABLE "movie_metadata"("movie_id" INTEGER PRIMARY KEY,"original_language" TEXT,"genres" TEXT NOT NULL,"director_names" TEXT NOT NULL,writer_names TEXT,director_credits TEXT,runtime_minutes INTEGER CHECK (runtime_minutes IS NULL OR (typeof(runtime_minutes)='integer' AND runtime_minutes>0)),FOREIGN KEY("movie_id") REFERENCES "movie"("id") ON UPDATE NO ACTION ON DELETE NO ACTION);

CREATE TABLE "movie_presentation"("movie_id" INTEGER PRIMARY KEY,"poster_url" TEXT,"overview" TEXT,"overview_language" TEXT,FOREIGN KEY("movie_id") REFERENCES "movie"("id") ON UPDATE NO ACTION ON DELETE CASCADE);

CREATE TABLE "movie_video"("movie_id" INTEGER NOT NULL,"provider" TEXT NOT NULL,"video_key" TEXT NOT NULL,"video_type" TEXT,"official" INTEGER NOT NULL,"language_code" TEXT,"published_at" TEXT,PRIMARY KEY("movie_id","provider","video_key"),FOREIGN KEY("movie_id") REFERENCES "movie"("id") ON UPDATE NO ACTION ON DELETE CASCADE);

CREATE TRIGGER movie_details_identity_change
AFTER UPDATE OF tmdb_id ON movie WHEN OLD.tmdb_id IS NOT NEW.tmdb_id
BEGIN
  UPDATE movie SET original_title=NULL,tmdb_rating=NULL,tmdb_rating_date=NULL WHERE id=NEW.id;
END;

CREATE TRIGGER movie_writers_identity_change
AFTER UPDATE OF tmdb_id ON movie WHEN OLD.tmdb_id IS NOT NEW.tmdb_id
BEGIN
  UPDATE movie_metadata SET writer_names=NULL WHERE movie_id=NEW.id;
END;

CREATE TRIGGER movie_directors_identity_change
AFTER UPDATE OF tmdb_id ON movie WHEN OLD.tmdb_id IS NOT NEW.tmdb_id
BEGIN
  UPDATE movie_metadata SET director_credits=NULL WHERE movie_id=NEW.id;
END;

CREATE TRIGGER movie_runtime_identity_change
AFTER UPDATE OF imdb_id ON movie WHEN OLD.imdb_id IS NOT NEW.imdb_id
BEGIN
  UPDATE movie_metadata SET runtime_minutes=NULL WHERE movie_id=NEW.id;
END;
