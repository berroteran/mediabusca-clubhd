package com.clubhd.catalog.infrastructure;

import java.sql.*;
import java.text.Normalizer;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Consolidates each movie's identity without replacing its inventory identity or links. */
public final class MovieIdentitySchema {
    private static final Map<String, String> COLUMNS;
    private static final String MATCH_VIEW = """
            CREATE VIEW external_match AS
            SELECT id AS movie_id,tmdb_id,imdb_id,matched_title,match_confidence AS confidence,
                   match_status AS status,match_updated_at AS updated_at
            FROM movie WHERE match_status IS NOT NULL""";
    private static final String TITLE_VIEW = """
            CREATE VIEW movie_primary_title AS
            SELECT id AS movie_id,canonical_title AS inventory_title,international_title,original_title,
                   title_updated_at AS updated_at FROM movie""";
    private static final String TECHNICAL_TAG = "(?:\\d{3,4}[pi]|[48]K|UHD|HDR(?:10\\+?)?|HEVC|[Hx]\\.?26[45]|Blu[- ]?ray|BDRip|WEB[- ]?DL|WEBRip)";
    private static final Pattern BRACKETED_TECHNICAL = Pattern.compile("(?iu)[\\[(]\\s*" + TECHNICAL_TAG + "(?:\\s+" + TECHNICAL_TAG + ")*\\s*[\\])]");
    private static final Pattern TRAILING_TECHNICAL = Pattern.compile("(?iu)^(.+?)(?:\\s+[-–—]\\s+|\\s+)" + TECHNICAL_TAG + "(?:\\s+" + TECHNICAL_TAG + ")*$");
    static {
        Map<String, String> columns = new LinkedHashMap<>();
        for (String name : List.of("normalized_title", "english_title", "international_title", "original_title", "imdb_id", "matched_title", "match_status", "match_updated_at", "title_updated_at")) columns.put(name, "TEXT");
        columns.put("tmdb_id", "INTEGER"); columns.put("match_confidence", "REAL");
        COLUMNS = Collections.unmodifiableMap(columns);
    }
    private MovieIdentitySchema() { }

    /** All destructive legacy-table changes share one transaction/savepoint. */
    public static void migrate(Connection connection) throws SQLException {
        boolean autoCommit = connection.getAutoCommit();
        if (autoCommit) connection.setAutoCommit(false);
        Savepoint savepoint = connection.setSavepoint("movie_identity_schema");
        try {
            Set<String> columns = columns(connection, "movie");
            for (var column : COLUMNS.entrySet()) if (!columns.contains(column.getKey())) execute(connection, "ALTER TABLE movie ADD COLUMN " + column.getKey() + " " + column.getValue());
            migrateMatches(connection);
            migrateTitles(connection);
            ensureView(connection, "external_match", MATCH_VIEW);
            ensureView(connection, "movie_primary_title", TITLE_VIEW);
            if ("table".equals(objectType(connection, "source_link_metadata"))) {
                addColumn(connection, "source_link_metadata", "subtitle_languages", "TEXT NOT NULL DEFAULT '[]'");
                addColumn(connection, "source_link_metadata", "version", "TEXT");
                addColumn(connection, "source_link_metadata", "edition", "TEXT");
            }
            backfillSearchTitles(connection);
            if (objectType(connection, "movie_title_variant") != null) {
                execute(connection, "UPDATE movie SET english_title=(" + englishSelection("movie.id") + ") WHERE english_title IS NULL");
            }
            execute(connection, "CREATE INDEX IF NOT EXISTS movie_tmdb_identity_idx ON movie(tmdb_id)");
            execute(connection, "CREATE INDEX IF NOT EXISTS movie_imdb_identity_idx ON movie(imdb_id)");
            MovieCheckedSchema.migrate(connection);
            if (autoCommit) connection.commit();
            else connection.releaseSavepoint(savepoint);
        } catch (SQLException | RuntimeException failure) {
            if (autoCommit) connection.rollback();
            else { connection.rollback(savepoint); connection.releaseSavepoint(savepoint); }
            throw failure;
        } finally {
            if (autoCommit) connection.setAutoCommit(true);
        }
    }

    private static void migrateMatches(Connection connection) throws SQLException {
        if (!"table".equals(objectType(connection, "external_match"))) return;
        String[] source = {"tmdb_id", "imdb_id", "matched_title", "confidence", "status", "updated_at"};
        String[] target = {"tmdb_id", "imdb_id", "matched_title", "match_confidence", "match_status", "match_updated_at"};
        try (Statement statement = connection.createStatement(); ResultSet rows = statement.executeQuery("SELECT * FROM external_match ORDER BY movie_id")) {
            while (rows.next()) migrateRow(connection, rows.getLong("movie_id"), rows, source, target);
        }
        execute(connection, "DROP TABLE external_match");
    }

    private static void migrateTitles(Connection connection) throws SQLException {
        if (!"table".equals(objectType(connection, "movie_primary_title"))) return;
        try (Statement statement = connection.createStatement(); ResultSet rows = statement.executeQuery("SELECT * FROM movie_primary_title ORDER BY movie_id")) {
            while (rows.next()) {
                long movieId = rows.getLong("movie_id");
                try (PreparedStatement movie = connection.prepareStatement("SELECT canonical_title FROM movie WHERE id=?")) {
                    movie.setLong(1, movieId);
                    try (ResultSet current = movie.executeQuery()) {
                        if (!current.next() || !Objects.equals(current.getString(1), rows.getString("inventory_title"))) throw new SQLException("LEGACY_INVENTORY_TITLE_CONFLICT:movie=" + movieId);
                    }
                }
                migrateRow(connection, movieId, rows, new String[]{"international_title", "original_title", "updated_at"}, new String[]{"international_title", "original_title", "title_updated_at"});
            }
        }
        execute(connection, "DROP TABLE movie_primary_title");
    }

    private static void migrateRow(Connection connection, long movieId, ResultSet legacy, String[] source, String[] target) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT " + String.join(",", target) + " FROM movie WHERE id=?")) {
            statement.setLong(1, movieId);
            try (ResultSet current = statement.executeQuery()) {
                if (!current.next()) throw new SQLException("LEGACY_IDENTITY_ORPHAN:movie=" + movieId);
                for (int i = 0; i < source.length; i++) {
                    Object value = legacy.getObject(source[i]), existing = current.getObject(i + 1);
                    if (value != null && existing != null && !Objects.equals(value, existing)) throw new SQLException("LEGACY_IDENTITY_FIELD_CONFLICT:movie=" + movieId + ":field=" + target[i]);
                }
            }
        }
        String assignments = String.join(",", Arrays.stream(target).map(name -> name + "=COALESCE(" + name + ",?)").toList());
        try (PreparedStatement statement = connection.prepareStatement("UPDATE movie SET " + assignments + " WHERE id=?")) {
            for (int i = 0; i < source.length; i++) statement.setObject(i + 1, legacy.getObject(source[i]));
            statement.setLong(source.length + 1, movieId);
            if (statement.executeUpdate() != 1) throw new SQLException("LEGACY_IDENTITY_NOT_MIGRATED:movie=" + movieId);
        }
        try (PreparedStatement statement = connection.prepareStatement("SELECT " + String.join(",", target) + " FROM movie WHERE id=?")) {
            statement.setLong(1, movieId);
            try (ResultSet current = statement.executeQuery()) {
                if (!current.next()) throw new SQLException("LEGACY_IDENTITY_NOT_VERIFIED:movie=" + movieId);
                for (int i = 0; i < source.length; i++) if (legacy.getObject(source[i]) != null && !Objects.equals(legacy.getObject(source[i]), current.getObject(i + 1))) throw new SQLException("LEGACY_LITERAL_NOT_PRESERVED:movie=" + movieId);
            }
        }
    }

    /** LOCALIZED uses the translation locale; ORIGINAL uses the provider's original_language. */
    static String englishSelection(String movieIdExpression) {
        return "SELECT title FROM movie_title_variant WHERE movie_id=" + movieIdExpression
                + " AND source_kind='TMDB' AND (upper(title_kind)='ENGLISH' OR (upper(title_kind) IN ('LOCALIZED','ORIGINAL') AND (lower(language_code)='en' OR lower(language_code) LIKE 'en-%')))"
                + " ORDER BY CASE upper(title_kind) WHEN 'ENGLISH' THEN 0 WHEN 'LOCALIZED' THEN 1 WHEN 'ORIGINAL' THEN 2 ELSE 3 END,"
                + " CASE upper(country_code) WHEN 'US' THEN 0 WHEN '' THEN 1 WHEN 'GB' THEN 2 ELSE 3 END,updated_at DESC,title LIMIT 1";
    }

    /** A single search key; preserves CJK and sequel numbers and never modifies normalized_key. */
    public static String normalizeTitle(String title) {
        if (title == null) return null;
        String value = title.replaceAll("\\s+", " ").trim();
        value = BRACKETED_TECHNICAL.matcher(value).replaceAll(" ").replaceAll("\\s+", " ").trim();
        Matcher suffix = TRAILING_TECHNICAL.matcher(value);
        if (suffix.matches()) value = suffix.group(1);
        StringBuilder folded = new StringBuilder();
        boolean latin = false;
        for (int cp : Normalizer.normalize(value, Normalizer.Form.NFKD).codePoints().toArray()) {
            int type = Character.getType(cp);
            boolean mark = type == Character.NON_SPACING_MARK || type == Character.COMBINING_SPACING_MARK || type == Character.ENCLOSING_MARK;
            if (!mark) latin = Character.UnicodeScript.of(cp) == Character.UnicodeScript.LATIN;
            if (!mark || !latin) folded.appendCodePoint(cp);
        }
        return Normalizer.normalize(folded, Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}\\p{M}]+", " ").replaceAll("\\s+", " ").trim();
    }

    private static void backfillSearchTitles(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement(); ResultSet rows = statement.executeQuery("SELECT id,canonical_title FROM movie WHERE normalized_title IS NULL");
             PreparedStatement update = connection.prepareStatement("UPDATE movie SET normalized_title=? WHERE id=? AND normalized_title IS NULL")) {
            while (rows.next()) { update.setString(1, normalizeTitle(rows.getString(2))); update.setLong(2, rows.getLong(1)); update.addBatch(); }
            update.executeBatch();
        }
    }

    static void addColumn(Connection connection, String table, String name, String definition) throws SQLException {
        if (!columns(connection, table).contains(name)) execute(connection, "ALTER TABLE " + table + " ADD COLUMN " + name + " " + definition);
    }
    private static Set<String> columns(Connection connection, String table) throws SQLException {
        Set<String> names = new HashSet<>();
        try (Statement statement = connection.createStatement(); ResultSet rows = statement.executeQuery("PRAGMA table_info(" + table + ")")) { while (rows.next()) names.add(rows.getString("name")); }
        return names;
    }
    private static void ensureView(Connection connection, String name, String sql) throws SQLException {
        String type = objectType(connection, name);
        if (type == null) { execute(connection, sql); return; }
        if (!type.equals("view")) throw new SQLException("IDENTITY_COMPATIBILITY_OBJECT_CONFLICT:" + name);
        try (PreparedStatement statement = connection.prepareStatement("SELECT sql FROM sqlite_master WHERE name=? AND type='view'")) {
            statement.setString(1, name);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next() || !rows.getString(1).replaceAll("\\s+", " ").trim().equalsIgnoreCase(sql.replaceAll("\\s+", " ").trim())) throw new SQLException("IDENTITY_COMPATIBILITY_VIEW_CONFLICT:" + name);
            }
        }
    }
    private static String objectType(Connection connection, String name) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT type FROM sqlite_master WHERE name=?")) {
            statement.setString(1, name);
            try (ResultSet rows = statement.executeQuery()) { return rows.next() ? rows.getString(1) : null; }
        }
    }
    private static void execute(Connection connection, String sql) throws SQLException { try (Statement statement = connection.createStatement()) { statement.execute(sql); } }
}
