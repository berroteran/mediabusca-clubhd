package com.clubhd.catalog.service;

import com.clubhd.catalog.domain.MovieTitle;
import com.clubhd.catalog.infrastructure.SqliteCatalogRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CollectionBaselineReconciliationTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void repairsOnlySelectedSagaAndPreservesBaselineAvailabilityAndMarkup(@TempDir Path directory) throws Exception {
        try (var repository = new SqliteCatalogRepository(directory.resolve("catalog.db"))) {
            long first = movie(repository, "2001: A Space Odyssey", 1968, "2001");
            long sequel = movie(repository, "2010: The Year We Make Contact", 1984, "2010");
            long other = movie(repository, "Other", 2000, "other");
            repository.saveExternalMatch(first, 62, "tt0062622", "2001", 1.0, "MATCHED");
            repository.saveCollection(first, 4438, "The Space Odyssey Series");
            repository.saveCollection(other, 9000, "Other Collection");
            repository.replaceCollectionMembers(4438, List.of(
                    new SqliteCatalogRepository.CollectionMemberInput(62, "2001: A Space Odyssey", 1968),
                    new SqliteCatalogRepository.CollectionMemberInput(4437, "2010", 1984),
                    new SqliteCatalogRepository.CollectionMemberInput(99999, "Absent", 2020)), null);
            repository.replaceCollectionMembers(9000, List.of(
                    new SqliteCatalogRepository.CollectionMemberInput(9001, "Other", 2000)), null);
            Path baseline = directory.resolve("baseline.html");
            var exporter = new HtmlExporter();
            exporter.export(baseline, repository);
            String html = Files.readString(baseline);
            JsonNode original = categories(html);
            ObjectNode inventoryMovie = (ObjectNode) original.get(0).path("movies").get(1);
            assertEquals("2010: The Year We Make Contact (1984)", inventoryMovie.path("title").asText());
            inventoryMovie.put("jellyfinAvailable", true);
            html = replaceCategories(html, original) + "<!-- Preserve the existing presentation -->";
            Files.writeString(baseline, html);

            // The identities were resolved after the baseline was exported; Jellyfin was not refreshed.
            repository.saveExternalMatch(sequel, 4437, "tt0086837", "2010", 1.0, "MATCHED");
            repository.saveExternalMatch(other, 9001, "tt9001", "Other", 1.0, "MATCHED");
            Path output = directory.resolve("reconciled.html");
            exporter.export(output, repository, baseline, 4438);
            String actualHtml = Files.readString(output);
            JsonNode actual = categories(actualHtml);
            JsonNode expected = original.deepCopy();
            ObjectNode expectedSequel = (ObjectNode) collection(expected, 4438).path("movies").get(1);
            expectedSequel.setAll(inventoryMovie);
            expectedSequel.put("title", "2010 (1984)");
            expectedSequel.put("missing", false);
            assertEquals(expected, actual, "Only the stale sequel entry may change");
            assertEquals(replaceCategories(html, expected), actualHtml, "Markup outside JSON must remain byte-identical");
            assertEquals(html, Files.readString(baseline));
            JsonNode repaired = collection(actual, 4438).path("movies").get(1);
            assertTrue(repaired.path("jellyfinAvailable").asBoolean());
            assertEquals("720p", repaired.path("linkQuality").asText());
            assertEquals("https://club-hd.com/threads/2010", repaired.path("url").asText());
            assertTrue(collection(actual, 4438).path("movies").get(2).path("missing").asBoolean());
            assertEquals(collection(original, 9000), collection(actual, 9000));

            Path repeated = directory.resolve("repeated.html");
            exporter.export(repeated, repository, output, 4438);
            assertEquals(actualHtml, Files.readString(repeated), "Reconciliation must be idempotent");
            Path defaultOutput = directory.resolve("default.html");
            exporter.export(defaultOutput, repository, baseline);
            assertEquals(original, categories(Files.readString(defaultOutput)), "Default baseline exports retain their existing contract");
        }
    }

    @Test
    void rejectsReconciliationWithoutBaselineOrPositiveId(@TempDir Path directory) throws Exception {
        try (var repository = new SqliteCatalogRepository(directory.resolve("catalog.db"))) {
            Path output = directory.resolve("output.html");
            assertThrows(IllegalArgumentException.class, () -> new HtmlExporter().export(output, repository, null, 4438));
            assertThrows(IllegalArgumentException.class, () -> new HtmlExporter().export(output, repository, directory.resolve("absent.html"), 0));
            assertFalse(Files.exists(output));
        }
    }

    @Test
    void rejectsUnknownCollectionWithoutWritingOutput(@TempDir Path directory) throws Exception {
        try (var repository = new SqliteCatalogRepository(directory.resolve("catalog.db"))) {
            Path baseline = directory.resolve("baseline.html"), output = directory.resolve("output.html");
            new HtmlExporter().export(baseline, repository);
            assertThrows(IllegalArgumentException.class, () -> new HtmlExporter().export(output, repository, baseline, 4438));
            assertFalse(Files.exists(output));
        }
    }

    private long movie(SqliteCatalogRepository repository, String title, int year, String slug) throws Exception {
        long id = repository.upsertMovie(new MovieTitle(title, String.valueOf(year), year));
        repository.upsertSourceLink(id, "https://club-hd.com/threads/" + slug, title + " (" + year + ") 720p");
        return id;
    }

    private JsonNode categories(String html) throws Exception {
        try (var parser = mapper.createParser(html.substring(html.indexOf("const categories=") + "const categories=".length()))) {
            return mapper.readTree(parser);
        }
    }

    private String replaceCategories(String html, JsonNode categories) throws Exception {
        int start = html.indexOf("const categories=") + "const categories=".length();
        int end;
        try (var parser = mapper.createParser(html.substring(start))) {
            mapper.readTree(parser);
            end = start + Math.toIntExact(parser.currentLocation().getCharOffset());
        }
        return html.substring(0, start) + mapper.writeValueAsString(categories).replace("</", "<\\/") + html.substring(end);
    }

    private JsonNode collection(JsonNode categories, int id) {
        for (JsonNode category : categories) {
            for (JsonNode collection : category.path("collections")) {
                if (collection.path("sourceUrl").asText().equals("https://www.themoviedb.org/collection/" + id)) return collection;
            }
        }
        throw new AssertionError("Collection not found: " + id);
    }
}
