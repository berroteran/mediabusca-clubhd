package com.clubhd.catalog.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.clubhd.catalog.infrastructure.CompactCatalogRepository;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.*;

/** Applies verified identities only; attempts and decisions remain in IdentityWorkStore. */
public final class IdentityCatalogApplier {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> TABLES = Set.of("movie", "links", "movie_metadata", "movie_presentation",
            "movie_cast", "actor_profile", "movie_video", "movie_award", "movie_collection", "collection_member",
            "collection_snapshot", "category", "movie_category", "director_profile", "editorial_collection",
            "editorial_collection_member", "editorial_pending_member", "imdb_rating_snapshot", "jellyfin_movie",
            "jellyfin_movie_quality", "jellyfin_catalog_match");
    private static final Set<String> FILM_TYPES = Set.of("movie", "short", "video", "tvmovie", "tvshort", "tvspecial");

    private IdentityCatalogApplier() { }

    public record ApplyIssue(String key, String reason) { }
    public record ApplyResult(int applied, int skipped, int needsReview, List<ApplyIssue> issues) {
        public ApplyResult { issues = List.copyOf(issues); }
    }

    public static ApplyResult apply(Path catalog, IdentityWorkStore store) throws SQLException, IOException {
        return apply(catalog, store, null);
    }

    public static ApplyResult apply(Path catalog, IdentityWorkStore store, String selectionKey)
            throws SQLException, IOException {
        if (!Files.isRegularFile(catalog)) throw new IOException("Existing catalog required: " + catalog);
        if (!catalog.toRealPath().equals(store.catalogPath().toRealPath()))
            throw new IOException("The work store belongs to a different catalog.");
        List<IdentityWorkStore.WorkItem> items = selectionKey == null ? store.all()
                : List.of(store.find(selectionKey).orElseThrow(() -> new IllegalArgumentException("Unknown work item: " + selectionKey)));
        int applied = 0, skipped = 0;
        List<ApplyIssue> issues = new ArrayList<>();
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + catalog.toAbsolutePath())) {
            control(c, "PRAGMA foreign_keys=ON");
            control(c, "PRAGMA busy_timeout=15000");
            validateTables(c);
            for (var item : items) {
                if (!Set.of("CONFIRMED", "IMDB_ONLY").contains(item.status())) { skipped++; continue; }
                boolean committed = false;
                control(c, "BEGIN IMMEDIATE");
                try {
                    // The write lock prevents a competing writer between the fingerprint check and UPDATE.
                    require(store.isCurrent(item), "STALE_WORK_ITEM");
                    var fresh = store.find(item.key()).orElseThrow(() -> new ReviewRequired("MISSING_WORK_ITEM"));
                    require(Objects.equals(fresh.fingerprint(), item.fingerprint())
                            && Objects.equals(fresh.status(), item.status()), "WORK_ITEM_CHANGED");
                    JsonNode candidate = confirmedCandidate(store.loadCandidates(item.key()), item.status(), item);
                    applyOne(c, item, candidate);
                    control(c, "COMMIT");
                    committed = true;
                } catch (SQLException | RuntimeException failure) {
                    if (!committed) control(c, "ROLLBACK");
                    String reason = failure instanceof ReviewRequired ? failure.getMessage()
                            : "APPLY_FAILED: " + failure.getMessage();
                    store.markReview(item.key(), reason);
                    issues.add(new ApplyIssue(item.key(), reason));
                } catch (IOException failure) {
                    control(c, "ROLLBACK");
                    throw failure;
                }
                if (committed) {
                    // If this auxiliary write fails, surface it. Never claim the catalog rolled back.
                    store.markApplied(item.key());
                    applied++;
                }
            }
        }
        return new ApplyResult(applied, skipped, issues.size(), issues);
    }

    private static JsonNode confirmedCandidate(List<JsonNode> candidates, String status,
                                              IdentityWorkStore.WorkItem item) throws ReviewRequired {
        List<JsonNode> confirmed = candidates.stream().filter(candidate ->
                Set.of("CONFIRMED", "IMDB_ONLY").contains(candidate.path("validation").asText())).toList();
        require(confirmed.size() == 1, "EXPECTED_ONE_CONFIRMED_CANDIDATE");
        JsonNode candidate = confirmed.getFirst();
        require(status.equals(candidate.path("validation").asText()), "CANDIDATE_STATUS_MISMATCH");
        require(FILM_TYPES.contains(candidate.path("type").asText().toLowerCase(Locale.ROOT))
                || ContinuousEditionProjection.isEditionCandidate(item, candidate), "UNSUPPORTED_WORK_TYPE");
        return candidate;
    }

    private static void applyOne(Connection c, IdentityWorkStore.WorkItem item, JsonNode candidate)
            throws SQLException, IOException, ReviewRequired {
        boolean imdbOnly = "IMDB_ONLY".equals(item.status());
        String imdb = text(candidate, "imdbId");
        Integer tmdb = candidate.path("tmdbId").canConvertToInt() ? candidate.path("tmdbId").intValue() : null;
        require(imdb == null || imdb.matches("tt[0-9]{5,12}"), "INVALID_IMDB_ID");
        require(imdbOnly ? imdb != null && tmdb == null : tmdb != null && tmdb > 0, "MISSING_CONFIRMED_ID");
        validateSourceLinks(c, item);

        List<MovieIdentity> matches = identities(c, tmdb, imdb);
        MovieIdentity existing = item.movieId() == null ? null : movie(c, item.movieId());
        if (item.movieId() != null) {
            require(existing != null, "SOURCE_MOVIE_MISSING");
            require(Objects.equals(existing.imdb(), blankToNull(item.oldImdbId()))
                    && Objects.equals(existing.tmdb(), item.oldTmdbId()), "SOURCE_IDS_CHANGED");
            require(matches.stream().noneMatch(row -> row.id() != item.movieId()), "IDENTITY_OCCUPIED_BY_ANOTHER_MOVIE");
        } else {
            require(matches.size() <= 1, "MULTIPLE_EXISTING_ID_MATCHES");
            if (!matches.isEmpty()) {
                existing = matches.getFirst();
                require(!imdbOnly || existing.tmdb() == null, "IMDB_ONLY_CANNOT_VERIFY_EXISTING_TMDB_PAIR");
                require(Objects.equals(existing.imdb(), imdb)
                        && (imdbOnly || Objects.equals(existing.tmdb(), tmdb)), "CONTRADICTORY_EXISTING_ID_PAIR");
                attachLinks(c, item, existing.id());
                return;
            }
        }

        boolean tmdbChanged = !Objects.equals(existing == null ? null : existing.tmdb(), tmdb);
        boolean identityChanged = existing == null || !Objects.equals(existing.imdb(), imdb)
                || (!imdbOnly && tmdbChanged);
        boolean replacingIdentity = existing != null &&
                ((existing.tmdb() != null && !Objects.equals(existing.tmdb(), tmdb) && !imdbOnly)
                || (existing.imdb() != null && !Objects.equals(existing.imdb(), imdb)));
        require(!imdbOnly || existing == null || existing.tmdb() == null,
                "IMDB_ONLY_CANNOT_VERIFY_EXISTING_TMDB_PAIR");
        if (replacingIdentity) rejectUnreconciledDependents(c, existing);

        JsonNode raw = null;
        boolean continuousEdition = candidate.has("continuousEdition");
        if (continuousEdition) {
            require(imdbOnly, "CONTINUOUS_EDITION_REQUIRES_IMDB_ONLY");
            try { raw = ContinuousEditionProjection.validatedMetadata(item, candidate); }
            catch (IllegalArgumentException invalid) { throw new ReviewRequired(invalid.getMessage()); }
        }
        if (!imdbOnly && (identityChanged || candidateRaw(candidate) != null))
            raw = verifiedRaw(candidate, tmdb, imdb);
        if (imdbOnly && replacingIdentity && hasIdentityMetadata(c, existing.id()))
            throw new ReviewRequired("IMDB_ONLY_CANNOT_REFRESH_EXISTING_METADATA");

        long movieId;
        if (existing == null) {
            require(item.movieId() == null, "ONLY_ORPHAN_LINKS_CAN_CREATE_MOVIES");
            String title = blankToNull(item.title());
            Integer year = item.year() != null ? item.year()
                    : candidate.path("year").canConvertToInt() ? candidate.path("year").intValue() : null;
            require(title != null && year != null && year > 1800 && year < 2200, "MISSING_SOURCE_TITLE_YEAR");
            try (PreparedStatement s = c.prepareStatement("INSERT INTO movie(canonical_title,release_label,release_year) VALUES(?,?,?) RETURNING id")) {
                bind(s, title, year.toString(), year);
                try (ResultSet r = s.executeQuery()) { r.next(); movieId = r.getLong(1); }
            }
        } else movieId = existing.id();

        if (imdbOnly) execute(c, "UPDATE movie SET imdb_id=?,match_status='IDENTIFIED_IMDB_ONLY' WHERE id=?", imdb, movieId);
        else execute(c, "UPDATE movie SET tmdb_id=?,imdb_id=?,match_status='MATCHED' WHERE id=?", tmdb, imdb, movieId);
        if (raw != null) replaceMetadata(c, movieId, candidate, raw);
        // The catalog may clear these fields in its tmdb_id-change trigger.
        // Populate them after the ID update, using only this identity's raw response.
        updateAdditionalMovieDetails(c, movieId, raw, identityChanged);
        if (item.movieId() == null) attachLinks(c, item, movieId);
    }

    private static void validateSourceLinks(Connection c, IdentityWorkStore.WorkItem item)
            throws SQLException, ReviewRequired {
        require(!item.linkIds().isEmpty() && item.linkIds().size() == item.urls().size(), "MISSING_SOURCE_LINKS");
        require(new HashSet<>(item.linkIds()).size() == item.linkIds().size(), "DUPLICATE_SOURCE_LINK_IDS");
        for (int i = 0; i < item.linkIds().size(); i++) {
            try (PreparedStatement s = c.prepareStatement("SELECT link,movie_id,is_pack FROM links WHERE id=?")) {
                bind(s, item.linkIds().get(i));
                try (ResultSet r = s.executeQuery()) {
                    require(r.next(), "SOURCE_LINK_MISSING");
                    require(Objects.equals(r.getString(1), item.urls().get(i)), "SOURCE_URL_CHANGED");
                    long owner = r.getLong(2); Long movieId = r.wasNull() ? null : owner;
                    require(Objects.equals(movieId, item.movieId()), "SOURCE_LINK_OWNER_CHANGED");
                    require(r.getInt(3) == 0, "PACK_NOT_AN_INDIVIDUAL_WORK");
                }
            }
        }
    }

    private static void attachLinks(Connection c, IdentityWorkStore.WorkItem item, long movieId)
            throws SQLException, ReviewRequired {
        for (long id : item.linkIds())
            require(execute(c, "UPDATE links SET movie_id=? WHERE id=? AND movie_id IS NULL", movieId, id) == 1,
                    "SOURCE_LINK_NO_LONGER_ORPHAN");
    }

    private static void rejectUnreconciledDependents(Connection c, MovieIdentity old)
            throws SQLException, ReviewRequired {
        for (String table : List.of("movie_award", "movie_category", "movie_collection", "jellyfin_catalog_match", "imdb_rating_snapshot"))
            require(!exists(c, "SELECT 1 FROM " + table + " WHERE movie_id=? LIMIT 1", old.id()), "UNRECONCILED_DEPENDENCY:" + table);
        require(!exists(c, "SELECT 1 FROM editorial_collection_member WHERE (? IS NOT NULL AND tmdb_id=?) OR (? IS NOT NULL AND imdb_id=?) LIMIT 1",
                old.tmdb(), old.tmdb(), old.imdb(), old.imdb()), "UNRECONCILED_DEPENDENCY:editorial_collection_member");
    }

    private static boolean hasIdentityMetadata(Connection c, long id) throws SQLException {
        for (String table : List.of("movie_metadata", "movie_presentation", "movie_cast", "movie_video"))
            if (exists(c, "SELECT 1 FROM " + table + " WHERE movie_id=? LIMIT 1", id)) return true;
        return false;
    }

    private static JsonNode verifiedRaw(JsonNode candidate, int tmdb, String imdb) throws ReviewRequired {
        JsonNode raw = candidateRaw(candidate);
        require(raw != null, "NEW_TMDB_RAW_DETAILS_REQUIRED");
        require(raw.path("id").asInt(-1) == tmdb, "RAW_TMDB_ID_MISMATCH");
        require(raw.path("external_ids").isObject() && raw.path("external_ids").has("imdb_id")
                && Objects.equals(text(raw.path("external_ids"), "imdb_id"), imdb), "RAW_IMDB_BRIDGE_MISMATCH");
        require(raw.path("genres").isArray() && raw.path("credits").path("cast").isArray()
                && raw.path("credits").path("crew").isArray() && raw.path("videos").path("results").isArray()
                && raw.has("overview") && raw.has("poster_path"), "INCOMPLETE_TMDB_RAW_DETAILS");
        require(!raw.has("media_type") || "movie".equals(raw.path("media_type").asText()), "RAW_NOT_A_MOVIE");
        return raw;
    }

    private static JsonNode candidateRaw(JsonNode candidate) {
        for (String key : List.of("rawDetails", "tmdbDetails", "raw", "details"))
            if (candidate.path(key).isObject()) return candidate.get(key);
        return null;
    }

    private static void updateAdditionalMovieDetails(Connection c, long id, JsonNode raw, boolean identityChanged)
            throws SQLException {
        Set<String> columns = new HashSet<>();
        try (Statement s = c.createStatement(); ResultSet rows = s.executeQuery("PRAGMA table_info(movie)")) {
            while (rows.next()) columns.add(rows.getString("name"));
        }
        String original = raw == null ? null : text(raw, "original_title");
        if (columns.contains("original_title") && (identityChanged || original != null))
            execute(c, "UPDATE movie SET original_title=? WHERE id=?", original == null ? null : original.strip(), id);

        Double rating = null;
        if (raw != null && raw.path("vote_average").isNumber() && raw.path("vote_count").canConvertToLong()
                && raw.path("vote_count").longValue() > 0) {
            double value = raw.path("vote_average").doubleValue();
            if (Double.isFinite(value) && value >= 0 && value <= 10) rating = value;
        }
        if (columns.contains("tmdb_rating") && (identityChanged || rating != null)) {
            String date = rating == null ? null : LocalDate.now(ZoneOffset.UTC).toString();
            if (columns.contains("tmdb_rating_date")) {
                if (identityChanged) execute(c, "UPDATE movie SET tmdb_rating=?,tmdb_rating_date=? WHERE id=?", rating, date, id);
                else execute(c, "UPDATE movie SET tmdb_rating=?,tmdb_rating_date=? WHERE id=? AND (tmdb_rating_date IS NULL OR tmdb_rating_date<=?)",
                        rating, date, id, date);
            }
            else execute(c, "UPDATE movie SET tmdb_rating=? WHERE id=?", rating, id);
        } else if (identityChanged && columns.contains("tmdb_rating_date")) {
            execute(c, "UPDATE movie SET tmdb_rating_date=NULL WHERE id=?", id);
        }
    }

    private static void replaceMetadata(Connection c, long id, JsonNode candidate, JsonNode raw)
            throws SQLException, IOException, ReviewRequired {
        List<String> genres = new ArrayList<>();
        for (JsonNode genre : raw.path("genres")) {
            require(text(genre, "name") != null, "INVALID_RAW_GENRE");
            genres.add(text(genre, "name"));
        }
        Set<String> directors = new LinkedHashSet<>();
        for (JsonNode crew : raw.path("credits").path("crew"))
            if ("Director".equals(crew.path("job").asText()) && text(crew, "name") != null) directors.add(text(crew, "name"));
        execute(c, "INSERT INTO movie_metadata(movie_id,original_language,genres,director_names) VALUES(?,?,?,?) ON CONFLICT(movie_id) DO UPDATE SET original_language=excluded.original_language,genres=excluded.genres,director_names=excluded.director_names",
                id, text(raw, "original_language"), JSON.writeValueAsString(genres), JSON.writeValueAsString(directors));
        Set<String> metadataColumns = new HashSet<>();
        try (Statement s = c.createStatement(); ResultSet columns = s.executeQuery("PRAGMA table_info(movie_metadata)")) {
            while (columns.next()) metadataColumns.add(columns.getString("name"));
        }
        if (metadataColumns.contains("writer_names"))
            execute(c, "UPDATE movie_metadata SET writer_names=? WHERE movie_id=?", JSON.writeValueAsString(WritingCredits.names(raw.path("credits").path("crew"))), id);
        if (metadataColumns.contains("director_credits"))
            execute(c, "UPDATE movie_metadata SET director_credits=? WHERE movie_id=?", JSON.writeValueAsString(DirectingCredits.fromCrew(raw.path("credits").path("crew"))), id);
        execute(c, "INSERT INTO movie_presentation(movie_id,poster_url,overview,overview_language) VALUES(?,?,?,?) ON CONFLICT(movie_id) DO UPDATE SET poster_url=excluded.poster_url,overview=excluded.overview,overview_language=excluded.overview_language",
                id, image(text(raw, "poster_path")), text(raw, "overview"), text(candidate, "overviewLanguage"));
        execute(c, "DELETE FROM movie_cast WHERE movie_id=?", id);
        Set<Integer> people = new HashSet<>();
        for (JsonNode cast : raw.path("credits").path("cast")) {
            int person = cast.path("id").asInt(-1);
            require(person > 0 && text(cast, "name") != null && cast.path("order").canConvertToInt(), "INVALID_RAW_CAST");
            if (!people.add(person)) continue;
            execute(c, "INSERT INTO movie_cast(movie_id,tmdb_person_id,person_name,character_name,cast_order) VALUES(?,?,?,?,?)",
                    id, person, text(cast, "name"), cast.path("character").asText(""), cast.path("order").intValue());
            if (text(cast, "profile_path") != null)
                execute(c, "INSERT INTO actor_profile(tmdb_person_id,profile_image_url) VALUES(?,?) ON CONFLICT(tmdb_person_id) DO UPDATE SET profile_image_url=COALESCE(NULLIF(actor_profile.profile_image_url,''),excluded.profile_image_url)", person, image(text(cast, "profile_path")));
        }
        execute(c, "DELETE FROM movie_video WHERE movie_id=?", id);
        Set<String> videos = new HashSet<>();
        for (JsonNode video : raw.path("videos").path("results")) {
            if (!"YouTube".equals(video.path("site").asText())) continue;
            String key = text(video, "key");
            require(key != null, "INVALID_RAW_VIDEO");
            if (!videos.add(key)) continue;
            execute(c, "INSERT INTO movie_video(movie_id,provider,video_key,video_type,official,language_code,published_at) VALUES(?,'YouTube',?,?,?,?,?)",
                    id, key, text(video, "type"), video.path("official").asBoolean() ? 1 : 0,
                    text(video, "iso_639_1"), text(video, "published_at"));
        }
    }

    private record MovieIdentity(long id, String imdb, Integer tmdb) { }

    private static MovieIdentity movie(Connection c, long id) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("SELECT id,imdb_id,tmdb_id FROM movie WHERE id=?")) {
            bind(s, id); try (ResultSet r = s.executeQuery()) { return r.next() ? identity(r) : null; }
        }
    }
    private static List<MovieIdentity> identities(Connection c, Integer tmdb, String imdb) throws SQLException {
        List<MovieIdentity> rows = new ArrayList<>();
        try (PreparedStatement s = c.prepareStatement("SELECT id,imdb_id,tmdb_id FROM movie WHERE (? IS NOT NULL AND tmdb_id=?) OR (? IS NOT NULL AND imdb_id=?)")) {
            bind(s, tmdb, tmdb, imdb, imdb);
            try (ResultSet r = s.executeQuery()) { while (r.next()) rows.add(identity(r)); }
        }
        return rows;
    }
    private static MovieIdentity identity(ResultSet r) throws SQLException {
        int tmdb = r.getInt(3); Integer value = r.wasNull() ? null : tmdb;
        return new MovieIdentity(r.getLong(1), blankToNull(r.getString(2)), value);
    }
    private static void validateTables(Connection c) throws SQLException, ReviewRequired {
        Set<String> actual = new HashSet<>();
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'")) {
            while (r.next()) actual.add(r.getString(1));
        }
        require(CompactCatalogRepository.hasCatalogTables(c, actual, TABLES), "EXPECTED_EXISTING_CATALOG");
    }
    private static boolean exists(Connection c, String sql, Object... args) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(sql)) { bind(s, args); try (ResultSet r = s.executeQuery()) { return r.next(); } }
    }
    private static int execute(Connection c, String sql, Object... args) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(sql)) { bind(s, args); return s.executeUpdate(); }
    }
    private static void control(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement()) { s.execute(sql); }
    }
    private static void bind(PreparedStatement s, Object... args) throws SQLException {
        for (int i = 0; i < args.length; i++) s.setObject(i + 1, args[i]);
    }
    private static String text(JsonNode node, String key) { return node.path(key).isTextual() ? blankToNull(node.path(key).textValue()) : null; }
    private static String blankToNull(String text) { return text == null || text.isBlank() ? null : text; }
    private static String image(String path) { return path == null ? null : "https://image.tmdb.org/t/p/w500" + path; }
    private static void require(boolean condition, String reason) throws ReviewRequired { if (!condition) throw new ReviewRequired(reason); }
    private static final class ReviewRequired extends SQLException {
        private ReviewRequired(String reason) { super(reason); }
    }
}
