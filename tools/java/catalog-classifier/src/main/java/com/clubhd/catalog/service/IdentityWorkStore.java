package com.clubhd.catalog.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/** Resumable identity work kept outside the read-only source catalog. */
public final class IdentityWorkStore implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> STATES = Set.of("PENDING", "REVIEW", "CONFIRMED", "IMDB_ONLY", "NO_MATCH", "ERROR", "APPLIED");
    private static final Set<Long> DEFERRED_LINKS = Set.of(744L, 6403L);
    private final Path catalogPath;
    private final String catalogIdentity;
    private final Connection work;
    private final boolean includeDeferred;

    public record WorkItem(String key, Long movieId, String title, Integer year,
                           List<Long> linkIds, List<String> urls, String oldImdbId,
                           Integer oldTmdbId, String fingerprint, String status, String reason,
                           List<String> sourceTitles, List<Integer> sourceYears) {
        public WorkItem {
            linkIds = List.copyOf(linkIds);
            urls = List.copyOf(urls);
            sourceTitles = List.copyOf(sourceTitles);
            sourceYears = List.copyOf(sourceYears);
        }
        public List<String> titles() { return sourceTitles; }
    }

    public IdentityWorkStore(Path catalogPath, Path workPath) throws SQLException, IOException {
        this(catalogPath,workPath,false);
    }
    public IdentityWorkStore(Path catalogPath, Path workPath,boolean includeDeferred) throws SQLException, IOException {
        this.includeDeferred=includeDeferred;
        this.catalogPath = catalogPath.toRealPath();
        if (!Files.isRegularFile(this.catalogPath)) throw new IOException("Source catalog must be an existing file");
        Path target = workPath.toAbsolutePath().normalize();
        Path parent = target.getParent();
        if (parent == null) throw new IOException("Identity work database requires a parent directory");
        Files.createDirectories(parent);
        target = parent.toRealPath().resolve(target.getFileName());
        boolean sameFile = target.equals(this.catalogPath)
                || Files.exists(target) && Files.isSameFile(this.catalogPath, target);
        this.catalogIdentity = sameFile ? maintenanceIdentity(this.catalogPath) : this.catalogPath.toString();
        work = DriverManager.getConnection("jdbc:sqlite:" + target);
        try (Statement statement = work.createStatement()) {
            statement.execute("PRAGMA foreign_keys=ON");
            statement.execute("PRAGMA busy_timeout=15000");
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS work_item(
                      work_key TEXT PRIMARY KEY, source_json TEXT NOT NULL,
                      fingerprint TEXT NOT NULL, status TEXT NOT NULL, reason TEXT,
                      active INTEGER NOT NULL DEFAULT 1 CHECK(active IN(0,1)), updated_at TEXT NOT NULL)
                    """);
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS candidate(
                      work_key TEXT NOT NULL, position INTEGER NOT NULL, candidate_json TEXT NOT NULL,
                      PRIMARY KEY(work_key,position), FOREIGN KEY(work_key) REFERENCES work_item(work_key))
                    """);
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS attempt(
                      id INTEGER PRIMARY KEY, work_key TEXT NOT NULL, source TEXT NOT NULL,
                      query_text TEXT NOT NULL, status TEXT NOT NULL, body TEXT, created_at TEXT NOT NULL,
                      FOREIGN KEY(work_key) REFERENCES work_item(work_key))
                    """);
            statement.execute("CREATE INDEX IF NOT EXISTS attempt_lookup ON attempt(source,query_text,id)");
            try (ResultSet existing = statement.executeQuery("SELECT source_json FROM work_item")) {
                while (existing.next()) {
                    JsonNode saved = JSON.readTree(existing.getString(1));
                    if (!saved.path("catalogPath").asText().equals(this.catalogIdentity))
                        throw new IOException("Identity work database belongs to another catalog");
                }
            }
        } catch (SQLException | IOException failure) {
            try { work.close(); } catch (SQLException closeFailure) { failure.addSuppressed(closeFailure); }
            throw failure;
        }
    }

    public static String maintenanceIdentity(Path path) throws SQLException, IOException {
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + path.toUri() + "?mode=ro");
             Statement statement = connection.createStatement();
             ResultSet tables = statement.executeQuery(
                     "SELECT 1 FROM sqlite_schema WHERE type='table' AND name='catalog_work_meta'")) {
            if (!tables.next()) throw new IOException("Identity work cannot write to the interface database");
            try (Statement marker = connection.createStatement();
                 ResultSet result = marker.executeQuery("SELECT source_catalog FROM catalog_work_meta WHERE version=1")) {
                if (result.next()) return result.getString(1);
            }
        }
        throw new IOException("Uninitialized maintenance database");
    }

    public Path catalogPath() { return catalogPath; }

    /** Refreshes queue inputs, preserving an unchanged result and its candidates. */
    public int refresh(Set<Long> conflictMovieIds) throws SQLException, IOException {
        Objects.requireNonNull(conflictMovieIds, "conflictMovieIds");
        Map<String, Group> groups = readGroups();
        int selected = 0;
        work.setAutoCommit(false);
        try {
            try (Statement statement = work.createStatement()) { statement.executeUpdate("UPDATE work_item SET active=0"); }
            for (Group group : groups.values()) {
                WorkItem item = group.item();
                Optional<WorkItem> existing = find(item.key());
                boolean retainedConflict=existing.isPresent()&&!blank(existing.get().oldImdbId())&&!existing.get().status().equals("APPLIED");
                if (group.movieId != null && !blank(group.imdbId) && !conflictMovieIds.contains(group.movieId)&&!retainedConflict) continue;
                boolean unchanged = existing.isPresent() && (existing.get().fingerprint().equals(item.fingerprint())
                        || "APPLIED".equals(existing.get().status()) && sameAppliedSource(group));
                String status = unchanged ? existing.get().status() : "PENDING";
                String reason = unchanged ? existing.get().reason() : null;
                try (PreparedStatement statement = work.prepareStatement("""
                        INSERT INTO work_item(work_key,source_json,fingerprint,status,reason,active,updated_at)
                        VALUES(?,?,?,?,?,1,?) ON CONFLICT(work_key) DO UPDATE SET
                        source_json=excluded.source_json,fingerprint=excluded.fingerprint,status=excluded.status,
                        reason=excluded.reason,active=1,updated_at=excluded.updated_at
                        """)) {
                    statement.setString(1, item.key());
                    statement.setString(2, encode(item, group));
                    statement.setString(3, item.fingerprint());
                    statement.setString(4, status);
                    statement.setString(5, reason);
                    statement.setString(6, Instant.now().toString());
                    statement.executeUpdate();
                }
                if (!unchanged) deleteCandidates(item.key());
                selected++;
            }
            work.commit();
        } catch (SQLException | IOException | RuntimeException failure) {
            work.rollback();
            throw failure;
        } finally { work.setAutoCommit(true); }
        return selected;
    }

    /** Only fresh or technically failed jobs are retried automatically. */
    public List<WorkItem> pending() throws SQLException, IOException {
        return items("WHERE active=1 AND status IN ('PENDING','ERROR')");
    }

    /** Active inventory only; historical jobs remain available through find. */
    public List<WorkItem> all() throws SQLException, IOException { return items("WHERE active=1"); }

    public Optional<WorkItem> find(String key) throws SQLException, IOException {
        try (PreparedStatement statement = work.prepareStatement("SELECT source_json,status,reason FROM work_item WHERE work_key=?")) {
            statement.setString(1, key);
            try (ResultSet result = statement.executeQuery()) { return result.next() ? Optional.of(readItem(result)) : Optional.empty(); }
        }
    }

    public List<JsonNode> loadCandidates(String key) throws SQLException, IOException {
        List<JsonNode> result = new ArrayList<>();
        try (PreparedStatement statement = work.prepareStatement("SELECT candidate_json FROM candidate WHERE work_key=? ORDER BY position")) {
            statement.setString(1, key);
            try (ResultSet rows = statement.executeQuery()) { while (rows.next()) result.add(JSON.readTree(rows.getString(1))); }
        }
        return List.copyOf(result);
    }

    public List<JsonNode> retainedNominations(String key) throws SQLException, IOException {
        Map<String,JsonNode> retained=new LinkedHashMap<>();
        try(var q=work.prepareStatement("SELECT body FROM attempt WHERE work_key=? AND source='DISCOVERY' AND status='NOMINATED' AND body IS NOT NULL ORDER BY id")) {
            q.setString(1,key);try(var r=q.executeQuery()){while(r.next()){JsonNode n=JSON.readTree(r.getString(1));if(n!=null&&n.isObject())retained.put(n.toString(),n);}}
        }
        return List.copyOf(retained.values());
    }

    public List<JsonNode> postEvidence(WorkItem item) throws SQLException, IOException {
        Map<String,JsonNode> latest=new LinkedHashMap<>();
        try(var q=work.prepareStatement("SELECT body FROM attempt WHERE work_key=? AND source='POST_PARSED' ORDER BY id")) {
            q.setString(1,item.key());try(var r=q.executeQuery()){while(r.next()) {
                JsonNode n=JSON.readTree(r.getString(1));
                if(n!=null&&item.urls().contains(n.path("sourceUrl").asText())&&Set.of("OK","PARSED").contains(n.path("status").asText()))latest.put(n.path("sourceUrl").asText(),n);
            }}
        }
        return List.copyOf(latest.values());
    }

    public void saveOutcome(WorkItem item, String status, List<JsonNode> candidates, String reason) throws SQLException, IOException {
        requireState(status);
        List<String> serialized = new ArrayList<>();
        for (JsonNode candidate : candidates) {
            if (candidate == null || !candidate.isObject()) throw new IllegalArgumentException("A candidate must be a JSON object");
            serialized.add(JSON.writeValueAsString(candidate));
        }
        work.setAutoCommit(false);
        try {
            try (PreparedStatement statement = work.prepareStatement("UPDATE work_item SET status=?,reason=?,updated_at=? WHERE work_key=? AND fingerprint=? AND active=1")) {
                statement.setString(1, status);
                statement.setString(2, reason);
                statement.setString(3, Instant.now().toString());
                statement.setString(4, item.key());
                statement.setString(5, item.fingerprint());
                if (statement.executeUpdate() != 1) throw new SQLException("Source work item changed or is inactive: " + item.key());
            }
            deleteCandidates(item.key());
            try (PreparedStatement statement = work.prepareStatement("INSERT INTO candidate(work_key,position,candidate_json) VALUES(?,?,?)")) {
                for (int i = 0; i < serialized.size(); i++) {
                    statement.setString(1, item.key()); statement.setInt(2, i); statement.setString(3, serialized.get(i)); statement.addBatch();
                }
                statement.executeBatch();
            }
            work.commit();
        } catch (SQLException | RuntimeException failure) {
            work.rollback(); throw failure;
        } finally { work.setAutoCommit(true); }
    }

    /** Attempts are append-only, including unsuccessful requests and source discovery. */
    public synchronized void logAttempt(String key, String source, String query, String status, String body) throws SQLException {
        try (PreparedStatement statement = work.prepareStatement("INSERT INTO attempt(work_key,source,query_text,status,body,created_at) VALUES(?,?,?,?,?,?)")) {
            statement.setString(1, key); statement.setString(2, source); statement.setString(3, query);
            statement.setString(4, status); statement.setString(5, body); statement.setString(6, Instant.now().toString());
            statement.executeUpdate();
        }
    }

    /** Reuses retained successful JSON responses; errors are never cached as success. */
    public Optional<JsonNode> cachedResponse(String source, String query) throws SQLException {
        try (PreparedStatement statement = work.prepareStatement("SELECT body FROM attempt WHERE source=? AND query_text=? AND status IN ('200','HTTP_200','HTTP200','OK','SUCCESS') AND body IS NOT NULL AND created_at>=? ORDER BY id DESC")) {
            statement.setString(1, source); statement.setString(2, query);
            statement.setString(3, Instant.now().minusSeconds(86400).toString());
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    try {
                        JsonNode response = JSON.readTree(result.getString(1));
                        if (response != null) return Optional.of(response);
                    } catch (IOException ignored) { /* Non-JSON success logs are not HTTP cache entries. */ }
                }
            }
        }
        return Optional.empty();
    }

    /** Caller must commit the catalog transaction before marking its auxiliary job applied. */
    public void markApplied(String key) throws SQLException, IOException {
        WorkItem item = find(key).orElseThrow(() -> new SQLException("Unknown identity work item: " + key));
        Map<String, Group> groups = readGroups();
        Group current = groups.get(key);
        if (current == null) current = groups.values().stream()
                .filter(group -> group.movieId != null && group.links.stream().map(link -> ((Number) link.get("id")).longValue()).toList().containsAll(item.linkIds()))
                .findFirst().orElse(null);
        if (current == null) throw new SQLException("Applied identity no longer has its source links: " + key);
        List<JsonNode> candidates = loadCandidates(key);
        List<Integer> selected = new ArrayList<>();
        for (int i = 0; i < candidates.size(); i++) {
            JsonNode candidate = candidates.get(i);
            if (Set.of("CONFIRMED", "IMDB_ONLY").contains(candidate.path("validation").asText()) && matchesSuppliedIds(candidate, current)) selected.add(i);
        }
        if (selected.size() != 1) throw new SQLException("Catalog IDs do not match one confirmed retained candidate: " + key);
        work.setAutoCommit(false);
        try {
            int index = selected.getFirst();
            var applied = (com.fasterxml.jackson.databind.node.ObjectNode) candidates.get(index);
            applied.put("applied", true);
            if (current.imdbId == null) applied.putNull("appliedImdbId"); else applied.put("appliedImdbId", current.imdbId);
            if (current.tmdbId == null) applied.putNull("appliedTmdbId"); else applied.put("appliedTmdbId", current.tmdbId);
            try (PreparedStatement statement = work.prepareStatement("UPDATE candidate SET candidate_json=? WHERE work_key=? AND position=?")) {
                statement.setString(1, JSON.writeValueAsString(applied)); statement.setString(2, key); statement.setInt(3, index); statement.executeUpdate();
            }
            changeStatus(key, "APPLIED", "Confirmed identity applied to catalog");
            work.commit();
        } catch (SQLException | IOException | RuntimeException failure) {
            work.rollback(); throw failure;
        } finally { work.setAutoCommit(true); }
    }
    public void markReview(String key, String reason) throws SQLException { changeStatus(key, "REVIEW", reason); }

    public boolean isCurrent(WorkItem item) throws SQLException, IOException {
        Group group = readGroups().get(item.key());
        return group != null && group.item().fingerprint().equals(item.fingerprint());
    }

    private void changeStatus(String key, String status, String reason) throws SQLException {
        requireState(status);
        try (PreparedStatement statement = work.prepareStatement("UPDATE work_item SET status=?,reason=?,updated_at=? WHERE work_key=?")) {
            statement.setString(1, status); statement.setString(2, reason); statement.setString(3, Instant.now().toString()); statement.setString(4, key);
            if (statement.executeUpdate() != 1) throw new SQLException("Unknown identity work item: " + key);
        }
    }

    private List<WorkItem> items(String clause) throws SQLException, IOException {
        List<WorkItem> result = new ArrayList<>();
        try (Statement statement = work.createStatement(); ResultSet rows = statement.executeQuery("SELECT source_json,status,reason FROM work_item " + clause + " ORDER BY work_key")) {
            while (rows.next()) result.add(readItem(rows));
        }
        return List.copyOf(result);
    }

    private static WorkItem readItem(ResultSet row) throws SQLException, IOException {
        WorkItem original = JSON.treeToValue(JSON.readTree(row.getString(1)).path("item"), WorkItem.class);
        return new WorkItem(original.key(), original.movieId(), original.title(), original.year(), original.linkIds(), original.urls(),
                original.oldImdbId(), original.oldTmdbId(), original.fingerprint(), row.getString(2), row.getString(3), original.sourceTitles(), original.sourceYears());
    }

    private String encode(WorkItem item, Group group) throws IOException {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("catalogPath", catalogIdentity); envelope.put("source", group.source()); envelope.put("item", item);
        return JSON.writeValueAsString(envelope);
    }

    private boolean sameAppliedSource(Group group) throws SQLException, IOException {
        JsonNode original;
        try (PreparedStatement statement = work.prepareStatement("SELECT source_json FROM work_item WHERE work_key=?")) {
            statement.setString(1, group.key);
            try (ResultSet row = statement.executeQuery()) {
                if (!row.next()) return false;
                original = JSON.readTree(row.getString(1)).path("source").deepCopy();
            }
        }
        JsonNode current = JSON.readTree(JSON.writeValueAsString(group.source()));
        for (JsonNode source : List.of(original, current)) {
            if (!source.isObject()) return false;
            ((com.fasterxml.jackson.databind.node.ObjectNode) source).remove(List.of("imdbId", "tmdbId", "matchStatus"));
        }
        if (!original.equals(current)) return false;
        return loadCandidates(group.key).stream().anyMatch(candidate -> candidate.path("applied").asBoolean()
                && Objects.equals(nullableText(candidate.get("appliedImdbId")), group.imdbId)
                && Objects.equals(nullableInt(candidate.get("appliedTmdbId")), group.tmdbId));
    }

    private static boolean matchesSuppliedIds(JsonNode candidate, Group group) {
        String imdb = nullableText(candidate.get("imdbId"));
        Integer tmdb = nullableInt(candidate.get("tmdbId"));
        return (imdb != null || tmdb != null) && (imdb == null || Objects.equals(imdb, group.imdbId)) && (tmdb == null || Objects.equals(tmdb, group.tmdbId));
    }

    private static String nullableText(JsonNode value) { return value != null && value.isTextual() ? value.asText() : null; }
    private static Integer nullableInt(JsonNode value) { return value != null && value.isIntegralNumber() ? value.asInt() : null; }

    private void deleteCandidates(String key) throws SQLException {
        try (PreparedStatement statement = work.prepareStatement("DELETE FROM candidate WHERE work_key=?")) { statement.setString(1, key); statement.executeUpdate(); }
    }

    private Map<String, Group> readGroups() throws SQLException, IOException {
        Map<String, Group> groups = new LinkedHashMap<>();
        String url = "jdbc:sqlite:" + catalogPath.toUri() + "?mode=ro";
        try (Connection catalog = DriverManager.getConnection(url); Statement statement = catalog.createStatement()) {
            statement.execute("PRAGMA query_only=ON");
            statement.execute("PRAGMA busy_timeout=15000");
            try (ResultSet rows = statement.executeQuery("""
                    SELECT l.*,m.canonical_title,m.release_year movie_year,m.imdb_id,m.tmdb_id,m.match_status
                    FROM links l LEFT JOIN movie m ON m.id=l.movie_id
                    WHERE l.is_pack=0 ORDER BY l.id
                    """)) {
                while (rows.next()) {
                    long linkId = rows.getLong("id");
                    if (DEFERRED_LINKS.contains(linkId)&&!includeDeferred) continue;
                    Long movieId = number(rows.getObject("movie_id"), Long.class);
                    String key = movieId != null ? "movie:" + movieId : "link:" + linkId;
                    Group group = groups.get(key);
                    if (group == null) {
                        group = new Group(key, movieId, rows.getString("canonical_title"), number(rows.getObject("movie_year"), Integer.class), rows.getString("imdb_id"), number(rows.getObject("tmdb_id"), Integer.class), rows.getString("match_status"));
                        groups.put(key, group);
                    }
                    Map<String, Object> source = new LinkedHashMap<>();
                    for (String column : List.of("id", "link", "extracted_title", "release_year", "variant", "quality", "method", "dual_audio", "movie_id", "is_pack", "is_corto")) source.put(column, rows.getObject(column));
                    group.links.add(source);
                }
            }
        }
        return groups;
    }

    private final class Group {
        final String key, canonicalTitle, imdbId, matchStatus;
        final Long movieId;
        final Integer movieYear, tmdbId;
        final List<Map<String, Object>> links = new ArrayList<>();
        Group(String key, Long movieId, String canonicalTitle, Integer movieYear, String imdbId, Integer tmdbId, String matchStatus) {
            this.key = key; this.movieId = movieId; this.canonicalTitle = canonicalTitle; this.movieYear = movieYear;
            this.imdbId = imdbId; this.tmdbId = tmdbId; this.matchStatus = matchStatus;
        }
        WorkItem item() throws IOException {
            List<Long> ids = new ArrayList<>(); List<String> urls = new ArrayList<>();
            Set<String> titles = new LinkedHashSet<>(); Set<Integer> years = new LinkedHashSet<>();
            for (Map<String, Object> link : links) {
                ids.add(((Number) link.get("id")).longValue()); urls.add((String) link.get("link"));
                String title = (String) link.get("extracted_title");
                if (!blank(title)) titles.add(title);
                Integer year = number(link.get("release_year"), Integer.class); if (year != null) years.add(year);
            }
            if (titles.isEmpty() && !blank(canonicalTitle)) titles.add(canonicalTitle);
            if (years.isEmpty() && movieYear != null) years.add(movieYear);
            return new WorkItem(key, movieId, titles.isEmpty() ? "" : titles.iterator().next(), years.isEmpty() ? null : years.iterator().next(),
                    ids, urls, imdbId, tmdbId, sha(JSON.writeValueAsString(source())), "PENDING", null, new ArrayList<>(titles), new ArrayList<>(years));
        }
        Map<String, Object> source() {
            Map<String, Object> input = new LinkedHashMap<>();
            input.put("catalog", catalogIdentity); input.put("movieId", movieId); input.put("canonicalTitle", canonicalTitle);
            input.put("movieYear", movieYear); input.put("imdbId", imdbId); input.put("tmdbId", tmdbId); input.put("matchStatus", matchStatus); input.put("links", links);
            return input;
        }
    }

    private static boolean blank(String value) { return value == null || value.isBlank(); }
    private static void requireState(String status) { if (!STATES.contains(status)) throw new IllegalArgumentException("Unsupported identity work status: " + status); }
    private static <T extends Number> T number(Object value, Class<T> type) {
        if (value == null) return null;
        return type.cast(type == Long.class ? Long.valueOf(((Number) value).longValue()) : (Object) Integer.valueOf(((Number) value).intValue()));
    }
    private static String sha(String text) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    @Override public void close() throws SQLException { work.close(); }
}
