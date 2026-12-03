package com.clubhd.catalog.infrastructure;

import com.clubhd.catalog.domain.MovieTitle;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class MovieRecordIdentityTest {
    @TempDir Path directory;
    private static final MovieTitle CANONICAL = new MovieTitle("Blade Runner", "1982", 1982);
    private static final MovieTitle RETIRED = new MovieTitle("Blade Runner: The Final Cut", "1982", 1982);
    private static final String OLD_URL = "https://club-hd.com/threads/blade-runner-final-cut.2/";
    private static final String OLD_SOURCE_TITLE = "Blade Runner: The Final Cut (1982) 1080p Latino";
    private record Fixture(Path file,long survivor,long retired) {}

    @Test void reimportOfRetiredTitleAndUrlUsesTheCanonicalMovieWithoutOverwritingItsName() throws Exception {
        Fixture f=merged("reimport.db");String oldJson,oldSha;
        try(Connection db=connect(f.file)){oldJson=(String)scalar(db,"SELECT original_record_json FROM movie_record_identity WHERE record_id=2");oldSha=(String)scalar(db,"SELECT original_sha256 FROM movie_record_identity WHERE record_id=2");}
        try(SqliteCatalogRepository repository=new SqliteCatalogRepository(f.file)) {
            assertEquals(f.survivor,repository.upsertMovie(RETIRED));
            assertEquals(f.survivor,repository.upsertMovie(RETIRED));
            assertEquals(Optional.of(f.survivor),repository.findMovieId(RETIRED.displayName()));
            assertEquals(Optional.of(f.survivor),repository.findMovieId(CANONICAL.displayName()));
            assertEquals(f.survivor,repository.canonicalMovieId(f.retired));
            repository.upsertSourceLink(f.retired,OLD_URL,OLD_SOURCE_TITLE);repository.commit();
        }
        try(Connection db=connect(f.file)) {
            assertEquals(1,number(db,"SELECT COUNT(*) FROM movie"));assertEquals(2,number(db,"SELECT COUNT(*) FROM source_link"));
            assertEquals("Blade Runner",scalar(db,"SELECT canonical_title FROM movie"));assertEquals(CANONICAL.normalizedKey(),scalar(db,"SELECT normalized_key FROM movie"));
            assertEquals(f.survivor,((Number)scalar(db,"SELECT movie_id FROM source_link WHERE source_url='"+OLD_URL+"'")).longValue());
            assertEquals(OLD_SOURCE_TITLE,scalar(db,"SELECT source_title FROM source_link WHERE source_url='"+OLD_URL+"'"));
            assertEquals(1,number(db,"SELECT COUNT(*) FROM movie_title_variant WHERE title='Blade Runner: The Final Cut' AND title_kind='INVENTORY' AND source_kind='MERGED'"));
            assertEquals(oldJson,scalar(db,"SELECT original_record_json FROM movie_record_identity WHERE record_id=2"));assertEquals(oldSha,scalar(db,"SELECT original_sha256 FROM movie_record_identity WHERE record_id=2"));
            assertEquals(0,number(db,"SELECT COUNT(*) FROM pragma_foreign_key_check"));
        }
    }

    @Test void aNewMovieDoesNotReuseARetiredHighIdAndGetsARealHashedSelfMap() throws Exception {
        Fixture f=merged("allocation.db");long created;
        try(SqliteCatalogRepository repository=new SqliteCatalogRepository(f.file)) {created=repository.upsertMovie(new MovieTitle("New Film","2025",2025));repository.commit();}
        assertTrue(created>9000);
        try(Connection db=connect(f.file)) {
            assertEquals(2,number(db,"SELECT COUNT(*) FROM movie"));
            assertEquals(created,((Number)scalar(db,"SELECT movie_id FROM movie_record_identity WHERE record_id="+created)).longValue());
            String json=(String)scalar(db,"SELECT original_record_json FROM movie_record_identity WHERE record_id="+created);
            assertEquals(created,new ObjectMapper().readTree(json).path("id").asLong());assertEquals("New Film",new ObjectMapper().readTree(json).path("canonical_title").asText());
            assertEquals(digest(json),scalar(db,"SELECT original_sha256 FROM movie_record_identity WHERE record_id="+created));
            assertEquals(1,number(db,"SELECT movie_id FROM movie_record_identity WHERE record_id=9000"));
        }
    }

    @Test void anInsertTriggerCanProvideMinimalJsonAndTheRepositoryHashesItWithoutRewritingIt() throws Exception {
        Fixture f=merged("trigger.db",false);
        try(Connection db=connect(f.file)) {execute(db,"""
                CREATE TRIGGER register_movie AFTER INSERT ON movie BEGIN
                  SELECT CASE WHEN EXISTS(SELECT 1 FROM movie_record_identity WHERE record_id=NEW.id)
                    THEN RAISE(ABORT,'HISTORICAL_MOVIE_ID_REUSE') END;
                  INSERT INTO movie_record_identity(record_id,movie_id,normalized_key,inventory_title,release_label,release_year,original_record_json,original_sha256)
                  VALUES(NEW.id,NEW.id,NEW.normalized_key,NEW.canonical_title,NEW.release_label,NEW.release_year,
                    json_object('id',NEW.id,'canonical_title',NEW.canonical_title,'capture','trigger'),NULL);
                END""");}
        long created;
        try(SqliteCatalogRepository repository=new SqliteCatalogRepository(f.file)) {created=repository.upsertMovie(new MovieTitle("Future Film","2025",2025));repository.commit();}
        try(Connection db=connect(f.file)) {
            String json=(String)scalar(db,"SELECT original_record_json FROM movie_record_identity WHERE record_id="+created);
            var body=new ObjectMapper().readTree(json);assertEquals("trigger",body.path("capture").asText());assertEquals(3,body.size());
            assertEquals(3,created);
            // Independent Python json.dumps(sort_keys=True,separators=(',',':'),ensure_ascii=False) oracle.
            assertEquals("126e937ef3f5dc951e2e98efb10f05c31147b98a3945e5511ec727b1e309031c",
                    scalar(db,"SELECT original_sha256 FROM movie_record_identity WHERE record_id="+created));
            assertTrue(json.startsWith("{\"id\":3,")); // Trigger's original, unsorted literal is untouched.
            assertThrows(SQLException.class,()->execute(db,"INSERT INTO movie(id,canonical_title,release_label,release_year,normalized_key)VALUES(2,'Wrong film','2025',2025,'wrong film|2025')"));
            assertEquals(0,number(db,"SELECT COUNT(*) FROM movie WHERE id=2"));
        }
    }

    @Test void canonicalHashMatchesAnIndependentNestedUnicodeOracle() throws Exception {
        String raw="{\"nested\":{\"z\":2,\"a\":1},\"canonical_title\":\"Película 日本語\",\"id\":7}";
        var method=SqliteCatalogRepository.class.getDeclaredMethod("registrySha",String.class);method.setAccessible(true);
        assertEquals("e339774b383cfbc2602ca53ec1bc9380e04399fba927eae6c8476874b700c7e1",method.invoke(null,raw));
        String arrays="{\"z\":[3,1.0,{\"z\":2,\"a\":\"Été\"},9007199254740993],\"a\":\"東京\"}";
        assertEquals("ed25716f34c7a994848ce44842890a9fa1e72717f4d7fde22cced4db18ceb6d8",method.invoke(null,arrays));
    }

    @Test void aDatabaseWithoutTheOptionalRegistryKeepsWorkingAndDoesNotCreateIt() throws Exception {
        Path file=directory.resolve("legacy.db");long first;
        try(SqliteCatalogRepository repository=new SqliteCatalogRepository(file)) {
            first=repository.upsertMovie(CANONICAL);assertEquals(first,repository.upsertMovie(CANONICAL));
            assertEquals(Optional.of(first),repository.findMovieId(CANONICAL.displayName()));assertEquals(first,repository.canonicalMovieId(first));
            repository.upsertSourceLink(first,OLD_URL,"Blade Runner (1982) 1080p Latino");repository.commit();
        }
        try(Connection db=connect(file)){assertEquals(1,number(db,"SELECT COUNT(*) FROM movie"));assertEquals(0,number(db,"SELECT COUNT(*) FROM sqlite_master WHERE name='movie_record_identity'"));}
    }

    @Test void staleRedirectsFailBeforeCreatingAMovieOrChangingALink() throws Exception {
        Fixture f=merged("stale.db");
        try(Connection db=connect(f.file)){execute(db,"PRAGMA foreign_keys=OFF");execute(db,"UPDATE movie_record_identity SET movie_id=99999 WHERE record_id=2");}
        try(SqliteCatalogRepository repository=new SqliteCatalogRepository(f.file)) {
            assertTrue(assertThrows(SQLException.class,()->repository.upsertMovie(RETIRED)).getMessage().contains("STALE_MOVIE_RECORD_ID"));
            assertThrows(SQLException.class,()->repository.upsertSourceLink(f.retired,"https://club-hd.com/no-insert",OLD_SOURCE_TITLE));
        }
        try(Connection db=connect(f.file)){assertEquals(1,number(db,"SELECT COUNT(*) FROM movie"));assertEquals(2,number(db,"SELECT COUNT(*) FROM source_link"));}
    }

    @Test void conflictingActiveAndHistoricalKeysAreNotSilentlyAssignedToOneFilm() throws Exception {
        Fixture f=merged("key-conflict.db");
        try(Connection db=connect(f.file)){execute(db,"INSERT INTO movie(id,canonical_title,release_label,release_year,normalized_key)VALUES(10,'Conflicting active entry','1982',1982,'"+RETIRED.normalizedKey()+"')");}
        try(SqliteCatalogRepository repository=new SqliteCatalogRepository(f.file)) {
            assertTrue(assertThrows(SQLException.class,()->repository.upsertMovie(RETIRED)).getMessage().contains("KEY_REDIRECT_CONFLICT"));
        }
        try(Connection db=connect(f.file)){assertEquals(2,number(db,"SELECT COUNT(*) FROM movie"));assertEquals("Blade Runner",scalar(db,"SELECT canonical_title FROM movie WHERE id=1"));}
    }

    private Fixture merged(String filename) throws Exception {
        return merged(filename,true);
    }
    private Fixture merged(String filename,boolean includeHighId) throws Exception {
        Path file=directory.resolve(filename);long survivor,retired;
        try(SqliteCatalogRepository repository=new SqliteCatalogRepository(file)) {
            survivor=repository.upsertMovie(CANONICAL);retired=repository.upsertMovie(RETIRED);
            repository.upsertSourceLink(survivor,"https://club-hd.com/original","Blade Runner (1982) 720p Inglés");
            repository.upsertSourceLink(retired,OLD_URL,OLD_SOURCE_TITLE);repository.commit();
        }
        try(Connection db=connect(file)) {
            execute(db,"""
                    CREATE TABLE movie_record_identity(record_id INTEGER PRIMARY KEY,movie_id INTEGER NOT NULL REFERENCES movie(id),
                      normalized_key TEXT NOT NULL UNIQUE,inventory_title TEXT NOT NULL,release_label TEXT NOT NULL,release_year INTEGER NOT NULL,
                      original_record_json TEXT NOT NULL,original_sha256 TEXT,merged_at TEXT,merge_run_id TEXT)""");
            for(long id:List.of(survivor,retired)) {
                try(Statement s=db.createStatement();ResultSet r=s.executeQuery("SELECT * FROM movie WHERE id="+id)) {
                    assertTrue(r.next());Map<String,Object> original=new LinkedHashMap<>();for(int i=1;i<=r.getMetaData().getColumnCount();i++)original.put(r.getMetaData().getColumnName(i),r.getObject(i));
                    String json=new ObjectMapper().writeValueAsString(original);register(db,id,survivor,r.getString("normalized_key"),r.getString("canonical_title"),r.getString("release_label"),r.getInt("release_year"),json);
                }
            }
            if(includeHighId)register(db,9000,survivor,"retired high|1900","Retired high","1900",1900,"{\"id\":9000,\"canonical_title\":\"Retired high\"}");
            execute(db,"UPDATE source_link SET movie_id="+survivor+" WHERE movie_id="+retired);execute(db,"DELETE FROM movie WHERE id="+retired);
        }
        return new Fixture(file,survivor,retired);
    }
    private static void register(Connection db,long record,long canonical,String key,String title,String label,int year,String json)throws Exception {
        try(PreparedStatement p=db.prepareStatement("INSERT INTO movie_record_identity(record_id,movie_id,normalized_key,inventory_title,release_label,release_year,original_record_json,original_sha256)VALUES(?,?,?,?,?,?,?,?)")) {
            p.setLong(1,record);p.setLong(2,canonical);p.setString(3,key);p.setString(4,title);p.setString(5,label);p.setInt(6,year);p.setString(7,json);p.setString(8,digest(json));p.executeUpdate();
        }
    }
    private static String digest(String text)throws Exception{ObjectMapper mapper=new ObjectMapper().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(mapper.writeValueAsBytes(mapper.readValue(text,Object.class))));}
    private static Connection connect(Path file)throws SQLException{Connection db=DriverManager.getConnection("jdbc:sqlite:"+file);execute(db,"PRAGMA foreign_keys=ON");return db;}
    private static Object scalar(Connection db,String sql)throws SQLException{try(Statement s=db.createStatement();ResultSet r=s.executeQuery(sql)){return r.next()?r.getObject(1):null;}}
    private static int number(Connection db,String sql)throws SQLException{return ((Number)scalar(db,sql)).intValue();}
    private static void execute(Connection db,String sql)throws SQLException{try(Statement s=db.createStatement()){s.execute(sql);}}
}
