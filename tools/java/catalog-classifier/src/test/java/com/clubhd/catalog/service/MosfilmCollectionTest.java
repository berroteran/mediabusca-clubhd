package com.clubhd.catalog.service;

import com.clubhd.catalog.domain.MovieTitle;
import com.clubhd.catalog.infrastructure.SqliteCatalogRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class MosfilmCollectionTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void preservesAllResolutionsAndDistinguishesUnidentifiedFromMissing(@TempDir Path directory) throws Exception {
        try (var repository = new SqliteCatalogRepository(directory.resolve("catalog.db"))) {
            long movie = repository.upsertMovie(new MovieTitle("Known", "2000", 2000));
            repository.upsertSourceLink(movie, "https://club-hd.com/threads/known-1080", "Known (2000) 1080p Latino");
            repository.upsertSourceLink(movie, "https://club-hd.com/threads/known-4k", "Known (2000) 2160p Inglés");
            repository.saveExternalMatch(movie, 10, "tt10", "Known", 1.0, "MATCHED");
            repository.replaceJellyfinLibrary("library", List.of(new SqliteCatalogRepository.JellyfinMovieInput(
                    "movie", "Known", 2000, 10, "tt10", "/movie.mkv", List.of("1080p"))));
            repository.matchJellyfinByImdb("library");
            Path baseline = directory.resolve("baseline.html");
            new HtmlExporter().export(baseline, repository);
            JsonNode original = categories(Files.readString(baseline));
            Path snapshot = directory.resolve("mosfilm.json");
            Files.writeString(snapshot, snapshot());
            var importer = new EditorialCollectionImporter();
            importer.importFile(snapshot, repository);
            importer.importFile(snapshot, repository);
            var stored = repository.editorialCollections().getFirst();
            assertEquals("CATALOG", stored.kind());
            assertEquals(1, stored.pendingMembers().size());
            Path output = directory.resolve("output.html");
            new HtmlExporter().export(output, repository, baseline);
            JsonNode result = categories(Files.readString(output));
            assertEquals(original.get(0), result.get(0));
            JsonNode collection = null;
            for (JsonNode category : result) if (category.path("code").asText().equals("COLLECTIONS")) collection = category.path("collections").get(0);
            assertNotNull(collection);
            assertEquals("Mosfilm", collection.path("sourceLabel").asText());
            JsonNode identified = collection.path("movies").get(0), pending = collection.path("movies").get(1);
            assertEquals(2, identified.path("links").size());
            assertTrue(identified.path("links").get(0).path("jellyfinAvailable").asBoolean());
            assertFalse(identified.path("links").get(1).path("jellyfinAvailable").asBoolean());
            assertFalse(identified.has("selectionLabel"), "A catalog snapshot is not an award year");
            assertTrue(pending.path("identityPending").asBoolean());
            assertFalse(pending.has("tmdbId"));
            assertFalse(pending.path("jellyfinAvailable").asBoolean());
            assertEquals("https://www.mosfilm.ru/cinema/films/unidentified/", pending.path("memberSourceUrl").asText());
            assertEquals(2, repository.movies().size(), "No inventory movie may be created for a pending member");
            // Replacing the selection clears stale pending identities.
            String resolved = snapshot().replace("\"pendingMembers\":[{\"position\":2,\"title\":\"Unknown\",\"releaseYear\":1960,\"identityMethod\":\"OFFICIAL_SOURCE_UNRESOLVED\",\"reason\":\"No verified match\",\"sourceUrl\":\"https://www.mosfilm.ru/cinema/films/unidentified/\"}]", "\"pendingMembers\":[]");
            Files.writeString(snapshot, resolved);
            importer.importFile(snapshot, repository);
            assertTrue(repository.editorialCollections().getFirst().pendingMembers().isEmpty());
        }
    }

    @Test
    void migratesThePreviousEditorialSchemaWithoutChangingItsKind(@TempDir Path directory) throws Exception {
        Path database = directory.resolve("old.db");
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + database);
             var statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TABLE editorial_collection(collection_key TEXT PRIMARY KEY,display_name TEXT NOT NULL,
                    source_label TEXT NOT NULL,source_url TEXT NOT NULL,edition TEXT NOT NULL,captured_at TEXT NOT NULL)
                    """);
            statement.execute("INSERT INTO editorial_collection VALUES('afi-100-2007','AFI 100','AFI','https://www.afi.com/','2007','2026-11-28T12:00:00Z')");
        }
        try (var repository = new SqliteCatalogRepository(database)) {
            assertEquals("RANKED", repository.editorialCollections().getFirst().kind());
            assertTrue(repository.editorialCollections().getFirst().pendingMembers().isEmpty());
        }
    }

    @Test
    void keepsUncertainFormatsSeparateFromTheFilmCount(@TempDir Path directory) throws Exception {
        try (var repository = new SqliteCatalogRepository(directory.resolve("catalog.db"))) {
            ObjectNode root = (ObjectNode) mapper.readTree(snapshot());
            ArrayNode pending = (ArrayNode) root.path("collections").get(0).path("pendingMembers");
            ObjectNode format = pending.addObject();
            format.put("position", 3).put("title", "Format unclear").put("releaseYear", 1961)
                    .put("identityMethod", "OFFICIAL_SOURCE_UNRESOLVED").put("reviewKind", "FORMAT")
                    .put("reason", "Movie and TV identities conflict").put("sourceUrl", "https://www.mosfilm.ru/cinema/films/unclear/");
            Path input = directory.resolve("snapshot.json"); mapper.writeValue(input.toFile(), root);
            new EditorialCollectionImporter().importFile(input, repository);
            Path output = directory.resolve("catalog.html"); new HtmlExporter().export(output, repository);
            JsonNode data = categories(Files.readString(output)), collection = null;
            for (JsonNode category : data) if (category.path("code").asText().equals("COLLECTIONS")) collection = category.path("collections").get(0);
            assertNotNull(collection);
            assertEquals(2, collection.path("movies").size());
            assertEquals(1, collection.path("formatReview").size());
            assertEquals("Format unclear (1961)", collection.path("formatReview").get(0).path("title").asText());
            assertEquals(2, repository.editorialCollections().getFirst().pendingMembers().size());
        }
    }

    private JsonNode categories(String html) throws Exception {
        String marker = "const categories=";
        try (var parser = mapper.createParser(html.substring(html.indexOf(marker) + marker.length()))) {
            return mapper.readTree(parser);
        }
    }

    private String snapshot() {
        return """
                {"cutoffYear":2026,"capturedAt":"2026-11-28T12:00:00Z","collections":[{
                "key":"mosfilm-catalog-2026","kind":"CATALOG","name":"Mosfilm","sourceLabel":"Mosfilm","sourceUrl":"https://www.mosfilm.ru/cinema/films/","edition":"Catálogo 2026",
                "members":[{"position":1,"title":"Known","releaseYear":2000,"selectionYear":2026,"tmdbId":10,"identityMethod":"REVIEWED_OFFICIAL_DIRECTOR","sourceUrl":"https://www.mosfilm.ru/cinema/films/known/"}],
                "pendingMembers":[{"position":2,"title":"Unknown","releaseYear":1960,"identityMethod":"OFFICIAL_SOURCE_UNRESOLVED","reason":"No verified match","sourceUrl":"https://www.mosfilm.ru/cinema/films/unidentified/"}]}]}
                """;
    }
}
