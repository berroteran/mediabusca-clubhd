package com.clubhd.catalog.identity;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class IdentityClientsTest {
    @TempDir Path temporary;
    private static final String BASE = "https://api.themoviedb.org/3";
    private static final String DETAILS = "?language=en-US&append_to_response=credits,external_ids,alternative_titles,translations,release_dates";

    @Test void findValidatesTheExternalIdentifierAndPreservesOriginalUnicode() throws Exception {
        fixture("/find/tt4768764?external_source=imdb_id&language=en-US", 200,
                "{\"movie_results\":[{\"id\":346646}],\"tv_results\":[]}");
        fixture("/movie/346646" + DETAILS, 200, details(346646, "tt4768764", "Veteran", "베테랑", 2015));
        var result = client().byImdb("tt4768764");
        assertTrue(result.complete());
        assertNull(result.error());
        assertEquals("tt4768764", result.movies().getFirst().imdbId());
        assertTrue(result.movies().getFirst().titles().contains("베테랑"));
        assertEquals(List.of(2015), result.movies().getFirst().years());
        assertEquals(List.of("Director Test"), result.movies().getFirst().directors());
        assertEquals(List.of("Actor One", "Actor Two"), result.movies().getFirst().actors());
        assertEquals(2, result.movies().getFirst().evidence().size());
    }

    @Test void findRejectsAConflictingIdentifierAndKeepsTvApartFromMovies() throws Exception {
        fixture("/find/tt100?external_source=imdb_id&language=en-US", 200,
                "{\"movie_results\":[{\"id\":10}],\"tv_results\":[{\"id\":10,\"name\":\"Different TV\",\"first_air_date\":\"2023-01-01\"}]}");
        fixture("/movie/10" + DETAILS, 200, details(10, "tt200", "A film", "A film", 2023));
        var result = client().byImdb("tt100");
        assertFalse(result.complete());
        assertEquals("CONFLICTING_OR_MISSING_IMDB_ID", result.movies().getFirst().error());
        assertEquals("TV", result.movies().get(1).type());
    }

    @Test void searchMustReadEveryPlannedPageBeforeClaimingCompleteness() throws Exception {
        String query = "/search/movie?query=Veteran&language=en-US&include_adult=true&year=2015&page=";
        fixture(query + "1", 200, "{\"total_pages\":2,\"results\":[{\"id\":1}]}");
        fixture(query + "2", 200, "{\"total_pages\":2,\"results\":[{\"id\":2}]}");
        fixture("/movie/1" + DETAILS, 200, details(1, "tt1", "Veteran", "Veteran", 2015));
        fixture("/movie/2" + DETAILS, 200, details(2, "tt2", "Veteran", "Veteran", 2015));
        var truncated = new TmdbLookup(new EvidenceStore(temporary, true), "test", 1, 50).search("Veteran", 2015);
        assertFalse(truncated.complete());
        assertEquals("TMDB_SEARCH_PAGE_LIMIT", truncated.error());
        var full = client().search("Veteran", 2015);
        assertTrue(full.complete());
        assertEquals(2, full.movies().size());
    }

    @Test void apiErrorAndCacheMissAreNotEmptySearchResults() throws Exception {
        fixture("/find/tt1?external_source=imdb_id&language=en-US", 404, "{\"status_message\":\"Not found\"}");
        assertFalse(client().byImdb("tt1").complete());
        var absent = client().byImdb("tt2");
        assertFalse(absent.complete());
        assertTrue(absent.error().contains("OFFLINE_CACHE_MISS"));
        assertEquals(List.of(), absent.evidence());
    }

    @Test void selectiveImdbIndexFindsLocalizedAliasesAndRetainsBothDatasetRows() throws Exception {
        Path basics = temporary.resolve("title.basics.tsv.gz");
        Path akas = temporary.resolve("title.akas.tsv.gz");
        gzip(basics, "tconst\ttitleType\tprimaryTitle\toriginalTitle\tisAdult\tstartYear\tendYear\truntimeMinutes\tgenres\n"
                + "tt1\tmovie\tVeteran\t베테랑\t0\t2015\t\\N\t123\tAction\n"
                + "tt2\tmovie\tDaddio\tDaddio\t0\t2023\t\\N\t101\tDrama\n");
        gzip(akas, "titleId\tordering\ttitle\tregion\tlanguage\ttypes\tattributes\tisOriginalTitle\n"
                + "tt1\t1\tBeterang\tKR\tko\talternative\t\\N\t0\n"
                + "tt2\t1\tDaddio\tUS\ten\t\\N\t\\N\t0\n");
        Path index = temporary.resolve("index.db");
        var build = ImdbIndex.build(basics, akas, index, Set.of("Beterang", "Daddio"));
        assertEquals(2, build.matchedTitles());
        assertFalse(build.reused());
        try (var lookup = new ImdbIndex(index)) {
            var veteran = lookup.lookup(List.of("Beterang")).getFirst();
            assertEquals("tt1", veteran.id());
            assertEquals("베테랑", veteran.originalTitle());
            assertEquals(2015, veteran.year());
            assertEquals(2, veteran.rawRows().size());
            assertTrue(veteran.evidence().getFirst().contains(build.basicsSha256()));
            assertTrue(veteran.evidence().stream().anyMatch(x -> x.contains(build.akasSha256())));
            assertThrows(IllegalArgumentException.class, () -> lookup.lookup(List.of("Unindexed alias")));
        }
        assertTrue(ImdbIndex.build(basics, akas, index, Set.of("Beterang")).reused());
    }

    @Test void documentedPersonAliasesResolveDifferentRomanizationsWithoutFuzzyMatching() throws Exception {
        fixture("/movie/367206" + DETAILS, 200, """
                {"id":367206,"title":"Sword Master","original_title":"三少爷的剑","imdb_id":"tt5269396","release_date":"2016-12-02",
                "external_ids":{"imdb_id":"tt5269396"},"credits":{
                  "crew":[{"id":240150,"name":"Derek Yee Tung-Sing","job":"Director"}],
                  "cast":[{"id":1254211,"name":"Lin Gengxin"},{"id":131334,"name":"Jiang Yiyan"}]}}
                """);
        fixture("/person/240150?language=en-US", 200,
                "{\"id\":240150,\"name\":\"Derek Yee Tung-Sing\",\"also_known_as\":[\"Yee Tung-Shing\",\"Derek Yee\"]}");
        fixture("/person/1254211?language=en-US", 200,
                "{\"id\":1254211,\"name\":\"Lin Gengxin\",\"also_known_as\":[\"Kenny Lin\"]}");
        fixture("/person/131334?language=en-US", 200,
                "{\"id\":131334,\"name\":\"Jiang Yiyan\",\"also_known_as\":[\"Yiyan Jiang\"]}");
        var client = client();
        var directors = List.of("Yee Tung-Shing (AKA Derek Yee)");
        var result = client.withMatchedPersonNames(client.byId(367206), directors, List.of("Kenny Lin", "Yiyan Jiang"));
        assertNull(result.error());
        assertTrue(Titles.exactAny(TmdbLookup.personAliases(directors), result.directors()));
        assertEquals(List.of("Kenny Lin", "Yiyan Jiang"), result.actors());
        assertEquals(4, result.evidence().size());
    }

    @Test void twoAliasesAndRepeatedCreditsOfOnePersonNeverCountAsTwoActors() throws Exception {
        fixture("/movie/1" + DETAILS, 200, """
                {"id":1,"title":"A film","original_title":"A film","imdb_id":"tt1","release_date":"2023-01-01",
                "external_ids":{"imdb_id":"tt1"},"credits":{"crew":[],
                "cast":[{"id":10,"name":"Lin Gengxin"},{"id":10,"name":"Lin Gengxin"}]}}
                """);
        fixture("/person/10?language=en-US", 200,
                "{\"id\":10,\"name\":\"Lin Gengxin\",\"also_known_as\":[\"Kenny Lin\",\"Gengxin Lin\"]}");
        var client = client();
        var result = client.withMatchedPersonNames(client.byId(1), List.of(), List.of("Kenny Lin", "Gengxin Lin"));
        assertNull(result.error());
        assertEquals(1, result.actors().size());
        long matches = List.of("Kenny Lin", "Gengxin Lin").stream()
                .filter(name -> Titles.exactAny(List.of(name), result.actors())).count();
        assertEquals(1, matches);
    }

    @Test void failedPersonAliasLookupPreservesTheIncompleteState() throws Exception {
        fixture("/movie/1" + DETAILS, 200, """
                {"id":1,"title":"A film","original_title":"A film","imdb_id":"tt1","release_date":"2023-01-01",
                "external_ids":{"imdb_id":"tt1"},"credits":{"crew":[],"cast":[{"id":10,"name":"Primary Name"}]}}
                """);
        var client = client();
        var result = client.withMatchedPersonNames(client.byId(1), List.of(), List.of("Another Name"));
        assertTrue(result.error().startsWith("PERSON_ALIASES_INCOMPLETE"));
        assertEquals(List.of("Primary Name"), result.actors());
    }

    @Test void wikidataAliasesRequireTheExactCreditedPersonIdentifier() throws Exception {
        directorWithMissingLatinAlias();
        wikiSearch("Yasujiro Ozu", "Q100");
        fixtureUrl("https://www.wikidata.org/wiki/Special:EntityData/Q100.json", 200, wikiPerson("Q100", "10", "nm0000693").toString());
        var client = client();
        var result = client.withMatchedPersonNames(client.byId(1), List.of("Yasujiro Ozu"), List.of());
        assertNull(result.error());
        assertEquals(List.of("Yasujiro Ozu"), result.directors());
        assertEquals(4, result.evidence().size());
    }

    @Test void aWikidataEntityForAnotherTmdbPersonCannotSupplyTheAlias() throws Exception {
        directorWithMissingLatinAlias();
        wikiSearch("Yasujiro Ozu", "Q100");
        fixtureUrl("https://www.wikidata.org/wiki/Special:EntityData/Q100.json", 200, wikiPerson("Q100", "11", "nm0000693").toString());
        var client = client();
        var result = client.withMatchedPersonNames(client.byId(1), List.of("Yasujiro Ozu"), List.of());
        assertNull(result.error());
        assertEquals(List.of("Yasujirō Ozu"), result.directors());
        assertFalse(Titles.exactAny(List.of("Yasujiro Ozu"), result.directors()));
        assertTrue(client.personAliasNotes().stream().anyMatch(note -> note.contains("TMDB_PERSON_ID_NOT_UNIQUE_OR_DIFFERENT")));
    }

    @Test void ambiguousImdbPersonIdentifiersDoNotBecomeAnHttpErrorOrAnAcceptedAlias() throws Exception {
        directorWithMissingLatinAlias();
        wikiSearch("Yasujiro Ozu", "Q100");
        ObjectNode entity = wikiPerson("Q100", "10", "nm0000693");
        ((ObjectNode) entity.path("entities").path("Q100").path("claims")).withArray("P345").add(wikiClaim("nm9999999", "normal"));
        fixtureUrl("https://www.wikidata.org/wiki/Special:EntityData/Q100.json", 200, entity.toString());
        var client = client();
        var result = client.withMatchedPersonNames(client.byId(1), List.of("Yasujiro Ozu"), List.of());
        assertNull(result.error());
        assertFalse(Titles.exactAny(List.of("Yasujiro Ozu"), result.directors()));
        assertTrue(client.personAliasNotes().stream().anyMatch(note -> note.contains("IMDB_IDENTIFIERS_AMBIGUOUS")));
    }

    @Test void deprecatedPersonIdsAreIgnoredAndMissingImdbDoesNotPreventAnExactTmdbIdJoin() throws Exception {
        directorWithMissingLatinAlias();
        wikiSearch("Yasujiro Ozu", "Q100");
        ObjectNode entity = wikiPerson("Q100", "10", null);
        ((ObjectNode) entity.path("entities").path("Q100").path("claims")).withArray("P4985").add(wikiClaim("999", "deprecated"));
        fixtureUrl("https://www.wikidata.org/wiki/Special:EntityData/Q100.json", 200, entity.toString());
        var client = client();
        var result = client.withMatchedPersonNames(client.byId(1), List.of("Yasujiro Ozu"), List.of());
        assertNull(result.error());
        assertEquals(List.of("Yasujiro Ozu"), result.directors());
    }

    @Test void wikidataDoesNotTurnTwoNamesForOneCreditedPersonIntoTwoCastMembers() throws Exception {
        fixture("/movie/1" + DETAILS, 200, """
                {"id":1,"title":"A film","original_title":"A film","imdb_id":"tt1","release_date":"2023-01-01",
                "external_ids":{"imdb_id":"tt1"},"credits":{"crew":[],"cast":[{"id":10,"name":"Primary Name"},{"id":10,"name":"Primary Name"}]}}
                """);
        fixture("/person/10?language=en-US", 200, "{\"id\":10,\"name\":\"Primary Name\",\"also_known_as\":[]}");
        wikiSearch("Alias One", "Q100");
        ObjectNode entity = wikiPerson("Q100", "10", null);
        ObjectNode person = (ObjectNode) entity.path("entities").path("Q100");
        person.putObject("labels").putObject("en").put("value", "Alias One");
        person.putObject("aliases").putArray("en").addObject().put("value", "Alias Two");
        fixtureUrl("https://www.wikidata.org/wiki/Special:EntityData/Q100.json", 200, entity.toString());
        var client = client();
        var result = client.withMatchedPersonNames(client.byId(1), List.of(), List.of("Alias One", "Alias Two"));
        assertNull(result.error());
        assertEquals(1, result.actors().size());
    }

    @Test void aBlockedWikidataLookupRemainsIncompleteRatherThanClaimingAnAliasDoesNotExist() throws Exception {
        directorWithMissingLatinAlias();
        fixtureUrl(wikiSearchUrl("Yasujiro Ozu"), 403, "{\"error\":\"blocked\"}");
        var client = client();
        var result = client.withMatchedPersonNames(client.byId(1), List.of("Yasujiro Ozu"), List.of());
        assertTrue(result.error().contains("WIKIDATA_HTTP_403"));
        assertEquals(List.of("Yasujirō Ozu"), result.directors());
    }

    @Test void sufficientTmdbAliasesAreEstablishedBeforeAnAuxiliaryProviderIsConsulted() throws Exception {
        fixture("/movie/1" + DETAILS, 200, """
                {"id":1,"title":"A film","original_title":"A film","imdb_id":"tt1","release_date":"2023-01-01",
                "external_ids":{"imdb_id":"tt1"},"credits":{"crew":[],"cast":[
                {"id":10,"name":"First Primary"},{"id":11,"name":"Unrelated Primary"},{"id":12,"name":"Third Primary"}]}}
                """);
        fixture("/person/10?language=en-US", 200, "{\"id\":10,\"name\":\"First Primary\",\"also_known_as\":[\"First Source\"]}");
        fixture("/person/11?language=en-US", 200, "{\"id\":11,\"name\":\"Unrelated Primary\",\"also_known_as\":[]}");
        fixture("/person/12?language=en-US", 200, "{\"id\":12,\"name\":\"Third Primary\",\"also_known_as\":[\"Third Source\"]}");
        var client = client();
        var result = client.withMatchedPersonNames(client.byId(1), List.of(), List.of("First Source", "Third Source"));
        assertNull(result.error());
        assertEquals(List.of("First Source", "Unrelated Primary", "Third Source"), result.actors());
        assertEquals(4, result.evidence().size());
    }

    private TmdbLookup client() throws Exception { return new TmdbLookup(new EvidenceStore(temporary, true), "test"); }

    private void fixture(String path, int status, String body) throws Exception {
        fixtureUrl(BASE + path, status, body);
    }

    private void fixtureUrl(String url, int status, String body) throws Exception {
        String key = EvidenceStore.sha(url.getBytes(StandardCharsets.UTF_8));
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        gzip(temporary.resolve(key + ".body.gz"), body);
        var meta = EvidenceStore.JSON.createObjectNode();
        meta.put("url", url); meta.put("status", status); meta.put("fetchedAt", "2026-11-23T00:00:00Z");
        meta.put("sha256", EvidenceStore.sha(bytes)); meta.putNull("error");
        Files.writeString(temporary.resolve(key + ".json"), meta.toString());
    }

    private void directorWithMissingLatinAlias() throws Exception {
        fixture("/movie/1" + DETAILS, 200, """
                {"id":1,"title":"A film","original_title":"A film","imdb_id":"tt1","release_date":"2023-01-01",
                "external_ids":{"imdb_id":"tt1"},"credits":{"crew":[{"id":10,"name":"Yasujirō Ozu","job":"Director"}],"cast":[]}}
                """);
        fixture("/person/10?language=en-US", 200, "{\"id\":10,\"name\":\"Yasujirō Ozu\",\"imdb_id\":\"nm0000693\",\"also_known_as\":[]}");
    }

    private void wikiSearch(String name, String id) throws Exception {
        fixtureUrl(wikiSearchUrl(name), 200, "{\"success\":1,\"search\":[{\"id\":\"" + id + "\"}]}");
    }

    private static String wikiSearchUrl(String name) {
        return "https://www.wikidata.org/w/api.php?action=wbsearchentities&search=" + URLEncoder.encode(name, StandardCharsets.UTF_8)
                + "&language=en&format=json&limit=3&type=item";
    }

    private static ObjectNode wikiPerson(String id, String tmdbId, String imdbId) {
        ObjectNode document = EvidenceStore.JSON.createObjectNode();
        ObjectNode person = document.putObject("entities").putObject(id); person.put("id", id); person.put("type", "item");
        ObjectNode claims = person.putObject("claims"); claims.putArray("P4985").add(wikiClaim(tmdbId, "normal"));
        if (imdbId != null) claims.putArray("P345").add(wikiClaim(imdbId, "normal"));
        person.putObject("labels").putObject("en").put("value", "Yasujirō Ozu");
        person.putObject("aliases").putArray("en").addObject().put("value", "Yasujiro Ozu");
        return document;
    }

    private static ObjectNode wikiClaim(String value, String rank) {
        ObjectNode claim = EvidenceStore.JSON.createObjectNode(); claim.put("rank", rank);
        ObjectNode snak = claim.putObject("mainsnak"); snak.put("snaktype", "value"); snak.putObject("datavalue").put("value", value);
        return claim;
    }

    private static void gzip(Path file, String body) throws Exception {
        try (var output = new GZIPOutputStream(Files.newOutputStream(file))) { output.write(body.getBytes(StandardCharsets.UTF_8)); }
    }

    private static String details(int id, String imdb, String title, String original, int year) {
        return "{\"id\":" + id + ",\"title\":\"" + title + "\",\"original_title\":\"" + original
                + "\",\"imdb_id\":\"" + imdb + "\",\"release_date\":\"" + year + "-01-01\","
                + "\"external_ids\":{\"imdb_id\":\"" + imdb + "\"},\"credits\":{\"cast\":[{\"name\":\"Actor One\"},{\"name\":\"Actor Two\"}],"
                + "\"crew\":[{\"name\":\"Director Test\",\"job\":\"Director\"}]},\"release_dates\":{\"results\":[]}}";
    }
}
