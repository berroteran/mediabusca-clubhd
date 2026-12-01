package com.clubhd.catalog.infrastructure;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.*;

/** A single physical link inventory, with legacy read/update projections. */
public final class LinksSchema {
    private LinksSchema() { }

    public static void migrate(Connection connection) throws SQLException {
        if ("table".equals(type(connection, "links"))) {
            if (!"view".equals(type(connection, "source_link")) || !"view".equals(type(connection, "source_link_metadata")))
                throw new SQLException("Incomplete links schema: legacy inventory must be a view");
            if (hasColumn(connection,"links","movie_id")) return;
        }
        boolean auto = connection.getAutoCommit();
        if (auto) connection.setAutoCommit(false);
        Savepoint savepoint = connection.setSavepoint("links_schema");
        try {
            // Unknown referencing tables must be reviewed before retiring the legacy tables.
            try (Statement s = connection.createStatement(); ResultSet tables = s.executeQuery("SELECT name FROM sqlite_master WHERE type='table'")) {
                while (tables.next()) {
                    String table = tables.getString(1);
                    if (table.equals("source_link_metadata")) continue;
                    try (Statement fk = connection.createStatement(); ResultSet keys = fk.executeQuery("PRAGMA foreign_key_list(\"" + table.replace("\"", "\"\"") + "\")")) {
                        while (keys.next()) if (keys.getString("table").equals("source_link") || keys.getString("table").equals("source_link_metadata"))
                            throw new SQLException("Unreviewed legacy link foreign key: " + table);
                    }
                }
            }
            if (!"table".equals(type(connection,"links"))) executeResource(connection,"/links-schema.sql");
            executeResource(connection,"/flat-links-schema.sql");
            // Original publication text remains evidence, not another metadata record.
            try (Statement s=connection.createStatement();ResultSet rows=s.executeQuery("""
                    SELECT l.id,l.link,COALESCE((SELECT published_title FROM link_source_occurrence o WHERE o.link_id=l.id
                    ORDER BY CASE WHEN source_file='repository:source_title' THEN 0 WHEN source_file LIKE '%lista-peliculas--limpia.html' THEN 1 ELSE 2 END,
                    source_file,anchor_ordinal LIMIT 1),'') source_title FROM links l""");
                 PreparedStatement update=connection.prepareStatement("UPDATE links SET method=? WHERE id=?")) {
                while(rows.next()) {
                    update.setString(1,SqliteCatalogRepository.methodFromSourceTitle(rows.getString("source_title")));
                    update.setLong(2,rows.getLong("id"));update.executeUpdate();
                }
            }
            try (Statement statement = connection.createStatement(); ResultSet errors = statement.executeQuery("PRAGMA foreign_key_check")) {
                if (errors.next()) throw new SQLException("Foreign key violation after links migration");
            }
            if (auto) connection.commit(); else connection.releaseSavepoint(savepoint);
        } catch (SQLException | IOException | RuntimeException failure) {
            if (auto) connection.rollback(); else { connection.rollback(savepoint); connection.releaseSavepoint(savepoint); }
            if (failure instanceof SQLException sql) throw sql;
            throw new SQLException("Links migration failed", failure);
        } finally {
            if (auto) connection.setAutoCommit(true);
        }
    }

    private static void executeResource(Connection connection,String resource)throws SQLException,IOException {
        String sql;
        try(var input=LinksSchema.class.getResourceAsStream(resource)) {
            if(input==null)throw new SQLException("Missing "+resource);
            sql=new String(input.readAllBytes(),StandardCharsets.UTF_8);
        }
        for(String block:sql.split("(?m)^-- @statement\\s*$")) {
            if(block.isBlank()||block.startsWith("-- "))continue;
            try(Statement s=connection.createStatement()){s.execute(block.trim());}
        }
    }

    private static boolean hasColumn(Connection c,String table,String column)throws SQLException {
        try(Statement s=c.createStatement();ResultSet r=s.executeQuery("PRAGMA table_info("+table+")")) {
            while(r.next())if(column.equals(r.getString("name")))return true;
        }
        return false;
    }

    private static String type(Connection connection, String name) throws SQLException {
        try (PreparedStatement s = connection.prepareStatement("SELECT type FROM sqlite_master WHERE name=?")) {
            s.setString(1, name);
            try (ResultSet rows = s.executeQuery()) { return rows.next() ? rows.getString(1) : null; }
        }
    }
}
