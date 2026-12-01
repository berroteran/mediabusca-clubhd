-- Each @statement block is executed separately by JDBC and by the migration runner.
-- @statement
CREATE TABLE links (
  id INTEGER PRIMARY KEY,
  link TEXT NOT NULL UNIQUE,
  extracted_title TEXT,
  release_year INTEGER,
  variant TEXT,
  dual_audio INTEGER CHECK(dual_audio IN(0,1))
)
-- @statement
CREATE TABLE link_details (
  link_id INTEGER PRIMARY KEY REFERENCES links(id) ON DELETE CASCADE,
  source_title TEXT NOT NULL,
  quality TEXT,
  audio_languages TEXT NOT NULL DEFAULT '[]',
  subtitle_languages TEXT NOT NULL DEFAULT '[]',
  version TEXT,
  edition TEXT,
  parser_version TEXT NOT NULL,
  updated_at TEXT NOT NULL
)
-- @statement
CREATE TABLE link_movie_match (
  id INTEGER PRIMARY KEY,
  link_id INTEGER NOT NULL UNIQUE REFERENCES links(id) ON DELETE CASCADE,
  movie_id INTEGER REFERENCES movie(id),
  imdb_id TEXT,
  tmdb_id INTEGER
)
-- @statement
CREATE INDEX link_movie_match_movie_idx ON link_movie_match(movie_id)
-- @statement
CREATE TABLE link_source_occurrence (
  link_id INTEGER NOT NULL REFERENCES links(id) ON DELETE CASCADE,
  source_file TEXT NOT NULL,
  anchor_ordinal INTEGER NOT NULL,
  published_title TEXT NOT NULL,
  PRIMARY KEY(source_file,anchor_ordinal)
)
-- @statement
INSERT INTO links(id,link,extracted_title,release_year,variant,dual_audio)
SELECT s.id,s.source_url,d.parsed_title,d.release_year,
       NULLIF(trim(COALESCE(d.quality,'') ||
         CASE WHEN d.version IS NULL OR d.version='' THEN '' ELSE ' | '||d.version END ||
         CASE WHEN d.edition IS NULL OR d.edition='' THEN '' ELSE ' | '||d.edition END,' |'),''),d.dual_audio
FROM source_link s LEFT JOIN source_link_metadata d ON d.source_link_id=s.id
-- @statement
INSERT INTO link_details
SELECT s.id,s.source_title,d.quality,COALESCE(d.audio_languages,'[]'),COALESCE(d.subtitle_languages,'[]'),
       d.version,d.edition,COALESCE(d.parser_version,'legacy-unparsed'),COALESCE(d.updated_at,CURRENT_TIMESTAMP)
FROM source_link s LEFT JOIN source_link_metadata d ON d.source_link_id=s.id
-- @statement
INSERT INTO link_movie_match(id,link_id,movie_id,imdb_id,tmdb_id)
SELECT s.id,s.id,s.movie_id,m.imdb_id,m.tmdb_id FROM source_link s JOIN movie m ON m.id=s.movie_id
-- @statement
DROP TABLE source_link_metadata
-- @statement
DROP TABLE source_link
-- @statement
CREATE VIEW source_link AS
SELECT l.id,x.movie_id,l.link AS source_url,d.source_title
FROM links l JOIN link_movie_match x ON x.link_id=l.id JOIN link_details d ON d.link_id=l.id
WHERE x.movie_id IS NOT NULL
-- @statement
CREATE VIEW source_link_metadata AS
SELECT l.id AS source_link_id,l.extracted_title AS parsed_title,l.release_year,d.quality,l.dual_audio,
       d.audio_languages,d.parser_version,d.updated_at,d.subtitle_languages,d.version,d.edition
FROM links l JOIN link_details d ON d.link_id=l.id
-- @statement
CREATE TRIGGER link_details_variant_insert AFTER INSERT ON link_details BEGIN
  UPDATE links SET variant=NULLIF(trim(COALESCE(NEW.quality,'') ||
    CASE WHEN NEW.version IS NULL OR NEW.version='' THEN '' ELSE ' | '||NEW.version END ||
    CASE WHEN NEW.edition IS NULL OR NEW.edition='' THEN '' ELSE ' | '||NEW.edition END,' |'),'') WHERE id=NEW.link_id;
END
-- @statement
CREATE TRIGGER link_details_variant_update AFTER UPDATE OF quality,version,edition ON link_details BEGIN
  UPDATE links SET variant=NULLIF(trim(COALESCE(NEW.quality,'') ||
    CASE WHEN NEW.version IS NULL OR NEW.version='' THEN '' ELSE ' | '||NEW.version END ||
    CASE WHEN NEW.edition IS NULL OR NEW.edition='' THEN '' ELSE ' | '||NEW.edition END,' |'),'') WHERE id=NEW.link_id;
END
-- @statement
CREATE TRIGGER link_match_ids_insert AFTER INSERT ON link_movie_match BEGIN
  UPDATE link_movie_match SET imdb_id=(SELECT imdb_id FROM movie WHERE id=NEW.movie_id),
    tmdb_id=(SELECT tmdb_id FROM movie WHERE id=NEW.movie_id) WHERE id=NEW.id;
END
-- @statement
CREATE TRIGGER link_match_ids_update AFTER UPDATE OF movie_id ON link_movie_match BEGIN
  UPDATE link_movie_match SET imdb_id=(SELECT imdb_id FROM movie WHERE id=NEW.movie_id),
    tmdb_id=(SELECT tmdb_id FROM movie WHERE id=NEW.movie_id) WHERE id=NEW.id;
END
-- @statement
CREATE TRIGGER link_match_ids_guard BEFORE UPDATE OF imdb_id,tmdb_id ON link_movie_match
WHEN NEW.imdb_id IS NOT (SELECT imdb_id FROM movie WHERE id=NEW.movie_id)
  OR NEW.tmdb_id IS NOT (SELECT tmdb_id FROM movie WHERE id=NEW.movie_id)
BEGIN SELECT RAISE(ABORT,'Link IDs must correspond to its canonical movie'); END
-- @statement
CREATE TRIGGER movie_link_ids_update AFTER UPDATE OF imdb_id,tmdb_id ON movie BEGIN
  UPDATE link_movie_match SET imdb_id=NEW.imdb_id,tmdb_id=NEW.tmdb_id WHERE movie_id=NEW.id;
END
-- @statement
CREATE TRIGGER source_link_update INSTEAD OF UPDATE ON source_link BEGIN
  SELECT CASE WHEN NEW.id IS NOT OLD.id THEN RAISE(ABORT,'Link IDs are immutable') END;
  UPDATE links SET link=NEW.source_url WHERE id=OLD.id;
  UPDATE link_details SET source_title=NEW.source_title WHERE link_id=OLD.id;
  UPDATE link_movie_match SET movie_id=NEW.movie_id WHERE link_id=OLD.id;
END
-- @statement
CREATE TRIGGER source_link_delete INSTEAD OF DELETE ON source_link BEGIN
  DELETE FROM links WHERE id=OLD.id;
END
-- @statement
CREATE TRIGGER source_link_metadata_update INSTEAD OF UPDATE ON source_link_metadata BEGIN
  SELECT CASE WHEN NEW.source_link_id IS NOT OLD.source_link_id THEN RAISE(ABORT,'Link IDs are immutable') END;
  UPDATE links SET extracted_title=NEW.parsed_title,release_year=NEW.release_year,dual_audio=NEW.dual_audio WHERE id=OLD.source_link_id;
  UPDATE link_details SET quality=NEW.quality,audio_languages=NEW.audio_languages,subtitle_languages=NEW.subtitle_languages,
    version=NEW.version,edition=NEW.edition,parser_version=NEW.parser_version,updated_at=NEW.updated_at WHERE link_id=OLD.source_link_id;
END
-- @statement
CREATE VIEW personal_link_availability AS
SELECT l.id AS link_id,x.movie_id,
       EXISTS(SELECT 1 FROM jellyfin_catalog_match jm JOIN jellyfin_movie_quality jq ON jq.jellyfin_item_id=jm.jellyfin_item_id
              WHERE jm.movie_id=x.movie_id AND jq.quality=d.quality) AS owned
FROM links l LEFT JOIN link_movie_match x ON x.link_id=l.id LEFT JOIN link_details d ON d.link_id=l.id
