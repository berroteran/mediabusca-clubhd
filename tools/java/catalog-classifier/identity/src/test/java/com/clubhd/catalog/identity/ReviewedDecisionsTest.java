package com.clubhd.catalog.identity;

import com.clubhd.catalog.identity.IdentityApplication.Decision;
import com.clubhd.catalog.identity.IdentityRepository.Link;
import com.clubhd.catalog.identity.IdentityRepository.Seed;
import com.clubhd.catalog.identity.TmdbLookup.ProviderMovie;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class ReviewedDecisionsTest {
    @TempDir Path directory;

    @Test void approvedPrimaryChainIsReplayedAndExternalCreditsAreNotRelabeledAsPostFacts() throws Exception {
        Fixture fixture = fixture(true);
        Decision reviewed = ReviewedDecisions.adjudicate(List.of(fixture.automatic()), fixture.manifest()).getFirst();
        assertEquals("VERIFIED_BY_REVIEW", reviewed.status());
        assertEquals("MANUAL_PRIMARY_SOURCE_CHAIN", reviewed.rule());
        assertEquals(100, reviewed.tmdbId());
        assertEquals("tt1", reviewed.imdbId());
        assertEquals(2020, reviewed.resolvedReleaseYear());
        assertEquals(fixture.automatic().posts(), reviewed.posts());
        assertTrue(reviewed.posts().getFirst().directors().isEmpty());
        assertTrue(reviewed.posts().getFirst().actors().isEmpty());
        assertEquals(fixture.automatic().imdbRows(), reviewed.imdbRows());
        ReviewedDecisions.validate(reviewed);
        Decision repeated = ReviewedDecisions.adjudicate(List.of(fixture.automatic()), fixture.manifest()).getFirst();
        assertEquals(reviewed, repeated);
    }

    @Test void pendingApprovalOrIncompleteAutomaticSearchCannotBePromoted() throws Exception {
        Fixture fixture = fixture(false);
        fixture.document().put("status", "pending_independent_review");
        write(fixture.manifest(), fixture.document());
        assertThrows(Exception.class, () -> ReviewedDecisions.adjudicate(List.of(fixture.automatic()), fixture.manifest()));
        assertFalse(Files.exists(fixture.manifest().getParent().resolve("review-envelopes")));
        fixture.document().put("status", "approved_independent_review"); write(fixture.manifest(), fixture.document());
        ObjectNode automatic = EvidenceStore.JSON.valueToTree(fixture.automatic()); automatic.put("complete", false);
        Decision incomplete = EvidenceStore.JSON.treeToValue(automatic, Decision.class);
        assertThrows(Exception.class, () -> ReviewedDecisions.adjudicate(List.of(incomplete), fixture.manifest()));
    }

    @Test void reviewCannotBypassAnExplicitSourceIdentifierEvenWithGoodExternalEvidence() throws Exception {
        Fixture fixture = fixture(false);
        var original = fixture.automatic().posts().getFirst();
        var post = new PostReader.Post(original.url(), original.snapshotPath(), original.httpStatus(), original.error(),
                original.facts(), Set.of("tt999"), Set.of(), original.aliases(), original.years(), original.directors(), original.actors(), original.contentType());
        ObjectNode automatic = EvidenceStore.JSON.valueToTree(fixture.automatic());
        automatic.set("posts", EvidenceStore.JSON.valueToTree(List.of(post)));
        Decision conflicting = EvidenceStore.JSON.treeToValue(automatic, Decision.class);
        Exception error = assertThrows(Exception.class, () -> ReviewedDecisions.adjudicate(List.of(conflicting), fixture.manifest()));
        assertTrue(error.getMessage().contains("EXPLICIT_SOURCE_IDS"));
    }

    @Test void configuredScopeAndInputFingerprintAreEnforced() throws Exception {
        Fixture fixture = fixture(false);
        record(fixture).put("movieId", 1418); write(fixture.manifest(), fixture.document());
        assertThrows(Exception.class, () -> ReviewedDecisions.adjudicate(List.of(fixture.automatic()), fixture.manifest()));
        record(fixture).put("movieId", 1); record(fixture).put("inputFingerprint", "different"); write(fixture.manifest(), fixture.document());
        assertThrows(Exception.class, () -> ReviewedDecisions.adjudicate(List.of(fixture.automatic()), fixture.manifest()));
    }

    @Test void rawPostIdentifiersCannotBeHiddenByChangingTheParsedPostRecord() throws Exception {
        Fixture fixture = fixture(false);
        Path post = Path.of(fixture.automatic().posts().getFirst().snapshotPath());
        replaceSnapshot(post, readText(post).replace("</div></div></article>",
                "<a href='https://www.imdb.com/title/tt9999999/'>IMDb</a></div></div></article>"));
        Exception error = assertThrows(Exception.class, () -> ReviewedDecisions.adjudicate(List.of(fixture.automatic()), fixture.manifest()));
        assertTrue(error.getMessage().contains("RAW_POST_HAS_EXPLICIT_IDS"));
    }

    @Test void everyInventorySourceLinkMustHaveBeenChecked() throws Exception {
        Fixture fixture = fixture(false);
        ObjectNode automatic = EvidenceStore.JSON.valueToTree(fixture.automatic());
        ObjectNode input = (ObjectNode) automatic.path("input");
        input.withArray("links").add(EvidenceStore.JSON.valueToTree(new Link(2, "https://club-hd.com/threads/unchecked.2/", "Example (2020)")));
        input.putNull("fingerprint");
        String fingerprint = EvidenceStore.sha(EvidenceStore.JSON.writeValueAsBytes(input));
        input.put("fingerprint", fingerprint); automatic.put("fingerprint", fingerprint);
        record(fixture).put("inputFingerprint", fingerprint); write(fixture.manifest(), fixture.document());
        Decision incomplete = EvidenceStore.JSON.treeToValue(automatic, Decision.class);
        Exception error = assertThrows(Exception.class, () -> ReviewedDecisions.adjudicate(List.of(incomplete), fixture.manifest()));
        assertTrue(error.getMessage().contains("SOURCE_LINK_NOT_CHECKED"));
    }

    @Test void wikidataIdsMustBeUniqueAndMatchTheSelectedRawTmdbCandidate() throws Exception {
        Fixture fixture = fixture(false);
        JsonNode wiki = body(fixture.wikidata());
        ((ObjectNode) wiki.path("entities").path("Q1").path("claims")).withArray("P345")
                .add(claim("tt999"));
        replaceSnapshot(fixture.wikidata(), EvidenceStore.JSON.writeValueAsString(wiki));
        refreshReference(fixture, "wikidata", fixture.wikidata());
        assertThrows(Exception.class, () -> ReviewedDecisions.adjudicate(List.of(fixture.automatic()), fixture.manifest()));
    }

    @Test void netflixMustBeTheSameMovieAndItsPartialTransportMustStayExplicit() throws Exception {
        Fixture fixture = fixture(false);
        ObjectNode netflixMetadata = (ObjectNode) EvidenceStore.JSON.readTree(fixture.netflix().toFile());
        netflixMetadata.put("error", "HTTP_403"); netflixMetadata.put("retrievalComplete", false);
        write(fixture.netflix(), netflixMetadata); refreshReference(fixture, "netflix", fixture.netflix());
        assertThrows(Exception.class, () -> ReviewedDecisions.adjudicate(List.of(fixture.automatic()), fixture.manifest()));
        netflixMetadata.put("error", "INCOMPLETE_HTTP_READ_PARTIAL_BODY_RETAINED"); netflixMetadata.put("retrievalComplete", false);
        write(fixture.netflix(), netflixMetadata); refreshReference(fixture, "netflix", fixture.netflix());
        Decision reviewed = ReviewedDecisions.adjudicate(List.of(fixture.automatic()), fixture.manifest()).getFirst();
        ReviewedDecisions.validate(reviewed);
        netflixMetadata.put("retrievalComplete", true); write(fixture.netflix(), netflixMetadata); refreshReference(fixture, "netflix", fixture.netflix());
        assertThrows(Exception.class, () -> ReviewedDecisions.adjudicate(List.of(fixture.automatic()), fixture.manifest()));
    }

    @Test void primaryFieldAgreementRequiresCreditsAndCannotUseAnUnrelatedNetflixId() throws Exception {
        Fixture fixture = fixture(false);
        String source = readText(fixture.netflix()).replace("2020-4-17", "2021-4-17");
        replaceSnapshot(fixture.netflix(), source); refreshReference(fixture, "netflix", fixture.netflix());
        assertThrows(Exception.class, () -> ReviewedDecisions.adjudicate(List.of(fixture.automatic()), fixture.manifest()));
        replaceSnapshot(fixture.netflix(), source.replace("2021-4-17", "2020-4-17").replace("Director One", "Unrelated Director"));
        refreshReference(fixture, "netflix", fixture.netflix());
        assertThrows(Exception.class, () -> ReviewedDecisions.adjudicate(List.of(fixture.automatic()), fixture.manifest()));
        replaceSnapshot(fixture.netflix(), readText(fixture.netflix()).replace("81058432", "99999999"));
        refreshReference(fixture, "netflix", fixture.netflix());
        assertThrows(Exception.class, () -> ReviewedDecisions.adjudicate(List.of(fixture.automatic()), fixture.manifest()));
    }

    @Test void literalProducerLinkAndItsQueryStringAreRetainedInsteadOfRewrittenAsEvidence() throws Exception {
        Fixture fixture = fixture(true);
        ((ObjectNode) record(fixture).path("producerLink")).put("literalHref", "https://www.netflix.com/title/81058432");
        write(fixture.manifest(), fixture.document());
        Exception error = assertThrows(Exception.class, () -> ReviewedDecisions.adjudicate(List.of(fixture.automatic()), fixture.manifest()));
        assertTrue(error.getMessage().contains("LITERAL_NETFLIX_LINK"));
    }

    @Test void reviewedDecisionAndPrimaryMetadataCannotBeAlteredAfterApproval() throws Exception {
        Fixture fixture = fixture(false);
        Decision reviewed = ReviewedDecisions.adjudicate(List.of(fixture.automatic()), fixture.manifest()).getFirst();
        ObjectNode tampered = EvidenceStore.JSON.valueToTree(reviewed); tampered.put("title", "Different work");
        Decision altered = EvidenceStore.JSON.treeToValue(tampered, Decision.class);
        assertThrows(Exception.class, () -> ReviewedDecisions.validate(altered));
        ObjectNode metadata = (ObjectNode) EvidenceStore.JSON.readTree(fixture.netflix().toFile());
        metadata.put("url", "https://www.netflix.com/es/title/99999999"); write(fixture.netflix(), metadata);
        assertThrows(Exception.class, () -> ReviewedDecisions.validate(reviewed));
    }

    @Test void typedImdbDatasetEvidenceIsPreservedAndNeverTreatedAsAWindowsFilePath() throws Exception {
        Fixture fixture = fixture(false);
        String row = "tt1\tmovie\tExample\tDataset Alternative\t0\t2020\t\\N\t94\tDrama";
        Path dataset = directory.resolve("title.basics.tsv.gz");
        try (var output = new GZIPOutputStream(Files.newOutputStream(dataset))) {
            output.write(("tconst\ttitleType\tprimaryTitle\toriginalTitle\tisAdult\tstartYear\tendYear\truntimeMinutes\tgenres\n" + row + "\n").getBytes(StandardCharsets.UTF_8));
        }
        String reference = "imdb-dataset:sha256:" + EvidenceStore.sha(Files.readAllBytes(dataset)) + "#title.basics.tsv:line=2";
        ObjectNode automatic = EvidenceStore.JSON.valueToTree(fixture.automatic());
        ((ObjectNode) automatic.path("candidates").get(0)).withArray("evidence").add(reference);
        ((ObjectNode) automatic.path("candidates").get(0)).withArray("titles").add("Dataset Alternative");
        automatic.withArray("evidence").add(reference);
        automatic.set("imdbRows", EvidenceStore.JSON.valueToTree(List.of(new ImdbIndex.ImdbTitle("tt1", "Example", "Dataset Alternative", "movie", 2020,
                List.of("Example", "Dataset Alternative"), List.of(row), List.of(reference)))));
        Decision original = EvidenceStore.JSON.treeToValue(automatic, Decision.class);
        Decision reviewed = ReviewedDecisions.adjudicate(List.of(original), fixture.manifest()).getFirst();
        ReviewedDecisions.validate(reviewed);
        assertTrue(reviewed.candidates().getFirst().evidence().contains(reference));
        assertEquals(original.imdbRows(), reviewed.imdbRows());
        IdentityApplication.verifyBundle(List.of(reviewed), directory);
    }

    @Test void anAdditionalCandidateAliasStillRequiresLiteralSameIdentityDatasetEvidence() throws Exception {
        Fixture fixture = fixture(false);
        ObjectNode automatic = EvidenceStore.JSON.valueToTree(fixture.automatic());
        ((ObjectNode) automatic.path("candidates").get(0)).withArray("titles").add("Unproved spelling");
        Decision unsupported = EvidenceStore.JSON.treeToValue(automatic, Decision.class);
        Exception error = assertThrows(Exception.class, () -> ReviewedDecisions.adjudicate(List.of(unsupported), fixture.manifest()));
        assertTrue(error.getMessage().contains("CANDIDATE_TITLES_NOT_IN_RETAINED_PROVIDER_EVIDENCE"));
    }

    private Fixture fixture(boolean ufa) throws Exception {
        String postUrl = "https://club-hd.com/threads/example.1/";
        String postBody = "<h1 class='p-title-value'>Example (2020)</h1><article class='message message-threadStarter'><div class='message-body'><div class='bbWrapper'>Sinopsis: A distinctive scenario.</div></div></article>";
        Path post = snapshot("post", postUrl, postBody, false, null, true);
        var parsed = new PostReader(null).parse(postUrl, postBody, post.toString());
        Link link = new Link(1, postUrl, "Example (2020)");
        Seed base = new Seed(1, "Example", 2020, "2020", "example|2020", "NOT_FOUND", null, null, null, 0.0, "old", List.of(link), null);
        ObjectNode seedNode = EvidenceStore.JSON.valueToTree(base);
        String fingerprint = EvidenceStore.sha(EvidenceStore.JSON.writeValueAsBytes(base)); seedNode.put("fingerprint", fingerprint);
        Seed seed = EvidenceStore.JSON.treeToValue(seedNode, Seed.class);
        String movie = """
                {"id":100,"title":"Example","original_title":"Example","imdb_id":"tt1","release_date":"2020-04-17",
                 "external_ids":{"imdb_id":"tt1"},"credits":{"crew":[{"id":10,"name":"Director One","job":"Director"}],
                 "cast":[{"id":20,"name":"Actor One"},{"id":21,"name":"Actor Two"}]},"release_dates":{"results":[]}}
                """;
        Path tmdb = snapshot("tmdb", "https://api.themoviedb.org/3/movie/100?language=en-US", movie, false, null, true);
        ProviderMovie candidate = new ProviderMovie(100, "tt1", List.of("Example"), List.of(2020), List.of("Director One"),
                List.of("Actor One", "Actor Two"), "MOVIE", List.of(tmdb.toString()), null);
        List<ImdbIndex.ImdbTitle> imdbRows = List.of();
        Decision automatic = new Decision(1, fingerprint, "REVIEW", "INSUFFICIENT_OR_INCOMPLETE_SUPPORT", null, null, null, null,
                seed, List.of(parsed), List.of(candidate), List.of("Example"), List.of(2020), List.of(post.toString(), tmdb.toString()),
                List.of("NO_DIRECTOR_OR_TWO_CAST_SUPPORT"), List.of("fixture query"), true, imdbRows);
        ObjectNode wiki = EvidenceStore.JSON.createObjectNode();
        ObjectNode entity = wiki.putObject("entities").putObject("Q1"); entity.put("id", "Q1");
        ObjectNode claims = entity.putObject("claims"); claims.putArray("P345").add(claim("tt1")); claims.putArray("P4947").add(claim("100")); claims.putArray("P1874").add(claim("81058432"));
        Path wikidata = snapshot("wikidata", "https://www.wikidata.org/wiki/Special:EntityData/Q1.json", wiki.toString(), true, null, true);
        String netflixBody = """
                <html><head><script type="application/ld+json">{"@type":"Movie","name":"Example","url":"https://www.netflix.com/ni/title/81058432",
                "dateCreated":"2020-4-17","directors":[{"@type":"Person","name":"Director One"}],"actors":[]}</script></head><body>partial retained page
                """;
        Path netflix = snapshot("netflix", "https://www.netflix.com/es/title/81058432", netflixBody, true,
                "INCOMPLETE_HTTP_READ_PARTIAL_BODY_RETAINED", false);
        ObjectNode document = EvidenceStore.JSON.createObjectNode(); document.put("schema", "identity-review-manifest-v1");
        approved(document); document.putArray("allowedMovieIds").add(1); document.putArray("approvedMovieIds").add(1);
        ObjectNode review = document.putArray("records").addObject(); approved(review);
        review.put("movieId", 1); review.put("inputFingerprint", fingerprint); review.put("tmdbId", 100); review.put("imdbId", "tt1");
        review.put("resolvedYear", 2020); review.put("netflixId", "81058432"); review.put("wikidataId", "Q1");
        review.put("netflixDateCreated", "2020-4-17"); review.put("caseRationale", "Synthetic independent-review fixture with a documentary primary source chain.");
        ObjectNode sources = review.putObject("sources"); sources.set("wikidata", reference(wikidata)); sources.set("netflix", reference(netflix));
        ObjectNode semantic = review.putObject("semanticComparison"); semantic.put("method", "INDEPENDENT_MANUAL_SEMANTIC_REVIEW");
        semantic.put("clubHdSnapshot", post.toString()); semantic.put("primarySnapshot", netflix.toString());
        semantic.put("notes", "Synthetic reviewer compared the distinctive scenario in the post and the primary source.");
        if (ufa) {
            Path producer = snapshot("ufa", "https://www.ufa.de/en/productions/example", "<h2>Example</h2><p>April 17, 2020</p><a href='https://www.netflix.com/de/title/81058432?source=35'>Netflix</a>", true, null, true);
            sources.set("ufa", reference(producer)); review.put("requireUfa", true);
            ObjectNode producerLink = review.putObject("producerLink"); producerLink.put("literalHref", "https://www.netflix.com/de/title/81058432?source=35");
            producerLink.put("normalizedTitleUrl", "https://www.netflix.com/title/81058432"); producerLink.put("producerTitle", "Example");
            producerLink.put("literalDateText", "April 17, 2020"); producerLink.put("releaseDate", "2020-04-17");
        }
        Path manifest = directory.resolve("manifest.json"); write(manifest, document);
        return new Fixture(automatic, manifest, document, wikidata, netflix);
    }

    private Path snapshot(String name, String url, String body, boolean primary, String error, boolean complete) throws Exception {
        Path bodyFile = directory.resolve(name + ".body.gz");
        try (var output = new GZIPOutputStream(Files.newOutputStream(bodyFile))) { output.write(body.getBytes(StandardCharsets.UTF_8)); }
        ObjectNode metadata = EvidenceStore.JSON.createObjectNode(); metadata.put("url", url); metadata.put("status", 200);
        metadata.put("fetchedAt", "2026-11-23T09:00:00Z"); metadata.put("sha256", EvidenceStore.sha(body.getBytes(StandardCharsets.UTF_8)));
        metadata.put("bodyFile", bodyFile.getFileName().toString()); metadata.put("bodyEncoding", "gzip"); metadata.put("error", error);
        if (primary) { metadata.put("kind", "PRIMARY_SOURCE_SNAPSHOT"); metadata.put("retrievalComplete", complete); }
        Path file = directory.resolve(name + ".json"); write(file, metadata); return file;
    }

    private static ObjectNode claim(String value) {
        ObjectNode result = EvidenceStore.JSON.createObjectNode(); result.put("rank", "normal");
        ObjectNode snak = result.putObject("mainsnak"); snak.put("snaktype", "value"); snak.putObject("datavalue").put("value", value);
        return result;
    }
    private static ObjectNode reference(Path path) throws Exception { ObjectNode result = EvidenceStore.JSON.createObjectNode(); result.put("metadataFile", path.toString()); result.put("metadataSha256", EvidenceStore.sha(Files.readAllBytes(path))); return result; }
    private static void approved(ObjectNode node) { node.put("status", "approved_independent_review"); node.put("reviewer", "independent-test-reviewer"); node.put("reviewedAtUTC", "2026-11-23T10:00:00Z"); }
    private static ObjectNode record(Fixture fixture) { return (ObjectNode) fixture.document().path("records").get(0); }
    private static void write(Path path, JsonNode value) throws Exception { Files.writeString(path, EvidenceStore.JSON.writerWithDefaultPrettyPrinter().writeValueAsString(value)); }
    private static void refreshReference(Fixture fixture, String name, Path source) throws Exception { ((ObjectNode) record(fixture).path("sources")).set(name, reference(source)); write(fixture.manifest(), fixture.document()); }
    private static JsonNode body(Path path) throws Exception { return EvidenceStore.JSON.readTree(readText(path)); }
    private static String readText(Path path) throws Exception { JsonNode metadata = EvidenceStore.JSON.readTree(path.toFile()); try (var input = new java.util.zip.GZIPInputStream(Files.newInputStream(path.getParent().resolve(metadata.path("bodyFile").asText())))) { return new String(input.readAllBytes(), StandardCharsets.UTF_8); } }
    private static void replaceSnapshot(Path path, String body) throws Exception { ObjectNode metadata = (ObjectNode) EvidenceStore.JSON.readTree(path.toFile()); try (var output = new GZIPOutputStream(Files.newOutputStream(path.getParent().resolve(metadata.path("bodyFile").asText())))) { output.write(body.getBytes(StandardCharsets.UTF_8)); } metadata.put("sha256", EvidenceStore.sha(body.getBytes(StandardCharsets.UTF_8))); write(path, metadata); }
    private record Fixture(Decision automatic, Path manifest, ObjectNode document, Path wikidata, Path netflix) { }
}
