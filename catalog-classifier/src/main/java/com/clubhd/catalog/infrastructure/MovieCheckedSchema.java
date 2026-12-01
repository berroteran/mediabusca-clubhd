package com.clubhd.catalog.infrastructure;

import java.sql.*;
import java.util.*;

/** Checked is a proof-bound result, never a synonym for an ID or MATCHED. */
public final class MovieCheckedSchema {
    public static final List<String> IDENTITY_FIELDS = List.of("canonical_title", "normalized_title", "release_year", "release_label", "normalized_key",
            "english_title", "international_title", "original_title", "imdb_id", "tmdb_id", "matched_title", "match_status");
    private static final String AUDIT_COLUMNS = "id,movie_id,run_id,checked_at,result,rule,identity_json,verified_imdb_id,verified_tmdb_id,evidence_json";
    private static final List<String> OWN_TRIGGERS = List.of("movie_checked_birth_guard", "movie_checked_proof_guard", "movie_checked_identity_reset",
            "movie_identity_check_no_update", "movie_identity_check_no_delete", "movie_identity_check_reject_reset");
    private MovieCheckedSchema() { }

    /** Called inside MovieIdentitySchema's transaction/savepoint. Does not populate positive checks. */
    public static void migrate(Connection connection) throws SQLException {
        if (connection.getAutoCommit()) throw new SQLException("CHECKED_SCHEMA_REQUIRES_TRANSACTION");
        MovieIdentitySchema.addColumn(connection, "movie", "checked", "INTEGER NOT NULL DEFAULT 0 CHECK(checked IN(0,1))");
        for (String trigger : OWN_TRIGGERS) execute(connection, "DROP TRIGGER IF EXISTS " + trigger);
        ensureAudit(connection);
        String inputType = objectType(connection, "movie_identity_input");
        if (inputType != null && !inputType.equals("view")) throw new SQLException("MOVIE_IDENTITY_INPUT_OBJECT_CONFLICT");
        execute(connection, "DROP VIEW IF EXISTS movie_identity_input");
        String pairs = String.join(",", IDENTITY_FIELDS.stream().map(field -> literal(field) + "," + quoted(field)).toList());
        execute(connection, "CREATE VIEW movie_identity_input(movie_id,identity_json) AS SELECT id,json_object(" + pairs + ") FROM movie");
        String changed = String.join(" OR ", IDENTITY_FIELDS.stream().map(field -> "NEW." + quoted(field) + " IS NOT OLD." + quoted(field)).toList());
        String imdb = "NULLIF(trim(NEW.imdb_id),'')";
        String validIds = "(" + imdb + " IS NOT NULL OR NEW.tmdb_id IS NOT NULL)"
                + " AND (" + imdb + " IS NULL OR (typeof(NEW.imdb_id)='text' AND substr(NEW.imdb_id,1,2)='tt' COLLATE BINARY"
                + " AND length(NEW.imdb_id)>2 AND substr(NEW.imdb_id,3) NOT GLOB '*[^0-9]*'))"
                + " AND (NEW.tmdb_id IS NULL OR (typeof(NEW.tmdb_id)='integer' AND NEW.tmdb_id>0))";
        String proof = "EXISTS(SELECT 1 FROM movie_identity_check audit JOIN movie_identity_input input ON input.movie_id=NEW.id"
                + " WHERE audit.movie_id=NEW.id AND audit.result='PASS' AND audit.identity_json=input.identity_json COLLATE BINARY"
                + " AND audit.verified_imdb_id IS " + imdb + " AND audit.verified_tmdb_id IS NEW.tmdb_id"
                + " AND audit.id=(SELECT MAX(latest.id) FROM movie_identity_check latest WHERE latest.movie_id=NEW.id"
                + " AND latest.identity_json=input.identity_json COLLATE BINARY AND latest.result IN('PASS','REJECT')))";
        execute(connection, "CREATE TRIGGER movie_checked_birth_guard BEFORE INSERT ON movie WHEN NEW.checked IS NOT 0"
                + " BEGIN SELECT RAISE(ABORT,'NEW_MOVIE_MUST_BE_UNCHECKED'); END");
        execute(connection, "CREATE TRIGGER movie_checked_proof_guard BEFORE UPDATE OF checked ON movie WHEN NEW.checked=1 BEGIN"
                + " SELECT CASE WHEN NOT(" + validIds + ") THEN RAISE(ABORT,'MOVIE_CHECK_INVALID_IDENTIFIERS') END;"
                + " SELECT CASE WHEN (" + changed + ") THEN RAISE(ABORT,'MOVIE_IDENTITY_CHANGED_MUST_RECHECK') END;"
                + " SELECT CASE WHEN NOT(" + proof + ") THEN RAISE(ABORT,'MOVIE_CHECK_PASS_REQUIRED') END; END");
        execute(connection, "CREATE TRIGGER movie_checked_identity_reset AFTER UPDATE OF " + String.join(",", IDENTITY_FIELDS)
                + " ON movie WHEN NEW.checked IS NOT 0 AND (" + changed + ") BEGIN UPDATE movie SET checked=0 WHERE id=NEW.id; END");
        execute(connection, "CREATE TRIGGER movie_identity_check_no_update BEFORE UPDATE ON movie_identity_check"
                + " BEGIN SELECT RAISE(ABORT,'MOVIE_CHECK_AUDIT_APPEND_ONLY'); END");
        execute(connection, "CREATE TRIGGER movie_identity_check_no_delete BEFORE DELETE ON movie_identity_check"
                + " BEGIN SELECT RAISE(ABORT,'MOVIE_CHECK_AUDIT_APPEND_ONLY'); END");
        execute(connection, "CREATE TRIGGER movie_identity_check_reject_reset AFTER INSERT ON movie_identity_check WHEN NEW.result='REJECT'"
                + " BEGIN UPDATE movie SET checked=0 WHERE id=NEW.movie_id AND checked IS NOT 0 AND EXISTS(SELECT 1 FROM movie_identity_input input"
                + " WHERE input.movie_id=NEW.movie_id AND input.identity_json=NEW.identity_json COLLATE BINARY); END");
        refreshOwnedRegistryTrigger(connection);
    }

    private static void ensureAudit(Connection connection) throws SQLException {
        String target = "table".equals(objectType(connection, "movie_record_identity")) ? "movie_record_identity(record_id)" : "movie(id)";
        String type = objectType(connection, "movie_identity_check");
        if (type == null) { execute(connection, auditDefinition("movie_identity_check", target)); return; }
        if (!type.equals("table")) throw new SQLException("MOVIE_IDENTITY_CHECK_OBJECT_CONFLICT");
        String expectedTable = target.substring(0, target.indexOf('('));
        String actualTable = null;
        try (Statement statement = connection.createStatement(); ResultSet rows = statement.executeQuery("PRAGMA foreign_key_list(movie_identity_check)")) {
            while (rows.next()) if (rows.getString("from").equals("movie_id")) actualTable = rows.getString("table");
        }
        if (expectedTable.equals(actualTable)) return;
        // A legacy database can gain the registry later. Preserve every audit value and ID.
        try (Statement statement = connection.createStatement(); ResultSet rows = statement.executeQuery("SELECT 1 FROM sqlite_master WHERE tbl_name='movie_identity_check' AND type IN('trigger','index') AND sql IS NOT NULL")) {
            if (rows.next()) throw new SQLException("CHECK_AUDIT_CUSTOM_OBJECTS_REQUIRE_EXPLICIT_MIGRATION");
        }
        execute(connection, auditDefinition("movie_identity_check_schema_migration", target));
        execute(connection, "INSERT INTO movie_identity_check_schema_migration(" + AUDIT_COLUMNS + ") SELECT " + AUDIT_COLUMNS + " FROM movie_identity_check");
        execute(connection, "DROP TABLE movie_identity_check");
        execute(connection, "ALTER TABLE movie_identity_check_schema_migration RENAME TO movie_identity_check");
    }

    private static String auditDefinition(String name, String target) {
        return "CREATE TABLE " + name + "(id INTEGER PRIMARY KEY,movie_id INTEGER NOT NULL REFERENCES " + target
                + ",run_id TEXT NOT NULL,checked_at TEXT NOT NULL,result TEXT NOT NULL CHECK(result IN('PASS','REJECT','ERROR'))"
                + ",rule TEXT NOT NULL,identity_json TEXT NOT NULL,verified_imdb_id TEXT,verified_tmdb_id INTEGER,evidence_json TEXT NOT NULL,UNIQUE(run_id,movie_id))";
    }

    private static void refreshOwnedRegistryTrigger(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement(); ResultSet rows = statement.executeQuery("SELECT tbl_name FROM sqlite_master WHERE type='trigger' AND name='movie_record_identity_after_insert'")) {
            if (!rows.next()) return;
            if (!rows.getString(1).equals("movie")) throw new SQLException("OWNED_REGISTRY_TRIGGER_TABLE_CONFLICT");
        }
        if (!"table".equals(objectType(connection, "movie_record_identity"))) throw new SQLException("REGISTRY_TRIGGER_WITHOUT_REGISTRY");
        List<String> pairs = new ArrayList<>();
        try (Statement statement = connection.createStatement(); ResultSet rows = statement.executeQuery("PRAGMA table_info(movie)")) {
            while (rows.next()) { String name = rows.getString("name"); pairs.add(literal(name) + ",NEW." + quoted(name)); }
        }
        execute(connection, "DROP TRIGGER movie_record_identity_after_insert");
        execute(connection, "CREATE TRIGGER movie_record_identity_after_insert AFTER INSERT ON movie BEGIN"
                + " SELECT CASE WHEN EXISTS(SELECT 1 FROM movie_record_identity WHERE record_id=NEW.id) THEN RAISE(ABORT,'RETIRED_MOVIE_ID_REUSE') END;"
                + " INSERT INTO movie_record_identity(record_id,movie_id,normalized_key,inventory_title,release_label,release_year,original_record_json)"
                + " VALUES(NEW.id,NEW.id,NEW.normalized_key,NEW.canonical_title,NEW.release_label,NEW.release_year,json_object(" + String.join(",", pairs) + ")); END");
    }
    private static String quoted(String name) { return '"' + name.replace("\"", "\"\"") + '"'; }
    private static String literal(String text) { return "'" + text.replace("'", "''") + "'"; }
    private static String objectType(Connection connection, String name) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT type FROM sqlite_master WHERE name=?")) {
            statement.setString(1, name); try (ResultSet rows = statement.executeQuery()) { return rows.next() ? rows.getString(1) : null; }
        }
    }
    private static void execute(Connection connection, String sql) throws SQLException { try (Statement statement = connection.createStatement()) { statement.execute(sql); } }
}
