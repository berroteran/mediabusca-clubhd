package com.clubhd.catalog.infrastructure;

import com.clubhd.catalog.domain.CatalogMovie;
import com.clubhd.catalog.domain.MovieTitle;
import com.clubhd.catalog.service.HtmlExporter;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class JellyfinAvailabilityTest {
    @Test
    void matchesEachLinkResolutionAcrossCategoriesAndExports(@TempDir Path directory) throws Exception {
        try (var repository = new SqliteCatalogRepository(directory.resolve("catalog.db"))) {
            long movie = repository.upsertMovie(new MovieTitle("Example", "2000", 2000));
            for (String quality : List.of("720p", "1080p", "1080i", "2160p", "SD", "BDRip")) {
                repository.upsertSourceLink(movie, "https://club-hd.com/threads/example-" + quality,
                        "Example (2000) " + quality + " Director's Cut Live at Home");
            }
            repository.saveExternalMatch(movie, 100, "tt123", "Example", 1.0, "MATCHED");
            repository.saveMetadata(movie, List.of("US"), "en", List.of("Drama"), List.of(), List.of("Director"), List.of());
            int category = repository.ensureCategory("OBRAS_CUMBRE_DE_SUS_DIRECTORES", "Obras cumbre de sus directores", 1);
            repository.assign(movie, category, "EDITORIAL", "manual", null, 1.0);
            repository.saveCollection(movie, 10, "Examples");
            repository.replaceCollectionMembers(10, List.of(new SqliteCatalogRepository.CollectionMemberInput(100, "Example", 2000)), null);

            sync(repository, List.of("1080p"));
            assertOnly(repository.movies(), "1080p");
            assertOnly(repository.categoriesWithMovies().getFirst().movies(), "1080p");
            assertOnly(repository.directorCutMovies(), "1080p");
            assertOnly(repository.concertMovies(), "1080p");
            assertOnly(repository.directorGroupsForCategory("OBRAS_CUMBRE_DE_SUS_DIRECTORES").getFirst().movies(), "1080p");
            // The collection selects the first (720p) link. Another resolution must not mark it.
            assertFalse(repository.collectionsWithMovies().getFirst().members().getFirst().availableMovie().jellyfinAvailable());

            Path html = directory.resolve("catalog.html");
            new HtmlExporter().export(html, repository);
            String text = Files.readString(html);
            String json = text.substring(text.indexOf("const categories=") + "const categories=".length());
            try (var parser = new ObjectMapper().createParser(json)) {
                JsonNode categories = new ObjectMapper().readTree(parser);
                assertEquals(1, categories.get(0).get("movies").findValues("jellyfinAvailable").stream().filter(value -> value.asBoolean()).count());
                assertTrue(text.contains("Esta resolución está disponible en mi Biblioteca"));
            }

            // Resync replaces all old resolutions, including those no longer present.
            sync(repository, List.of("720p", "2160p / 4K"));
            assertOnly(repository.movies(), "720p", "2160p / 4K");
            assertTrue(repository.collectionsWithMovies().getFirst().members().getFirst().availableMovie().jellyfinAvailable());
            sync(repository, List.of());
            assertOnly(repository.movies());
        }
    }

    private static void sync(SqliteCatalogRepository repository, List<String> qualities) throws Exception {
        repository.replaceJellyfinLibrary("library", List.of(new SqliteCatalogRepository.JellyfinMovieInput(
                "item", "Example", 2000, 100, "tt123", "/movies/example.mkv", qualities)));
        repository.matchJellyfinByImdb("library");
    }

    private static void assertOnly(List<CatalogMovie> movies, String... expected) {
        assertEquals(6, movies.size());
        assertEquals(List.of(expected).stream().sorted().toList(), movies.stream().filter(CatalogMovie::jellyfinAvailable)
                .map(CatalogMovie::linkQuality).sorted().toList());
    }
}
