package com.clubhd.catalog.identity;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

/** TMDB candidate retrieval. Matching and acceptance belong to the decision policy. */
public final class TmdbLookup {
    private static final String BASE = "https://api.themoviedb.org/3";
    private static final ObjectMapper JSON = new ObjectMapper();
    private final EvidenceStore store;
    private final String token;
    private final int maxPages;
    private final int maxCandidates;
    private final Map<Integer, ProviderMovie> detailsCache = new ConcurrentHashMap<>();
    private final Map<Integer, Object> detailsLocks = new ConcurrentHashMap<>();
    private final Map<Integer, JsonNode> rawDetailsCache = new ConcurrentHashMap<>();
    private final Map<Integer, PersonNames> personCache = new ConcurrentHashMap<>();
    private final Map<Integer, Object> personLocks = new ConcurrentHashMap<>();
    private final Map<String, WikiSearch> wikiSearchCache = new ConcurrentHashMap<>();
    private final Map<String, WikiEntity> wikiEntityCache = new ConcurrentHashMap<>();
    private final Map<String, PersonNames> wikiPersonCache = new ConcurrentHashMap<>();
    private final Set<String> personAliasNotes = ConcurrentHashMap.newKeySet();

    public TmdbLookup(EvidenceStore store, String token) {
        this(store, token, 5, 50);
    }

    public TmdbLookup(EvidenceStore store, String token, int maxPages, int maxCandidates) {
        if (maxPages < 1 || maxCandidates < 1) throw new IllegalArgumentException("Positive search limits required");
        this.store = store;
        this.token = token == null ? "" : token.trim();
        this.maxPages = maxPages;
        this.maxCandidates = maxCandidates;
    }

    public record ProviderMovie(int id, String imdbId, List<String> titles, List<Integer> years,
                                List<String> directors, List<String> actors, String type,
                                List<String> evidence, String error, List<String> tmdbTitles, List<Integer> tmdbYears) {
        public ProviderMovie(int id,String imdbId,List<String> titles,List<Integer> years,List<String> directors,List<String> actors,String type,List<String> evidence,String error) {
            this(id,imdbId,titles,years,directors,actors,type,evidence,error,titles,years);
        }
        public ProviderMovie {
            tmdbTitles=tmdbTitles==null?titles:List.copyOf(tmdbTitles);
            tmdbYears=tmdbYears==null?years:List.copyOf(tmdbYears);
        }
    }

    public record LookupResult(List<ProviderMovie> movies, List<String> evidence,
                               boolean complete, String error) { }

    public LookupResult byImdb(String imdbId) throws Exception {
        if (imdbId == null || !imdbId.matches("tt[0-9]+")) {
            return new LookupResult(List.of(), List.of(), false, "INVALID_IMDB_ID");
        }
        if (token.isBlank()) return missingToken();
        var fetched = request("/find/" + imdbId + "?external_source=imdb_id&language=en-US");
        List<String> evidence = evidence(fetched);
        String error = failure(fetched);
        if (error != null) return new LookupResult(List.of(), evidence, false, error);
        JsonNode data = parse(fetched.body());
        if (!data.path("movie_results").isArray() || !data.path("tv_results").isArray()) {
            return new LookupResult(List.of(), evidence, false, "INVALID_TMDB_FIND_RESPONSE");
        }
        List<ProviderMovie> movies = new ArrayList<>();
        boolean complete = true;
        for (JsonNode row : data.path("movie_results")) {
            if (row.path("id").asInt() <= 0) {
                complete = false;
                continue;
            }
            ProviderMovie movie = byId(row.path("id").asInt());
            var allEvidence = new LinkedHashSet<>(evidence);
            allEvidence.addAll(movie.evidence());
            String itemError = movie.error();
            if (itemError == null && !imdbId.equals(movie.imdbId())) itemError = "CONFLICTING_OR_MISSING_IMDB_ID";
            if (itemError != null) complete = false;
            movies.add(new ProviderMovie(movie.id(), movie.imdbId(), movie.titles(), movie.years(),
                    movie.directors(), movie.actors(), movie.type(), List.copyOf(allEvidence), itemError, movie.tmdbTitles(), movie.tmdbYears()));
        }
        // Preserve non-film matches instead of calling the movie endpoint with a TV identifier.
        addNonMovies(movies, data.path("tv_results"), "TV", imdbId, evidence);
        addNonMovies(movies, data.path("tv_episode_results"), "TV_EPISODE", imdbId, evidence);
        return new LookupResult(List.copyOf(movies), evidence, complete,
                complete ? null : "INCOMPLETE_OR_CONFLICTING_TMDB_FIND");
    }

    public ProviderMovie byId(int tmdbId) throws Exception {
        if (tmdbId <= 0) return emptyMovie(tmdbId, "INVALID_TMDB_ID", List.of());
        if (token.isBlank()) return emptyMovie(tmdbId, "TMDB_TOKEN_REQUIRED", List.of());
        ProviderMovie existing = detailsCache.get(tmdbId);
        if (existing != null) return existing;
        // A cached snapshot also protects against duplicate network calls from concurrent workers.
        synchronized (detailsLocks.computeIfAbsent(tmdbId, ignored -> new Object())) {
            existing = detailsCache.get(tmdbId);
            if (existing != null) return existing;
            var fetched = request("/movie/" + tmdbId
                    + "?language=en-US&append_to_response=credits,external_ids,alternative_titles,translations,release_dates");
            List<String> evidence = evidence(fetched);
            String error = failure(fetched);
            ProviderMovie result;
            if (error != null) result = emptyMovie(tmdbId, error, evidence);
            else {
                JsonNode data = parse(fetched.body());
                if (data.path("id").asInt() != tmdbId || !data.path("title").isTextual()
                        || !data.path("credits").path("cast").isArray()
                        || !data.path("credits").path("crew").isArray()) {
                    result = emptyMovie(tmdbId, "INVALID_TMDB_MOVIE_RESPONSE", evidence);
                } else {
                    rawDetailsCache.put(tmdbId, data);
                    result = fromDetails(data, evidence);
                }
            }
            detailsCache.put(tmdbId, result);
            return result;
        }
    }

    public LookupResult search(String alias, Integer year) throws Exception {
        if (alias == null || alias.isBlank()) return new LookupResult(List.of(), List.of(), false, "EMPTY_ALIAS");
        if (token.isBlank()) return missingToken();
        String query = "/search/movie?query=" + URLEncoder.encode(alias, StandardCharsets.UTF_8)
                + "&language=en-US&include_adult=true" + (year == null ? "" : "&year=" + year);
        var evidence = new LinkedHashSet<String>();
        var rows = new LinkedHashMap<Integer, ProviderMovie>();
        int totalPages = 1;
        boolean complete = true;
        String error = null;
        for (int page = 1; page <= Math.min(totalPages, maxPages); page++) {
            var fetched = request(query + "&page=" + page);
            if (fetched.snapshotPath() != null) evidence.add(fetched.snapshotPath());
            error = failure(fetched);
            if (error != null) { complete = false; break; }
            JsonNode data = parse(fetched.body());
            if (!data.path("results").isArray() || !data.has("total_pages")) {
                complete = false;
                error = "INVALID_TMDB_SEARCH_RESPONSE";
                break;
            }
            totalPages = Math.max(1, data.path("total_pages").asInt());
            if (totalPages > maxPages) complete = false;
            for (JsonNode row : data.path("results")) {
                int id = row.path("id").asInt();
                if (id <= 0) { complete = false; error = "INVALID_TMDB_SEARCH_ID"; continue; }
                if (rows.containsKey(id)) continue;
                if (rows.size() >= maxCandidates) { complete = false; error = "TMDB_CANDIDATE_LIMIT"; break; }
                ProviderMovie movie = byId(id);
                rows.put(id, movie);
                evidence.addAll(movie.evidence());
                if (movie.error() != null) { complete = false; error = "TMDB_CANDIDATE_DETAILS_INCOMPLETE"; }
            }
            if (rows.size() >= maxCandidates && (page < totalPages || data.path("results").size() > rows.size())) {
                complete = false;
                error = "TMDB_CANDIDATE_LIMIT";
                break;
            }
        }
        if (!complete && error == null) error = "TMDB_SEARCH_PAGE_LIMIT";
        return new LookupResult(List.copyOf(rows.values()), List.copyOf(evidence), complete, error);
    }

    /**
     * Refines only the spelling of credited people from their own TMDB profiles.
     * One chosen label is retained for each person ID, so aliases do not inflate cast support.
     */
    public ProviderMovie withMatchedPersonNames(ProviderMovie movie, Collection<String> sourceDirectors,
                                                Collection<String> sourceActors) throws Exception {
        if (movie.error() != null || !"MOVIE".equals(movie.type())) return movie;
        List<String> directorAliases = personAliases(sourceDirectors);
        List<String> actorAliases = personAliases(sourceActors);
        if (directorAliases.isEmpty() && actorAliases.isEmpty()) return movie;
        JsonNode details = rawDetailsCache.get(movie.id());
        if (details == null) {
            ProviderMovie loaded = byId(movie.id());
            if (loaded.error() != null) return loaded;
            details = rawDetailsCache.get(movie.id());
        }
        if (details == null) return withError(movie, "MISSING_CREDIT_PERSON_IDENTITIES", movie.evidence());
        if ((!directorAliases.isEmpty() && hasMissingPersonId(details, true))
                || (!actorAliases.isEmpty() && hasMissingPersonId(details, false))) {
            return withError(movie, "MISSING_CREDIT_PERSON_ID", movie.evidence());
        }
        var evidence = new LinkedHashSet<>(movie.evidence());
        var errors = new LinkedHashSet<String>();
        List<String> directors = directorAliases.isEmpty() ? movie.directors()
                : matchedPeople(credits(details, true), directorAliases, 1, evidence, errors);
        List<String> actors = actorAliases.isEmpty() ? movie.actors()
                : matchedPeople(credits(details, false), actorAliases, Math.min(2, actorAliases.size()), evidence, errors);
        return new ProviderMovie(movie.id(), movie.imdbId(), movie.titles(), movie.years(), directors, actors,
                movie.type(), List.copyOf(evidence), errors.isEmpty() ? null : "PERSON_ALIASES_INCOMPLETE:" + String.join(",", errors), movie.tmdbTitles(), movie.tmdbYears());
    }

    /** Source-name hypotheses only; authoritative equivalence still requires a profile alias. */
    public static List<String> personAliases(Collection<String> sourceNames) {
        var result = new TreeSet<String>();
        if (sourceNames == null) return List.of();
        for (String source : sourceNames) {
            if (source == null || source.isBlank()) continue;
            for (String variant : Titles.aliases(source)) {
                result.add(variant);
                if ((source.contains("(") || source.contains("[")) && !variant.equals(source)) {
                    String withoutMarker = variant.replaceFirst("(?iu)^(?:AKA|a\\.k\\.a\\.)\\s*[:\\-]?\\s+", "").trim();
                    if (!withoutMarker.isBlank()) result.add(withoutMarker);
                }
            }
        }
        return List.copyOf(result);
    }

    private record PersonCredit(int id, String name) { }
    private record PersonNames(int id, String imdbId, List<String> names, List<String> evidence, String error) { }
    private record WikiSearch(List<String> ids, List<String> evidence, String error) { }
    private record WikiEntity(JsonNode entity, List<String> evidence, String error) { }

    /** Nontechnical rejections are retained separately from HTTP/schema failures. */
    public List<String> personAliasNotes() { return personAliasNotes.stream().sorted().toList(); }

    private static boolean hasMissingPersonId(JsonNode details, boolean directors) {
        for (JsonNode credit : details.path("credits").path(directors ? "crew" : "cast")) {
            if (directors && !"Director".equals(credit.path("job").asText())) continue;
            if (!credit.path("name").asText("").isBlank() && credit.path("id").asInt() <= 0) return true;
        }
        return false;
    }

    private static List<PersonCredit> credits(JsonNode details, boolean directors) {
        var people = new LinkedHashMap<Integer, PersonCredit>();
        for (JsonNode credit : details.path("credits").path(directors ? "crew" : "cast")) {
            if (directors && !"Director".equals(credit.path("job").asText())) continue;
            int id = credit.path("id").asInt();
            String name = credit.path("name").asText("").strip();
            if (id > 0 && !name.isEmpty()) people.putIfAbsent(id, new PersonCredit(id, name));
        }
        return List.copyOf(people.values());
    }

    private List<String> matchedPeople(List<PersonCredit> people, List<String> sourceNames, int targetMatches,
                                       Set<String> evidence, Set<String> errors) throws Exception {
        var labels = new LinkedHashMap<Integer, String>();
        var matchedIds = new LinkedHashSet<Integer>();
        for (PersonCredit person : people) {
            String exact = firstMatch(sourceNames, List.of(person.name()));
            labels.put(person.id(), exact == null ? person.name() : exact);
            if (exact != null) matchedIds.add(person.id());
        }
        if (sourceNames.isEmpty() || matchedIds.size() >= targetMatches) return List.copyOf(labels.values());
        var profiles = new LinkedHashMap<Integer, PersonNames>();
        // Prefer sufficient TMDB evidence before attempting an auxiliary provider.
        for (PersonCredit person : people) {
            if (matchedIds.contains(person.id())) continue;
            PersonNames names = person(person.id());
            profiles.put(person.id(), names);
            evidence.addAll(names.evidence());
            if (names.error() != null) { errors.add(names.error()); continue; }
            String matched = firstMatch(sourceNames, names.names());
            if (matched != null) { labels.put(person.id(), matched); matchedIds.add(person.id()); }
            if (matchedIds.size() >= targetMatches) break;
        }
        if (matchedIds.size() >= targetMatches) return List.copyOf(labels.values());
        for (PersonNames names : profiles.values()) {
            if (matchedIds.contains(names.id()) || names.error() != null) continue;
            PersonNames wikidata = wikidataPerson(names, sourceNames);
            evidence.addAll(wikidata.evidence());
            if (wikidata.error() != null) { errors.add(wikidata.error()); continue; }
            String matched = firstMatch(sourceNames, wikidata.names());
            if (matched != null) { labels.put(names.id(), matched); matchedIds.add(names.id()); }
            if (matchedIds.size() >= targetMatches) break;
        }
        return List.copyOf(labels.values());
    }

    private PersonNames person(int id) throws Exception {
        PersonNames existing = personCache.get(id);
        if (existing != null) return existing;
        synchronized (personLocks.computeIfAbsent(id, ignored -> new Object())) {
            existing = personCache.get(id);
            if (existing != null) return existing;
            var fetched = request("/person/" + id + "?language=en-US");
            List<String> evidence = evidence(fetched);
            String error = failure(fetched);
            String imdbId = null;
            var names = new LinkedHashSet<String>();
            if (error == null) {
                JsonNode data = parse(fetched.body());
                if (data.path("id").asInt() != id || !data.path("name").isTextual()
                        || data.path("name").asText().isBlank() || !data.path("also_known_as").isArray()) {
                    error = "INVALID_TMDB_PERSON_RESPONSE_" + id;
                } else {
                    String value = data.path("imdb_id").asText("");
                    if (value.matches("nm[0-9]+")) imdbId = value;
                    addText(names, data.path("name"));
                    for (JsonNode alias : data.path("also_known_as")) addText(names, alias);
                }
            }
            PersonNames result = new PersonNames(id, imdbId, List.copyOf(names), evidence, error);
            personCache.put(id, result);
            return result;
        }
    }

    /** Wikidata contributes spelling only after an exact, unique TMDB-person-ID join. */
    private PersonNames wikidataPerson(PersonNames person, List<String> observedNames) throws Exception {
        String key = person.id() + ":" + person.imdbId() + ":" + String.join("\n", observedNames);
        PersonNames cached = wikiPersonCache.get(key);
        if (cached != null) return cached;
        var evidence = new LinkedHashSet<String>();
        var errors = new LinkedHashSet<String>();
        var acceptedNames = new LinkedHashSet<String>();
        var inspectedEntities = new LinkedHashSet<String>();
        int queries = 0;
        for (String observed : observedNames) {
            if (queries >= 3) { personAliasNotes.add("WIKIDATA_PERSON_ALIAS_UNCONFIRMED:person=" + person.id() + ":SOURCE_QUERY_LIMIT"); break; }
            if (observed.isBlank() || observed.length() > 200) continue;
            queries++;
            WikiSearch search = wikiSearch(observed);
            evidence.addAll(search.evidence());
            if (search.error() != null) { errors.add(search.error()); continue; }
            for (String qid : search.ids()) {
                if (!inspectedEntities.add(qid)) continue;
                if (inspectedEntities.size() > 9) { personAliasNotes.add("WIKIDATA_PERSON_ALIAS_UNCONFIRMED:person=" + person.id() + ":ENTITY_LIMIT"); break; }
                WikiEntity fetched = wikiEntity(qid);
                evidence.addAll(fetched.evidence());
                if (fetched.error() != null) { errors.add(fetched.error()); continue; }
                JsonNode entity = fetched.entity();
                Set<String> tmdbIds = claimStrings(entity, "P4985");
                if (!tmdbIds.equals(Set.of(Integer.toString(person.id())))) {
                    personAliasNotes.add("WIKIDATA_PERSON_ALIAS_UNCONFIRMED:person=" + person.id() + ":entity=" + qid + ":TMDB_PERSON_ID_NOT_UNIQUE_OR_DIFFERENT");
                    continue;
                }
                Set<String> imdbIds = claimStrings(entity, "P345");
                if (imdbIds.size() > 1) {
                    personAliasNotes.add("WIKIDATA_PERSON_ALIAS_UNCONFIRMED:person=" + person.id() + ":entity=" + qid + ":IMDB_IDENTIFIERS_AMBIGUOUS");
                    continue;
                }
                if (person.imdbId() != null && !imdbIds.isEmpty() && !imdbIds.equals(Set.of(person.imdbId()))) {
                    personAliasNotes.add("WIKIDATA_PERSON_ALIAS_UNCONFIRMED:person=" + person.id() + ":entity=" + qid + ":IMDB_IDENTIFIER_CONFLICT");
                    continue;
                }
                Set<String> names = entityNames(entity);
                if (firstMatch(observedNames, List.copyOf(names)) != null) {
                    acceptedNames.addAll(names);
                    break;
                }
                personAliasNotes.add("WIKIDATA_PERSON_ALIAS_UNCONFIRMED:person=" + person.id() + ":entity=" + qid + ":NO_EXACT_DOCUMENTED_SOURCE_NAME");
            }
            if (!acceptedNames.isEmpty()) break;
        }
        PersonNames result = new PersonNames(person.id(), person.imdbId(), List.copyOf(acceptedNames), List.copyOf(evidence),
                errors.isEmpty() ? null : "WIKIDATA_PERSON_ALIASES_INCOMPLETE:" + String.join(",", errors));
        wikiPersonCache.put(key, result);
        return result;
    }

    private WikiSearch wikiSearch(String name) throws Exception {
        WikiSearch cached = wikiSearchCache.get(name);
        if (cached != null) return cached;
        String url = "https://www.wikidata.org/w/api.php?action=wbsearchentities&search="
                + URLEncoder.encode(name, StandardCharsets.UTF_8) + "&language=en&format=json&limit=3&type=item";
        var fetched = store.fetch(url, Map.of("Accept", "application/json"));
        List<String> evidence = evidence(fetched);
        String error = wikiFailure(fetched);
        var ids = new LinkedHashSet<String>();
        if (error == null) {
            try {
                JsonNode data = parse(fetched.body());
                if (data == null || !data.path("search").isArray() || data.path("success").asInt() != 1) error = "INVALID_WIKIDATA_SEARCH_RESPONSE";
                else for (JsonNode item : data.path("search")) {
                    String id = item.path("id").asText();
                    if (!id.matches("Q[1-9][0-9]*")) { error = "INVALID_WIKIDATA_SEARCH_ENTITY_ID"; continue; }
                    if (ids.size() < 3) ids.add(id);
                }
            } catch (com.fasterxml.jackson.core.JsonProcessingException exception) { error = "INVALID_WIKIDATA_SEARCH_JSON"; }
        }
        WikiSearch result = new WikiSearch(List.copyOf(ids), evidence, error);
        wikiSearchCache.put(name, result);
        return result;
    }

    private WikiEntity wikiEntity(String id) throws Exception {
        WikiEntity cached = wikiEntityCache.get(id);
        if (cached != null) return cached;
        if (!id.matches("Q[1-9][0-9]*")) return new WikiEntity(null, List.of(), "INVALID_WIKIDATA_ENTITY_ID");
        var fetched = store.fetch("https://www.wikidata.org/wiki/Special:EntityData/" + id + ".json", Map.of("Accept", "application/json"));
        List<String> evidence = evidence(fetched);
        String error = wikiFailure(fetched);
        JsonNode entity = null;
        if (error == null) {
            try {
                JsonNode data = parse(fetched.body());
                entity = data == null ? null : data.path("entities").path(id);
                if (entity == null || !entity.isObject() || !id.equals(entity.path("id").asText()) || entity.has("missing")) error = "INVALID_WIKIDATA_ENTITY_RESPONSE";
            } catch (com.fasterxml.jackson.core.JsonProcessingException exception) { error = "INVALID_WIKIDATA_ENTITY_JSON"; }
        }
        WikiEntity result = new WikiEntity(entity, evidence, error);
        wikiEntityCache.put(id, result);
        return result;
    }

    private static String wikiFailure(EvidenceStore.Fetch fetched) {
        if (fetched.error() != null && !fetched.error().isBlank()) return "WIKIDATA_FETCH_" + fetched.error();
        return fetched.httpStatus() == 200 ? null : "WIKIDATA_HTTP_" + fetched.httpStatus();
    }

    static Set<String> claimStrings(JsonNode entity, String property) {
        var values = new LinkedHashSet<String>();
        for (JsonNode claim : entity.path("claims").path(property)) {
            if ("deprecated".equals(claim.path("rank").asText())) continue;
            JsonNode snak = claim.path("mainsnak");
            if ("value".equals(snak.path("snaktype").asText()) && snak.path("datavalue").path("value").isTextual()) values.add(snak.path("datavalue").path("value").asText());
        }
        return values;
    }

    static Set<String> entityNames(JsonNode entity) {
        var names = new LinkedHashSet<String>();
        entity.path("labels").elements().forEachRemaining(label -> addText(names, label.path("value")));
        entity.path("aliases").elements().forEachRemaining(values -> {
            for (JsonNode alias : values) addText(names, alias.path("value"));
        });
        return names;
    }

    private static String firstMatch(List<String> sourceNames, List<String> providerNames) {
        for (String source : sourceNames) if (Titles.exactAny(List.of(source), providerNames)) return source;
        return null;
    }

    private static ProviderMovie withError(ProviderMovie movie, String error, List<String> evidence) {
        return new ProviderMovie(movie.id(), movie.imdbId(), movie.titles(), movie.years(), movie.directors(),
                movie.actors(), movie.type(), evidence, error, movie.tmdbTitles(), movie.tmdbYears());
    }

    static ProviderMovie fromDetails(JsonNode data, List<String> evidence) {
        var titles = new LinkedHashSet<String>();
        addText(titles, data.path("title"));
        addText(titles, data.path("original_title"));
        for (JsonNode item : data.path("alternative_titles").path("titles")) addText(titles, item.path("title"));
        for (JsonNode item : data.path("translations").path("translations")) addText(titles, item.path("data").path("title"));
        var years = new LinkedHashSet<Integer>();
        addYear(years, data.path("release_date").asText());
        for (JsonNode country : data.path("release_dates").path("results")) {
            for (JsonNode release : country.path("release_dates")) addYear(years, release.path("release_date").asText());
        }
        var directors = new LinkedHashSet<String>();
        var actors = new LinkedHashSet<String>();
        for (JsonNode credit : data.path("credits").path("crew")) {
            if ("Director".equals(credit.path("job").asText())) addText(directors, credit.path("name"));
        }
        for (JsonNode credit : data.path("credits").path("cast")) addText(actors, credit.path("name"));
        String imdb = validImdb(data.path("external_ids").path("imdb_id").asText(null));
        String rootImdb = validImdb(data.path("imdb_id").asText(null));
        String error = imdb != null && rootImdb != null && !imdb.equals(rootImdb) ? "CONFLICTING_TMDB_IMDB_FIELDS" : null;
        return new ProviderMovie(data.path("id").asInt(), imdb == null ? rootImdb : imdb,
                List.copyOf(titles), List.copyOf(years), List.copyOf(directors), List.copyOf(actors),
                "MOVIE", evidence, error);
    }

    private EvidenceStore.Fetch request(String path) throws Exception {
        return store.fetch(BASE + path, Map.of("Authorization", "Bearer " + token, "Accept", "application/json"));
    }

    private static String failure(EvidenceStore.Fetch fetched) {
        if (fetched.error() != null && !fetched.error().isBlank()) return "TMDB_FETCH_" + fetched.error();
        return fetched.httpStatus() == 200 ? null : "TMDB_HTTP_" + fetched.httpStatus();
    }

    private static List<String> evidence(EvidenceStore.Fetch fetched) {
        return fetched.snapshotPath() == null ? List.of() : List.of(fetched.snapshotPath());
    }

    private static JsonNode parse(String body) throws Exception {
        return JSON.readTree(body);
    }

    private static void addNonMovies(List<ProviderMovie> movies, JsonNode rows, String type,
                                     String imdbId, List<String> evidence) {
        for (JsonNode row : rows) {
            var titles = new LinkedHashSet<String>();
            addText(titles, row.path("name"));
            addText(titles, row.path("original_name"));
            var years = new LinkedHashSet<Integer>();
            addYear(years, row.path(type.equals("TV") ? "first_air_date" : "air_date").asText());
            movies.add(new ProviderMovie(row.path("id").asInt(), imdbId, List.copyOf(titles),
                    List.copyOf(years), List.of(), List.of(), type, evidence, null));
        }
    }

    private static void addText(Set<String> destination, JsonNode value) {
        if (value.isTextual() && !value.asText().isBlank()) destination.add(value.asText().strip());
    }

    private static void addYear(Set<Integer> years, String date) {
        if (date != null && date.matches("[12][0-9]{3}.*")) years.add(Integer.parseInt(date.substring(0, 4)));
    }

    private static String validImdb(String value) {
        return value != null && value.matches("tt[0-9]+") ? value : null;
    }

    private static ProviderMovie emptyMovie(int id, String error, List<String> evidence) {
        return new ProviderMovie(id, null, List.of(), List.of(), List.of(), List.of(), "MOVIE", evidence, error);
    }

    private static LookupResult missingToken() {
        return new LookupResult(List.of(), List.of(), false, "TMDB_TOKEN_REQUIRED");
    }
}
