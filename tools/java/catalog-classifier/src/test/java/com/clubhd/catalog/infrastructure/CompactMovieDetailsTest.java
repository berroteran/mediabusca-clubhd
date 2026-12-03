package com.clubhd.catalog.infrastructure;

import com.clubhd.catalog.domain.CastCredit;
import com.clubhd.catalog.domain.DirectorCredit;
import com.clubhd.catalog.domain.TitleVariant;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class CompactMovieDetailsTest {
    @TempDir Path temporary;

    private Path catalog() throws Exception {
        Path file = temporary.resolve("catalog.sqlite");
        Path schema = Path.of(System.getProperty("basedir"), "..", "..", "..", "docs", "SCHEMA_CURRENT.sql");
        try (var c = DriverManager.getConnection("jdbc:sqlite:" + file); var s = c.createStatement()) {
            for (String statement : Files.readString(schema).replace("\r\n", "\n").split("\n[\t ]*\n")) {
                if (!statement.isBlank()) s.execute(statement);
            }
            s.execute("INSERT INTO movie(id,canonical_title,release_label,release_year,tmdb_id,imdb_id,match_status) VALUES(1,'Example','2021',2021,7,'tt1234567','MATCHED')");
        }
        return file;
    }

    @Test void detailsSurviveReopeningAndMetadataRefresh() throws Exception {
        Path file = catalog();
        try (var repository = new CompactCatalogRepository(file)) {
            assertEquals(1, repository.matchedTmdbMoviesMissingTitles().size());
            assertEquals(1, repository.matchedTmdbMoviesMissingRatings().size());
            repository.saveTitleVariants(1, List.of(new TitleVariant("原題", "ORIGINAL", "ja", null)));
            repository.saveTmdbRating(1, 8.489, 21776, 42.7, LocalDate.of(2026, 11, 23));
            repository.saveTmdbRating(1, 5.0, 10, 1, LocalDate.of(2026, 11, 22));
            repository.saveMetadata(1, List.of(), "ja", List.of("Drama"), List.of(), List.of(), List.of());
            repository.saveWriters(1, List.of("Writer A", "Writer B"));
            repository.saveDirectorCredits(1, List.of(new DirectorCredit(500, "Director", null)));
            repository.saveCast(1, List.of(new CastCredit(100, "Actor", "Role", 0, "https://image.tmdb.org/t/p/w185/photo.jpg")));
            repository.saveCast(1, List.of(new CastCredit(100, "Actor", "Role", 0, null)));
            repository.commit();
        }
        try (var repository = new CompactCatalogRepository(file)) {
            assertEquals("原題", repository.primaryTitles(1).orElseThrow().originalTitle());
            assertTrue(repository.matchedTmdbMoviesMissingTitles().isEmpty());
            assertTrue(repository.matchedTmdbMoviesMissingRatings().isEmpty());
        }
        try (var c = DriverManager.getConnection("jdbc:sqlite:" + file); var s = c.createStatement()) {
            try (var r = s.executeQuery("SELECT tmdb_rating,tmdb_rating_date FROM movie WHERE id=1")) {
                assertTrue(r.next()); assertEquals(8.489, r.getDouble(1)); assertEquals("2026-11-23", r.getString(2));
            }
            try (var r = s.executeQuery("SELECT profile_image_url FROM actor_profile WHERE tmdb_person_id=100")) {
                assertTrue(r.next()); assertTrue(r.getString(1).endsWith("/photo.jpg"));
            }
            try (var r = s.executeQuery("SELECT writer_names FROM movie_metadata WHERE movie_id=1")) {
                assertTrue(r.next()); assertEquals("[\"Writer A\",\"Writer B\"]", r.getString(1));
            }
            try (var r = s.executeQuery("SELECT json_extract(director_credits,'$[0].personId') FROM movie_metadata WHERE movie_id=1")) {
                assertTrue(r.next()); assertEquals(500, r.getInt(1));
            }
        }
    }

    @Test void changingTmdbIdentityInvalidatesOnlyItsDetails() throws Exception {
        Path file = catalog();
        try (var repository = new CompactCatalogRepository(file)) {
            repository.saveTitleVariants(1, List.of(new TitleVariant("Original", "ORIGINAL", "en", null)));
            repository.saveTmdbRating(1, 8.5, 100, 1, LocalDate.of(2026, 11, 23));
            repository.saveMetadata(1, List.of(), "en", List.of(), List.of(), List.of(), List.of());
            repository.saveWriters(1, List.of("Writer A"));
            repository.saveDirectorCredits(1, List.of(new DirectorCredit(500, "Director", null)));
            repository.saveExternalMatch(1, 8, "tt1234568", "Other", 1, "MATCHED");
            repository.commit();
        }
        try (var c = DriverManager.getConnection("jdbc:sqlite:" + file); var s = c.createStatement();
                var r = s.executeQuery("SELECT original_title,tmdb_rating,tmdb_rating_date,canonical_title FROM movie WHERE id=1")) {
            assertTrue(r.next()); assertNull(r.getString(1)); assertNull(r.getObject(2)); assertNull(r.getString(3));
            assertEquals("Example", r.getString(4));
        }
        try (var c = DriverManager.getConnection("jdbc:sqlite:" + file); var s = c.createStatement();
                var r = s.executeQuery("SELECT writer_names,director_credits FROM movie_metadata WHERE movie_id=1")) {
            assertTrue(r.next()); assertNull(r.getString(1)); assertNull(r.getString(2));
        }
    }

    @Test void invalidOrUnvotedScoresAreNotPersisted() throws Exception {
        Path file = catalog();
        try (var repository = new CompactCatalogRepository(file)) {
            LocalDate day = LocalDate.of(2026, 11, 23);
            assertThrows(IllegalArgumentException.class, () -> repository.saveTmdbRating(1, Double.NaN, 10, 0, day));
            assertThrows(IllegalArgumentException.class, () -> repository.saveTmdbRating(1, 11, 10, 0, day));
            repository.saveTmdbRating(1, 0, 0, 0, day);
            assertEquals(1, repository.matchedTmdbMoviesMissingRatings().size());
        }
    }
}
