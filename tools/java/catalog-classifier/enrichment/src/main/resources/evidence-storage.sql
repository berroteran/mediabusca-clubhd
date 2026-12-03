-- Operational evidence retains provenance and transformations, not literal JSON.
CREATE TABLE IF NOT EXISTS enrichment_transformation(
 id INTEGER PRIMARY KEY, value TEXT NOT NULL UNIQUE CHECK(typeof(value)='text'));
-- statement
CREATE TABLE IF NOT EXISTS enrichment_evidence_record(
 id INTEGER PRIMARY KEY, fact_kind TEXT NOT NULL, fact_id INTEGER NOT NULL,
 snapshot_id INTEGER NOT NULL REFERENCES enrichment_snapshot(id), source_path TEXT NOT NULL,
 transformation_id INTEGER NOT NULL REFERENCES enrichment_transformation(id),
 UNIQUE(fact_kind,fact_id,snapshot_id,source_path));
-- statement
CREATE INDEX IF NOT EXISTS enrichment_evidence_fact ON enrichment_evidence_record(fact_kind,fact_id);
-- statement
CREATE INDEX IF NOT EXISTS enrichment_evidence_snapshot ON enrichment_evidence_record(snapshot_id);
-- statement
CREATE VIEW IF NOT EXISTS enrichment_evidence AS
 SELECT e.id,e.fact_kind,e.fact_id,e.snapshot_id,e.source_path,NULL AS literal_json,t.value AS transformation
 FROM enrichment_evidence_record e
 JOIN enrichment_transformation t ON t.id=e.transformation_id;
-- statement
CREATE TRIGGER IF NOT EXISTS enrichment_evidence_insert INSTEAD OF INSERT ON enrichment_evidence BEGIN
 INSERT INTO enrichment_transformation(value) SELECT NEW.transformation
 WHERE NOT EXISTS(SELECT 1 FROM enrichment_evidence_record WHERE id=NEW.id OR
   (fact_kind=NEW.fact_kind AND fact_id=NEW.fact_id AND snapshot_id=NEW.snapshot_id AND source_path=NEW.source_path))
 AND NOT EXISTS(SELECT 1 FROM enrichment_transformation WHERE value=NEW.transformation COLLATE BINARY);
 INSERT INTO enrichment_evidence_record(id,fact_kind,fact_id,snapshot_id,source_path,transformation_id)
 VALUES(NEW.id,NEW.fact_kind,NEW.fact_id,NEW.snapshot_id,NEW.source_path,
   (SELECT id FROM enrichment_transformation WHERE value=NEW.transformation COLLATE BINARY));
END;
-- statement
CREATE TRIGGER IF NOT EXISTS enrichment_evidence_update INSTEAD OF UPDATE ON enrichment_evidence BEGIN
 INSERT INTO enrichment_transformation(value) SELECT NEW.transformation
 WHERE NOT EXISTS(SELECT 1 FROM enrichment_evidence_record WHERE id<>OLD.id AND (id=NEW.id OR
   (fact_kind=NEW.fact_kind AND fact_id=NEW.fact_id AND snapshot_id=NEW.snapshot_id AND source_path=NEW.source_path)))
 AND NOT EXISTS(SELECT 1 FROM enrichment_transformation WHERE value=NEW.transformation COLLATE BINARY);
 UPDATE enrichment_evidence_record SET id=NEW.id,fact_kind=NEW.fact_kind,fact_id=NEW.fact_id,
 snapshot_id=NEW.snapshot_id,source_path=NEW.source_path,
 transformation_id=(SELECT id FROM enrichment_transformation WHERE value=NEW.transformation COLLATE BINARY)
 WHERE id=OLD.id;
END;
-- statement
CREATE TRIGGER IF NOT EXISTS enrichment_evidence_delete INSTEAD OF DELETE ON enrichment_evidence BEGIN
 DELETE FROM enrichment_evidence_record WHERE id=OLD.id;
END;
