package com.clubhd.catalog.infrastructure;

import com.clubhd.catalog.domain.CastCredit;
import com.clubhd.catalog.domain.MovieTitle;
import com.clubhd.catalog.domain.TitleVariant;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Files;
import java.sql.*;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;

/** Writes only the existing GUI columns. No schema migration or audit storage. */
public final class CompactCatalogRepository extends SqliteCatalogRepository {
    private final ObjectMapper json = new ObjectMapper();
    private final Map<String, Long> inventory = new HashMap<>();
    private final Map<Long, TmdbRatedMovie> receivedRatings = new LinkedHashMap<>();
    private List<JellyfinMovieInput> library = List.of();
    private String libraryParent;
    private final Map<String, String> libraryMatchMethods = new HashMap<>();
    private final Set<String> matchedLibraryItems = new HashSet<>();
    private static final Set<String> TABLES = Set.of("movie", "links", "movie_metadata", "movie_presentation",
        "movie_cast", "actor_profile", "movie_video", "movie_award", "movie_collection", "collection_member",
        "collection_snapshot", "category", "movie_category", "director_profile", "editorial_collection",
        "editorial_collection_member", "editorial_pending_member", "imdb_rating_snapshot", "jellyfin_movie",
        "jellyfin_movie_quality", "jellyfin_catalog_match");

    public CompactCatalogRepository(Path path) throws SQLException, IOException {
        super(path, false);
        try {
            Set<String> actual = new HashSet<>();
            try (Statement s = connection.createStatement(); ResultSet r = s.executeQuery(
                    "SELECT name FROM main.sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'")) {
                while (r.next()) actual.add(r.getString(1));
            }
            if (!hasCatalogTables(connection, actual, TABLES)) throw new SQLException("Se requieren las 21 tablas del catálogo compacto.");
            try (Statement s = connection.createStatement()) {
                s.executeQuery("SELECT original_title,tmdb_rating,tmdb_rating_date FROM movie LIMIT 0").close();
            }
            // Connection-local read projections. They do not change the SQLite file's schema.
            execute("CREATE TEMP VIEW source_link AS SELECT id,movie_id,link source_url,COALESCE(extracted_title,'')||CASE WHEN release_year IS NULL THEN '' ELSE ' ('||release_year||')' END source_title FROM main.links WHERE movie_id IS NOT NULL");
            execute("CREATE TEMP VIEW source_link_metadata AS SELECT id source_link_id,extracted_title parsed_title,release_year,quality,dual_audio,'[]' audio_languages,'[]' subtitle_languages,NULL parser_version,NULL updated_at,NULL version,variant edition,method FROM main.links");
            execute("CREATE TEMP VIEW external_match AS SELECT id movie_id,tmdb_id,imdb_id,canonical_title matched_title,0.0 confidence,match_status status,NULL updated_at FROM main.movie WHERE match_status IS NOT NULL");
            execute("CREATE TEMP VIEW movie_primary_title AS SELECT id movie_id,canonical_title inventory_title,NULL international_title,original_title,NULL updated_at FROM main.movie");
            try (Statement s = connection.createStatement(); ResultSet r = s.executeQuery("SELECT id,canonical_title,release_label,release_year FROM movie")) {
                while (r.next()) {
                    String key = new MovieTitle(r.getString(2), r.getString(3), r.getInt(4)).normalizedKey();
                    inventory.merge(key, r.getLong(1), (a, b) -> a.equals(b) ? a : -1L);
                }
            }
        } catch (SQLException | RuntimeException failure) {
            try { close(); } catch (SQLException closeFailure) { failure.addSuppressed(closeFailure); }
            throw failure;
        }
    }

    private int execute(String sql, Object... args) throws SQLException {
        try (PreparedStatement s = connection.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) s.setObject(i + 1, args[i]);
            return s.executeUpdate();
        }
    }
    private long countRows(String table) throws SQLException {
        try (Statement s = connection.createStatement(); ResultSet r = s.executeQuery("SELECT COUNT(*) FROM " + table)) { r.next(); return r.getLong(1); }
    }
    private static SQLException retired() { return new SQLException("Esta operación depende de información retirada del catálogo compacto."); }

    @Override public long upsertMovie(MovieTitle movie) throws SQLException {
        Long existing = inventory.get(movie.normalizedKey());
        if (existing != null) {
            if (existing < 0) throw new SQLException("Título de inventario ambiguo; no se fusionarán películas automáticamente.");
            return existing;
        }
        try (PreparedStatement s = connection.prepareStatement("INSERT INTO movie(canonical_title,release_label,release_year) VALUES(?,?,?) RETURNING id")) {
            s.setString(1, movie.title()); s.setString(2, movie.releaseLabel()); s.setInt(3, movie.releaseYear());
            try (ResultSet r = s.executeQuery()) { r.next(); long id = r.getLong(1); inventory.put(movie.normalizedKey(), id); return id; }
        }
    }
    @Override public Optional<Long> findMovieId(String displayName) throws SQLException {
        var parsed = MovieTitle.parse(displayName);
        if (parsed.isEmpty()) return Optional.empty();
        Long id = inventory.get(parsed.get().normalizedKey());
        if (id != null && id < 0) throw new SQLException("Título de inventario ambiguo.");
        return Optional.ofNullable(id);
    }
    private void saveLink(long movieId, String url, String title) throws SQLException {
        canonicalMovieId(movieId);
        var parsed = parseSourceLink(url, title);
        execute("INSERT INTO links(link,extracted_title,release_year,variant,quality,method,dual_audio,movie_id) VALUES(?,?,?,?,?,?,?,?) ON CONFLICT(link) DO UPDATE SET extracted_title=excluded.extracted_title,release_year=excluded.release_year,variant=excluded.variant,quality=excluded.quality,method=excluded.method,dual_audio=excluded.dual_audio,movie_id=excluded.movie_id",
            url, parsed.title(), parsed.releaseYear(), variant(parsed), parsed.quality(), methodFromSourceTitle(title), parsed.dualAudio() ? 1 : 0, movieId);
    }
    private static String variant(SourceLinkMetadata tags) {
        return java.util.stream.Stream.of(tags.version(), tags.edition()).filter(Objects::nonNull)
            .filter(value -> !value.isBlank()).reduce((a,b) -> a + " / " + b).orElse(null);
    }
    @Override public void upsertSourceLink(long movieId, String url, String title) throws SQLException { saveLink(movieId, url, title); }
    @Override public long retainOriginalLink(String url, String title, Path source, int ordinal) throws SQLException {
        try (PreparedStatement s = connection.prepareStatement("SELECT id FROM links WHERE link=?")) {
            s.setString(1, url); try (ResultSet r = s.executeQuery()) { if (r.next()) return r.getLong(1); }
        }
        var parsed = MovieTitle.parse(title);
        var tags = parsed.isPresent() ? parseSourceLink(url, title) : null;
        execute("INSERT INTO links(link,extracted_title,release_year,quality,method,variant,dual_audio) VALUES(?,?,?,?,?,?,?)",
            url, tags == null ? title : tags.title(), tags == null ? null : tags.releaseYear(), tags == null ? null : tags.quality(),
            methodFromSourceTitle(title), tags == null ? null : variant(tags), tags != null && tags.dualAudio() ? 1 : 0);
        try (PreparedStatement s = connection.prepareStatement("SELECT id FROM links WHERE link=?")) {
            s.setString(1, url); try (ResultSet r = s.executeQuery()) { r.next(); return r.getLong(1); }
        }
    }
    @Override public int refreshSourceLinkMetadata() { return 0; } // Tags are already the authoritative links columns.
    @Override public int backfillSourceLinkDetails() { return 0; }
    @Override public void assign(long movieId, int categoryId, String origin, String rule, String note, double confidence) throws SQLException {
        // A compact category assignment has no audit/provenance columns.
        if ("RULE".equals(origin)) note = null;
        try (PreparedStatement s = connection.prepareStatement("SELECT 1 FROM movie_category WHERE movie_id=? AND category_id=? AND note IS ?")) {
            s.setLong(1, movieId); s.setInt(2, categoryId); s.setString(3, note);
            try (ResultSet r = s.executeQuery()) { if (r.next()) return; }
        }
        execute("INSERT INTO movie_category(movie_id,category_id,note) VALUES(?,?,?)", movieId, categoryId, note);
    }
    @Override public void clearRuleAssignments(Collection<String> codes) throws SQLException { throw retired(); }
    @Override public int deleteNonRuleAssignments() throws SQLException { throw retired(); }
    @Override public int deleteRuleAssignments() throws SQLException { throw retired(); }
    @Override public void saveMetadata(long movieId, List<String> countries, String language, List<String> genres,
            List<String> companies, List<String> directors, List<String> keywords) throws SQLException, IOException {
        execute("INSERT INTO movie_metadata(movie_id,original_language,genres,director_names) VALUES(?,?,?,?) ON CONFLICT(movie_id) DO UPDATE SET original_language=excluded.original_language,genres=excluded.genres,director_names=excluded.director_names",
            movieId, language, json.writeValueAsString(genres), json.writeValueAsString(directors));
    }
    @Override public List<MetadataMovie> metadataMovies() throws SQLException { throw retired(); }
    @Override public void saveCast(long movieId, List<CastCredit> credits) throws SQLException {
        execute("DELETE FROM movie_cast WHERE movie_id=?", movieId);
        Map<Integer, CastCredit> unique = new LinkedHashMap<>();
        for (var credit : credits) unique.merge(credit.personId(), credit, (a,b) -> a.castOrder() <= b.castOrder() ? a : b);
        for (var credit : unique.values()) {
            execute("INSERT INTO movie_cast(movie_id,tmdb_person_id,person_name,character_name,cast_order) VALUES(?,?,?,?,?)",
                movieId, credit.personId(), credit.personName(), credit.characterName(), credit.castOrder());
            execute("INSERT INTO actor_profile(tmdb_person_id,profile_image_url) VALUES(?,?) ON CONFLICT(tmdb_person_id) DO UPDATE SET profile_image_url=COALESCE(excluded.profile_image_url,actor_profile.profile_image_url)", credit.personId(), credit.profileImageUrl());
        }
    }
    @Override public void savePresentation(long id, String poster, String overview, String language) throws SQLException {
        execute("INSERT INTO movie_presentation(movie_id,poster_url,overview,overview_language) VALUES(?,?,?,?) ON CONFLICT(movie_id) DO UPDATE SET poster_url=excluded.poster_url,overview=excluded.overview,overview_language=excluded.overview_language", id, poster, overview, language);
    }
    @Override public void saveVideos(long id, List<MovieVideoInput> videos) throws SQLException {
        execute("DELETE FROM movie_video WHERE movie_id=?", id);
        for (var video : videos) if ("YouTube".equals(video.provider()) && video.videoKey() != null && !video.videoKey().isBlank())
            execute("INSERT OR IGNORE INTO movie_video(movie_id,provider,video_key,video_type,official,language_code,published_at) VALUES(?,?,?,?,?,?,?)",
                id, video.provider(), video.videoKey(), video.type(), video.official() ? 1 : 0, video.languageCode(), video.publishedAt());
    }
    @Override public void saveTitleVariants(long id, List<TitleVariant> variants) throws SQLException {
        for (TitleVariant title : variants) {
            if ("ORIGINAL".equals(title.kind()) && title.title() != null && !title.title().isBlank()) {
                if (execute("UPDATE movie SET original_title=? WHERE id=?", title.title().strip(), id) != 1)
                    throw new SQLException("Película no encontrada: " + id);
                break;
            }
        }
    }
    public static boolean hasCatalogTables(Connection connection, Set<String> actual,
                                           Set<String> catalogTables) throws SQLException {
        if (actual.equals(catalogTables)) return true;
        Set<String> allowed = new HashSet<>(catalogTables);
        allowed.addAll(Set.of("work_item", "candidate", "attempt", "catalog_work_meta",
                "work_artifact", "work_artifact_ref"));
        if (!actual.equals(allowed)) return false;
        try (Statement statement = connection.createStatement();
             ResultSet marker = statement.executeQuery("SELECT 1 FROM catalog_work_meta WHERE version=1")) {
            return marker.next();
        }
    }

    @Override public int normalizeTitleVariants() throws SQLException { throw retired(); }
    public static void rejectInterfaceOutput(Path path) throws IOException {
        Path target = path.toAbsolutePath().normalize();
        for (Path output : List.of(Path.of("data/Club-HD 2026.sqlite"), Path.of("data/Club HD 2026.sqlite"),
                Path.of("shared/catalog-embedded.js"))) {
            Path absolute = output.toAbsolutePath().normalize();
            if (target.equals(absolute)
                    || (Files.exists(target) && Files.exists(absolute) && Files.isSameFile(target, absolute))) {
                throw new IOException("La proyección y el embebido solo se cambian con el publicador.");
            }
        }
    }

    @Override public void saveAward(long id, AwardRecord award) throws SQLException {
        String body = award.awardingBody();
        if ("Academy Awards".equalsIgnoreCase(body)) body = "Óscar";
        Set<String> columns = new HashSet<>();
        try (Statement statement = connection.createStatement();
             ResultSet schema = statement.executeQuery("PRAGMA main.table_info(movie_award)")) {
            while (schema.next()) columns.add(schema.getString("name"));
        }
        if (columns.contains("source_kind")) {
            super.saveAward(id, award);
            return;
        }
        if (!columns.contains("event_key")) {
            String fields = columns.contains("source_name") ? ",source_name" : "";
            String value = fields.isEmpty() ? "" : ",'Selección editorial Club-HD'";
            execute("INSERT INTO movie_award(movie_id,awarding_body,award_name,result" + fields
                    + ") SELECT ?,?,?,?" + value + " WHERE NOT EXISTS "
                    + "(SELECT 1 FROM movie_award WHERE movie_id=? AND awarding_body=? COLLATE NOCASE "
                    + "AND award_name=? COLLATE NOCASE AND result=?)",
                    id, body, award.awardName(), award.result(), id, body, award.awardName(), award.result());
            return;
        }
        execute("""
                INSERT OR IGNORE INTO movie_award(movie_id,awarding_body,award_name,result,event_key,source_name)
                SELECT ?,?,?,?,?,'Selección editorial Club-HD'
                WHERE NOT EXISTS (SELECT 1 FROM movie_award
                  WHERE movie_id=? AND awarding_body=? COLLATE NOCASE
                    AND award_name=? COLLATE NOCASE AND result=?)
                """, id, body, award.awardName(), award.result(),
                "editorial:" + body + ":" + award.awardName() + ":" + award.result(),
                id, body, award.awardName(), award.result());
    }
    @Override public void saveTmdbRating(long id, double rating, int votes, double popularity, LocalDate date) throws SQLException {
        if (!Double.isFinite(rating) || rating < 0 || rating > 10 || date == null)
            throw new IllegalArgumentException("Puntuación TMDB o fecha inválida.");
        if (votes < 1) return;
        canonicalMovieId(id);
        if (execute("UPDATE movie SET tmdb_rating=?,tmdb_rating_date=? WHERE id=? AND (tmdb_rating_date IS NULL OR tmdb_rating_date<=?)",
                rating, date.toString(), id, date.toString()) == 0) return;
        int category = ensureCategory("TMDB_7_5", "TMDb >= 7.5", 124);
        execute("DELETE FROM movie_category WHERE movie_id=? AND category_id=?", id, category);
        if (rating >= 7.5) assign(id, category, "RULE", "", null, 1);
        receivedRatings.put(id, new TmdbRatedMovie(id, rating, votes, popularity, date));
    }
    @Override public List<TmdbRatedMovie> latestTmdbRatings() { return List.copyOf(receivedRatings.values()); }
    @Override public void saveExternalMatch(long id, Integer tmdb, String imdb, String title, double confidence, String status) throws SQLException {
        if (execute("UPDATE movie SET tmdb_id=?,imdb_id=?,match_status=? WHERE id=?", tmdb, imdb, status, id) != 1) throw new SQLException("Película no encontrada: " + id);
    }
    @Override public void saveManualOverride(long id, int tmdb, String note) throws SQLException {
        canonicalMovieId(id); // Identification was saved by saveExternalMatch; discard audit-only note.
    }
    @Override public long upsertCommunityCollection(String a, String b, String c, String d, String e) throws SQLException { throw retired(); }
    @Override public void replaceCommunityCollectionMembers(long id, List<CommunityCollectionMemberInput> members) throws SQLException { throw retired(); }
    @Override public List<CommunityCollectionMembership> communityCollectionsForMovie(long id) { return List.of(); }
    @Override public void replaceEditorialCollection(EditorialCollectionInput item) throws SQLException {
        execute("INSERT INTO editorial_collection(collection_key,display_name,source_label,source_url,edition,selection_kind) VALUES(?,?,?,?,?,?) ON CONFLICT(collection_key) DO UPDATE SET display_name=excluded.display_name,source_label=excluded.source_label,source_url=excluded.source_url,edition=excluded.edition,selection_kind=excluded.selection_kind",
            item.key(), item.name(), item.sourceLabel(), item.sourceUrl(), item.edition(), item.kind());
        execute("DELETE FROM editorial_collection_member WHERE collection_key=?", item.key());
        execute("DELETE FROM editorial_pending_member WHERE collection_key=?", item.key());
        for (var member : item.members()) execute("INSERT INTO editorial_collection_member(collection_key,position,title,release_year,selection_year,tmdb_id,imdb_id,source_url) VALUES(?,?,?,?,?,?,?,?)",
            item.key(), member.position(), member.title(), member.releaseYear(), member.selectionYear(), member.tmdbId(), member.imdbId(), member.sourceUrl());
        for (var member : item.pendingMembers()) execute("INSERT INTO editorial_pending_member(collection_key,position,title,release_year,source_url,reason,review_kind) VALUES(?,?,?,?,?,?,?)",
            item.key(), member.position(), member.title(), member.releaseYear(), member.sourceUrl(), member.reason(), member.reviewKind());
    }
    @Override public List<EditorialCollectionInput> editorialCollections() throws SQLException { throw retired(); }
    @Override public void replaceCollectionMembers(int id, List<CollectionMemberInput> members, String poster) throws SQLException {
        execute("DELETE FROM collection_member WHERE tmdb_collection_id=?", id);
        for (var member : members) execute("INSERT INTO collection_member(tmdb_collection_id,tmdb_movie_id,title,release_year) VALUES(?,?,?,?)", id, member.tmdbMovieId(), member.title(), member.releaseYear());
        execute("INSERT INTO collection_snapshot(tmdb_collection_id,poster_url) VALUES(?,?) ON CONFLICT(tmdb_collection_id) DO UPDATE SET poster_url=excluded.poster_url", id, poster);
    }
    @Override public void saveDirectorProfile(String name, Integer person, String image, String status) throws SQLException {
        execute("INSERT INTO director_profile(director_name,profile_image_url) VALUES(?,?) ON CONFLICT(director_name) DO UPDATE SET profile_image_url=excluded.profile_image_url", name, image);
    }
    @Override public Optional<DirectorProfile> directorProfile(String name) throws SQLException {
        try (PreparedStatement s = connection.prepareStatement("SELECT profile_image_url FROM director_profile WHERE director_name=?")) {
            s.setString(1, name); try (ResultSet r = s.executeQuery()) { return r.next() ? Optional.of(new DirectorProfile(name, null, r.getString(1), r.getString(1) == null ? "NOT_FOUND" : "MATCHED")) : Optional.empty(); }
        }
    }
    @Override public List<TmdbMatchedMovie> matchedTmdbMoviesMissingCast() throws SQLException {
        List<TmdbMatchedMovie> result = new ArrayList<>();
        try (Statement s = connection.createStatement(); ResultSet r = s.executeQuery("SELECT id,tmdb_id FROM movie WHERE match_status='MATCHED' AND tmdb_id IS NOT NULL AND NOT EXISTS(SELECT 1 FROM movie_cast c WHERE c.movie_id=movie.id) ORDER BY id")) {
            while (r.next()) result.add(new TmdbMatchedMovie(r.getLong(1), r.getInt(2)));
        }
        return result;
    }
    @Override public List<TmdbMatchedMovie> matchedTmdbMoviesMissingTitles() throws SQLException {
        return matchedMoviesMissing("original_title IS NULL OR trim(original_title)=''");
    }
    @Override public List<TmdbMatchedMovie> matchedTmdbMoviesMissingRatings() throws SQLException {
        return matchedMoviesMissing("tmdb_rating IS NULL");
    }
    private List<TmdbMatchedMovie> matchedMoviesMissing(String condition) throws SQLException {
        List<TmdbMatchedMovie> result = new ArrayList<>();
        try (Statement s = connection.createStatement(); ResultSet r = s.executeQuery(
                "SELECT id,tmdb_id FROM movie WHERE match_status='MATCHED' AND tmdb_id IS NOT NULL AND (" + condition + ") ORDER BY id")) {
            while (r.next()) result.add(new TmdbMatchedMovie(r.getLong(1), r.getInt(2)));
        }
        return result;
    }
    @Override public List<TmdbMatchedMovie> matchedTmdbMoviesUpdatedSince(Instant since) throws SQLException { throw retired(); }
    @Override public void saveImdbRating(long id, double rating, int votes, LocalDate date) throws SQLException {
        try (PreparedStatement s = connection.prepareStatement("SELECT MAX(snapshot_date) FROM imdb_rating_snapshot WHERE movie_id=?")) {
            s.setLong(1, id); try (ResultSet r = s.executeQuery()) { if (r.next() && r.getString(1) != null && r.getString(1).compareTo(date.toString()) > 0) return; }
        }
        execute("DELETE FROM imdb_rating_snapshot WHERE movie_id=?", id);
        execute("INSERT INTO imdb_rating_snapshot(movie_id,rating,snapshot_date) VALUES(?,?,?)", id, rating, date.toString());
    }
    @Override public List<ImdbRatedMovie> latestImdbRatings() throws SQLException {
        List<ImdbRatedMovie> result = new ArrayList<>();
        try (Statement s = connection.createStatement(); ResultSet r = s.executeQuery("SELECT movie_id,rating,snapshot_date FROM imdb_rating_snapshot")) {
            while (r.next()) result.add(new ImdbRatedMovie(r.getLong(1), r.getDouble(2), 0, LocalDate.parse(r.getString(3))));
        }
        return result;
    }

    @Override public void replaceJellyfinLibrary(String parent, List<JellyfinMovieInput> movies) throws SQLException {
        if (parent == null || parent.isBlank()) throw new SQLException("Falta la biblioteca Jellyfin.");
        libraryParent = parent; library = List.copyOf(movies); libraryMatchMethods.clear(); matchedLibraryItems.clear();
        execute("DELETE FROM jellyfin_catalog_match"); execute("DELETE FROM jellyfin_movie_quality"); execute("DELETE FROM jellyfin_movie");
        for (var movie : library) {
            execute("INSERT INTO jellyfin_movie(jellyfin_item_id) VALUES(?)", movie.itemId());
            for (String quality : new HashSet<>(movie.qualities())) execute("INSERT INTO jellyfin_movie_quality(jellyfin_item_id,quality) VALUES(?,?)", movie.itemId(), quality);
        }
    }
    private int matchLibrary(String parent, String method) throws SQLException {
        if (!Objects.equals(parent, libraryParent)) throw new SQLException("Primero carga la biblioteca completa recibida de Jellyfin.");
        int matched = 0;
        String predicate = switch (method) { case "TMDB" -> "tmdb_id=?"; case "IMDB" -> "imdb_id=?"; default -> "canonical_title=? COLLATE NOCASE AND release_year=?"; };
        String identityStatus = switch (method) {
            case "IMDB" -> "match_status IN ('MATCHED','IDENTIFIED_IMDB_ONLY') AND ";
            case "TMDB" -> "match_status='MATCHED' AND ";
            default -> "";
        };
        for (var item : library) {
            if (matchedLibraryItems.contains(item.itemId())) continue;
            // TMDb is a secondary key only when Jellyfin has no IMDb identifier.
            if (method.equals("TMDB") && item.imdbId() != null && !item.imdbId().isBlank()) continue;
            Object key = method.equals("TMDB") ? item.tmdbId() : method.equals("IMDB") ? item.imdbId() : item.title();
            if (key == null || key.toString().isBlank() || method.equals("TITLE_YEAR") && item.productionYear() == null) continue;
            List<Long> candidates = new ArrayList<>();
            try (PreparedStatement s = connection.prepareStatement("SELECT id FROM movie WHERE " + identityStatus + predicate)) {
                s.setObject(1, key); if (method.equals("TITLE_YEAR")) s.setObject(2, item.productionYear());
                try (ResultSet r = s.executeQuery()) { while (r.next()) candidates.add(r.getLong(1)); }
            }
            if (candidates.isEmpty() || method.equals("TITLE_YEAR") && candidates.size() != 1) continue;
            for (long id : candidates) {
                execute("INSERT INTO jellyfin_catalog_match(movie_id,jellyfin_item_id) VALUES(?,?)", id, item.itemId());
                libraryMatchMethods.put(item.itemId() + "/" + id, method); matched++;
            }
            matchedLibraryItems.add(item.itemId());
        }
        return matched;
    }
    @Override public int matchJellyfinByTmdb(String parent) throws SQLException { return matchLibrary(parent, "TMDB"); }
    @Override public int matchJellyfinByImdb(String parent) throws SQLException { return matchLibrary(parent, "IMDB"); }
    @Override public int matchJellyfinByUniqueTitleYear(String parent) throws SQLException { return matchLibrary(parent, "TITLE_YEAR"); }
    @Override public JellyfinMatchSummary jellyfinMatchSummary(String parent) throws SQLException {
        if (!Objects.equals(parent, libraryParent)) throw new SQLException("La biblioteca no está cargada en este proceso.");
        int available = (int) countRows("(SELECT DISTINCT movie_id FROM jellyfin_catalog_match)");
        return new JellyfinMatchSummary(library.size(), (int) libraryMatchMethods.values().stream().filter("TMDB"::equals).count(),
            (int) libraryMatchMethods.values().stream().filter("IMDB"::equals).count(), (int) libraryMatchMethods.values().stream().filter("TITLE_YEAR"::equals).count(), available, (int) countRows("movie") - available);
    }
    @Override public Statistics statistics() throws SQLException {
        return new Statistics(countRows("movie"), countRows("links"), countRows("source_link_metadata"), countRows("category"), countRows("movie_category"),
            countRows("movie_metadata"), countRows("external_match"), countRows("movie_cast"), countRows("movie_award"), 0, 0);
    }
}
