package com.clubhd.catalog.identity;

import com.clubhd.catalog.identity.IdentityRepository.*;
import com.clubhd.catalog.identity.IdentityApplication.*;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class IdentityRepositoryTest {
    @TempDir Path temp;
    Path file;
    @BeforeEach void setup()throws Exception {
        file=temp.resolve("test.db");
        try(var db=DriverManager.getConnection("jdbc:sqlite:"+file);var s=db.createStatement()) {
            s.execute("CREATE TABLE movie(id INTEGER PRIMARY KEY,canonical_title TEXT,release_year INTEGER,release_label TEXT,normalized_key TEXT)");
            s.execute("CREATE TABLE external_match(movie_id INTEGER PRIMARY KEY,tmdb_id INTEGER,imdb_id TEXT,matched_title TEXT,confidence REAL NOT NULL,status TEXT,updated_at TEXT)");
            s.execute("CREATE TABLE source_link(id INTEGER PRIMARY KEY,movie_id INTEGER,source_url TEXT,source_title TEXT)");
            s.execute("INSERT INTO movie VALUES(1,'Daddio',2026,'2026','daddio|2026')");s.execute("INSERT INTO external_match VALUES(1,NULL,NULL,'Daddio',0.8,'AMBIGUOUS','old')");s.execute("INSERT INTO source_link VALUES(1,1,'https://club-hd.com/threads/test.1/','Daddio (2026) 1080p')");
        }
    }
    Decision decision()throws Exception {
        Seed seed;try(var repo=new IdentityRepository(file,true)){seed=repo.pending(Set.of()).getFirst();}
        var post=IdentityPolicyTest.post("Daddio",2023,"Christy Hall",List.of("Sean Penn","Dakota Johnson"),Set.of("tt7461686"));var movie=IdentityPolicyTest.movie("Daddio",List.of(2024,2023),"Christy Hall",List.of("Sean Penn","Dakota Johnson"));
        return new Decision(1,seed.fingerprint(),"VERIFIED_BY_ID","EXPLICIT_SOURCE_ID_VALIDATED",843416,"tt7461686","Daddio",2023,seed,List.of(post),List.of(movie),List.of("Daddio"),List.of(2023),List.of("snapshot.json","api.json"),List.of(),List.of("TMDB_FIND_IMDB:tt7461686"),true,List.of());
    }
    @Test void appliesVerifiedIdentityWithoutOverwritingPublishedYearAndIsIdempotent()throws Exception {
        var d=decision();try(var repo=new IdentityRepository(file,false)){assertEquals(1,repo.apply("run","hash",List.of(d)).get("APPLIED_MATCH"));assertEquals(1,repo.apply("run","hash",List.of(d)).get("ALREADY_RECORDED"));}
        try(var db=DriverManager.getConnection("jdbc:sqlite:"+file);var s=db.createStatement()) {try(var r=s.executeQuery("SELECT m.release_year,e.tmdb_id,e.imdb_id,d.resolved_release_year FROM movie m JOIN external_match e ON e.movie_id=m.id JOIN identity_decision d ON d.movie_id=m.id")){assertTrue(r.next());assertEquals(2026,r.getInt(1));assertEquals(843416,r.getInt(2));assertEquals("tt7461686",r.getString(3));assertEquals(2023,r.getInt(4));}}
    }
    @Test void changedSourceCannotBeAppliedFromAnOldProposal()throws Exception {
        var d=decision();try(var db=DriverManager.getConnection("jdbc:sqlite:"+file);var s=db.createStatement()){s.execute("UPDATE source_link SET source_title='Another title' WHERE id=1");}
        try(var repo=new IdentityRepository(file,false)){assertEquals(1,repo.apply("run","hash",List.of(d)).get("SKIPPED_CONCURRENT_CHANGE"));}
    }
    @Test void differentManifestCannotReuseRunIdentifier()throws Exception {
        var d=decision();try(var repo=new IdentityRepository(file,false)){repo.apply("run","hash",List.of(d));assertThrows(IllegalArgumentException.class,()->repo.apply("run","different",List.of(d)));}
    }
    @Test void changedMatchingMetadataIsAlsoAConcurrentChange()throws Exception {
        var d=decision();try(var db=DriverManager.getConnection("jdbc:sqlite:"+file);var s=db.createStatement()){s.execute("UPDATE external_match SET confidence=0.9,updated_at='reviewed' WHERE movie_id=1");}
        try(var repo=new IdentityRepository(file,false)){assertEquals(1,repo.apply("run","hash",List.of(d)).get("SKIPPED_CONCURRENT_CHANGE"));}
    }
    @Test void rollbackRestoresOnlyTheRunAndKeepsPublishedYear()throws Exception {
        var d=decision();try(var repo=new IdentityRepository(file,false)){repo.apply("run","hash",List.of(d));assertEquals(1,repo.rollback("run").get("ROLLED_BACK"));assertEquals(1,repo.rollback("run").get("ALREADY_ROLLED_BACK"));}
        try(var db=DriverManager.getConnection("jdbc:sqlite:"+file);var s=db.createStatement();var r=s.executeQuery("SELECT status,confidence,updated_at FROM external_match WHERE movie_id=1")){assertEquals("AMBIGUOUS",r.getString(1));assertEquals(0.8,r.getDouble(2));assertEquals("old",r.getString(3));}
    }
    @Test void rollbackCannotOverwriteLaterEdits()throws Exception {
        var d=decision();try(var repo=new IdentityRepository(file,false)){repo.apply("run","hash",List.of(d));}
        try(var db=DriverManager.getConnection("jdbc:sqlite:"+file);var s=db.createStatement()){s.execute("UPDATE external_match SET updated_at='a later operation' WHERE movie_id=1");}
        try(var repo=new IdentityRepository(file,false)){assertEquals(1,repo.rollback("run").get("SKIPPED_CONCURRENT_CHANGE"));}
    }
    @Test void rollbackDoesNotLeaveDerivedDataActiveUnderRetiredIdentity()throws Exception {
        var d=decision();try(var repo=new IdentityRepository(file,false)){repo.apply("run","hash",List.of(d));}
        try(var db=DriverManager.getConnection("jdbc:sqlite:"+file);var s=db.createStatement()){s.execute("CREATE TABLE enrichment_state(movie_id INTEGER,last_success TEXT)");s.execute("INSERT INTO enrichment_state VALUES(1,'after identity change')");}
        try(var repo=new IdentityRepository(file,false)){assertEquals(1,repo.rollback("run").get("SKIPPED_DERIVED_DATA_REQUIRES_RECONCILIATION"));}
    }
    @Test void applyRefusesMultipleSupportedMetadataCandidates()throws Exception {
        var d=decision();var m=d.candidates().getFirst();var another=new com.clubhd.catalog.identity.TmdbLookup.ProviderMovie(99,"tt9999999",m.titles(),m.years(),m.directors(),m.actors(),m.type(),m.evidence(),null);
        var bad=new Decision(d.movieId(),d.fingerprint(),"VERIFIED_BY_METADATA","EXACT_ALIAS_YEAR_TYPE_AND_CREATIVE_SUPPORT",d.tmdbId(),d.imdbId(),d.title(),d.resolvedReleaseYear(),d.input(),List.of(IdentityPolicyTest.post("Daddio",2023,"Christy Hall",List.of("Sean Penn","Dakota Johnson"),Set.of())),List.of(m,another),d.aliases(),d.years(),d.evidence(),d.reasons(),d.queries(),true,List.of());
        assertThrows(IllegalArgumentException.class,()->IdentityApplication.validateForApply(bad));
    }
    @Test void applyRefusesArbitrarySelectionAmongMultipleDocumentedYears()throws Exception {
        var d=decision();var bad=new Decision(d.movieId(),d.fingerprint(),d.status(),d.rule(),d.tmdbId(),d.imdbId(),d.title(),2023,d.input(),d.posts(),d.candidates(),d.aliases(),List.of(2023,2024),d.evidence(),d.reasons(),d.queries(),true,List.of());assertThrows(IllegalArgumentException.class,()->IdentityApplication.validateForApply(bad));
    }
    @Test void unsupportedCandidateIsRejectedAndTransactionRolledBack()throws Exception {
        var d=decision();var bad=new Decision(d.movieId(),d.fingerprint(),d.status(),d.rule(),99999,d.imdbId(),d.title(),d.resolvedReleaseYear(),d.input(),d.posts(),d.candidates(),d.aliases(),d.years(),d.evidence(),d.reasons(),d.queries(),d.complete(),d.imdbRows());
        try(var repo=new IdentityRepository(file,false)){assertThrows(IllegalArgumentException.class,()->repo.apply("run","hash",List.of(bad)));}
        try(var db=DriverManager.getConnection("jdbc:sqlite:"+file);var s=db.createStatement();var r=s.executeQuery("SELECT status FROM external_match WHERE movie_id=1")){assertEquals("AMBIGUOUS",r.getString(1));}
    }

    @Test void consolidatedCompatibilityViewWritesOnlyMovieMatchFieldsAndRemainsIdempotent()throws Exception {
        var d=decision();consolidateMatchStorage();
        try(var repo=new IdentityRepository(file,false)) {
            assertEquals(1,repo.apply("view-run","hash",List.of(d)).get("APPLIED_MATCH"));
            assertEquals(1,repo.apply("view-run","hash",List.of(d)).get("ALREADY_RECORDED"));
        }
        try(var db=DriverManager.getConnection("jdbc:sqlite:"+file);var s=db.createStatement();var r=s.executeQuery("SELECT m.canonical_title,m.release_year,m.release_label,m.international_title,m.original_title,m.tmdb_id,m.imdb_id,m.matched_title,m.match_confidence,m.match_status,e.tmdb_id FROM movie m JOIN external_match e ON e.movie_id=m.id")) {
            assertTrue(r.next());assertEquals("Daddio",r.getString(1));assertEquals(2026,r.getInt(2));assertEquals("2026",r.getString(3));
            assertEquals("Existing international title",r.getString(4));assertEquals("Existing original title",r.getString(5));
            assertEquals(843416,r.getInt(6));assertEquals("tt7461686",r.getString(7));assertEquals("Daddio",r.getString(8));
            assertEquals(1.0,r.getDouble(9));assertEquals("MATCHED",r.getString(10));assertEquals(843416,r.getInt(11));
        }
    }

    @Test void consolidatedRollbackRestoresPreviousMatchAndLeavesInventoryUntouched()throws Exception {
        consolidateMatchStorage();var d=decision();
        try(var repo=new IdentityRepository(file,false)) {
            repo.apply("view-run","hash",List.of(d));
            assertEquals(1,repo.rollback("view-run").get("ROLLED_BACK"));
            assertEquals(1,repo.rollback("view-run").get("ALREADY_ROLLED_BACK"));
        }
        try(var db=DriverManager.getConnection("jdbc:sqlite:"+file);var s=db.createStatement();var r=s.executeQuery("SELECT tmdb_id,imdb_id,matched_title,match_confidence,match_status,match_updated_at,release_year FROM movie WHERE id=1")) {
            assertTrue(r.next());assertNull(r.getObject(1));assertNull(r.getObject(2));assertEquals("Daddio",r.getString(3));
            assertEquals(0.8,r.getDouble(4));assertEquals("AMBIGUOUS",r.getString(5));assertEquals("old",r.getString(6));assertEquals(2026,r.getInt(7));
        }
    }

    @Test void consolidatedRollbackClearsAllSixFieldsWhenThereWasNoMatchRow()throws Exception {
        try(var db=DriverManager.getConnection("jdbc:sqlite:"+file);var s=db.createStatement()){s.execute("DELETE FROM external_match");}
        consolidateMatchStorage();var d=decision();
        try(var repo=new IdentityRepository(file,false)) {
            assertEquals(1,repo.apply("view-run","hash",List.of(d)).get("APPLIED_MATCH"));
            assertEquals(1,repo.rollback("view-run").get("ROLLED_BACK"));
            assertEquals(1,repo.pending(Set.of(1L)).size());
        }
        try(var db=DriverManager.getConnection("jdbc:sqlite:"+file);var s=db.createStatement()) {
            try(var r=s.executeQuery("SELECT tmdb_id,imdb_id,matched_title,match_confidence,match_status,match_updated_at,canonical_title,release_year FROM movie WHERE id=1")) {
                assertTrue(r.next());for(int i=1;i<=6;i++)assertNull(r.getObject(i));assertEquals("Daddio",r.getString(7));assertEquals(2026,r.getInt(8));
            }
            try(var r=s.executeQuery("SELECT COUNT(*) FROM external_match")){assertEquals(0,r.getInt(1));}
        }
    }

    @Test void legacyRunCanBeRolledBackAfterConsolidation()throws Exception {
        var d=decision();try(var repo=new IdentityRepository(file,false)){repo.apply("legacy-run","hash",List.of(d));}
        consolidateMatchStorage();
        try(var repo=new IdentityRepository(file,false)){assertEquals(1,repo.rollback("legacy-run").get("ROLLED_BACK"));}
        try(var db=DriverManager.getConnection("jdbc:sqlite:"+file);var s=db.createStatement();var r=s.executeQuery("SELECT status,confidence,updated_at FROM external_match WHERE movie_id=1")) {
            assertTrue(r.next());assertEquals("AMBIGUOUS",r.getString(1));assertEquals(0.8,r.getDouble(2));assertEquals("old",r.getString(3));
        }
    }

    @Test void legacyRunWithoutPreviousRowClearsFieldsAfterConsolidation()throws Exception {
        try(var db=DriverManager.getConnection("jdbc:sqlite:"+file);var s=db.createStatement()){s.execute("DELETE FROM external_match");}
        var d=decision();try(var repo=new IdentityRepository(file,false)){repo.apply("legacy-run","hash",List.of(d));}
        consolidateMatchStorage();
        try(var repo=new IdentityRepository(file,false)){assertEquals(1,repo.rollback("legacy-run").get("ROLLED_BACK"));}
        try(var db=DriverManager.getConnection("jdbc:sqlite:"+file);var s=db.createStatement();var r=s.executeQuery("SELECT COUNT(*) FROM external_match")){assertEquals(0,r.getInt(1));}
    }

    @Test void consolidatedApplyAndRollbackStillProtectConcurrentChanges()throws Exception {
        consolidateMatchStorage();var d=decision();
        try(var db=DriverManager.getConnection("jdbc:sqlite:"+file);var s=db.createStatement()){s.execute("UPDATE movie SET match_updated_at='changed' WHERE id=1");}
        try(var repo=new IdentityRepository(file,false)){assertEquals(1,repo.apply("stale-run","hash",List.of(d)).get("SKIPPED_CONCURRENT_CHANGE"));}
        var fresh=decision();try(var repo=new IdentityRepository(file,false)){repo.apply("view-run","hash",List.of(fresh));}
        try(var db=DriverManager.getConnection("jdbc:sqlite:"+file);var s=db.createStatement()){s.execute("UPDATE movie SET match_confidence=0.5 WHERE id=1");}
        try(var repo=new IdentityRepository(file,false)){assertEquals(1,repo.rollback("view-run").get("SKIPPED_CONCURRENT_CHANGE"));}
    }

    @Test void consolidatedRollbackDoesNotDetachExistingDerivedData()throws Exception {
        consolidateMatchStorage();var d=decision();try(var repo=new IdentityRepository(file,false)){repo.apply("view-run","hash",List.of(d));}
        try(var db=DriverManager.getConnection("jdbc:sqlite:"+file);var s=db.createStatement()){s.execute("CREATE TABLE enrichment_credit(movie_id INTEGER,active INTEGER)");s.execute("INSERT INTO enrichment_credit VALUES(1,1)");}
        try(var repo=new IdentityRepository(file,false)){assertEquals(1,repo.rollback("view-run").get("SKIPPED_DERIVED_DATA_REQUIRES_RECONCILIATION"));}
    }

    @Test void consolidatedRollbackPreservesNullableConfidenceAndTimestamp()throws Exception {
        consolidateMatchStorage();
        try(var db=DriverManager.getConnection("jdbc:sqlite:"+file);var s=db.createStatement()){s.execute("UPDATE movie SET match_confidence=NULL,match_updated_at=NULL WHERE id=1");}
        var d=decision();try(var repo=new IdentityRepository(file,false)){repo.apply("view-run","hash",List.of(d));assertEquals(1,repo.rollback("view-run").get("ROLLED_BACK"));}
        try(var db=DriverManager.getConnection("jdbc:sqlite:"+file);var s=db.createStatement();var r=s.executeQuery("SELECT match_confidence,match_updated_at,match_status FROM movie WHERE id=1")) {
            assertTrue(r.next());assertNull(r.getObject(1));assertNull(r.getObject(2));assertEquals("AMBIGUOUS",r.getString(3));
        }
    }

    private void consolidateMatchStorage()throws Exception {
        try(var db=DriverManager.getConnection("jdbc:sqlite:"+file);var s=db.createStatement()) {
            for(String column:List.of("tmdb_id INTEGER","imdb_id TEXT","matched_title TEXT","match_confidence REAL","match_status TEXT","match_updated_at TEXT","international_title TEXT","original_title TEXT"))
                s.execute("ALTER TABLE movie ADD COLUMN "+column);
            s.execute("UPDATE movie SET tmdb_id=(SELECT tmdb_id FROM external_match WHERE movie_id=movie.id),imdb_id=(SELECT imdb_id FROM external_match WHERE movie_id=movie.id),matched_title=(SELECT matched_title FROM external_match WHERE movie_id=movie.id),match_confidence=(SELECT confidence FROM external_match WHERE movie_id=movie.id),match_status=(SELECT status FROM external_match WHERE movie_id=movie.id),match_updated_at=(SELECT updated_at FROM external_match WHERE movie_id=movie.id),international_title='Existing international title',original_title='Existing original title'");
            s.execute("DROP TABLE external_match");
            s.execute("CREATE VIEW external_match AS SELECT id AS movie_id,tmdb_id,imdb_id,matched_title,match_confidence AS confidence,match_status AS status,match_updated_at AS updated_at FROM movie WHERE match_status IS NOT NULL");
        }
    }
}
