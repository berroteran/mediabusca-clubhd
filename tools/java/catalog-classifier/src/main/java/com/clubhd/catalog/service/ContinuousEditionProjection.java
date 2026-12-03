package com.clubhd.catalog.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.util.*;

/** Four reviewed continuous editions, never a general acceptance rule for TV seasons. */
public final class ContinuousEditionProjection {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Map<String, JsonNode> EDITIONS = registry();

    private ContinuousEditionProjection() { }

    public static boolean isEditionCandidate(IdentityWorkStore.WorkItem item, JsonNode candidate) {
        return EDITIONS.containsKey(item.key()) && candidate.path("continuousEdition").isObject()
                && "IMDB_ONLY".equals(candidate.path("validation").asText())
                && "tvMiniSeries".equals(candidate.path("type").asText());
    }

    /** Stages evidence in the auxiliary candidate only. rawTv is copied without rewriting its fields. */
    public static ObjectNode candidate(IdentityWorkStore.WorkItem item, JsonNode rawTv, JsonNode proof) {
        JsonNode edition = EDITIONS.get(item.key());
        check(edition != null, "NOT_CURATED");
        ObjectNode candidate = JSON.createObjectNode();
        candidate.put("validation", "IMDB_ONLY").put("type", "tvMiniSeries")
                .put("imdbId", edition.path("imdbId").asText()).putNull("tmdbId")
                .put("title", item.title()).put("year", edition.path("year").asInt())
                .put("runtime", edition.path("runtimeMinutes").asInt()).put("overviewLanguage", "en");
        candidate.set("rawTv", rawTv.deepCopy());
        candidate.set("continuousEdition", proof.deepCopy());
        candidate.set("tvProjection", derive(item, candidate));
        return candidate;
    }

    /** Called again under the catalog write lock; staged projections are never trusted as raw data. */
    public static JsonNode validatedMetadata(IdentityWorkStore.WorkItem item, JsonNode candidate) {
        ObjectNode derived = derive(item, candidate);
        check(derived.equals(candidate.path("tvProjection")), "PROJECTION_CHANGED");
        return derived;
    }

    private static ObjectNode derive(IdentityWorkStore.WorkItem item, JsonNode candidate) {
        JsonNode edition = EDITIONS.get(item.key());
        check(edition != null && isEditionCandidate(item, candidate), "NOT_CURATED");
        JsonNode proof = candidate.path("continuousEdition"), tv = candidate.path("rawTv");
        String imdb = edition.path("imdbId").asText();
        check(item.movieId() != null && item.movieId() == edition.path("movieId").asLong(), "MOVIE_KEY_MISMATCH");
        check(item.oldTmdbId() == null && (item.oldImdbId() == null || imdb.equals(item.oldImdbId())), "EXISTING_ID_CONFLICT");
        check(imdb.equals(candidate.path("imdbId").asText()) && candidate.path("tmdbId").isNull(), "ID_MISMATCH");
        check(Objects.equals(item.year(), edition.path("year").asInt())
                && candidate.path("year").asInt() == edition.path("year").asInt(), "YEAR_MISMATCH");
        check(item.linkIds().equals(List.of(edition.path("linkId").asLong()))
                && item.urls().equals(List.of(edition.path("sourceUrl").asText())), "SOURCE_LINK_MISMATCH");
        check("VERIFIED_SAME_WORK_CONTINUOUS_EDITION".equals(proof.path("status").asText()), "UNREVIEWED_EDITION");
        check(item.fingerprint().equals(proof.path("workFingerprint").asText()), "STALE_EDITION_PROOF");
        check(strings(proof.path("sourceUrls")).equals(new LinkedHashSet<>(item.urls())), "PROOF_SOURCE_MISMATCH");
        check(edition.path("sourceBodySha256").asText().equals(proof.path("sourceBodySha256").asText()), "POST_EVIDENCE_MISMATCH");
        check(proof.path("runtimeMinutes").asInt() == edition.path("runtimeMinutes").asInt()
                && candidate.path("runtime").asInt() == edition.path("runtimeMinutes").asInt(), "EDITION_RUNTIME_MISMATCH");
        check(strings(proof.path("primaryUrls")).containsAll(strings(edition.path("primaryUrls"))), "PRIMARY_PROOF_MISSING");
        Set<String> imdbDirectors = strings(edition.path("imdbDirectorIds"));
        check(strings(proof.path("imdbDirectorIds")).equals(imdbDirectors), "IMDB_DIRECTOR_MISMATCH");
        check(tv.isObject() && tv.path("id").asInt() == edition.path("tmdbTvId").asInt()
                && imdb.equals(tv.path("external_ids").path("imdb_id").asText()), "TV_ID_BRIDGE_MISMATCH");
        check(tv.path("name").isTextual() && tv.path("original_name").isTextual()
                && !tv.has("title") && !tv.has("release_date")
                && (!tv.has("media_type") || "tv".equals(tv.path("media_type").asText())), "TV_NAMESPACE_REQUIRED");
        check(tv.path("first_air_date").asText().startsWith(edition.path("year").asText() + "-"), "TV_YEAR_MISMATCH");
        check(tv.path("genres").isArray() && tv.has("overview") && tv.has("poster_path"), "INCOMPLETE_TV_DETAILS");

        // Build a separate movie-presentation shape; this object is never a TMDB movie record.
        ObjectNode projection = JSON.createObjectNode();
        projection.put("sourceMediaType", "tv").put("tmdbTvId", edition.path("tmdbTvId").asInt())
                .put("title", tv.path("name").asText()).put("original_title", tv.path("original_name").asText())
                .put("runtime", edition.path("runtimeMinutes").asInt());
        for (String field : List.of("original_language", "genres", "overview", "poster_path"))
            projection.set(field, tv.path(field).deepCopy());
        ObjectNode credits = projection.putObject("credits");
        ArrayNode projectedCrew = credits.putArray("crew");
        List<JsonNode> crew = flattenedCrew(tv);
        Map<Integer, JsonNode> knownPeople = new LinkedHashMap<>();
        for (JsonNode person : crew) knownPeople.putIfAbsent(person.path("id").asInt(), person);
        for (JsonNode person : tv.path("created_by")) knownPeople.putIfAbsent(person.path("id").asInt(), person);
        Set<String> verified = new LinkedHashSet<>();
        Set<Integer> projectedDirectorIds = new HashSet<>();
        check(proof.path("directorPeople").isArray(), "DIRECTOR_PEOPLE_REQUIRED");
        for (JsonNode person : proof.path("directorPeople")) {
            int personId = person.path("id").asInt();
            String personImdb = person.path("imdb_id").asText();
            if (personImdb.isBlank() || "null".equals(personImdb)) {
                personImdb = nameCorroboratedDirector(proof, edition, person);
            }
            JsonNode credited = knownPeople.get(personId);
            check(imdbDirectors.contains(personImdb) && verified.add(personImdb)
                    && projectedDirectorIds.add(personId) && personId > 0 && credited != null
                    && person.path("name").isTextual() && !person.path("name").asText().isBlank()
                    && person.path("name").asText().equals(credited.path("name").asText()), "DIRECTOR_PERSON_BRIDGE_MISMATCH");
            ObjectNode director = person.deepCopy();
            director.put("job", "Director"); // IMDb official crew, not an inference from the TV creator role.
            projectedCrew.add(director);
        }
        check(verified.equals(imdbDirectors), "INCOMPLETE_VERIFIED_DIRECTORS");
        Set<String> imdbWriters = strings(edition.path("imdbWriterIds"));
        for (JsonNode member : crew) {
            if (!Set.of("Writer", "Screenplay", "Teleplay", "Co-Writer", "Scenario Writer").contains(member.path("job").asText())) continue;
            // The TV record can contain a person attached to the wrong IMDb name. Never copy that credit.
            for (JsonNode person : proof.path("writerPeople")) {
                if (person.path("id").asInt() == member.path("id").asInt()
                        && person.path("name").asText().equals(member.path("name").asText())
                        && imdbWriters.contains(person.path("imdb_id").asText())
                        && approvedWritingJob(proof, person, member.path("job").asText())) {
                    projectedCrew.add(member.deepCopy()); break;
                }
            }
        }
        JsonNode cast = tv.path("aggregate_credits").path("cast");
        if (!cast.isArray()) cast = tv.path("credits").path("cast");
        check(cast.isArray(), "TV_CAST_REQUIRED");
        ArrayNode projectedCast = credits.putArray("cast");
        Set<Integer> expectedCast = new HashSet<>(), verifiedCast = new HashSet<>();
        for (JsonNode expected : edition.path("cast")) expectedCast.add(expected.path("id").asInt());
        for (JsonNode member : cast) {
            if (!expectedCast.contains(member.path("id").asInt())) continue;
            check(castPersonVerified(edition, proof, member), "CAST_PERSON_BRIDGE_MISMATCH");
            check(verifiedCast.add(member.path("id").asInt()), "DUPLICATE_CAST_PERSON");
            ObjectNode actor = member.deepCopy();
            if (member.path("roles").isArray()) {
                Set<String> roles = new LinkedHashSet<>();
                for (JsonNode role : member.path("roles"))
                    if (!role.path("character").asText().isBlank()) roles.add(role.path("character").asText());
                actor.put("character", String.join(" / ", roles));
            }
            projectedCast.add(actor);
        }
        check(verifiedCast.equals(expectedCast), "INCOMPLETE_VERIFIED_CAST");
        // Only independently reviewed edition trailers, never arbitrary TV episode videos.
        ArrayNode videos = projection.putObject("videos").putArray("results");
        if (proof.path("trailerUrl").isTextual()) {
            String url = proof.path("trailerUrl").asText();
            check(url.equals(edition.path("trailerUrl").asText())
                    && strings(proof.path("primaryUrls")).contains(url), "UNREVIEWED_TRAILER");
            videos.addObject().put("site", "YouTube").put("key", url.substring(url.indexOf("?v=") + 3))
                    .put("type", "Trailer").put("official", true);
        }
        return projection;
    }

    private static boolean approvedWritingJob(JsonNode proof, JsonNode person, String job) {
        for (JsonNode credit : proof.path("writingCredits"))
            if (credit.path("tmdbPersonId").asInt() == person.path("id").asInt()
                    && credit.path("imdbPersonId").asText().equals(person.path("imdb_id").asText())
                    && credit.path("name").asText().equals(person.path("name").asText())
                    && job.equals(credit.path("job").asText())) return true;
        return false;
    }

    private static boolean castPersonVerified(JsonNode edition, JsonNode proof, JsonNode credit) {
        for (JsonNode expected : edition.path("cast")) {
            if (expected.path("id").asInt() != credit.path("id").asInt()) continue;
            if (!expected.path("name").asText().equals(credit.path("name").asText())) return false;
            for (JsonNode person : proof.path("castPeople")) {
                if (person.path("id").asInt() != credit.path("id").asInt()) continue;
                if (!expected.path("name").asText().equals(person.path("name").asText())) return false;
                String imdb = person.path("imdb_id").asText("");
                if (!imdb.isBlank()) return expected.path("imdbId").asText().equals(imdb);
                // A missing provider bridge may be corroborated; an explicit contradictory bridge may not.
                for (JsonNode corroboration : proof.path("castProofs")) {
                    if (corroboration.path("tmdbPersonId").asInt() == person.path("id").asInt()
                            && expected.path("imdbId").asText().equals(corroboration.path("imdbPersonId").asText())
                            && expected.path("name").asText().equals(corroboration.path("name").asText())
                            && "IMDB_PRIMARY_PERSON_AND_WORK_CREDIT".equals(corroboration.path("basis").asText())
                            && strings(corroboration.path("primaryUrls")).containsAll(Set.of(
                                    "https://www.imdb.com/title/" + edition.path("imdbId").asText() + "/fullcredits/",
                                    "https://www.imdb.com/name/" + expected.path("imdbId").asText() + "/"))) return true;
                }
            }
        }
        return false;
    }

    private static String nameCorroboratedDirector(JsonNode proof, JsonNode edition, JsonNode person) {
        String creditsUrl = "https://www.imdb.com/title/" + edition.path("imdbId").asText() + "/fullcredits/";
        for (JsonNode corroboration : proof.path("directorProofs")) {
            if (corroboration.path("tmdbPersonId").asInt() != person.path("id").asInt()) continue;
            String imdb = corroboration.path("imdbPersonId").asText(), name = person.path("name").asText();
            for (int i = 0; i < edition.path("imdbDirectorIds").size(); i++) {
                if (imdb.equals(edition.path("imdbDirectorIds").get(i).asText())
                        && name.equals(edition.path("imdbDirectorNames").get(i).asText())
                        && name.equals(corroboration.path("name").asText())
                        && "IMDB_CREW_AND_PRIMARY_NAME".equals(corroboration.path("basis").asText())
                        && strings(corroboration.path("primaryUrls")).contains(creditsUrl)) return imdb;
            }
        }
        throw new IllegalArgumentException("CONTINUOUS_EDITION_DIRECTOR_PRIMARY_CORROBORATION_REQUIRED");
    }

    private static List<JsonNode> flattenedCrew(JsonNode tv) {
        List<JsonNode> result = new ArrayList<>();
        for (JsonNode member : tv.path("credits").path("crew")) result.add(member);
        for (JsonNode member : tv.path("aggregate_credits").path("crew")) {
            for (JsonNode job : member.path("jobs")) {
                ObjectNode copy = member.deepCopy();
                copy.put("job", job.path("job").asText()); result.add(copy);
            }
        }
        return result;
    }

    private static Set<String> strings(JsonNode node) {
        check(node.isArray(), "EXPECTED_EVIDENCE_ARRAY");
        Set<String> values = new LinkedHashSet<>();
        for (JsonNode value : node) {
            check(value.isTextual() && !value.asText().isBlank(), "INVALID_EVIDENCE_VALUE");
            check(values.add(value.asText()), "DUPLICATE_EVIDENCE_VALUE");
        }
        return values;
    }

    private static Map<String, JsonNode> registry() {
        try (InputStream input = ContinuousEditionProjection.class.getResourceAsStream("/continuous-editions.json")) {
            if (input == null) throw new IOException("Missing curated continuous edition registry");
            Map<String, JsonNode> result = new LinkedHashMap<>();
            for (JsonNode edition : JSON.readTree(input)) {
                String key = edition.path("key").asText();
                if (result.putIfAbsent(key, edition) != null) throw new IOException("Duplicate curated key: " + key);
            }
            return Map.copyOf(result);
        } catch (IOException failure) { throw new ExceptionInInitializerError(failure); }
    }

    private static void check(boolean condition, String reason) {
        if (!condition) throw new IllegalArgumentException("CONTINUOUS_EDITION_" + reason);
    }
}
