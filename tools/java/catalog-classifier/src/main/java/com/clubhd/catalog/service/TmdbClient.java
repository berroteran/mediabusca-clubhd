package com.clubhd.catalog.service;

import com.clubhd.catalog.infrastructure.SqliteCatalogRepository.EnrichmentCandidate;
import com.clubhd.catalog.domain.CastCredit;
import com.clubhd.catalog.domain.DirectorCredit;
import com.clubhd.catalog.domain.TitleVariant;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Cliente mínimo de TMDb. No consulta ni extrae datos de IMDb. */
public final class TmdbClient {
    private static final String API_BASE = "https://api.themoviedb.org/3";
    private static final double MIN_AUTOMATIC_CONFIDENCE = 0.95;
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final String token;

    public TmdbClient(String token) {
        if (token == null || token.isBlank()) throw new IllegalArgumentException("TMDB_API_TOKEN no está configurado");
        this.token = token;
        this.httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build();
    }

    public LookupResult lookup(EnrichmentCandidate movie) throws IOException, InterruptedException {
        Candidate best = null;
        for (String searchTitle : searchTitles(movie.title())) {
            String query = URLEncoder.encode(searchTitle, StandardCharsets.UTF_8);
            JsonNode search = get("/search/movie?query=" + query + "&year=" + movie.releaseYear());
            Candidate candidate = bestCandidate(movie, search.path("results"));
            if (candidate != null && (best == null || candidate.confidence() > best.confidence())) best = candidate;
        }
        if (best == null) return LookupResult.notFound();
        if (best.confidence() < MIN_AUTOMATIC_CONFIDENCE) return LookupResult.ambiguous(best.title(), best.confidence());

        JsonNode details = getMovieDetails(best.id());
        return matchedFromDetails(best.title(), best.confidence(), best.id(), details);
    }

    public LookupResult lookupTmdbId(int tmdbMovieId) throws IOException, InterruptedException {
        JsonNode details = getMovieDetails(tmdbMovieId);
        return matchedFromDetails(details.path("title").asText(), 1.0, tmdbMovieId, details);
    }

    public RatingSnapshot lookupRating(int tmdbMovieId) throws IOException, InterruptedException {
        JsonNode details = get("/movie/" + tmdbMovieId + "?language=en-US");
        return new RatingSnapshot(details.path("vote_average").asDouble(), details.path("vote_count").asInt(), details.path("popularity").asDouble());
    }

    /** Resolves a director only when TMDb returns exactly one normalized name match. */
    public DirectorProfile lookupDirectorProfile(String directorName) throws IOException, InterruptedException {
        String query = URLEncoder.encode(directorName, StandardCharsets.UTF_8);
        List<JsonNode> exactMatches = new ArrayList<>();
        for (JsonNode person : get("/search/person?query=" + query + "&include_adult=false&language=en-US").path("results")) {
            if (comparable(directorName).equals(comparable(person.path("name").asText()))) exactMatches.add(person);
        }
        if (exactMatches.size() != 1) return DirectorProfile.notFound();
        JsonNode person = exactMatches.getFirst();
        int personId = person.path("id").asInt();
        if (personId <= 0) return DirectorProfile.notFound();
        String profilePath = person.path("profile_path").asText("");
        String profileImageUrl = profilePath.isBlank() ? null : "https://image.tmdb.org/t/p/w342" + profilePath;
        return new DirectorProfile(personId, profileImageUrl);
    }

    /** Uses the director credit of a verified film to disambiguate namesakes. */
    public DirectorProfile lookupDirectorProfileFromMovie(int tmdbMovieId, String directorName) throws IOException, InterruptedException {
        List<JsonNode> directors = new ArrayList<>();
        for (JsonNode member : get("/movie/" + tmdbMovieId + "/credits?language=en-US").path("crew")) {
            if ("Director".equals(member.path("job").asText()) && comparable(directorName).equals(comparable(member.path("name").asText()))) {
                directors.add(member);
            }
        }
        if (directors.size() != 1) return DirectorProfile.notFound();
        int personId = directors.getFirst().path("id").asInt();
        if (personId <= 0) return DirectorProfile.notFound();
        JsonNode person = get("/person/" + personId + "?language=en-US");
        String profilePath = person.path("profile_path").asText("");
        String profileImageUrl = profilePath.isBlank() ? null : "https://image.tmdb.org/t/p/w342" + profilePath;
        return new DirectorProfile(personId, profileImageUrl);
    }

    private LookupResult matchedFromDetails(String matchedTitle, double confidence, int tmdbId, JsonNode details) {
        JsonNode collection = details.path("belongs_to_collection");
        Integer collectionId = collection.isObject() && collection.hasNonNull("id") ? collection.path("id").asInt() : null;
        String collectionName = collectionId == null ? null : collection.path("name").asText(null);
        return LookupResult.matched(matchedTitle, confidence, tmdbId, details.path("external_ids").path("imdb_id").asText(null),
                collectionId, collectionName,
                textValues(details.path("production_countries"), "iso_3166_1"),
                details.path("original_language").asText(null),
                textValues(details.path("genres"), "name"),
                textValues(details.path("production_companies"), "name"),
                directors(details.path("credits").path("crew")),
                WritingCredits.names(details.path("credits").path("crew")),
                DirectingCredits.fromCrew(details.path("credits").path("crew")),
                cast(details.path("credits").path("cast")),
                titleVariants(details),
                presentation(details),
                videos(details.path("videos").path("results")),
                details.path("vote_average").asDouble(),
                details.path("vote_count").asInt(),
                details.path("popularity").asDouble(),
                textValues(details.path("keywords").path("keywords"), "name"));
    }

    private JsonNode getMovieDetails(int tmdbMovieId) throws IOException, InterruptedException {
        return get("/movie/" + tmdbMovieId + "?language=en-US&append_to_response=credits,keywords,external_ids,alternative_titles,translations,videos");
    }

    public CollectionReference collectionForMovie(int tmdbMovieId) throws IOException, InterruptedException {
        JsonNode collection = get("/movie/" + tmdbMovieId).path("belongs_to_collection");
        if (!collection.isObject() || !collection.hasNonNull("id")) return CollectionReference.none();
        return new CollectionReference(collection.path("id").asInt(), collection.path("name").asText(null));
    }

    public CollectionDetails collectionDetails(int tmdbCollectionId) throws IOException, InterruptedException {
        JsonNode collection = get("/collection/" + tmdbCollectionId + "?language=en-US");
        String posterPath = collection.path("poster_path").asText("");
        String posterUrl = posterPath.isBlank() ? null : "https://image.tmdb.org/t/p/w342" + posterPath;
        List<CollectionMember> members = new ArrayList<>();
        for (JsonNode part : collection.path("parts")) {
            int movieId = part.path("id").asInt();
            String title = part.path("title").asText();
            if (movieId <= 0 || title.isBlank()) continue;
            members.add(new CollectionMember(movieId, title, year(part.path("release_date").asText())));
        }
        members.sort(Comparator.comparingInt(CollectionMember::releaseYear).thenComparing(CollectionMember::title, String.CASE_INSENSITIVE_ORDER));
        return new CollectionDetails(posterUrl, members);
    }

    private JsonNode get(String pathAndQuery) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(API_BASE + pathAndQuery))
                .header("Authorization", "Bearer " + token).header("Accept", "application/json")
                .timeout(Duration.ofSeconds(30)).GET().build();
        IOException failure = null;
        for (int attempt = 1; attempt <= 4; attempt++) {
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200) return objectMapper.readTree(response.body());
            if (response.statusCode() != 429 && response.statusCode() < 500) {
                throw new IOException("TMDb respondió HTTP " + response.statusCode());
            }
            failure = new IOException("TMDb respondió HTTP " + response.statusCode() + " (intento " + attempt + ")");
            long retryAfterSeconds = response.headers().firstValue("Retry-After").map(this::parseRetryAfterSeconds).orElse((long) attempt);
            Thread.sleep(Math.min(retryAfterSeconds, 30) * 1_000L);
        }
        throw failure;
    }

    private long parseRetryAfterSeconds(String value) {
        try { return Long.parseLong(value); } catch (NumberFormatException ignored) { return 1L; }
    }

    private Candidate bestCandidate(EnrichmentCandidate movie, JsonNode results) {
        List<Candidate> candidates = new ArrayList<>();
        for (JsonNode result : results) {
            String title = result.path("title").asText();
            String originalTitle = result.path("original_title").asText();
            int year = year(result.path("release_date").asText());
            double titleConfidence = titleConfidence(movie.title(), title, originalTitle);
            if (titleConfidence == 0.0) continue;
            double confidence = year == movie.releaseYear() ? titleConfidence : Math.abs(year - movie.releaseYear()) <= 1 ? Math.min(titleConfidence, 0.95) : 0.80;
            candidates.add(new Candidate(result.path("id").asInt(), title, confidence));
        }
        return candidates.stream().max(Comparator.comparingDouble(Candidate::confidence)).orElse(null);
    }

    private static int year(String value) {
        if (value == null || value.length() < 4) return 0;
        try { return Integer.parseInt(value.substring(0, 4)); } catch (NumberFormatException ignored) { return 0; }
    }

    private static String comparable(String value) {
        return Normalizer.normalize(value == null ? "" : value, Normalizer.Form.NFKD)
                .replaceAll("\\p{M}", "").toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "");
    }

    private static double titleConfidence(String source, String title, String originalTitle) {
        String normalizedSource = comparable(source);
        if (normalizedSource.equals(comparable(title)) || normalizedSource.equals(comparable(originalTitle))) return 1.0;
        return Math.max(subsetConfidence(source, title), subsetConfidence(source, originalTitle));
    }

    private static double subsetConfidence(String source, String candidate) {
        Set<String> sourceTokens = titleTokens(source);
        Set<String> candidateTokens = titleTokens(candidate);
        if (candidateTokens.size() < 3 || sourceTokens.isEmpty()) return 0.0;
        return sourceTokens.containsAll(candidateTokens) || candidateTokens.containsAll(sourceTokens) ? 0.96 : 0.0;
    }

    private static Set<String> titleTokens(String value) {
        String normalized = Normalizer.normalize(value == null ? "" : value, Normalizer.Form.NFKD)
                .replaceAll("\\p{M}", "").toLowerCase(Locale.ROOT);
        Set<String> tokens = new HashSet<>();
        for (String token : normalized.split("[^\\p{L}\\p{N}]+")) {
            if (!token.isBlank()) tokens.add(normalizeRomanNumeral(token));
        }
        return tokens;
    }

    private static String normalizeRomanNumeral(String token) {
        return switch (token) {
            case "ii" -> "2";
            case "iii" -> "3";
            case "iv" -> "4";
            case "v" -> "5";
            case "vi" -> "6";
            case "vii" -> "7";
            case "viii" -> "8";
            case "ix" -> "9";
            case "x" -> "10";
            default -> token;
        };
    }

    private static List<String> searchTitles(String title) {
        LinkedHashSet<String> values = new LinkedHashSet<>();
        values.add(title);
        String withoutBrackets = title.replaceAll("\\s*\\[[^]]+\\]", "").replaceAll("\\s{2,}", " ").trim();
        if (!withoutBrackets.isBlank()) values.add(withoutBrackets);
        java.util.regex.Matcher brackets = java.util.regex.Pattern.compile("\\[([^]]+)]").matcher(title);
        while (brackets.find()) {
            String alternate = brackets.group(1).trim();
            if (alternate.length() >= 3) values.add(alternate);
        }
        String withoutTags = withoutBrackets.replaceAll("\\s*\\((?:TV|DC|Theatrical|Unrated|Extended|Remastered|Final Cut)\\)", "").trim();
        if (!withoutTags.isBlank()) values.add(withoutTags);
        return new ArrayList<>(values);
    }

    private static List<String> textValues(JsonNode entries, String field) {
        List<String> values = new ArrayList<>();
        for (JsonNode entry : entries) { String value = entry.path(field).asText(); if (!value.isBlank()) values.add(value); }
        return values;
    }

    private static List<String> directors(JsonNode crew) {
        List<String> values = new ArrayList<>();
        for (JsonNode member : crew) if ("Director".equals(member.path("job").asText())) {
            String name = member.path("name").asText(); if (!name.isBlank()) values.add(name);
        }
        return values;
    }

    private static List<CastCredit> cast(JsonNode cast) {
        List<CastCredit> values = new ArrayList<>();
        for (JsonNode member : cast) {
            int personId = member.path("id").asInt();
            String name = member.path("name").asText();
            if (personId <= 0 || name.isBlank()) continue;
            int order = member.path("order").asInt(Integer.MAX_VALUE);
            String profilePath = member.path("profile_path").asText("");
            String profileImageUrl = profilePath.isBlank() ? null : "https://image.tmdb.org/t/p/w185" + profilePath;
            values.add(new CastCredit(personId, name, member.path("character").asText(""), order, profileImageUrl));
        }
        values.sort(Comparator.comparingInt(CastCredit::castOrder));
        return values;
    }

    private static List<TitleVariant> titleVariants(JsonNode details) {
        List<TitleVariant> values = new ArrayList<>();
        String internationalTitle = details.path("title").asText();
        if (!internationalTitle.isBlank()) values.add(new TitleVariant(internationalTitle, "INTERNATIONAL", "en", ""));
        String originalTitle = details.path("original_title").asText();
        String originalLanguage = details.path("original_language").asText();
        if (!originalTitle.isBlank()) values.add(new TitleVariant(originalTitle, "ORIGINAL", originalLanguage, ""));
        for (JsonNode alternative : details.path("alternative_titles").path("titles")) {
            String title = alternative.path("title").asText();
            if (!title.isBlank()) values.add(new TitleVariant(title, "ALTERNATIVE", "", alternative.path("iso_3166_1").asText("")));
        }
        for (JsonNode translation : details.path("translations").path("translations")) {
            String title = translation.path("data").path("title").asText();
            if (!title.isBlank()) values.add(new TitleVariant(title, "LOCALIZED", translation.path("iso_639_1").asText(""),
                    translation.path("iso_3166_1").asText("")));
        }
        return values;
    }

    private static MoviePresentation presentation(JsonNode details) {
        String posterPath = details.path("poster_path").asText("");
        String posterUrl = posterPath.isBlank() ? null : "https://image.tmdb.org/t/p/w342" + posterPath;
        String originalLanguage = details.path("original_language").asText("");
        for (JsonNode translation : details.path("translations").path("translations")) {
            if (!"es".equals(translation.path("iso_639_1").asText())) continue;
            String overview = translation.path("data").path("overview").asText("").trim();
            if (!overview.isBlank()) return new MoviePresentation(posterUrl, overview, "es");
        }
        for (JsonNode translation : details.path("translations").path("translations")) {
            if (!originalLanguage.equals(translation.path("iso_639_1").asText())) continue;
            String overview = translation.path("data").path("overview").asText("").trim();
            if (!overview.isBlank()) return new MoviePresentation(posterUrl, overview, originalLanguage);
        }
        String overview = details.path("overview").asText("").trim();
        return new MoviePresentation(posterUrl, overview.isBlank() ? null : overview, overview.isBlank() ? null : "en");
    }

    private static List<MovieVideo> videos(JsonNode videos) {
        List<MovieVideo> values = new ArrayList<>();
        for (JsonNode video : videos) {
            String provider = video.path("site").asText("");
            String key = video.path("key").asText("");
            if (provider.isBlank() || key.isBlank()) continue;
            values.add(new MovieVideo(provider, key, video.path("name").asText(""), video.path("type").asText(""),
                    video.path("official").asBoolean(false), video.path("iso_639_1").asText(""),
                    video.path("iso_3166_1").asText(""), video.path("published_at").asText("")));
        }
        return values;
    }

    private record Candidate(int id, String title, double confidence) { }
    public record CollectionReference(Integer id, String name) {
        static CollectionReference none() { return new CollectionReference(null, null); }
    }
    public record CollectionMember(int tmdbMovieId, String title, int releaseYear) { }
    public record CollectionDetails(String posterUrl, List<CollectionMember> members) { }
    public record LookupResult(String status, String matchedTitle, double confidence, Integer tmdbId, String imdbId, Integer collectionId, String collectionName,
                               List<String> countries, String originalLanguage, List<String> genres, List<String> companies,
                               List<String> directors, List<String> writers, List<DirectorCredit> directorCredits, List<CastCredit> cast, List<TitleVariant> titleVariants,
                               MoviePresentation presentation, List<MovieVideo> videos,
                               double tmdbRating, int tmdbVoteCount, double tmdbPopularity, List<String> keywords) {
        static LookupResult matched(String title, double confidence, int tmdbId, String imdbId, Integer collectionId, String collectionName, List<String> countries,
                                    String language, List<String> genres, List<String> companies, List<String> directors, List<String> writers, List<DirectorCredit> directorCredits, List<CastCredit> cast, List<TitleVariant> titleVariants,
                                    MoviePresentation presentation, List<MovieVideo> videos,
                                    double tmdbRating, int tmdbVoteCount, double tmdbPopularity, List<String> keywords) {
            return new LookupResult("MATCHED", title, confidence, tmdbId, imdbId, collectionId, collectionName, countries, language, genres, companies, directors, writers, directorCredits, cast, titleVariants, presentation, videos, tmdbRating, tmdbVoteCount, tmdbPopularity, keywords);
        }
        static LookupResult ambiguous(String title, double confidence) {
            return new LookupResult("AMBIGUOUS", title, confidence, null, null, null, null, List.of(), null, List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), null, List.of(), 0.0, 0, 0.0, List.of());
        }
        static LookupResult notFound() {
            return new LookupResult("NOT_FOUND", null, 0.0, null, null, null, null, List.of(), null, List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), null, List.of(), 0.0, 0, 0.0, List.of());
        }
    }
    public record MoviePresentation(String posterUrl, String overview, String overviewLanguage) { }
    public record MovieVideo(String provider, String videoKey, String name, String type, boolean official,
                             String languageCode, String countryCode, String publishedAt) { }
    public record RatingSnapshot(double rating, int voteCount, double popularity) { }
    public record DirectorProfile(Integer tmdbPersonId, String profileImageUrl) {
        static DirectorProfile notFound() { return new DirectorProfile(null, null); }
        boolean matched() { return tmdbPersonId != null; }
    }
}
