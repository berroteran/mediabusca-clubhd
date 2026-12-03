-- Migration v2: one physical row per URL, with a nullable canonical movie FK.
-- @statement
DROP VIEW personal_link_availability
-- @statement
DROP VIEW source_link
-- @statement
DROP VIEW source_link_metadata
-- @statement
DROP TRIGGER movie_link_ids_update
-- @statement
CREATE INDEX IF NOT EXISTS link_source_occurrence_link_idx ON link_source_occurrence(link_id,source_file,anchor_ordinal)
-- @statement
INSERT INTO link_source_occurrence(link_id,source_file,anchor_ordinal,published_title)
SELECT d.link_id,'repository:source_title',d.link_id,d.source_title FROM link_details d
WHERE NOT EXISTS(SELECT 1 FROM link_source_occurrence o WHERE o.link_id=d.link_id AND o.published_title=d.source_title)
-- @statement
ALTER TABLE links ADD COLUMN quality TEXT
-- @statement
ALTER TABLE links ADD COLUMN method TEXT
-- @statement
ALTER TABLE links ADD COLUMN movie_id INTEGER REFERENCES movie(id)
-- @statement
UPDATE links SET
 movie_id=(SELECT movie_id FROM link_movie_match x WHERE x.link_id=links.id),
 quality=(SELECT CASE WHEN quality IN('DVD') OR quality LIKE '%sin resolución%' THEN NULL ELSE quality END FROM link_details d WHERE d.link_id=links.id),
 variant=(SELECT NULLIF(COALESCE(version,'') || CASE WHEN version IS NOT NULL AND edition IS NOT NULL THEN ' / ' ELSE '' END || COALESCE(edition,''),'') FROM link_details d WHERE d.link_id=links.id)
-- @statement
DROP TABLE link_movie_match
-- @statement
DROP TABLE link_details
-- @statement
CREATE INDEX links_movie_idx ON links(movie_id)
-- @statement
CREATE VIEW source_link AS
SELECT l.id,l.movie_id,l.link AS source_url,
 COALESCE((SELECT o.published_title FROM link_source_occurrence o WHERE o.link_id=l.id
   ORDER BY CASE WHEN o.source_file='repository:source_title' THEN 0 WHEN o.source_file LIKE '%lista-peliculas--limpia.html' THEN 1 ELSE 2 END,
   o.source_file,o.anchor_ordinal LIMIT 1),
   COALESCE(l.extracted_title,'') || CASE WHEN l.release_year IS NULL THEN '' ELSE ' ('||l.release_year||')' END) AS source_title
FROM links l WHERE l.movie_id IS NOT NULL
-- @statement
CREATE VIEW source_link_metadata AS
SELECT id AS source_link_id,extracted_title AS parsed_title,release_year,quality,dual_audio,
 '[]' AS audio_languages,NULL AS parser_version,NULL AS updated_at,'[]' AS subtitle_languages,
 NULL AS version,variant AS edition,method FROM links
-- @statement
CREATE TRIGGER source_link_update INSTEAD OF UPDATE ON source_link BEGIN
 SELECT CASE WHEN NEW.id IS NOT OLD.id THEN RAISE(ABORT,'Link IDs are immutable') END;
 UPDATE links SET link=NEW.source_url,movie_id=NEW.movie_id WHERE id=OLD.id;
 INSERT INTO link_source_occurrence(link_id,source_file,anchor_ordinal,published_title)
 SELECT OLD.id,'repository:source_title',OLD.id,NEW.source_title WHERE NEW.source_title IS NOT OLD.source_title
 ON CONFLICT(source_file,anchor_ordinal) DO UPDATE SET published_title=excluded.published_title;
END
-- @statement
CREATE TRIGGER source_link_delete INSTEAD OF DELETE ON source_link BEGIN
 DELETE FROM links WHERE id=OLD.id;
END
-- @statement
CREATE TRIGGER source_link_metadata_update INSTEAD OF UPDATE ON source_link_metadata BEGIN
 SELECT CASE WHEN NEW.source_link_id IS NOT OLD.source_link_id THEN RAISE(ABORT,'Link IDs are immutable') END;
 UPDATE links SET extracted_title=NEW.parsed_title,release_year=NEW.release_year,quality=NEW.quality,
   dual_audio=NEW.dual_audio,variant=NEW.edition,method=NEW.method WHERE id=OLD.source_link_id;
END
-- @statement
CREATE VIEW personal_link_availability AS
SELECT l.id AS link_id,l.movie_id,EXISTS(
 SELECT 1 FROM jellyfin_catalog_match jm JOIN jellyfin_movie_quality jq ON jq.jellyfin_item_id=jm.jellyfin_item_id
 WHERE jm.movie_id=l.movie_id AND jq.quality=l.quality) AS owned FROM links l
