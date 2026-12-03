package com.clubhd.catalog.service;

import com.clubhd.catalog.domain.MovieTitle;
import com.clubhd.catalog.infrastructure.SqliteCatalogRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.jsoup.Jsoup;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class EditorialCollectionImporterTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void retainsMissingMembersAndSourceAndDoesNotDuplicateRepeatedImports(@TempDir Path directory) throws Exception {
        try (var repository = new SqliteCatalogRepository(directory.resolve("catalog.db"))) {
            Path snapshot = snapshot(directory);
            var importer = new EditorialCollectionImporter();
            assertEquals(1, importer.importFile(snapshot, repository));
            assertEquals(1, importer.importFile(snapshot, repository));
            var collections = repository.editorialCollections();
            assertEquals(1, collections.size());
            assertEquals("AFI", collections.getFirst().sourceLabel());
            assertEquals(2, collections.getFirst().members().size());
            assertEquals(11, collections.getFirst().members().get(1).tmdbId());
            assertTrue(repository.movies().isEmpty(), "Editorial selections must not create inventory movies");
        }
    }

    @Test
    void rejectsUnreviewedOrIncompleteSnapshotsBeforeReplacingExistingData(@TempDir Path directory) throws Exception {
        try (var repository = new SqliteCatalogRepository(directory.resolve("catalog.db"))) {
            Path snapshot = snapshot(directory);
            var importer = new EditorialCollectionImporter();
            importer.importFile(snapshot, repository);
            ObjectNode root = (ObjectNode) mapper.readTree(snapshot.toFile());
            ((ObjectNode) root.path("collections").get(0)).put("name", "Unexpected replacement");
            ((ObjectNode) root.path("collections").get(0).path("members").get(1)).remove("tmdbId");
            mapper.writeValue(snapshot.toFile(), root);
            assertThrows(IllegalArgumentException.class, () -> importer.importFile(snapshot, repository));
            assertEquals("AFI 100", repository.editorialCollections().getFirst().name());
            snapshot(directory);
            root = (ObjectNode) mapper.readTree(snapshot.toFile());
            ((ObjectNode) root.path("collections").get(0).path("members").get(1)).put("identityMethod", "LOCAL_UNCHECKED");
            mapper.writeValue(snapshot.toFile(), root);
            assertThrows(IllegalArgumentException.class, () -> importer.importFile(snapshot, repository));
            assertEquals(2, repository.editorialCollections().getFirst().members().size());
        }
    }

    @Test
    void exportsRanksSourcesAndMissingTitlesWhilePreservingExistingAvailability(@TempDir Path directory) throws Exception {
        try (var repository = new SqliteCatalogRepository(directory.resolve("catalog.db"))) {
            long movie = repository.upsertMovie(new MovieTitle("Known", "2000", 2000));
            repository.upsertSourceLink(movie, "https://club-hd.com/threads/known-1080", "Known (2000) 1080p");
            repository.upsertSourceLink(movie, "https://club-hd.com/threads/known-4k", "Known (2000) 2160p");
            repository.saveExternalMatch(movie, 10, "tt10", "Known", 1.0, "MATCHED");
            Path baseline = directory.resolve("baseline.html");
            new HtmlExporter().export(baseline, repository);
            String html = Files.readString(baseline);
            JsonNode original = categories(html);
            String originalJson = mapper.writeValueAsString(original);
            ((ObjectNode) original.get(0).path("movies").get(1)).put("jellyfinAvailable", true);
            html = html.replace(originalJson, mapper.writeValueAsString(original));
            assertNotEquals(originalJson, mapper.writeValueAsString(original));
            Files.writeString(baseline, html);

            new EditorialCollectionImporter().importFile(snapshot(directory), repository);
            Path output = directory.resolve("catalog.html");
            new HtmlExporter().export(output, repository, baseline);
            JsonNode result = categories(Files.readString(output));
            assertEquals(original.get(0), result.get(0), "The original inventory and badges must remain unchanged");
            JsonNode collection = null;
            for (JsonNode category : result) {
                if (category.path("code").asText().equals("COLLECTIONS")) collection = category.path("collections").get(0);
            }
            assertNotNull(collection);
            assertEquals("AFI", collection.path("sourceLabel").asText());
            assertEquals("2007", collection.path("edition").asText());
            assertTrue(collection.path("movies").get(0).path("url").asText().endsWith("known-4k"));
            assertTrue(collection.path("movies").get(0).path("jellyfinAvailable").asBoolean());
            assertFalse(collection.path("movies").get(0).path("missing").asBoolean());
            assertEquals("#1", collection.path("movies").get(0).path("selectionLabel").asText());
            assertTrue(collection.path("movies").get(1).path("missing").asBoolean());
            assertTrue(collection.path("movies").get(1).path("title").asText().startsWith("Absent"));
            var document = Jsoup.parse(Files.readString(output));
            assertTrue(document.select("style").stream().anyMatch(style -> style.data().contains(".collection-source")));
            assertTrue(document.select("script").last().data().contains("Fuente: "));
            // Exporting against an already augmented baseline replaces the same keys.
            new HtmlExporter().export(baseline, repository, output);
            assertEquals(result, categories(Files.readString(baseline)));
        }
    }

    private JsonNode categories(String html) throws Exception {
        String marker = "const categories=";
        try (var parser = mapper.createParser(html.substring(html.indexOf(marker) + marker.length()))) {
            return mapper.readTree(parser);
        }
    }

    private Path snapshot(Path directory) throws Exception {
        Path snapshot = directory.resolve("snapshot.json");
        Files.writeString(snapshot, """
                {"cutoffYear":2026,"capturedAt":"2026-11-28T12:00:00Z","collections":[{
                 "key":"afi-100-2007","name":"AFI 100","sourceLabel":"AFI","sourceUrl":"https://www.afi.com/list/","edition":"2007",
                 "members":[
                  {"position":1,"title":"Known","releaseYear":2000,"selectionYear":2007,"tmdbId":10,"imdbId":"tt10","identityMethod":"LOCAL_EXACT_ALIAS_YEAR","sourceUrl":"https://www.afi.com/list/"},
                  {"position":2,"title":"Absent","releaseYear":2001,"selectionYear":2007,"tmdbId":11,"identityMethod":"TMDB_EXACT_TITLE_YEAR","sourceUrl":"https://www.afi.com/list/"}
                 ]}]}
                """);
        return snapshot;
    }
}
