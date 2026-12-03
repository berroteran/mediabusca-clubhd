package com.clubhd.catalog.infrastructure;

import com.clubhd.catalog.domain.MovieTitle;
import com.clubhd.catalog.domain.TitleVariant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.sql.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class MovieIdentitySchemaTest {
    @TempDir Path directory;

    @Test void migratesLegacyIdentityTablesWithoutChangingInventoryLinksOrCollections() throws Exception {
        try (Connection db = legacy("migration.db")) {
            var movies = rows(db, "SELECT id,canonical_title,release_label,release_year,normalized_key,created_at FROM movie ORDER BY id");
            var links = rows(db, "SELECT * FROM source_link ORDER BY id");
            var aliases = rows(db, "SELECT * FROM movie_title_variant ORDER BY movie_id,title");
            var oldMatches = rows(db, "SELECT * FROM external_match ORDER BY movie_id");
            var oldTitles = rows(db, "SELECT * FROM movie_primary_title ORDER BY movie_id");
            var pending = rows(db, "SELECT * FROM editorial_pending_member");
            MovieIdentitySchema.migrate(db);
            assertEquals("view", kind(db, "external_match")); assertEquals("view", kind(db, "movie_primary_title"));
            assertEquals(oldMatches, rows(db, "SELECT * FROM external_match ORDER BY movie_id"));
            assertEquals(oldTitles, rows(db, "SELECT * FROM movie_primary_title WHERE movie_id IN(1,2) ORDER BY movie_id"));
            assertEquals(movies, rows(db, "SELECT id,canonical_title,release_label,release_year,normalized_key,created_at FROM movie ORDER BY id"));
            assertEquals(links, rows(db, "SELECT * FROM source_link ORDER BY id"));
            assertEquals(aliases, rows(db, "SELECT * FROM movie_title_variant ORDER BY movie_id,title"));
            assertEquals(pending, rows(db, "SELECT * FROM editorial_pending_member"));
            assertEquals(List.of("arbol ii", "arbol ii", "unmatched"), rows(db, "SELECT normalized_title FROM movie ORDER BY id").stream().map(r -> r.getFirst()).toList());
            assertEquals("English translation", scalar(db, "SELECT english_title FROM movie WHERE id=1"));
            assertNull(scalar(db, "SELECT english_title FROM movie WHERE id=2"));
            assertEquals(2, ((Number)scalar(db, "SELECT COUNT(*) FROM movie WHERE tmdb_id=100")).intValue());
            assertEquals(3, ((Number)scalar(db, "SELECT COUNT(*) FROM movie")).intValue());
            assertEquals(2, ((Number)scalar(db, "SELECT COUNT(*) FROM external_match")).intValue());
            var data = rows(db, "SELECT * FROM movie ORDER BY id");
            var schema = rows(db, "SELECT type,name,sql FROM sqlite_master WHERE name NOT LIKE 'sqlite_%' ORDER BY type,name");
            MovieIdentitySchema.migrate(db);
            assertEquals(data, rows(db, "SELECT * FROM movie ORDER BY id"));
            assertEquals(schema, rows(db, "SELECT type,name,sql FROM sqlite_master WHERE name NOT LIKE 'sqlite_%' ORDER BY type,name"));
            assertTrue(rows(db, "PRAGMA foreign_key_check").isEmpty());
        }
    }

    @Test void conflictingInventoryLiteralRollsBackEvenAnEarlierLegacyTableDrop() throws Exception {
        try (Connection db = legacy("conflict.db")) {
            execute(db, "UPDATE movie_primary_title SET inventory_title='Different literal' WHERE movie_id=1");
            var before = rows(db, "SELECT * FROM movie ORDER BY id");
            SQLException error = assertThrows(SQLException.class, () -> MovieIdentitySchema.migrate(db));
            assertTrue(error.getMessage().contains("INVENTORY_TITLE_CONFLICT"));
            assertEquals("table", kind(db, "external_match")); assertEquals("table", kind(db, "movie_primary_title"));
            assertEquals(before, rows(db, "SELECT * FROM movie ORDER BY id"));
            assertFalse(rows(db, "PRAGMA table_info(movie)").stream().anyMatch(r -> r.get(1).equals("normalized_title")));
        }
    }

    @Test void anExistingConflictingCentralIdentifierIsNotOverwritten() throws Exception {
        try (Connection db = legacy("identifier-conflict.db")) {
            execute(db, "ALTER TABLE movie ADD COLUMN tmdb_id INTEGER"); execute(db, "UPDATE movie SET tmdb_id=999 WHERE id=1");
            assertTrue(assertThrows(SQLException.class, () -> MovieIdentitySchema.migrate(db)).getMessage().contains("FIELD_CONFLICT"));
            assertEquals(999, ((Number)scalar(db, "SELECT tmdb_id FROM movie WHERE id=1")).intValue());
            assertEquals("table", kind(db, "external_match"));
        }
    }

    @Test void migrationRespectsAnEnclosingTransaction() throws Exception {
        try (Connection db = legacy("transaction.db")) {
            db.setAutoCommit(false); MovieIdentitySchema.migrate(db);
            assertFalse(db.getAutoCommit()); assertEquals("view", kind(db, "external_match"));
            db.rollback(); assertEquals("table", kind(db, "external_match"));
        }
    }

    @Test void repositoryWritersUseTheCentralRowAndDoNotEraseMissingProviderNames() throws Exception {
        Path file = directory.resolve("writers.db"); long id;
        try (SqliteCatalogRepository repository = new SqliteCatalogRepository(file)) {
            id = repository.upsertMovie(new MovieTitle("Nuestro título II 4K", "2005", 2005));
            repository.saveExternalMatch(id, 100, "tt0000001", "International", 0.8, "MATCHED");
            repository.saveTitleVariants(id, List.of(new TitleVariant("International", "INTERNATIONAL", "en", ""), new TitleVariant("原題", "ORIGINAL", "ja", "")));
            repository.commit();
            try (Connection db = connect(file)) { assertNull(scalar(db, "SELECT english_title FROM movie")); }
            repository.saveTitleVariants(id, List.of(new TitleVariant("Documented English", "LOCALIZED", "en", "US")));
            repository.commit();
        }
        try (Connection db = connect(file)) {
            assertEquals("Documented English", scalar(db, "SELECT english_title FROM movie"));
            assertEquals("International", scalar(db, "SELECT matched_title FROM movie"));
            assertEquals("nuestro titulo ii", scalar(db, "SELECT normalized_title FROM movie"));
            assertEquals("MATCHED", scalar(db, "SELECT status FROM external_match"));
            execute(db, "DELETE FROM movie_title_variant WHERE source_kind='TMDB'");
        }
        try (SqliteCatalogRepository repository = new SqliteCatalogRepository(file)) { repository.normalizeTitleVariants(); repository.commit(); }
        try (Connection db = connect(file)) {
            assertEquals("International", scalar(db, "SELECT international_title FROM movie")); assertEquals("原題", scalar(db, "SELECT original_title FROM movie"));
            assertEquals("Documented English", scalar(db, "SELECT english_title FROM movie"));
            assertThrows(SQLException.class, () -> execute(db, "INSERT INTO external_match(movie_id,status,confidence,updated_at)VALUES(999,'MATCHED',1,'now')"));
        }
    }

    @Test void searchNormalizationPreservesNonLatinWritingAndSignificantNumbers() {
        assertEquals("ete ii 東京 ガンダム 베테랑", MovieIdentitySchema.normalizeTitle("Été II 東京 ガンダム 베테랑 [1080p] 4K"));
        assertEquals("malcolm x", MovieIdentitySchema.normalizeTitle("Malcolm X"));
        assertEquals("i am legend", MovieIdentitySchema.normalizeTitle("I Am Legend"));
        assertEquals("the 4k experiment", MovieIdentitySchema.normalizeTitle("The 4K Experiment"));
        assertEquals("4k", MovieIdentitySchema.normalizeTitle("4K"));
        assertEquals("alien iii director s cut", MovieIdentitySchema.normalizeTitle("Alien III (Director's Cut)"));
    }

    private Connection legacy(String name) throws Exception {
        Connection db = connect(directory.resolve(name));
        execute(db, "CREATE TABLE movie(id INTEGER PRIMARY KEY,canonical_title TEXT NOT NULL,release_label TEXT NOT NULL,release_year INTEGER NOT NULL,normalized_key TEXT UNIQUE NOT NULL,created_at TEXT NOT NULL)");
        execute(db, "INSERT INTO movie VALUES(1,'Árbol II 4K','2005',2005,'árbol ii 4k|2005','old-one'),(2,'Arbol II 4K','2006',2006,'arbol ii 4k|2006','old-two'),(3,'Unmatched','2020',2020,'unmatched|2020','old-three')");
        execute(db, "CREATE TABLE external_match(movie_id INTEGER PRIMARY KEY REFERENCES movie(id),tmdb_id INTEGER,imdb_id TEXT,matched_title TEXT,confidence REAL NOT NULL,status TEXT NOT NULL,updated_at TEXT NOT NULL)");
        execute(db, "INSERT INTO external_match VALUES(1,100,'tt0000001','International',0.8,'MATCHED','match-one'),(2,100,'tt0000001','International',0.8,'MATCHED','match-two')");
        execute(db, "CREATE TABLE movie_primary_title(movie_id INTEGER PRIMARY KEY REFERENCES movie(id),inventory_title TEXT NOT NULL,international_title TEXT,original_title TEXT,updated_at TEXT NOT NULL)");
        execute(db, "INSERT INTO movie_primary_title VALUES(1,'Árbol II 4K','International','原題','title-one'),(2,'Arbol II 4K','日本の原題','日本の原題','title-two')");
        execute(db, "CREATE TABLE movie_title_variant(movie_id INTEGER,title TEXT,title_kind TEXT,language_code TEXT,country_code TEXT,source_kind TEXT,updated_at TEXT)");
        execute(db, "INSERT INTO movie_title_variant VALUES(1,'English translation','LOCALIZED','en','US','TMDB','variant-one'),(2,'日本の原題','INTERNATIONAL','en','','TMDB','variant-two'),(2,'日本の原題','ORIGINAL','ja','','TMDB','variant-two')");
        execute(db, "CREATE TABLE source_link(id INTEGER PRIMARY KEY,movie_id INTEGER REFERENCES movie(id),source_url TEXT,source_title TEXT)");
        execute(db, "INSERT INTO source_link VALUES(1,1,'https://club-hd.com/one','Árbol II 4K (2005) 1080p'),(2,1,'https://club-hd.com/two','Árbol II 4K (2005) 720p'),(3,2,'https://club-hd.com/three','Arbol II 4K (2006) 1080p')");
        execute(db, "CREATE TABLE source_link_metadata(source_link_id INTEGER PRIMARY KEY REFERENCES source_link(id),parsed_title TEXT,release_year INTEGER,quality TEXT,dual_audio INTEGER,audio_languages TEXT,parser_version TEXT,updated_at TEXT)");
        execute(db, "INSERT INTO source_link_metadata VALUES(1,'Árbol II 4K',2005,'1080p',0,'[]','legacy','source-date')");
        execute(db, "CREATE TABLE editorial_pending_member(collection_key TEXT,position INTEGER,title TEXT,reason TEXT)");
        execute(db, "INSERT INTO editorial_pending_member VALUES('preserve',1,'An unassociated film','Keep literal')");
        return db;
    }
    private static Connection connect(Path file) throws SQLException { Connection db=DriverManager.getConnection("jdbc:sqlite:"+file); execute(db,"PRAGMA foreign_keys=ON");return db; }
    private static String kind(Connection db,String name) throws SQLException {return (String)scalar(db,"SELECT type FROM sqlite_master WHERE name='"+name+"'");}
    private static Object scalar(Connection db,String sql) throws SQLException {try(Statement s=db.createStatement();ResultSet r=s.executeQuery(sql)){return r.next()?r.getObject(1):null;}}
    private static List<List<Object>> rows(Connection db,String sql) throws SQLException {List<List<Object>> out=new ArrayList<>();try(Statement s=db.createStatement();ResultSet r=s.executeQuery(sql)){while(r.next()){List<Object> row=new ArrayList<>();for(int i=1;i<=r.getMetaData().getColumnCount();i++)row.add(r.getObject(i));out.add(row);}}return out;}
    private static void execute(Connection db,String sql) throws SQLException {try(Statement s=db.createStatement()){s.execute(sql);}}
}
