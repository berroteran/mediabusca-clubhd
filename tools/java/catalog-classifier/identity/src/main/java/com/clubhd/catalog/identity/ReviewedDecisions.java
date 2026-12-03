package com.clubhd.catalog.identity;

import com.clubhd.catalog.identity.IdentityApplication.Decision;
import com.clubhd.catalog.identity.TmdbLookup.ProviderMovie;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/** Applies separately approved, evidence-backed adjudications without altering automatic decisions. */
public final class ReviewedDecisions {
    private static final String MANIFEST_SCHEMA = "identity-review-manifest-v1";
    private static final String ENVELOPE_SCHEMA = "identity-reviewed-decision-v1";
    private static final String APPROVED = "approved_independent_review";
    private static final String KIND = "INDEPENDENT_IDENTITY_REVIEW";
    private static final String STATUS = "VERIFIED_BY_REVIEW";
    private static final String RULE = "MANUAL_PRIMARY_SOURCE_CHAIN";
    private static final String PARTIAL = "INCOMPLETE_HTTP_READ_PARTIAL_BODY_RETAINED";
    private static final Pattern NETFLIX_PATH = Pattern.compile("/(?:[A-Za-z-]+/)?title/([0-9]+)/?");

    private ReviewedDecisions() { }

    /** Returns only reviewed replacements. The caller merges them by movie ID into its bundle. */
    public static List<Decision> adjudicate(List<Decision> automatic, Path reviewManifest) throws Exception {
        Path manifestPath = reviewManifest.toAbsolutePath().normalize();
        byte[] manifestBytes = Files.readAllBytes(manifestPath);
        String manifestHash = EvidenceStore.sha(manifestBytes);
        JsonNode manifest = EvidenceStore.JSON.readTree(manifestBytes);
        List<JsonNode> records = approvedRecords(manifest);
        Map<Long, Decision> byId = new LinkedHashMap<>();
        for (Decision decision : automatic) require(byId.put(decision.movieId(), decision) == null, "DUPLICATE_AUTOMATIC_MOVIE");
        record Prepared(Decision original, JsonNode record, Path metadata, byte[] body, byte[] metadataBytes) { }
        List<Prepared> prepared = new ArrayList<>();
        Path directory = manifestPath.getParent().resolve("review-envelopes");
        for (JsonNode review : records) {
            Decision original = byId.get(review.path("movieId").asLong());
            require(original != null, "REVIEW_MOVIE_NOT_IN_AUTOMATIC_BUNDLE");
            validateChain(original, review);
            ObjectNode body = EvidenceStore.JSON.createObjectNode();
            body.put("schema", ENVELOPE_SCHEMA);
            body.put("manifestSha256", manifestHash);
            body.put("manifestBytesBase64", java.util.Base64.getEncoder().encodeToString(manifestBytes));
            body.set("reviewManifest", manifest.deepCopy());
            body.set("reviewRecord", review.deepCopy());
            body.set("automaticDecision", EvidenceStore.JSON.valueToTree(original));
            byte[] bodyBytes = EvidenceStore.JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(body);
            String bodyHash = EvidenceStore.sha(bodyBytes);
            Path metadata = directory.resolve("review-" + bodyHash + ".json");
            ObjectNode envelope = EvidenceStore.JSON.createObjectNode();
            envelope.put("kind", KIND);
            envelope.put("url", "urn:clubhd:identity-review:" + bodyHash);
            envelope.put("bodyEncoding", "identity");
            envelope.put("bodyFile", "review-body-" + bodyHash + ".json");
            envelope.put("sha256", bodyHash);
            envelope.put("reviewedAtUTC", text(review, "reviewedAtUTC"));
            envelope.put("reviewer", text(review, "reviewer"));
            envelope.put("manifestSha256", manifestHash);
            byte[] metadataBytes = EvidenceStore.JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(envelope);
            prepared.add(new Prepared(original, review, metadata, bodyBytes, metadataBytes));
        }
        // Every approval and source is checked before materializing any review envelope.
        Files.createDirectories(directory);
        List<Decision> result = new ArrayList<>();
        for (Prepared item : prepared) {
            JsonNode metadata = EvidenceStore.JSON.readTree(item.metadataBytes());
            immutableWrite(directory.resolve(metadata.path("bodyFile").asText()), item.body());
            immutableWrite(item.metadata(), item.metadataBytes());
            Decision reviewed = reviewed(item.original(), item.record(), item.metadata(), manifestHash);
            validate(reviewed);
            result.add(reviewed);
        }
        return List.copyOf(result);
    }

    /** Replays the approval and primary-source checks; does not trust the reviewed decision's fields. */
    public static void validate(Decision reviewed) throws Exception {
        require(STATUS.equals(reviewed.status()) && RULE.equals(reviewed.rule()), "UNSUPPORTED_REVIEW_DECISION");
        List<Path> envelopes = new ArrayList<>();
        for (String evidence : reviewed.evidence()) {
            if (evidence.startsWith("imdb-dataset:")) continue;
            Path path = Path.of(evidence).toAbsolutePath().normalize();
            if (!Files.isRegularFile(path)) continue;
            JsonNode metadata = EvidenceStore.JSON.readTree(path.toFile());
            if (KIND.equals(metadata.path("kind").asText())) envelopes.add(path);
        }
        require(envelopes.size() == 1, "EXACTLY_ONE_REVIEW_ENVELOPE_REQUIRED");
        Path envelopePath = envelopes.getFirst();
        EvidenceStore.verify(envelopePath.toString());
        JsonNode metadata = EvidenceStore.JSON.readTree(envelopePath.toFile());
        require("identity".equals(metadata.path("bodyEncoding").asText()), "REVIEW_ENVELOPE_ENCODING");
        String bodyHash = text(metadata, "sha256");
        require(envelopePath.getFileName().toString().equals("review-" + bodyHash + ".json"), "REVIEW_ENVELOPE_CONTENT_ADDRESS_MISMATCH");
        Path bodyPath = child(envelopePath, text(metadata, "bodyFile"));
        require(bodyPath.getFileName().toString().equals("review-body-" + bodyHash + ".json"), "REVIEW_BODY_CONTENT_ADDRESS_MISMATCH");
        JsonNode body = EvidenceStore.JSON.readTree(bodyPath.toFile());
        require(ENVELOPE_SCHEMA.equals(body.path("schema").asText()), "REVIEW_BODY_SCHEMA");
        byte[] originalManifest = java.util.Base64.getDecoder().decode(text(body, "manifestBytesBase64"));
        String manifestHash = EvidenceStore.sha(originalManifest);
        require(manifestHash.equals(text(body, "manifestSha256"))
                && manifestHash.equals(text(metadata, "manifestSha256")), "REVIEW_MANIFEST_HASH_MISMATCH");
        JsonNode manifest = EvidenceStore.JSON.readTree(originalManifest);
        require(manifest.equals(body.path("reviewManifest")), "REVIEW_MANIFEST_CONTENT_MISMATCH");
        JsonNode review = approvedRecords(manifest).stream()
                .filter(record -> record.path("movieId").asLong() == reviewed.movieId()).findFirst()
                .orElseThrow(() -> new IOException("REVIEW_NOT_IN_APPROVED_SCOPE"));
        require(review.equals(body.path("reviewRecord")), "REVIEW_RECORD_CONTENT_MISMATCH");
        require(text(metadata, "reviewer").equals(text(review, "reviewer"))
                && text(metadata, "reviewedAtUTC").equals(text(review, "reviewedAtUTC")), "REVIEW_HEADER_MISMATCH");
        Decision automatic = EvidenceStore.JSON.treeToValue(body.path("automaticDecision"), Decision.class);
        validateChain(automatic, review);
        Decision expected = reviewed(automatic, review, envelopePath, manifestHash);
        require(EvidenceStore.JSON.valueToTree(expected).equals(EvidenceStore.JSON.valueToTree(reviewed)), "REVIEWED_DECISION_FIELDS_ALTERED");
    }

    private static List<JsonNode> approvedRecords(JsonNode manifest) throws Exception {
        require(MANIFEST_SCHEMA.equals(manifest.path("schema").asText()), "REVIEW_MANIFEST_SCHEMA");
        approval(manifest);
        Set<Long> allowed = ids(manifest.path("allowedMovieIds"));
        Set<Long> approved = ids(manifest.path("approvedMovieIds"));
        require(!allowed.isEmpty() && allowed.equals(approved), "REVIEW_SCOPE_NOT_APPROVED");
        require(manifest.path("records").isArray(), "REVIEW_RECORDS_REQUIRED");
        List<JsonNode> records = new ArrayList<>();
        Set<Long> seen = new TreeSet<>();
        for (JsonNode record : manifest.path("records")) {
            approval(record);
            require(record.path("movieId").isIntegralNumber() && record.path("movieId").canConvertToLong(), "REVIEW_MOVIE_ID_REQUIRED");
            long id = record.path("movieId").asLong();
            require(allowed.contains(id) && seen.add(id), "REVIEW_MOVIE_OUT_OF_SCOPE_OR_DUPLICATED");
            text(record, "caseRationale");
            JsonNode semantic = record.path("semanticComparison");
            require("INDEPENDENT_MANUAL_SEMANTIC_REVIEW".equals(semantic.path("method").asText()), "MANUAL_SEMANTIC_REVIEW_REQUIRED");
            text(semantic, "notes"); text(semantic, "clubHdSnapshot"); text(semantic, "primarySnapshot");
            records.add(record);
        }
        require(seen.equals(allowed), "REVIEW_RECORD_SCOPE_MISMATCH");
        return List.copyOf(records);
    }

    private static void approval(JsonNode node) throws Exception {
        require(APPROVED.equals(node.path("status").asText()), "INDEPENDENT_REVIEW_NOT_APPROVED");
        text(node, "reviewer");
        Instant.parse(text(node, "reviewedAtUTC"));
    }

    private static void validateChain(Decision automatic, JsonNode review) throws Exception {
        require(automatic != null && "REVIEW".equals(automatic.status()) && automatic.complete(), "AUTOMATIC_REVIEW_MUST_BE_COMPLETE");
        require(automatic.movieId() == review.path("movieId").asLong()
                && automatic.movieId() == automatic.input().id()
                && automatic.fingerprint().equals(text(review, "inputFingerprint"))
                && automatic.fingerprint().equals(automatic.input().fingerprint()), "REVIEW_INPUT_FINGERPRINT_MISMATCH");
        ObjectNode input = EvidenceStore.JSON.valueToTree(automatic.input());
        input.putNull("fingerprint");
        require(EvidenceStore.sha(EvidenceStore.JSON.writeValueAsBytes(input)).equals(automatic.fingerprint()), "AUTOMATIC_INPUT_FINGERPRINT_INVALID");
        require(automatic.posts().stream().allMatch(post -> post.imdbIds().isEmpty() && post.tmdbIds().isEmpty()), "REVIEW_CANNOT_OVERRIDE_EXPLICIT_SOURCE_IDS");
        int tmdbId = positiveInt(review, "tmdbId");
        String imdbId = text(review, "imdbId");
        require(imdbId.matches("tt[0-9]+"), "INVALID_REVIEW_IMDB_ID");
        int year = positiveInt(review, "resolvedYear");
        String netflixId = text(review, "netflixId");
        require(netflixId.matches("[0-9]+"), "INVALID_NETFLIX_ID");
        String wikidataId = text(review, "wikidataId");
        require(wikidataId.matches("Q[1-9][0-9]*"), "INVALID_WIKIDATA_ID");
        List<ProviderMovie> selected = automatic.candidates().stream()
                .filter(movie -> movie.id() == tmdbId && imdbId.equals(movie.imdbId()) && "MOVIE".equals(movie.type())).toList();
        require(selected.size() == 1 && selected.getFirst().error() == null, "UNIQUE_SUCCESSFUL_MOVIE_CANDIDATE_REQUIRED");
        ProviderMovie movie = selected.getFirst();
        require(IdentityApplication.contradictions(movie, automatic.posts(), List.of(automatic.input().title()), new TreeSet<>(automatic.years())).isEmpty(), "MANUAL_REVIEW_HAS_IDENTITY_CONTRADICTIONS");
        Set<Integer> agreedYears = new TreeSet<>(automatic.years());
        agreedYears.retainAll(movie.years());
        require(agreedYears.size() == 1 && agreedYears.contains(year), "REVIEW_RESOLVED_YEAR_NOT_UNIQUE");
        String semanticPost = text(review.path("semanticComparison"), "clubHdSnapshot");
        boolean semanticPostVerified = false;
        for (var post : automatic.posts()) if (semanticPost.equals(post.snapshotPath())
                && automatic.input().links().stream().anyMatch(link -> link.url().equals(post.url()))) {
            JsonNode source = EvidenceStore.JSON.readTree(Path.of(semanticPost).toFile());
            if (post.url().equals(source.path("url").asText())) semanticPostVerified = true;
        }
        require(semanticPostVerified, "SEMANTIC_SOURCE_POST_NOT_IN_INVENTORY");
        verifyPostInputs(automatic);
        JsonNode rawMovie = rawMovie(movie, automatic, tmdbId, imdbId, year);
        JsonNode sourceRefs = review.path("sources");
        require(sourceRefs.isObject(), "PRIMARY_SOURCE_CHAIN_REQUIRED");
        Source wikidata = load(sourceRefs.path("wikidata"), Set.of("www.wikidata.org"), false);
        require(wikidata.url().getPath().equals("/wiki/Special:EntityData/" + wikidataId + ".json"), "WIKIDATA_SOURCE_ID_MISMATCH");
        JsonNode entity = EvidenceStore.JSON.readTree(wikidata.text()).path("entities").path(wikidataId);
        require(!entity.isMissingNode() && wikidataId.equals(entity.path("id").asText()), "WIKIDATA_ENTITY_MISMATCH");
        require(claims(entity, "P345").equals(Set.of(imdbId))
                && claims(entity, "P4947").equals(Set.of(Integer.toString(tmdbId))), "WIKIDATA_IDENTIFIERS_NOT_UNIQUE_OR_CONFLICTING");
        Set<String> netflixClaims = claims(entity, "P1874");
        require(netflixClaims.isEmpty() || netflixClaims.equals(Set.of(netflixId)), "WIKIDATA_NETFLIX_ID_CONFLICT");
        Source netflix = load(sourceRefs.path("netflix"), Set.of("www.netflix.com", "netflix.com"), true);
        require(netflixId.equals(netflixId(netflix.url())), "NETFLIX_SOURCE_ID_MISMATCH");
        JsonNode netflixMovie = netflixMovie(netflix.text(), netflixId);
        require(Titles.exactAny(List.of(text(netflixMovie, "name")), movie.titles()), "NETFLIX_TITLE_NOT_IN_CANDIDATE_ALIASES");
        String dateCreated = text(netflixMovie, "dateCreated");
        require(dateCreated.equals(text(review, "netflixDateCreated")) && dateCreated.matches("[12][0-9]{3}-[0-9]{1,2}-[0-9]{1,2}.*")
                && Integer.parseInt(dateCreated.substring(0, 4)) == year, "NETFLIX_DATE_CREATED_YEAR_CONFLICT");
        require(creativeSupport(netflixMovie, rawMovie), "NETFLIX_CREATIVE_CREDITS_NOT_CORROBORATED");
        String semanticPrimary = text(review.path("semanticComparison"), "primarySnapshot");
        Set<String> sourcePaths = new LinkedHashSet<>();
        sourceRefs.fields().forEachRemaining(entry -> sourcePaths.add(entry.getValue().path("metadataFile").asText()));
        require(semanticPrimary.equals(sourceRefs.path("netflix").path("metadataFile").asText())
                || semanticPrimary.equals(sourceRefs.path("ufa").path("metadataFile").asText()), "SEMANTIC_PRIMARY_SOURCE_NOT_IN_CHAIN");
        require(sourcePaths.size() == sourceRefs.size(), "DUPLICATED_OR_MISSING_SOURCE_REFERENCES");
        if (sourceRefs.has("ufa")) verifyUfa(review, sourceRefs.path("ufa"), netflixId, year, movie);
        require(!review.path("requireUfa").asBoolean() || sourceRefs.has("ufa"), "UFA_PRODUCER_SOURCE_REQUIRED");
        for (var entry : iterable(sourceRefs.fields())) {
            require(Set.of("wikidata", "netflix", "ufa").contains(entry.getKey()), "UNSUPPORTED_REVIEW_SOURCE_KIND");
        }
    }

    private static void verifyPostInputs(Decision automatic) throws Exception {
        Set<String> checkedUrls = new LinkedHashSet<>();
        for (var post : automatic.posts()) {
            require(post.error() == null && post.snapshotPath() != null, "INCOMPLETE_SOURCE_POST");
            EvidenceStore.verify(post.snapshotPath());
            JsonNode metadata = EvidenceStore.JSON.readTree(Path.of(post.snapshotPath()).toFile());
            if (!post.url().equals(metadata.path("url").asText())) continue; // Supplemental visual evidence has its own image URL.
            require(metadata.path("status").asInt() == 200 && !metadata.hasNonNull("error"), "SOURCE_POST_FETCH_NOT_SUCCESSFUL");
            require(automatic.input().links().stream().anyMatch(link -> link.url().equals(post.url())), "SOURCE_POST_NOT_IN_INVENTORY");
            PostReader.Post parsed = new PostReader(null).parse(post.url(), readBody(Path.of(post.snapshotPath()), metadata), post.snapshotPath());
            require(parsed.error() == null && parsed.imdbIds().isEmpty() && parsed.tmdbIds().isEmpty(), "RAW_POST_HAS_EXPLICIT_IDS_OR_PARSE_ERROR");
            checkedUrls.add(post.url());
        }
        require(automatic.input().links().stream().allMatch(link -> checkedUrls.contains(link.url())), "SOURCE_LINK_NOT_CHECKED_IN_REVIEW");
    }

    private static JsonNode rawMovie(ProviderMovie candidate, Decision automatic, int id, String imdbId, int year) throws Exception {
        ImdbFields imdbFields = imdbFields(automatic, candidate, imdbId);
        List<JsonNode> matching = new ArrayList<>();
        for (String path : candidate.evidence()) {
            if (path.startsWith("imdb-dataset:")) {
                require(path.matches("imdb-dataset:sha256:[a-f0-9]{64}#title\\.(?:basics|akas)\\.tsv:line=[1-9][0-9]*"), "INVALID_TYPED_DATASET_REFERENCE");
                continue; // Dataset rows are verified by the bundle; they are not HTTP/TMDB snapshots.
            }
            Path metadataPath = Path.of(path);
            EvidenceStore.verify(path);
            JsonNode metadata = EvidenceStore.JSON.readTree(metadataPath.toFile());
            URI url = uri(text(metadata, "url"), Set.of("api.themoviedb.org"));
            if (!url.getPath().equals("/3/movie/" + id)) continue;
            require(metadata.path("status").asInt() == 200 && !metadata.hasNonNull("error"), "TMDB_CANDIDATE_FETCH_NOT_SUCCESSFUL");
            JsonNode raw = EvidenceStore.JSON.readTree(readBody(metadataPath, metadata));
            require(raw.path("id").asInt() == id, "RAW_TMDB_ID_MISMATCH");
            Set<String> ids = new LinkedHashSet<>();
            for (JsonNode value : List.of(raw.path("imdb_id"), raw.path("external_ids").path("imdb_id"))) {
                if (value.isTextual() && !value.asText().isBlank()) ids.add(value.asText());
            }
            require(ids.equals(Set.of(imdbId)), "RAW_TMDB_IMDB_CONFLICT");
            Set<String> titles = rawTitles(raw);
            require(!candidate.titles().isEmpty() && titles.contains(candidate.titles().getFirst()), "SELECTED_TITLE_NOT_IN_RAW_TMDB");
            Set<String> demonstratedTitles = new LinkedHashSet<>(titles);
            demonstratedTitles.addAll(imdbFields.titles());
            require(demonstratedTitles.containsAll(candidate.titles()), "CANDIDATE_TITLES_NOT_IN_RETAINED_PROVIDER_EVIDENCE");
            Set<Integer> years = new TreeSet<>(); addYear(years, raw.path("release_date").asText());
            for (JsonNode region : raw.path("release_dates").path("results")) for (JsonNode date : region.path("release_dates")) addYear(years, date.path("release_date").asText());
            require(years.contains(year), "SELECTED_YEAR_NOT_IN_RAW_TMDB");
            Set<Integer> demonstratedYears = new TreeSet<>(years);
            demonstratedYears.addAll(imdbFields.years());
            require(demonstratedYears.containsAll(candidate.years()), "CANDIDATE_YEARS_NOT_IN_RETAINED_PROVIDER_EVIDENCE");
            matching.add(raw);
        }
        require(matching.size() == 1, "EXACTLY_ONE_RAW_TMDB_MOVIE_SNAPSHOT_REQUIRED");
        return matching.getFirst();
    }

    private record ImdbFields(Set<String> titles, Set<Integer> years) { }

    /** IMDb-only spellings remain IMDb claims; their literal rows and typed references are retained. */
    private static ImdbFields imdbFields(Decision automatic, ProviderMovie candidate, String imdbId) throws Exception {
        Set<String> titles = new LinkedHashSet<>();
        Set<Integer> years = new TreeSet<>();
        if (automatic.imdbRows() == null) return new ImdbFields(titles, years);
        for (ImdbIndex.ImdbTitle row : automatic.imdbRows()) {
            if (!imdbId.equals(row.id())) continue;
            require(Set.of("movie", "tvMovie", "short", "video").contains(row.type()), "IMDB_SELECTED_ID_TYPE_CONFLICT");
            require(!row.rawRows().isEmpty() && row.rawRows().size() == row.evidence().size(), "IMDB_LITERAL_ROW_REFERENCES_REQUIRED");
            require(automatic.evidence().containsAll(row.evidence()) && candidate.evidence().containsAll(row.evidence()), "IMDB_ROWS_NOT_BOUND_TO_CANDIDATE_AND_BUNDLE");
            Set<String> rowTitles = new LinkedHashSet<>();
            boolean basicsSeen = false;
            for (int index = 0; index < row.rawRows().size(); index++) {
                String reference = row.evidence().get(index);
                Matcher ref = Pattern.compile("imdb-dataset:sha256:([a-f0-9]{64})#title\\.(basics|akas)\\.tsv:line=([1-9][0-9]*)").matcher(reference);
                require(ref.matches(), "INVALID_IMDB_LITERAL_ROW_REFERENCE");
                String[] fields = row.rawRows().get(index).split("\t", -1);
                require(fields.length > 0 && imdbId.equals(fields[0]), "IMDB_LITERAL_ROW_ID_CONFLICT");
                if ("basics".equals(ref.group(2))) {
                    require(fields.length == 9 && row.type().equals(fields[1])
                            && java.util.Objects.equals(row.primaryTitle(), fields[2])
                            && java.util.Objects.equals(row.originalTitle(), fields[3]), "IMDB_BASICS_FIELDS_NOT_LITERAL");
                    Integer literalYear = fields[5].matches("[12][0-9]{3}") ? Integer.valueOf(fields[5]) : null;
                    require(java.util.Objects.equals(row.year(), literalYear), "IMDB_BASICS_YEAR_NOT_LITERAL");
                    if (literalYear != null) years.add(literalYear);
                    if (!fields[2].isBlank() && !"\\N".equals(fields[2])) rowTitles.add(fields[2]);
                    if (!fields[3].isBlank() && !"\\N".equals(fields[3])) rowTitles.add(fields[3]);
                    basicsSeen = true;
                } else {
                    require(fields.length == 8 && fields[1].matches("[1-9][0-9]*"), "IMDB_AKAS_FIELDS_NOT_LITERAL");
                    if (!fields[2].isBlank() && !"\\N".equals(fields[2])) rowTitles.add(fields[2]);
                }
            }
            require(basicsSeen && rowTitles.containsAll(row.matchedAliases()), "IMDB_TITLES_NOT_SUPPORTED_BY_LITERAL_ROWS");
            titles.addAll(rowTitles);
        }
        return new ImdbFields(titles, years);
    }

    private static void verifyUfa(JsonNode review, JsonNode reference, String netflixId, int year,
                                  ProviderMovie candidate) throws Exception {
        Source ufa = load(reference, Set.of("www.ufa.de", "ufa.de"), false);
        Document document = Jsoup.parse(ufa.text(), ufa.url().toString());
        JsonNode producer = review.path("producerLink");
        String literal = text(producer, "literalHref");
        require(document.select("a[href]").stream().anyMatch(link -> literal.equals(link.attr("href"))), "UFA_LITERAL_NETFLIX_LINK_NOT_FOUND");
        URI target = uri(literal, Set.of("www.netflix.com", "netflix.com"));
        require(netflixId.equals(netflixId(target)), "UFA_NETFLIX_LINK_ID_MISMATCH");
        require(("https://www.netflix.com/title/" + netflixId).equals(text(producer, "normalizedTitleUrl")), "UFA_NORMALIZED_NETFLIX_URL_MISMATCH");
        String title = text(producer, "producerTitle");
        require(Titles.exactAny(List.of(title), candidate.titles()) && document.text().contains(title), "UFA_TITLE_NOT_CORROBORATED");
        String dateText = text(producer, "literalDateText");
        require(document.text().contains(dateText), "UFA_RELEASE_DATE_TEXT_NOT_FOUND");
        LocalDate date = LocalDate.parse(dateText, DateTimeFormatter.ofPattern("MMMM d, uuuu", Locale.ENGLISH));
        require(date.toString().equals(text(producer, "releaseDate")) && date.getYear() == year, "UFA_RELEASE_CONTEXT_CONFLICT");
    }

    private static JsonNode netflixMovie(String html, String id) throws Exception {
        Document document = Jsoup.parse(html);
        List<JsonNode> movies = new ArrayList<>();
        for (var script : document.select("script[type=application/ld+json]")) collectMovies(EvidenceStore.JSON.readTree(script.data()), movies);
        List<JsonNode> matching = new ArrayList<>();
        for (JsonNode movie : movies) {
            String url = movie.path("url").asText();
            if (!url.isBlank() && id.equals(netflixId(uri(url, Set.of("www.netflix.com", "netflix.com"))))) matching.add(movie);
        }
        require(matching.size() == 1, "ONE_COMPLETE_NETFLIX_MOVIE_JSONLD_REQUIRED");
        return matching.getFirst();
    }

    private static void collectMovies(JsonNode node, List<JsonNode> result) {
        if (node == null) return;
        if (node.isArray()) { for (JsonNode item : node) collectMovies(item, result); return; }
        if (!node.isObject()) return;
        JsonNode type = node.path("@type");
        if (type.asText().equals("Movie") || type.isArray() && iterable(type.elements()).stream().anyMatch(value -> "Movie".equals(value.asText()))) result.add(node);
        if (node.has("@graph")) collectMovies(node.path("@graph"), result);
    }

    private static boolean creativeSupport(JsonNode netflix, JsonNode tmdb) {
        Set<String> directors = names(netflix.path("directors")); directors.addAll(names(netflix.path("director")));
        Set<String> actors = names(netflix.path("actors")); actors.addAll(names(netflix.path("actor")));
        Set<String> tmdbDirectors = new LinkedHashSet<>();
        for (JsonNode person : tmdb.path("credits").path("crew")) if ("Director".equals(person.path("job").asText())) tmdbDirectors.add(person.path("name").asText());
        if (Titles.exactAny(directors, tmdbDirectors)) return true;
        Set<Integer> cast = new LinkedHashSet<>();
        for (JsonNode person : tmdb.path("credits").path("cast")) {
            int id = person.path("id").asInt();
            if (id > 0 && Titles.exactAny(actors, List.of(person.path("name").asText()))) cast.add(id);
        }
        return cast.size() >= 2;
    }

    private static Set<String> names(JsonNode value) {
        Set<String> names = new LinkedHashSet<>();
        if (value.isArray()) for (JsonNode item : value) names.addAll(names(item));
        else if (value.isObject() && value.path("name").isTextual()) names.add(value.path("name").asText());
        return names;
    }

    private record Source(URI url, String text) { }

    private static Source load(JsonNode reference, Set<String> hosts, boolean allowNetflixPartial) throws Exception {
        Path path = Path.of(text(reference, "metadataFile")).toAbsolutePath().normalize();
        byte[] metadataBytes = Files.readAllBytes(path);
        require(EvidenceStore.sha(metadataBytes).equals(text(reference, "metadataSha256")), "PRIMARY_SOURCE_METADATA_HASH_MISMATCH");
        JsonNode metadata = EvidenceStore.JSON.readTree(metadataBytes);
        require("PRIMARY_SOURCE_SNAPSHOT".equals(metadata.path("kind").asText()), "PRIMARY_SOURCE_KIND_REQUIRED");
        URI url = uri(text(metadata, "url"), hosts);
        require(metadata.path("status").asInt() == 200, "PRIMARY_SOURCE_HTTP_NOT_SUCCESSFUL");
        Instant.parse(text(metadata, "fetchedAt"));
        String error = metadata.path("error").asText("");
        if (!error.isBlank()) require(allowNetflixPartial && PARTIAL.equals(error) && metadata.has("retrievalComplete")
                && !metadata.path("retrievalComplete").asBoolean(), "PRIMARY_SOURCE_FETCH_INCOMPLETE_OR_BLOCKED");
        else require(metadata.path("retrievalComplete").asBoolean(), "PRIMARY_SOURCE_COMPLETENESS_REQUIRED");
        EvidenceStore.verify(path.toString());
        return new Source(url, readBody(path, metadata));
    }

    private static String readBody(Path metadataPath, JsonNode metadata) throws Exception {
        Path body = child(metadataPath.toAbsolutePath().normalize(), text(metadata, "bodyFile"));
        byte[] bytes;
        if ("identity".equals(metadata.path("bodyEncoding").asText())) bytes = Files.readAllBytes(body);
        else {
            require(Set.of("", "gzip").contains(metadata.path("bodyEncoding").asText()), "UNSUPPORTED_SOURCE_BODY_ENCODING");
            try (var input = new GZIPInputStream(Files.newInputStream(body))) { bytes = input.readAllBytes(); }
        }
        require(EvidenceStore.sha(bytes).equals(text(metadata, "sha256")), "SOURCE_BODY_HASH_MISMATCH");
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static Decision reviewed(Decision automatic, JsonNode review, Path envelope, String manifestHash) {
        ProviderMovie selected = automatic.candidates().stream().filter(movie -> movie.id() == review.path("tmdbId").asInt()
                && review.path("imdbId").asText().equals(movie.imdbId()) && "MOVIE".equals(movie.type())).findFirst().orElseThrow();
        var evidence = new LinkedHashSet<>(automatic.evidence());
        review.path("sources").fields().forEachRemaining(entry -> evidence.add(entry.getValue().path("metadataFile").asText()));
        evidence.add(envelope.toAbsolutePath().normalize().toString());
        var reasons = new ArrayList<>(automatic.reasons());
        reasons.add("INDEPENDENT_MANUAL_REVIEW:" + review.path("reviewer").asText());
        reasons.add("MANUAL_CASE_RATIONALE:" + review.path("caseRationale").asText());
        var queries = new ArrayList<>(automatic.queries());
        queries.add("INDEPENDENT_REVIEW_MANIFEST_SHA256:" + manifestHash);
        return new Decision(automatic.movieId(), automatic.fingerprint(), STATUS, RULE, selected.id(), selected.imdbId(),
                selected.titles().getFirst(), review.path("resolvedYear").asInt(), automatic.input(), automatic.posts(),
                automatic.candidates(), automatic.aliases(), automatic.years(), List.copyOf(evidence), List.copyOf(reasons),
                List.copyOf(queries), true, automatic.imdbRows());
    }

    private static Set<String> claims(JsonNode entity, String property) {
        Set<String> result = new LinkedHashSet<>();
        for (JsonNode claim : entity.path("claims").path(property)) {
            if ("deprecated".equals(claim.path("rank").asText())) continue;
            JsonNode snak = claim.path("mainsnak");
            if ("value".equals(snak.path("snaktype").asText()) && snak.path("datavalue").path("value").isTextual()) result.add(snak.path("datavalue").path("value").asText());
        }
        return result;
    }

    private static Set<String> rawTitles(JsonNode raw) {
        Set<String> result = new LinkedHashSet<>();
        addText(result, raw.path("title")); addText(result, raw.path("original_title"));
        for (JsonNode title : raw.path("alternative_titles").path("titles")) addText(result, title.path("title"));
        for (JsonNode title : raw.path("translations").path("translations")) addText(result, title.path("data").path("title"));
        return result;
    }

    private static void addText(Set<String> result, JsonNode node) { if (node.isTextual() && !node.asText().isBlank()) result.add(node.asText().strip()); }
    private static void addYear(Set<Integer> result, String date) { if (date.matches("[12][0-9]{3}.*")) result.add(Integer.parseInt(date.substring(0, 4))); }
    private static String netflixId(URI url) { Matcher matcher = NETFLIX_PATH.matcher(url.getPath()); return matcher.matches() ? matcher.group(1) : null; }

    private static URI uri(String text, Set<String> hosts) throws Exception {
        URI value = URI.create(text);
        require("https".equalsIgnoreCase(value.getScheme()) && value.getHost() != null
                && hosts.contains(value.getHost().toLowerCase(Locale.ROOT)) && value.getUserInfo() == null
                && (value.getPort() == -1 || value.getPort() == 443), "UNSUPPORTED_PRIMARY_SOURCE_URL");
        return value;
    }

    private static Path child(Path metadata, String relative) throws Exception {
        Path parent = metadata.getParent().toAbsolutePath().normalize();
        Path result = parent.resolve(relative).normalize();
        require(result.startsWith(parent), "INVALID_SOURCE_BODY_PATH");
        return result;
    }

    private static Set<Long> ids(JsonNode values) throws Exception {
        require(values.isArray(), "REVIEW_SCOPE_ARRAY_REQUIRED");
        Set<Long> ids = new TreeSet<>();
        for (JsonNode value : values) require(value.isIntegralNumber() && value.canConvertToLong() && value.asLong() > 0 && ids.add(value.asLong()), "INVALID_OR_DUPLICATED_REVIEW_SCOPE_ID");
        return ids;
    }

    private static int positiveInt(JsonNode object, String field) throws Exception { require(object.path(field).isIntegralNumber() && object.path(field).canConvertToInt() && object.path(field).asInt() > 0, "MISSING_POSITIVE_" + field); return object.path(field).asInt(); }
    private static String text(JsonNode object, String field) throws Exception { require(object.path(field).isTextual() && !object.path(field).asText().isBlank(), "MISSING_REVIEW_FIELD_" + field); return object.path(field).asText(); }
    private static void require(boolean condition, String error) throws IOException { if (!condition) throw new IOException(error); }
    private static <T> List<T> iterable(java.util.Iterator<T> iterator) { List<T> result = new ArrayList<>(); iterator.forEachRemaining(result::add); return result; }
    private static void immutableWrite(Path path, byte[] bytes) throws Exception { if (Files.exists(path)) require(java.util.Arrays.equals(Files.readAllBytes(path), bytes), "IMMUTABLE_REVIEW_EVIDENCE_CONFLICT"); else Files.write(path, bytes, StandardOpenOption.CREATE_NEW); }
}
