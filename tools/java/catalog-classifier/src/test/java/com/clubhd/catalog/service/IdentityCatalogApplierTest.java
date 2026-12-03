package com.clubhd.catalog.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class IdentityCatalogApplierTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    @TempDir Path directory;

    @Test
    void appliesOnlyTheConfirmedCandidateAndIsIdempotentWithoutChangingInventory() throws Exception {
        Path catalog = catalog();
        sql(catalog, "INSERT INTO movie VALUES(1,'Inventory spelling','1999',1999,NULL,NULL,'NOT_FOUND')",
                "INSERT INTO links VALUES(10,'https://club-hd.com/threads/inventory.10/','Published spelling',1999,'Extended','1080p','BDRip',1,1,0,1)");
        try (var store = store(catalog)) {
            store.refresh(Set.of());
            var item = store.find("movie:1").orElseThrow();
            ObjectNode ignored = candidate(999, "tt0099999"); ignored.put("validation", "REVIEW");
            store.saveOutcome(item, "CONFIRMED", List.of(ignored, candidate(123, "tt0012345")), "verified");

            var result = IdentityCatalogApplier.apply(catalog, store, item.key());

            assertEquals(1, result.applied());
            assertEquals(0, result.needsReview());
            assertEquals("Inventory spelling|1999|1999|tt0012345|123|MATCHED", scalar(catalog,
                    "SELECT canonical_title||'|'||release_label||'|'||release_year||'|'||imdb_id||'|'||tmdb_id||'|'||match_status FROM movie"));
            assertEquals("Published spelling|1999|Extended|1080p|BDRip|1|0|1", scalar(catalog,
                    "SELECT extracted_title||'|'||release_year||'|'||variant||'|'||quality||'|'||method||'|'||dual_audio||'|'||is_pack||'|'||is_corto FROM links"));
            assertEquals("new overview", scalar(catalog, "SELECT overview FROM movie_presentation"));
            assertEquals("New actor|New character", scalar(catalog, "SELECT person_name||'|'||character_name FROM movie_cast"));
            assertEquals("New director", JSON.readTree(scalar(catalog, "SELECT director_names FROM movie_metadata")).get(0).asText());
            assertEquals("new-trailer", scalar(catalog, "SELECT video_key FROM movie_video"));
            assertEquals("21", scalar(catalog, "SELECT count(*) FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'"));
            assertEquals("APPLIED", store.find(item.key()).orElseThrow().status());

            byte[] before = digest(catalog);
            assertEquals(1, IdentityCatalogApplier.apply(catalog, store, item.key()).skipped());
            assertArrayEquals(before, digest(catalog));
        }
    }

    @Test
    void staleSourceCannotApplyAConfirmedResult() throws Exception {
        Path catalog = existingMovie();
        try (var store = store(catalog)) {
            store.refresh(Set.of());
            var item = store.find("movie:1").orElseThrow();
            store.saveOutcome(item, "CONFIRMED", List.of(candidate(123, "tt0012345")), "verified");
            sql(catalog, "UPDATE links SET extracted_title='Changed source' WHERE id=10");
            byte[] before = digest(catalog);

            var result = IdentityCatalogApplier.apply(catalog, store, item.key());

            assertEquals(0, result.applied());
            assertEquals("STALE_WORK_ITEM", result.issues().getFirst().reason());
            assertEquals("REVIEW", store.find(item.key()).orElseThrow().status());
            assertArrayEquals(before, digest(catalog));
        }
    }

    @Test
    void invalidNewCastRollsBackIdsAndPreviouslyReplacedMetadata() throws Exception {
        Path catalog = existingMovie();
        sql(catalog, "INSERT INTO movie_presentation VALUES(1,NULL,'old overview','en')",
                "INSERT INTO movie_cast VALUES(1,1,'Old actor','Old character',0)");
        try (var store = store(catalog)) {
            store.refresh(Set.of());
            var item = store.find("movie:1").orElseThrow();
            ObjectNode invalid = candidate(123, "tt0012345");
            ((ObjectNode) invalid.path("raw").path("credits").path("cast").get(0)).remove("name");
            store.saveOutcome(item, "CONFIRMED", List.of(invalid), "verified");
            byte[] before = digest(catalog);

            var result = IdentityCatalogApplier.apply(catalog, store, item.key());

            assertEquals(0, result.applied());
            assertEquals("INVALID_RAW_CAST", result.issues().getFirst().reason());
            assertEquals("old overview", scalar(catalog, "SELECT overview FROM movie_presentation"));
            assertEquals("Old actor", scalar(catalog, "SELECT person_name FROM movie_cast"));
            assertArrayEquals(before, digest(catalog));
        }
    }

    @Test
    void rejectsIdentityCorrectionsWithUnreconciledDependentsOrMissingRaw() throws Exception {
        Path catalog = existingMovie();
        sql(catalog, "UPDATE movie SET imdb_id='tt0000001',tmdb_id=1,match_status='MATCHED' WHERE id=1",
                "INSERT INTO movie_award VALUES(1,'Body','Award','WINNER')");
        try (var store = store(catalog)) {
            store.refresh(Set.of(1L));
            var item = store.find("movie:1").orElseThrow();
            store.saveOutcome(item, "CONFIRMED", List.of(candidate(123, "tt0012345")), "verified");
            byte[] before = digest(catalog);
            assertEquals("UNRECONCILED_DEPENDENCY:movie_award",
                    IdentityCatalogApplier.apply(catalog, store, item.key()).issues().getFirst().reason());
            assertArrayEquals(before, digest(catalog));

            sql(catalog, "DELETE FROM movie_award");
            store.refresh(Set.of(1L));
            item = store.find("movie:1").orElseThrow();
            ObjectNode noRaw = candidate(123, "tt0012345"); noRaw.remove("raw");
            store.saveOutcome(item, "CONFIRMED", List.of(noRaw), "verified");
            before = digest(catalog);
            assertEquals("NEW_TMDB_RAW_DETAILS_REQUIRED",
                    IdentityCatalogApplier.apply(catalog, store, item.key()).issues().getFirst().reason());
            assertArrayEquals(before, digest(catalog));
        }
    }

    @Test
    void appliesImdbOnlyWithoutTmdbAndRefusesToTrustAnExistingTmdbPair() throws Exception {
        Path catalog = existingMovie();
        try (var store = store(catalog)) {
            store.refresh(Set.of(1L));
            var item = store.find("movie:1").orElseThrow();
            store.saveOutcome(item, "IMDB_ONLY", List.of(imdbOnly("tt0012345")), "verified");
            assertEquals(1, IdentityCatalogApplier.apply(catalog, store, item.key()).applied());
            assertEquals("tt0012345|NULL", scalar(catalog, "SELECT imdb_id||'|'||coalesce(tmdb_id,'NULL') FROM movie"));

            sql(catalog, "UPDATE movie SET tmdb_id=123,match_status='MATCHED' WHERE id=1");
            store.refresh(Set.of(1L));
            item = store.find("movie:1").orElseThrow();
            for (String imdb : List.of("tt0012345", "tt0099999")) {
                store.saveOutcome(item, "IMDB_ONLY", List.of(imdbOnly(imdb)), "verified");
                byte[] before = digest(catalog);
                assertEquals("IMDB_ONLY_CANNOT_VERIFY_EXISTING_TMDB_PAIR",
                        IdentityCatalogApplier.apply(catalog, store, item.key()).issues().getFirst().reason());
                assertArrayEquals(before, digest(catalog));
            }
        }
    }

    @Test
    void reusesOneConsistentExistingIdentityForOrphansWithoutMergingMovies() throws Exception {
        Path catalog = catalog();
        sql(catalog, "INSERT INTO movie VALUES(1,'Existing','2000',2000,'tt0012345',123,'MATCHED')",
                "INSERT INTO links VALUES(10,'https://club-hd.com/threads/orphan.10/','Alternate',2000,NULL,'1080p',NULL,0,NULL,0,0)");
        try (var store = store(catalog)) {
            store.refresh(Set.of());
            var item = store.all().getFirst();
            assertNull(item.movieId());
            ObjectNode noRaw = candidate(123, "tt0012345"); noRaw.remove("raw");
            store.saveOutcome(item, "CONFIRMED", List.of(noRaw), "verified");
            assertEquals(1, IdentityCatalogApplier.apply(catalog, store, item.key()).applied());
            assertEquals("1", scalar(catalog, "SELECT count(*) FROM movie"));
            assertEquals("1", scalar(catalog, "SELECT movie_id FROM links WHERE id=10"));
            assertEquals("Existing", scalar(catalog, "SELECT canonical_title FROM movie"));
        }
    }

    @Test
    void createsOnlyAnOrphanMovieAndSkipsReviewOrNoMatchItems() throws Exception {
        Path catalog = catalog();
        sql(catalog, "INSERT INTO links VALUES(10,'https://club-hd.com/threads/orphan.10/','Orphan source',2000,NULL,'1080p',NULL,0,NULL,0,1)");
        try (var store = store(catalog)) {
            store.refresh(Set.of());
            var item = store.all().getFirst();
            store.saveOutcome(item, "REVIEW", List.of(candidate(123, "tt0012345")), "not approved");
            assertEquals(1, IdentityCatalogApplier.apply(catalog, store).skipped());
            assertEquals("0", scalar(catalog, "SELECT count(*) FROM movie"));
            store.saveOutcome(item, "NO_MATCH", List.of(), "not found");
            assertEquals(1, IdentityCatalogApplier.apply(catalog, store).skipped());
            store.saveOutcome(item, "CONFIRMED", List.of(candidate(123, "tt0012345")), "verified");
            assertEquals(1, IdentityCatalogApplier.apply(catalog, store).applied());
            assertEquals("Orphan source|2000|2000", scalar(catalog,
                    "SELECT canonical_title||'|'||release_label||'|'||release_year FROM movie"));
            assertEquals("1|1", scalar(catalog, "SELECT movie_id||'|'||is_corto FROM links"));
        }
    }

    @Test
    void refusesMultipleOrOccupiedIdentitiesAndContinuesTheBatch() throws Exception {
        Path catalog = existingMovie();
        sql(catalog, "INSERT INTO movie VALUES(2,'Occupied','2000',2000,'tt0012345',123,'MATCHED')");
        try (var store = store(catalog)) {
            store.refresh(Set.of());
            var item = store.find("movie:1").orElseThrow();
            store.saveOutcome(item, "CONFIRMED", List.of(candidate(123, "tt0012345")), "verified");
            byte[] before = digest(catalog);
            assertEquals("IDENTITY_OCCUPIED_BY_ANOTHER_MOVIE",
                    IdentityCatalogApplier.apply(catalog, store).issues().getFirst().reason());
            assertArrayEquals(before, digest(catalog));
            store.saveOutcome(item, "CONFIRMED", List.of(candidate(555, "tt0055555"), candidate(556, "tt0055556")), "invalid ambiguous selection");
            assertEquals("EXPECTED_ONE_CONFIRMED_CANDIDATE",
                    IdentityCatalogApplier.apply(catalog, store).issues().getFirst().reason());
            assertArrayEquals(before, digest(catalog));
        }
    }

    @Test
    void fillsNewMovieDetailsAfterTheRealIdentityChangeTrigger() throws Exception {
        Path catalog = existingMovie();
        additionalMovieColumns(catalog);
        sql(catalog, "UPDATE movie SET imdb_id='tt0000001',tmdb_id=1,match_status='MATCHED' WHERE id=1",
                "UPDATE movie SET original_title='Other work',tmdb_rating=2.0,tmdb_rating_date='2001-01-01' WHERE id=1");
        try (var store = store(catalog)) {
            store.refresh(Set.of(1L));
            var item = store.find("movie:1").orElseThrow();
            ObjectNode candidate = candidate(123, "tt0012345");
            ObjectNode raw = (ObjectNode) candidate.path("raw");
            raw.put("original_title", "  Correct original title  ").put("vote_average", 8.25).put("vote_count", 30);
            store.saveOutcome(item, "CONFIRMED", List.of(candidate), "verified");
            String beforeDate = LocalDate.now(ZoneOffset.UTC).toString();

            assertEquals(1, IdentityCatalogApplier.apply(catalog, store).applied());

            assertEquals("123|Correct original title|8.25", scalar(catalog,
                    "SELECT tmdb_id||'|'||original_title||'|'||tmdb_rating FROM movie"));
            assertTrue(List.of(beforeDate, LocalDate.now(ZoneOffset.UTC).toString())
                    .contains(scalar(catalog, "SELECT tmdb_rating_date FROM movie")));
            assertEquals("Inventory|2000|2000", scalar(catalog,
                    "SELECT canonical_title||'|'||release_label||'|'||release_year FROM movie"));
            assertEquals("21", scalar(catalog, "SELECT count(*) FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'"));
        }
    }

    @Test
    void missingNewDetailsCannotRetainAnotherWorksValuesEvenWithoutTheTrigger() throws Exception {
        Path catalog = existingMovie();
        additionalMovieColumns(catalog);
        sql(catalog, "DROP TRIGGER movie_details_identity_change",
                "UPDATE movie SET imdb_id='tt0000001',tmdb_id=1,match_status='MATCHED',original_title='Other work',tmdb_rating=9.0,tmdb_rating_date='2099-01-01' WHERE id=1");
        try (var store = store(catalog)) {
            store.refresh(Set.of(1L));
            var item = store.find("movie:1").orElseThrow();
            ObjectNode candidate = candidate(123, "tt0012345");
            ((ObjectNode) candidate.path("raw")).putNull("original_title").put("vote_average", 0).put("vote_count", 0);
            store.saveOutcome(item, "CONFIRMED", List.of(candidate), "verified");

            assertEquals(1, IdentityCatalogApplier.apply(catalog, store).applied());

            assertEquals("1|1|1", scalar(catalog,
                    "SELECT (original_title IS NULL)||'|'||(tmdb_rating IS NULL)||'|'||(tmdb_rating_date IS NULL) FROM movie"));
            assertEquals("123|tt0012345", scalar(catalog, "SELECT tmdb_id||'|'||imdb_id FROM movie"));
        }
    }

    @Test
    void unchangedIdentityPreservesUnavailableDetailsAndNewerRatingDate() throws Exception {
        Path catalog = existingMovie();
        additionalMovieColumns(catalog);
        sql(catalog, "UPDATE movie SET imdb_id='tt0012345',tmdb_id=123,match_status='MATCHED' WHERE id=1",
                "UPDATE movie SET original_title='Known original',tmdb_rating=9.0,tmdb_rating_date='2099-01-01' WHERE id=1");
        try (var store = store(catalog)) {
            store.refresh(Set.of(1L));
            var item = store.find("movie:1").orElseThrow();
            ObjectNode candidate = candidate(123, "tt0012345");
            ((ObjectNode) candidate.path("raw")).put("vote_average", 8.0).put("vote_count", 10);
            store.saveOutcome(item, "CONFIRMED", List.of(candidate), "verified");

            assertEquals(1, IdentityCatalogApplier.apply(catalog, store).applied());

            assertEquals("Known original|9.0|2099-01-01", scalar(catalog,
                    "SELECT original_title||'|'||tmdb_rating||'|'||tmdb_rating_date FROM movie"));
        }
    }

    private static void additionalMovieColumns(Path catalog) throws Exception {
        sql(catalog, "ALTER TABLE movie ADD COLUMN original_title TEXT",
                "ALTER TABLE movie ADD COLUMN tmdb_rating REAL",
                "ALTER TABLE movie ADD COLUMN tmdb_rating_date TEXT",
                """
                CREATE TRIGGER movie_details_identity_change
                AFTER UPDATE OF tmdb_id ON movie WHEN OLD.tmdb_id IS NOT NEW.tmdb_id
                BEGIN
                  UPDATE movie SET original_title=NULL,tmdb_rating=NULL,tmdb_rating_date=NULL WHERE id=NEW.id;
                END
                """);
    }

    @Test
    void persistsPresentationDetailsAndFillsAnExistingEmptyActorImage() throws Exception {
        Path catalog = existingMovie();
        sql(catalog, "ALTER TABLE movie ADD COLUMN original_title TEXT", "ALTER TABLE movie ADD COLUMN tmdb_rating REAL",
                "ALTER TABLE movie ADD COLUMN tmdb_rating_date TEXT", "ALTER TABLE movie_metadata ADD COLUMN writer_names TEXT", "ALTER TABLE movie_metadata ADD COLUMN director_credits TEXT", "INSERT INTO actor_profile VALUES(77,NULL)");
        try (var store = store(catalog)) {
            store.refresh(Set.of());
            var item = store.find("movie:1").orElseThrow();
            ObjectNode verified = candidate(123, "tt0012345");
            ObjectNode raw = (ObjectNode) verified.path("raw");
            raw.put("original_title", "原題").put("vote_average", 8.489).put("vote_count", 100);
            ((com.fasterxml.jackson.databind.node.ArrayNode) raw.path("credits").path("crew")).addObject().put("id", 88).put("name", "New writer").put("job", "Screenplay");
            ((ObjectNode) raw.path("credits").path("crew").get(0)).put("id", 99);
            ((ObjectNode) raw.path("credits").path("cast").get(0)).put("profile_path", "/actor.jpg");
            store.saveOutcome(item, "CONFIRMED", List.of(verified), "verified");
            assertEquals(1, IdentityCatalogApplier.apply(catalog, store, item.key()).applied());
            assertEquals("原題", scalar(catalog, "SELECT original_title FROM movie"));
            assertEquals("8.489", scalar(catalog, "SELECT tmdb_rating FROM movie"));
            assertEquals("[\"New writer\"]", scalar(catalog, "SELECT writer_names FROM movie_metadata"));
            assertEquals("99", scalar(catalog, "SELECT json_extract(director_credits,'$[0].personId') FROM movie_metadata"));
            assertEquals(java.time.LocalDate.now(java.time.ZoneOffset.UTC).toString(), scalar(catalog, "SELECT tmdb_rating_date FROM movie"));
            assertTrue(scalar(catalog, "SELECT profile_image_url FROM actor_profile WHERE tmdb_person_id=77").endsWith("/actor.jpg"));
        }
    }

    @Test
    void appliesCuratedContinuousEditionMetadataWithoutAPersistedTvIdOrTvRating() throws Exception {
        Path catalog = catalog();
        var fixture = ContinuousEditionProjectionTest.item("movie:2150");
        sql(catalog, "INSERT INTO movie VALUES(2150,'Inventory spelling','2012',2012,NULL,NULL,'NOT_FOUND')",
                "INSERT INTO links VALUES(2651,'" + fixture.urls().getFirst() + "','Source spelling',2012,NULL,'720p',NULL,0,2150,0,0)",
                "ALTER TABLE movie ADD COLUMN original_title TEXT", "ALTER TABLE movie ADD COLUMN tmdb_rating REAL",
                "ALTER TABLE movie ADD COLUMN tmdb_rating_date TEXT", "ALTER TABLE movie_metadata ADD COLUMN writer_names TEXT",
                "ALTER TABLE movie_metadata ADD COLUMN director_credits TEXT");
        try (var store = store(catalog)) {
            store.refresh(Set.of());
            var item = store.find(fixture.key()).orElseThrow();
            ObjectNode raw = ContinuousEditionProjectionTest.raw(item), beforeRaw = raw.deepCopy();
            ObjectNode candidate = ContinuousEditionProjection.candidate(item, raw, ContinuousEditionProjectionTest.proof(item));
            store.saveOutcome(item, "IMDB_ONLY", List.of(candidate), "independently reviewed continuous edition");

            assertEquals(1, IdentityCatalogApplier.apply(catalog, store, item.key()).applied());

            assertEquals("tt2262308|NULL|IDENTIFIED_IMDB_ONLY|Inventory spelling|2012", scalar(catalog,
                    "SELECT imdb_id||'|'||coalesce(tmdb_id,'NULL')||'|'||match_status||'|'||canonical_title||'|'||release_year FROM movie"));
            assertEquals("Original TV title|NULL", scalar(catalog,
                    "SELECT original_title||'|'||coalesce(tmdb_rating,'NULL') FROM movie"));
            assertEquals("[\"Stewart Hendler\"]", scalar(catalog, "SELECT director_names FROM movie_metadata"));
            assertEquals("1001", scalar(catalog, "SELECT json_extract(director_credits,'$[0].personId') FROM movie_metadata"));
            assertEquals("4", scalar(catalog, "SELECT count(*) FROM movie_cast"));
            assertEquals("Verified work overview", scalar(catalog, "SELECT overview FROM movie_presentation"));
            assertEquals("21", scalar(catalog, "SELECT count(*) FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'"));
            assertEquals(beforeRaw, raw);
            assertEquals("tvMiniSeries", store.loadCandidates(item.key()).getFirst().path("type").asText());
            assertEquals(1, IdentityCatalogApplier.apply(catalog, store, item.key()).skipped());
        }
    }

    @Test
    void rejectsStaleEditionEvidenceAndUnlistedTvSeasonsWithoutChangingCatalogBytes() throws Exception {
        Path catalog = catalog();
        var fixture = ContinuousEditionProjectionTest.item("movie:2150");
        sql(catalog, "INSERT INTO movie VALUES(2150,'Inventory','2012',2012,NULL,NULL,'NOT_FOUND')",
                "INSERT INTO links VALUES(2651,'" + fixture.urls().getFirst() + "','Inventory',2012,NULL,'720p',NULL,0,2150,0,0)");
        try (var store = store(catalog)) {
            store.refresh(Set.of());
            var item = store.find(fixture.key()).orElseThrow();
            ObjectNode candidate = ContinuousEditionProjection.candidate(item, ContinuousEditionProjectionTest.raw(item),
                    ContinuousEditionProjectionTest.proof(item));
            ((ObjectNode) candidate.path("continuousEdition")).put("workFingerprint", "old-fingerprint");
            store.saveOutcome(item, "IMDB_ONLY", List.of(candidate), "stale proof");
            byte[] before = digest(catalog);
            assertEquals("CONTINUOUS_EDITION_STALE_EDITION_PROOF",
                    IdentityCatalogApplier.apply(catalog, store, item.key()).issues().getFirst().reason());
            assertArrayEquals(before, digest(catalog));

            ObjectNode season = imdbOnly("tt2262308"); season.put("type", "tvMiniSeries");
            store.saveOutcome(item, "IMDB_ONLY", List.of(season), "not a reviewed edition");
            assertEquals("UNSUPPORTED_WORK_TYPE",
                    IdentityCatalogApplier.apply(catalog, store, item.key()).issues().getFirst().reason());
            assertArrayEquals(before, digest(catalog));
        }
    }

    private IdentityWorkStore store(Path catalog) throws Exception {
        return new IdentityWorkStore(catalog, directory.resolve("work.sqlite"));
    }
    private Path existingMovie() throws Exception {
        Path catalog = catalog();
        sql(catalog, "INSERT INTO movie VALUES(1,'Inventory','2000',2000,NULL,NULL,'NOT_FOUND')",
                "INSERT INTO links VALUES(10,'https://club-hd.com/threads/inventory.10/','Inventory',2000,NULL,'1080p',NULL,0,1,0,0)");
        return catalog;
    }
    private Path catalog() throws Exception {
        Path catalog = directory.resolve("catalog.sqlite");
        sql(catalog,
                "CREATE TABLE movie(id INTEGER PRIMARY KEY,canonical_title TEXT NOT NULL,release_label TEXT NOT NULL,release_year INTEGER NOT NULL,imdb_id TEXT,tmdb_id INTEGER,match_status TEXT)",
                "CREATE TABLE links(id INTEGER PRIMARY KEY,link TEXT NOT NULL UNIQUE,extracted_title TEXT,release_year INTEGER,variant TEXT,quality TEXT,method TEXT,dual_audio INTEGER,movie_id INTEGER REFERENCES movie(id),is_pack INTEGER NOT NULL DEFAULT 0,is_corto INTEGER NOT NULL DEFAULT 0)",
                "CREATE TABLE movie_metadata(movie_id INTEGER PRIMARY KEY REFERENCES movie(id),original_language TEXT,genres TEXT NOT NULL,director_names TEXT NOT NULL)",
                "CREATE TABLE movie_presentation(movie_id INTEGER PRIMARY KEY REFERENCES movie(id),poster_url TEXT,overview TEXT,overview_language TEXT)",
                "CREATE TABLE movie_cast(movie_id INTEGER REFERENCES movie(id),tmdb_person_id INTEGER,person_name TEXT NOT NULL,character_name TEXT NOT NULL,cast_order INTEGER NOT NULL,PRIMARY KEY(movie_id,tmdb_person_id))",
                "CREATE TABLE movie_video(movie_id INTEGER REFERENCES movie(id),provider TEXT,video_key TEXT,video_type TEXT,official INTEGER,language_code TEXT,published_at TEXT,PRIMARY KEY(movie_id,provider,video_key))",
                "CREATE TABLE actor_profile(tmdb_person_id INTEGER PRIMARY KEY,profile_image_url TEXT)",
                "CREATE TABLE movie_award(movie_id INTEGER REFERENCES movie(id),awarding_body TEXT,award_name TEXT,result TEXT)",
                "CREATE TABLE movie_category(movie_id INTEGER REFERENCES movie(id),category_id INTEGER,note TEXT)",
                "CREATE TABLE movie_collection(movie_id INTEGER REFERENCES movie(id),tmdb_collection_id INTEGER,collection_name TEXT)",
                "CREATE TABLE imdb_rating_snapshot(movie_id INTEGER REFERENCES movie(id),rating REAL,snapshot_date TEXT)",
                "CREATE TABLE jellyfin_catalog_match(movie_id INTEGER REFERENCES movie(id),jellyfin_item_id TEXT)",
                "CREATE TABLE editorial_collection_member(collection_key TEXT,position INTEGER,title TEXT,release_year INTEGER,selection_year INTEGER,tmdb_id INTEGER,imdb_id TEXT,source_url TEXT)",
                "CREATE TABLE editorial_pending_member(collection_key TEXT,position INTEGER,title TEXT,release_year INTEGER,source_url TEXT,reason TEXT,review_kind TEXT)",
                "CREATE TABLE collection_member(tmdb_collection_id INTEGER,tmdb_movie_id INTEGER,title TEXT,release_year INTEGER)",
                "CREATE TABLE collection_snapshot(tmdb_collection_id INTEGER,poster_url TEXT)",
                "CREATE TABLE category(id INTEGER,code TEXT,display_name TEXT,sort_order INTEGER)",
                "CREATE TABLE director_profile(director_name TEXT,profile_image_url TEXT)",
                "CREATE TABLE editorial_collection(collection_key TEXT,display_name TEXT,source_label TEXT,source_url TEXT,edition TEXT,selection_kind TEXT)",
                "CREATE TABLE jellyfin_movie(jellyfin_item_id TEXT)",
                "CREATE TABLE jellyfin_movie_quality(jellyfin_item_id TEXT,quality TEXT)");
        return catalog;
    }
    private static ObjectNode candidate(int tmdb, String imdb) throws Exception {
        ObjectNode candidate = (ObjectNode) JSON.readTree("""
                {"validation":"CONFIRMED","type":"movie","title":"Verified title","year":2000,
                  "raw":{"original_language":"en","overview":"new overview","poster_path":"/new.jpg",
                    "genres":[{"name":"Drama"}],"credits":{"cast":[{"id":77,"name":"New actor","character":"New character","order":0}],
                    "crew":[{"name":"New director","job":"Director"}]},
                    "videos":{"results":[{"site":"YouTube","key":"new-trailer","type":"Trailer","official":true,"iso_639_1":"en"}]}}}
                """);
        candidate.put("tmdbId", tmdb); candidate.put("imdbId", imdb);
        ObjectNode raw = (ObjectNode) candidate.path("raw"); raw.put("id", tmdb);
        raw.putObject("external_ids").put("imdb_id", imdb);
        return candidate;
    }
    private static ObjectNode imdbOnly(String imdb) {
        return JSON.createObjectNode().put("validation", "IMDB_ONLY").put("type", "movie")
                .put("title", "Verified title").put("year", 2000).put("imdbId", imdb);
    }
    private static void sql(Path path, String... commands) throws Exception {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + path); Statement s = c.createStatement()) {
            s.execute("PRAGMA foreign_keys=ON");
            for (String command : commands) s.execute(command);
        }
    }
    private static String scalar(Path path, String query) throws Exception {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + path); Statement s = c.createStatement(); ResultSet r = s.executeQuery(query)) {
            assertTrue(r.next()); return r.getString(1);
        }
    }
    private static byte[] digest(Path path) throws Exception { return MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)); }
}
