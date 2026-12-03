-- Shared by the importer and the lossless maintenance migration.
-- Each statement is separated explicitly so JDBC can execute trigger bodies intact.
CREATE TABLE IF NOT EXISTS enrichment_transformation(
 id INTEGER PRIMARY KEY, value TEXT NOT NULL UNIQUE CHECK(typeof(value)='text'));
-- statement
CREATE TABLE IF NOT EXISTS enrichment_literal(
 id INTEGER PRIMARY KEY, digest BLOB NOT NULL CHECK(length(digest)=8 AND typeof(digest)='blob'),
 value TEXT NOT NULL CHECK(typeof(value)='text'));
-- statement
CREATE INDEX IF NOT EXISTS enrichment_literal_digest ON enrichment_literal(digest);
-- statement
CREATE TABLE IF NOT EXISTS enrichment_evidence_record(
 id INTEGER PRIMARY KEY, fact_kind TEXT NOT NULL, fact_id INTEGER NOT NULL,
 snapshot_id INTEGER NOT NULL REFERENCES enrichment_snapshot(id), source_path TEXT NOT NULL,
 literal_id INTEGER NOT NULL REFERENCES enrichment_literal(id),
 transformation_id INTEGER NOT NULL REFERENCES enrichment_transformation(id),
 UNIQUE(fact_kind,fact_id,snapshot_id,source_path));
-- statement
CREATE INDEX IF NOT EXISTS enrichment_evidence_fact ON enrichment_evidence_record(fact_kind,fact_id);
-- statement
CREATE INDEX IF NOT EXISTS enrichment_evidence_snapshot ON enrichment_evidence_record(snapshot_id);
-- statement
CREATE VIEW IF NOT EXISTS enrichment_evidence AS
 SELECT e.id,e.fact_kind,e.fact_id,e.snapshot_id,e.source_path,l.value AS literal_json,t.value AS transformation
 FROM enrichment_evidence_record e
 JOIN enrichment_literal l ON l.id=e.literal_id
 JOIN enrichment_transformation t ON t.id=e.transformation_id;
-- statement
CREATE TRIGGER IF NOT EXISTS enrichment_evidence_insert INSTEAD OF INSERT ON enrichment_evidence BEGIN
 INSERT INTO enrichment_literal(digest,value)
 SELECT evidence_digest(NEW.literal_json),NEW.literal_json
 WHERE NOT EXISTS(SELECT 1 FROM enrichment_evidence_record WHERE id=NEW.id OR
   (fact_kind=NEW.fact_kind AND fact_id=NEW.fact_id AND snapshot_id=NEW.snapshot_id AND source_path=NEW.source_path))
 AND NOT EXISTS(SELECT 1 FROM enrichment_literal
   WHERE digest=evidence_digest(NEW.literal_json) AND value=NEW.literal_json COLLATE BINARY);
 INSERT INTO enrichment_transformation(value) SELECT NEW.transformation
 WHERE NOT EXISTS(SELECT 1 FROM enrichment_evidence_record WHERE id=NEW.id OR
   (fact_kind=NEW.fact_kind AND fact_id=NEW.fact_id AND snapshot_id=NEW.snapshot_id AND source_path=NEW.source_path))
 AND NOT EXISTS(SELECT 1 FROM enrichment_transformation WHERE value=NEW.transformation COLLATE BINARY);
 INSERT INTO enrichment_evidence_record(id,fact_kind,fact_id,snapshot_id,source_path,literal_id,transformation_id)
 VALUES(NEW.id,NEW.fact_kind,NEW.fact_id,NEW.snapshot_id,NEW.source_path,
   (SELECT id FROM enrichment_literal WHERE digest=evidence_digest(NEW.literal_json) AND value=NEW.literal_json COLLATE BINARY),
   (SELECT id FROM enrichment_transformation WHERE value=NEW.transformation COLLATE BINARY));
END;
-- statement
CREATE TRIGGER IF NOT EXISTS enrichment_evidence_update INSTEAD OF UPDATE ON enrichment_evidence BEGIN
 INSERT INTO enrichment_literal(digest,value)
 SELECT evidence_digest(NEW.literal_json),NEW.literal_json
 WHERE NOT EXISTS(SELECT 1 FROM enrichment_evidence_record WHERE id<>OLD.id AND (id=NEW.id OR
   (fact_kind=NEW.fact_kind AND fact_id=NEW.fact_id AND snapshot_id=NEW.snapshot_id AND source_path=NEW.source_path)))
 AND NOT EXISTS(SELECT 1 FROM enrichment_literal
   WHERE digest=evidence_digest(NEW.literal_json) AND value=NEW.literal_json COLLATE BINARY);
 INSERT INTO enrichment_transformation(value) SELECT NEW.transformation
 WHERE NOT EXISTS(SELECT 1 FROM enrichment_evidence_record WHERE id<>OLD.id AND (id=NEW.id OR
   (fact_kind=NEW.fact_kind AND fact_id=NEW.fact_id AND snapshot_id=NEW.snapshot_id AND source_path=NEW.source_path)))
 AND NOT EXISTS(SELECT 1 FROM enrichment_transformation WHERE value=NEW.transformation COLLATE BINARY);
 UPDATE enrichment_evidence_record SET id=NEW.id,fact_kind=NEW.fact_kind,fact_id=NEW.fact_id,
 snapshot_id=NEW.snapshot_id,source_path=NEW.source_path,
 literal_id=(SELECT id FROM enrichment_literal WHERE digest=evidence_digest(NEW.literal_json) AND value=NEW.literal_json COLLATE BINARY),
 transformation_id=(SELECT id FROM enrichment_transformation WHERE value=NEW.transformation COLLATE BINARY)
 WHERE id=OLD.id;
END;
-- statement
CREATE TRIGGER IF NOT EXISTS enrichment_evidence_delete INSTEAD OF DELETE ON enrichment_evidence BEGIN
 DELETE FROM enrichment_evidence_record WHERE id=OLD.id;
END;
