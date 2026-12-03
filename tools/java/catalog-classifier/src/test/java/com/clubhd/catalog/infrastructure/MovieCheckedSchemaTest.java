package com.clubhd.catalog.infrastructure;

import com.clubhd.catalog.domain.MovieTitle;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.sql.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class MovieCheckedSchemaTest {
    @TempDir Path directory;

    @Test void idsAndMatchedDoNotCheckAMovieAndBirthMustBeUnchecked() throws Exception {
        Path file=movie("default.db",100,"tt0000001");
        try(Connection db=connect(file)) {
            assertEquals(0,number(db,"SELECT checked FROM movie"));
            assertTrue(assertThrows(SQLException.class,()->execute(db,"UPDATE movie SET checked=1")).getMessage().contains("PASS_REQUIRED"));
            assertThrows(SQLException.class,()->execute(db,"UPDATE movie SET checked=2"));
            assertThrows(SQLException.class,()->execute(db,"INSERT INTO movie(canonical_title,release_label,release_year,normalized_key,checked)VALUES('Another','2020',2020,'another|2020',1)"));
            assertEquals(1,number(db,"SELECT COUNT(*) FROM movie"));
        }
    }

    @Test void exactPassBindsAllPresentIdentifiersAndTheSQLiteIdentitySnapshot() throws Exception {
        Path file=movie("pass.db",100,"tt0000001");
        try(Connection db=connect(file)) {
            String snapshot=input(db);
            assertTrue(snapshot.startsWith("{\"canonical_title\":\"Película 東京\",\"normalized_title\":"));
            List<String> fields=new ArrayList<>();new ObjectMapper().readTree(snapshot).fieldNames().forEachRemaining(fields::add);
            assertEquals(MovieCheckedSchema.IDENTITY_FIELDS,fields);
            proof(db,"wrong-id","PASS",snapshot,"tt0000001",101);
            assertThrows(SQLException.class,()->execute(db,"UPDATE movie SET checked=1"));
            proof(db,"valid","PASS",snapshot,"tt0000001",100);execute(db,"UPDATE movie SET checked=1");
            assertEquals(1,number(db,"SELECT checked FROM movie"));
            assertEquals(snapshot,scalar(db,"SELECT identity_json FROM movie_identity_check WHERE run_id='valid'"));
            assertEquals("2026-11-29T12:00:00Z",scalar(db,"SELECT checked_at FROM movie_identity_check WHERE run_id='valid'"));
            assertThrows(SQLException.class,()->proof(db,"valid","PASS",snapshot,"tt0000001",100));
        }
        try(SqliteCatalogRepository repository=new SqliteCatalogRepository(file)) { repository.commit(); }
        try(Connection db=connect(file)) { assertEquals(1,number(db,"SELECT checked FROM movie"));assertEquals(2,number(db,"SELECT COUNT(*) FROM movie_identity_check")); }
    }

    @Test void imdbOnlyCanBeCheckedAndAbsentTmdbRemainsAbsent() throws Exception {
        Path file=movie("imdb-only.db",null,"tt32094375");
        try(Connection db=connect(file)) {
            execute(db,"UPDATE movie SET match_status='IDENTIFIED_IMDB_ONLY'");
            proof(db,"imdb","PASS",input(db),"tt32094375",null);execute(db,"UPDATE movie SET checked=1");
            assertEquals(1,number(db,"SELECT checked FROM movie"));assertNull(scalar(db,"SELECT tmdb_id FROM movie"));
            assertEquals("IDENTIFIED_IMDB_ONLY",scalar(db,"SELECT match_status FROM movie"));
        }
    }

    @Test void errorsPreservePassButARejectionRevokesItUntilANewPassAndAuditsAreAppendOnly() throws Exception {
        Path file=movie("audit-sequence.db",100,"tt0000001");
        try(Connection db=connect(file)) {
            String snapshot=input(db);
            proof(db,"pass","PASS",snapshot,"tt0000001",100);execute(db,"UPDATE movie SET checked=1");
            proof(db,"transport-error","ERROR",snapshot,null,null);
            assertEquals(1,number(db,"SELECT checked FROM movie"));execute(db,"UPDATE movie SET checked=1");
            proof(db,"rejected","REJECT",snapshot,"tt0000001",100);
            assertEquals(0,number(db,"SELECT checked FROM movie"));
            assertTrue(assertThrows(SQLException.class,()->execute(db,"UPDATE movie SET checked=1")).getMessage().contains("PASS_REQUIRED"));
            proof(db,"another-error","ERROR",snapshot,null,null);
            assertThrows(SQLException.class,()->execute(db,"UPDATE movie SET checked=1"));
            proof(db,"new-pass","PASS",snapshot,"tt0000001",100);execute(db,"UPDATE movie SET checked=1");
            assertEquals(1,number(db,"SELECT checked FROM movie"));
            assertTrue(assertThrows(SQLException.class,()->execute(db,"UPDATE movie_identity_check SET result='PASS' WHERE run_id='rejected'")).getMessage().contains("APPEND_ONLY"));
            assertTrue(assertThrows(SQLException.class,()->execute(db,"DELETE FROM movie_identity_check WHERE run_id='rejected'")).getMessage().contains("APPEND_ONLY"));
            assertEquals(5,number(db,"SELECT COUNT(*) FROM movie_identity_check"));
            assertEquals("REJECT",scalar(db,"SELECT result FROM movie_identity_check WHERE run_id='rejected'"));
        }
    }

    @Test void aRejectionOfAnOldPreimageDoesNotRevokeTheNewIdentityProof() throws Exception {
        Path file=movie("old-rejection.db",100,"tt0000001");
        try(Connection db=connect(file)) {
            String old=input(db);proof(db,"old-pass","PASS",old,"tt0000001",100);execute(db,"UPDATE movie SET checked=1");
            execute(db,"UPDATE movie SET english_title='A documented new English name'");
            proof(db,"current-pass","PASS",input(db),"tt0000001",100);execute(db,"UPDATE movie SET checked=1");
            proof(db,"old-preimage-reject","REJECT",old,"tt0000001",100);
            assertEquals(1,number(db,"SELECT checked FROM movie"));execute(db,"UPDATE movie SET checked=1");
        }
    }

    @Test void rejectedOrMalformedIdentifiersCannotBeCheckedAndEmptyImdbIsNormalizedOnlyForBinding() throws Exception {
        Path file=movie("rejected.db",100,"tt0000001");
        try(Connection db=connect(file)) {
            proof(db,"reject","REJECT",input(db),"tt0000001",100);assertThrows(SQLException.class,()->execute(db,"UPDATE movie SET checked=1"));
            proof(db,"error","ERROR",input(db),"tt0000001",100);assertThrows(SQLException.class,()->execute(db,"UPDATE movie SET checked=1"));
            for(String value:List.of("tt","tt１２３","tt12A","TT123"," tt123 ")) {
                try(PreparedStatement p=db.prepareStatement("UPDATE movie SET imdb_id=?")){p.setString(1,value);p.executeUpdate();}
                proof(db,"bad-"+value,"PASS",input(db),value,100);
                assertTrue(assertThrows(SQLException.class,()->execute(db,"UPDATE movie SET checked=1")).getMessage().contains("INVALID_IDENTIFIERS"));
            }
            execute(db,"UPDATE movie SET imdb_id='',tmdb_id=NULL");proof(db,"none","PASS",input(db),null,null);
            assertThrows(SQLException.class,()->execute(db,"UPDATE movie SET checked=1"));
            execute(db,"UPDATE movie SET tmdb_id=100");proof(db,"tmdb-only","PASS",input(db),null,100);execute(db,"UPDATE movie SET checked=1");
            assertEquals(1,number(db,"SELECT checked FROM movie"));assertEquals("",scalar(db,"SELECT imdb_id FROM movie"));
            for(String invalid:List.of("0","-1","100.5","'bad'")) {
                execute(db,"UPDATE movie SET tmdb_id="+invalid);
                assertTrue(assertThrows(SQLException.class,()->execute(db,"UPDATE movie SET checked=1")).getMessage().contains("INVALID_IDENTIFIERS"));
            }
        }
    }

    @Test void everyIdentityFieldInvalidatesTheProofIncludingMultilingualNamesAndNullChanges() throws Exception {
        Map<String,String> changes=new LinkedHashMap<>();
        changes.put("canonical_title","'Otra película 日本語'");changes.put("normalized_title","'otra pelicula 日本語'");
        changes.put("release_year","2021");changes.put("release_label","'2021'");changes.put("normalized_key","'otra|2021'");
        changes.put("english_title","'Another English title'");changes.put("international_title","'Another international title'");changes.put("original_title","'別の原題'");
        changes.put("imdb_id","'tt0000002'");changes.put("tmdb_id","101");changes.put("matched_title","'Different selected name'");changes.put("match_status","'REVIEW'");
        assertEquals(new HashSet<>(MovieCheckedSchema.IDENTITY_FIELDS),changes.keySet());
        for(var change:changes.entrySet()) {
            Path file=movie(change.getKey()+".db",100,"tt0000001");
            try(Connection db=connect(file)) {
                String original=input(db);proof(db,"before","PASS",original,"tt0000001",100);execute(db,"UPDATE movie SET checked=1");
                execute(db,"UPDATE movie SET "+change.getKey()+"="+change.getValue());
                assertEquals(0,number(db,"SELECT checked FROM movie"),change.getKey());
                assertEquals(original,scalar(db,"SELECT identity_json FROM movie_identity_check"));
                assertThrows(SQLException.class,()->execute(db,"UPDATE movie SET checked=1"),change.getKey());
            }
        }
    }

    @Test void simultaneousIdentityAndPositiveFlagUpdateIsRejectedButQualityAudioAndTimestampsAreIndependent() throws Exception {
        Path file=movie("no-stale-update.db",100,"tt0000001");
        try(Connection db=connect(file)) {
            proof(db,"valid","PASS",input(db),"tt0000001",100);execute(db,"UPDATE movie SET checked=1");
            assertThrows(SQLException.class,()->execute(db,"UPDATE movie SET canonical_title='Changed',checked=1"));
            assertEquals("Película 東京",scalar(db,"SELECT canonical_title FROM movie"));
            execute(db,"UPDATE source_link_metadata SET quality='2160p / 4K',audio_languages='[\"Inglés\"]'");
            execute(db,"UPDATE movie SET match_updated_at='later',title_updated_at='later'");
            assertEquals(1,number(db,"SELECT checked FROM movie"));
        }
    }

    @Test void auditFkAndOwnedRegistryTriggerMigrateWithoutTouchingSignedHistoryOrOtherTriggers() throws Exception {
        Path file=movie("registry.db",100,"tt0000001");String oldJson="{\"id\":1,\"canonical_title\":\"Original snapshot\"}";
        try(Connection db=connect(file)) {
            proof(db,"retained","REJECT",input(db),null,null);
            execute(db,"""
                    CREATE TABLE movie_record_identity(record_id INTEGER PRIMARY KEY,movie_id INTEGER NOT NULL REFERENCES movie(id),
                      normalized_key TEXT NOT NULL UNIQUE,inventory_title TEXT NOT NULL,release_label TEXT NOT NULL,release_year INTEGER NOT NULL,
                      original_record_json TEXT NOT NULL,original_sha256 TEXT,merged_at TEXT,merge_run_id TEXT)""");
            try(PreparedStatement p=db.prepareStatement("INSERT INTO movie_record_identity(record_id,movie_id,normalized_key,inventory_title,release_label,release_year,original_record_json,original_sha256)SELECT id,id,normalized_key,canonical_title,release_label,release_year,?,'existing-signed-hash' FROM movie")){p.setString(1,oldJson);p.executeUpdate();}
            execute(db,"INSERT INTO movie_record_identity(record_id,movie_id,normalized_key,inventory_title,release_label,release_year,original_record_json,original_sha256)VALUES(99,1,'historical|1900','Historical','1900',1900,'{\"id\":99}','retained-history-hash')");
            execute(db,"""
                    CREATE TRIGGER movie_record_identity_after_insert AFTER INSERT ON movie BEGIN
                      SELECT CASE WHEN EXISTS(SELECT 1 FROM movie_record_identity WHERE record_id=NEW.id) THEN RAISE(ABORT,'RETIRED_MOVIE_ID_REUSE') END;
                      INSERT INTO movie_record_identity(record_id,movie_id,normalized_key,inventory_title,release_label,release_year,original_record_json)
                      VALUES(NEW.id,NEW.id,NEW.normalized_key,NEW.canonical_title,NEW.release_label,NEW.release_year,json_object('id',NEW.id)); END""");
            execute(db,"CREATE TRIGGER unrelated_movie_trigger AFTER INSERT ON movie BEGIN SELECT 1; END");
        }
        String unrelated;try(Connection db=connect(file)){unrelated=(String)scalar(db,"SELECT sql FROM sqlite_master WHERE name='unrelated_movie_trigger'");}
        long created;
        try(SqliteCatalogRepository repository=new SqliteCatalogRepository(file)){created=repository.upsertMovie(new MovieTitle("New English Film","2025",2025));repository.commit();}
        try(Connection db=connect(file)) {
            assertEquals("movie_record_identity",scalar(db,"SELECT \"table\" FROM pragma_foreign_key_list('movie_identity_check') WHERE \"from\"='movie_id'"));
            assertEquals(1,number(db,"SELECT COUNT(*) FROM movie_identity_check WHERE run_id='retained'"));
            assertThrows(SQLException.class,()->execute(db,"UPDATE movie_identity_check SET rule='Changed' WHERE run_id='retained'"));
            assertThrows(SQLException.class,()->execute(db,"DELETE FROM movie_identity_check WHERE run_id='retained'"));
            assertEquals(oldJson,scalar(db,"SELECT original_record_json FROM movie_record_identity WHERE record_id=1"));
            assertEquals("existing-signed-hash",scalar(db,"SELECT original_sha256 FROM movie_record_identity WHERE record_id=1"));
            assertEquals(unrelated,scalar(db,"SELECT sql FROM sqlite_master WHERE name='unrelated_movie_trigger'"));
            String captured=(String)scalar(db,"SELECT original_record_json FROM movie_record_identity WHERE record_id="+created);
            var json=new ObjectMapper().readTree(captured);assertEquals(0,json.path("checked").asInt(-1));
            assertEquals(number(db,"SELECT COUNT(*) FROM pragma_table_info('movie')"),json.size());
            assertNotNull(scalar(db,"SELECT original_sha256 FROM movie_record_identity WHERE record_id="+created));
            assertTrue(assertThrows(SQLException.class,()->execute(db,"INSERT INTO movie(id,canonical_title,release_label,release_year,normalized_key)VALUES(99,'Reuse','2025',2025,'reuse|2025')")).getMessage().contains("RETIRED_MOVIE_ID_REUSE"));
            assertEquals(0,number(db,"SELECT COUNT(*) FROM pragma_foreign_key_check"));
        }
    }

    private Path movie(String filename,Integer tmdb,String imdb)throws Exception {
        Path file=directory.resolve(filename);
        try(SqliteCatalogRepository repository=new SqliteCatalogRepository(file)) {
            long id=repository.upsertMovie(new MovieTitle("Película 東京","2020",2020));
            repository.saveExternalMatch(id,tmdb,imdb,"Documented title",1.0,"MATCHED");
            repository.upsertSourceLink(id,"https://club-hd.com/fixture","Película 東京 (2020) 1080p Latino");repository.commit();
        }
        return file;
    }
    private static void proof(Connection db,String run,String result,String snapshot,String imdb,Integer tmdb)throws SQLException {
        try(PreparedStatement p=db.prepareStatement("INSERT INTO movie_identity_check(movie_id,run_id,checked_at,result,rule,identity_json,verified_imdb_id,verified_tmdb_id,evidence_json)VALUES(1,?,'2026-11-29T12:00:00Z',?,'TEST_RULE',?,?,?,'[\"unit-fixture-evidence\"]')")) {
            p.setString(1,run);p.setString(2,result);p.setString(3,snapshot);p.setString(4,imdb);if(tmdb==null)p.setNull(5,Types.INTEGER);else p.setInt(5,tmdb);p.executeUpdate();
        }
    }
    private static String input(Connection db)throws SQLException{return (String)scalar(db,"SELECT identity_json FROM movie_identity_input WHERE movie_id=1");}
    private static Connection connect(Path file)throws SQLException{Connection db=DriverManager.getConnection("jdbc:sqlite:"+file);execute(db,"PRAGMA foreign_keys=ON");return db;}
    private static Object scalar(Connection db,String sql)throws SQLException{try(Statement s=db.createStatement();ResultSet r=s.executeQuery(sql)){return r.next()?r.getObject(1):null;}}
    private static int number(Connection db,String sql)throws SQLException{return ((Number)scalar(db,sql)).intValue();}
    private static void execute(Connection db,String sql)throws SQLException{try(Statement s=db.createStatement()){s.execute(sql);}}
}
