package com.clubhd.catalog.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ContinuousEditionProjectionTest {
    static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void projectsOnlyFourCuratedWorksWithoutChangingTvRawOrInventingMovieIds() throws Exception {
        for (String key : List.of("movie:2150", "movie:2151", "movie:3898", "movie:419")) {
            var item = item(key);
            ObjectNode raw = raw(item), before = raw.deepCopy();
            ObjectNode candidate = ContinuousEditionProjection.candidate(item, raw, proof(item));
            JsonNode metadata = ContinuousEditionProjection.validatedMetadata(item, candidate);
            assertEquals(before, raw);
            assertEquals(before, candidate.path("rawTv"));
            assertEquals("tvMiniSeries", candidate.path("type").asText());
            assertTrue(candidate.path("tmdbId").isNull());
            assertFalse(metadata.has("id"));
            assertFalse(metadata.has("vote_average"));
            assertEquals("Original TV title", metadata.path("original_title").asText());
            assertEquals("Character", metadata.path("credits").path("cast").get(0).path("character").asText());
            assertEquals(edition(key).path("imdbDirectorIds").size(), DirectingCredits.fromCrew(metadata.path("credits").path("crew")).size());
        }
    }

    @Test
    void rejectsChangedProofsAndTvMovieNamespaceConfusion() throws Exception {
        var item = item("movie:2150");
        for (String field : List.of("workFingerprint", "sourceBodySha256")) {
            ObjectNode proof = proof(item); proof.put(field, "changed");
            assertThrows(IllegalArgumentException.class, () -> ContinuousEditionProjection.candidate(item, raw(item), proof));
        }
        ObjectNode wrongRuntime = proof(item); wrongRuntime.put("runtimeMinutes", 15);
        assertThrows(IllegalArgumentException.class, () -> ContinuousEditionProjection.candidate(item, raw(item), wrongRuntime));
        ObjectNode wrongSource = proof(item); wrongSource.putArray("sourceUrls").add("https://club-hd.com/threads/another.999/");
        assertThrows(IllegalArgumentException.class, () -> ContinuousEditionProjection.candidate(item, raw(item), wrongSource));
        ObjectNode movie = raw(item); movie.put("title", "Numeric movie ID collision");
        assertThrows(IllegalArgumentException.class, () -> ContinuousEditionProjection.candidate(item, movie, proof(item)));
        ObjectNode wrongId = raw(item); wrongId.put("id", 77184);
        assertThrows(IllegalArgumentException.class, () -> ContinuousEditionProjection.candidate(item, wrongId, proof(item)));
        ObjectNode candidate = ContinuousEditionProjection.candidate(item, raw(item), proof(item));
        ((ObjectNode) candidate.path("tvProjection")).put("overview", "tampered");
        assertThrows(IllegalArgumentException.class, () -> ContinuousEditionProjection.validatedMetadata(item, candidate));
    }

    @Test
    void requiresPrimaryCorroborationWhenDirectorPersonHasNoImdbIdAndRejectsAnExplicitConflict() throws Exception {
        var item = item("movie:419");
        ObjectNode proof = proof(item);
        ((ObjectNode) proof.path("directorPeople").get(0)).putNull("imdb_id");
        assertThrows(IllegalArgumentException.class, () -> ContinuousEditionProjection.candidate(item, raw(item), proof));
        proof.putArray("directorProofs").addObject().put("imdbPersonId", "nm8714941").put("tmdbPersonId", 1001)
                .put("name", "Keith Pakiz").put("basis", "IMDB_CREW_AND_PRIMARY_NAME")
                .putArray("primaryUrls").add("https://www.imdb.com/title/tt11639062/fullcredits/");
        assertDoesNotThrow(() -> ContinuousEditionProjection.candidate(item, raw(item), proof));
        ((ObjectNode) proof.path("directorPeople").get(0)).put("imdb_id", "nm0000001");
        assertThrows(IllegalArgumentException.class, () -> ContinuousEditionProjection.candidate(item, raw(item), proof));
    }

    @Test
    void copiesOnlyWritingCreditsWithTheCorrectOfficialImdbPersonBridge() throws Exception {
        var item = item("movie:2151");
        ObjectNode raw = raw(item), proof = proof(item);
        ArrayNode crew = (ArrayNode) raw.path("aggregate_credits").path("crew");
        addCrew(crew, 2001, "Heath Corson", "Writer");
        addCrew(crew, 2002, "Kenneth Peters", "Writer");
        addCrew(crew, 2003, "Source novelist", "Novel");
        proof.putArray("writerPeople").addObject().put("id", 2001).put("name", "Heath Corson").put("imdb_id", "nm1236620");
        ((ArrayNode) proof.path("writerPeople")).addObject().put("id", 2002).put("name", "Kenneth Peters").put("imdb_id", "nm0229971");
        ((ArrayNode) proof.path("writerPeople")).addObject().put("id", 2003).put("name", "Source novelist").put("imdb_id", "nm1582614");
        JsonNode metadata = ContinuousEditionProjection.candidate(item, raw, proof).path("tvProjection");
        assertEquals(List.of(), WritingCredits.names(metadata.path("credits").path("crew")));
        proof.putArray("writingCredits").addObject().put("tmdbPersonId", 2001).put("imdbPersonId", "nm1236620")
                .put("name", "Heath Corson").put("job", "Writer");
        metadata = ContinuousEditionProjection.candidate(item, raw, proof).path("tvProjection");
        assertEquals(List.of("Heath Corson"), WritingCredits.names(metadata.path("credits").path("crew")));
    }

    @Test
    void missingCastBridgeRequiresPrimaryPersonAndWorkEvidenceInsteadOfOverwritingRaw() throws Exception {
        var item = item("movie:2151");
        ObjectNode proof = proof(item);
        ObjectNode steve = (ObjectNode) proof.path("castPeople").get(0);
        steve.putNull("imdb_id");
        assertThrows(IllegalArgumentException.class, () -> ContinuousEditionProjection.candidate(item, raw(item), proof));
        proof.putArray("castProofs").addObject().put("tmdbPersonId", 1542390).put("imdbPersonId", "nm1091994")
                .put("name", "Steve Downes").put("basis", "IMDB_PRIMARY_PERSON_AND_WORK_CREDIT")
                .putArray("primaryUrls").add("https://www.imdb.com/title/tt4856322/fullcredits/")
                .add("https://www.imdb.com/name/nm1091994/");
        assertDoesNotThrow(() -> ContinuousEditionProjection.candidate(item, raw(item), proof));
        assertTrue(steve.path("imdb_id").isNull());
        steve.put("imdb_id", "nm0000001");
        assertThrows(IllegalArgumentException.class, () -> ContinuousEditionProjection.candidate(item, raw(item), proof));
    }

    @Test
    void unlistedSeasonCannotBecomeAnEditionByClaimingItIsVerified() throws Exception {
        var original = item("movie:2150");
        var unrelated = new IdentityWorkStore.WorkItem("movie:999", 999L, original.title(), original.year(),
                original.linkIds(), original.urls(), null, null, original.fingerprint(), "IMDB_ONLY", null,
                original.sourceTitles(), original.sourceYears());
        assertThrows(IllegalArgumentException.class, () -> ContinuousEditionProjection.candidate(unrelated, raw(original), proof(original)));
    }

    static JsonNode edition(String key) throws Exception {
        try (var input = ContinuousEditionProjectionTest.class.getResourceAsStream("/continuous-editions.json")) {
            for (JsonNode edition : JSON.readTree(input)) if (key.equals(edition.path("key").asText())) return edition;
        }
        throw new IllegalArgumentException(key);
    }

    static IdentityWorkStore.WorkItem item(String key) throws Exception {
        JsonNode e = edition(key);
        return new IdentityWorkStore.WorkItem(key, e.path("movieId").asLong(), "Inventory title", e.path("year").asInt(),
                List.of(e.path("linkId").asLong()), List.of(e.path("sourceUrl").asText()), null, null,
                "fixture-fingerprint", "IMDB_ONLY", null, List.of("Inventory title"), List.of(e.path("year").asInt()));
    }

    static ObjectNode proof(IdentityWorkStore.WorkItem item) throws Exception {
        JsonNode e = edition(item.key());
        ObjectNode proof = JSON.createObjectNode().put("status", "VERIFIED_SAME_WORK_CONTINUOUS_EDITION")
                .put("workFingerprint", item.fingerprint()).put("runtimeMinutes", e.path("runtimeMinutes").asInt())
                .put("sourceBodySha256", e.path("sourceBodySha256").asText());
        proof.set("sourceUrls", JSON.valueToTree(item.urls()));
        proof.set("primaryUrls", e.path("primaryUrls").deepCopy());
        proof.set("imdbDirectorIds", e.path("imdbDirectorIds").deepCopy());
        ArrayNode people = proof.putArray("directorPeople");
        for (int i = 0; i < e.path("imdbDirectorIds").size(); i++)
            people.addObject().put("id", 1001 + i).put("name", e.path("imdbDirectorNames").get(i).asText())
                    .put("imdb_id", e.path("imdbDirectorIds").get(i).asText()).put("profile_path", "/director.jpg");
        ArrayNode castPeople = proof.putArray("castPeople");
        for (JsonNode actor : e.path("cast"))
            castPeople.addObject().put("id", actor.path("id").asInt()).put("name", actor.path("name").asText())
                    .put("imdb_id", actor.path("imdbId").asText());
        return proof;
    }

    static ObjectNode raw(IdentityWorkStore.WorkItem item) throws Exception {
        JsonNode e = edition(item.key());
        ObjectNode raw = JSON.createObjectNode().put("id", e.path("tmdbTvId").asInt()).put("name", "TV title")
                .put("original_name", "Original TV title").put("first_air_date", e.path("year").asText() + "-01-01")
                .put("original_language", "en").put("overview", "Verified work overview").put("poster_path", "/tv.jpg")
                .put("vote_average", 9.9).put("vote_count", 1000);
        raw.putObject("external_ids").put("imdb_id", e.path("imdbId").asText());
        raw.putArray("genres").addObject().put("id", 10765).put("name", "Sci-Fi & Fantasy");
        ObjectNode aggregate = raw.putObject("aggregate_credits");
        ArrayNode cast = aggregate.putArray("cast");
        int order = 0;
        for (JsonNode actor : e.path("cast"))
            cast.addObject().put("id", actor.path("id").asInt()).put("name", actor.path("name").asText()).put("order", order++)
                    .putArray("roles").addObject().put("character", "Character");
        ArrayNode crew = aggregate.putArray("crew");
        for (int i = 0; i < e.path("imdbDirectorIds").size(); i++)
            addCrew(crew, 1001 + i, e.path("imdbDirectorNames").get(i).asText(), "Series Director");
        return raw;
    }

    private static void addCrew(ArrayNode crew, int id, String name, String job) {
        crew.addObject().put("id", id).put("name", name).putArray("jobs").addObject().put("job", job);
    }
}
