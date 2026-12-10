package com.clubhd.catalog.infrastructure;

import com.clubhd.catalog.domain.CatalogMovie;
import com.clubhd.catalog.domain.CastCredit;
import com.clubhd.catalog.domain.DirectorCredit;
import com.clubhd.catalog.domain.MovieTitle;
import com.clubhd.catalog.domain.TitleVariant;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.*;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class SqliteCatalogRepository implements AutoCloseable {
    private static final Pattern DIRECTOR_CUT_PATTERN = Pattern.compile("(?i)\\b(?:director\\s*(?:['’´`]s)?\\s*cut|final\\s+cut)\\b");
    private static final Pattern CONCERT_PATTERN = Pattern.compile("(?i)\\b(?:concierto(?:s)?|concert(?:s)?|live\\s+(?:at|in|from|performance)|en\\s+vivo)\\b");
    private static final Pattern RESOLUTION_PATTERN = Pattern.compile("(?i)(?<!\\d)(2160|1440|1080|720|576|540|480|360|240)(p|i)?\\b");
    private static final Pattern DECLARED_RESOLUTION_PATTERN = Pattern.compile("(?i)(?<!\\d)(\\d{2,4})(p|i)\\b");
    private static final Pattern DUAL_AUDIO_PATTERN = Pattern.compile("(?iu)\\bdual(?:\\s+audio)?\\b");
    private static final List<String> QUALITY_ORDER = List.of("2160p / 4K", "2K", "1440p", "1080p", "1080i", "720p", "SD (≤576p)", "DVD");
    private static final String SOURCE_YEAR_LABEL = "(?:18|19|20)\\d{2}(?:\\s*[-–/]\\s*(?:18|19|20)\\d{2})?";
    private static final Pattern RELEASE_LABEL_PATTERN = Pattern.compile("\\(" + SOURCE_YEAR_LABEL + "\\)|\\[" + SOURCE_YEAR_LABEL + "]");
    private static final Pattern SUBTITLE_BLOCK_PATTERN = Pattern.compile("(?iu)(?:\\[|\\()\\s*(?:sub(?:t(?:[íi]tulos?)?)?|subs?)\\.?[^\\])]*(?:]|\\))");
    private static final Pattern LINK_VERSION_PATTERN = Pattern.compile("(?iu)(?<![\\p{L}\\p{N}])(?:IMAX|Open[ -]?Matte|3D)(?![\\p{L}\\p{N}])");
    private static final Pattern LINK_EDITION_PATTERN = Pattern.compile("(?iu)(?<![\\p{L}\\p{N}])(?:director['’]?s?\\s+cut|DC|final\\s+cut|theatrical\\s+cut|extended(?:\\s+(?:cut|edition))?|unrated|uncut|special\\s+edition|edici[oó]n\\s+(?:especial|extendida)|remastered)(?![\\p{L}\\p{N}])");
    private static final Pattern JSON_STRING_VALUE_PATTERN = Pattern.compile("\"([^\"]+)\"");
    private static final Map<String, String> LINK_LANGUAGE_PATTERNS = Map.ofEntries(
            Map.entry("Latino", "latino|lat"), Map.entry("Castellano", "castellano|cast"), Map.entry("Español", "español|espanol"),
            Map.entry("Inglés", "inglés|ingles|ing"), Map.entry("Japonés", "japonés|japones|jap"), Map.entry("Coreano", "coreano|kor"),
            Map.entry("Chino", "chino|mandarín|mandarin|cantonés|cantones"), Map.entry("Francés", "francés|frances"),
            Map.entry("Alemán", "alemán|aleman"), Map.entry("Italiano", "italiano"), Map.entry("Portugués", "portugués|portugues|brasileño|brasileno"),
            Map.entry("Ruso", "ruso"), Map.entry("Polaco", "polaco"), Map.entry("Checo", "checo"), Map.entry("Holandés", "holandés|holandes"),
            Map.entry("Danés", "danés|danes"), Map.entry("Sueco", "sueco"), Map.entry("Noruego", "noruego"), Map.entry("Turco", "turco"),
            Map.entry("Árabe", "árabe|arabe"), Map.entry("Tailandés", "tailandés|tailandes"), Map.entry("Vietnamita", "vietnamita"),
            Map.entry("Indonesio", "indonesio"), Map.entry("Filipino", "filipino"), Map.entry("Estonio", "estonio"), Map.entry("Serbio", "serbio"),
            Map.entry("Multi-audio", "multi[-\\s]?audio"));
    protected final Connection connection;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public SqliteCatalogRepository(Path databasePath) throws SQLException, IOException {
        this(databasePath, true);
    }

    protected SqliteCatalogRepository(Path databasePath, boolean initializeLegacy) throws SQLException, IOException {
        String fileName = databasePath.getFileName().toString();
        if (initializeLegacy && (fileName.equals("Club-HD 2026.sqlite") || fileName.equals("Club HD 2026.sqlite")))
            throw new IOException("La proyección de Catalogo Club-HD requiere CompactCatalogRepository.");
        if (!initializeLegacy && !Files.isRegularFile(databasePath)) throw new IOException("No existe la base: " + databasePath);
        Path parent = databasePath.toAbsolutePath().getParent();
        if (parent != null) Files.createDirectories(parent);
        this.connection = DriverManager.getConnection("jdbc:sqlite:" + databasePath.toAbsolutePath());
        try {
            if (initializeLegacy) initialize();
            else try (Statement statement = connection.createStatement()) { statement.execute("PRAGMA foreign_keys=ON"); }
            this.connection.setAutoCommit(false);
        } catch (SQLException | RuntimeException failure) {
            try { this.connection.close(); } catch (SQLException closeFailure) { failure.addSuppressed(closeFailure); }
            throw failure;
        }
    }

    private void initialize() throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA foreign_keys = ON");
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS movie (
                      id INTEGER PRIMARY KEY,
                      canonical_title TEXT NOT NULL,
                      release_label TEXT NOT NULL,
                      release_year INTEGER NOT NULL,
                      normalized_key TEXT NOT NULL UNIQUE,
                      created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP
                    )""");
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS source_link (
                      id INTEGER PRIMARY KEY,
                      movie_id INTEGER NOT NULL REFERENCES movie(id),
                      source_url TEXT NOT NULL UNIQUE,
                      source_title TEXT NOT NULL
                    )""");
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS source_link_metadata (
                      source_link_id INTEGER PRIMARY KEY REFERENCES source_link(id) ON DELETE CASCADE,
                      parsed_title TEXT NOT NULL,
                      release_year INTEGER NOT NULL,
                      quality TEXT,
                      dual_audio INTEGER NOT NULL,
                      audio_languages TEXT NOT NULL,
                      parser_version TEXT NOT NULL,
                      updated_at TEXT NOT NULL
                    )""");
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS category (
                      id INTEGER PRIMARY KEY,
                      code TEXT NOT NULL UNIQUE,
                      display_name TEXT NOT NULL UNIQUE,
                      sort_order INTEGER NOT NULL
                    )""");
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS movie_category (
                      movie_id INTEGER NOT NULL REFERENCES movie(id),
                      category_id INTEGER NOT NULL REFERENCES category(id),
                      origin TEXT NOT NULL,
                      rule_version TEXT,
                      note TEXT,
                      confidence REAL,
                      PRIMARY KEY (movie_id, category_id, origin)
                    )""");
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS match_override (
                      movie_id INTEGER PRIMARY KEY REFERENCES movie(id),
                      tmdb_id INTEGER NOT NULL,
                      note TEXT,
                      applied_at TEXT NOT NULL
                    )""");
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS movie_metadata (
                      movie_id INTEGER PRIMARY KEY REFERENCES movie(id),
                      country_codes TEXT NOT NULL,
                      original_language TEXT,
                      genres TEXT NOT NULL,
                      production_companies TEXT NOT NULL,
                      director_names TEXT NOT NULL,
                      keywords TEXT NOT NULL,
                      updated_at TEXT NOT NULL
                    )""");
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS movie_cast (
                      movie_id INTEGER NOT NULL REFERENCES movie(id) ON DELETE CASCADE,
                      tmdb_person_id INTEGER NOT NULL,
                      person_name TEXT NOT NULL,
                      character_name TEXT NOT NULL,
                      cast_order INTEGER NOT NULL,
                      updated_at TEXT NOT NULL,
                      PRIMARY KEY(movie_id, tmdb_person_id)
                    )""");
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS movie_cast_snapshot (
                      movie_id INTEGER PRIMARY KEY REFERENCES movie(id) ON DELETE CASCADE,
                      credit_count INTEGER NOT NULL,
                      updated_at TEXT NOT NULL
                    )""");
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS actor_profile (
                      tmdb_person_id INTEGER PRIMARY KEY,
                      person_name TEXT NOT NULL,
                      profile_image_url TEXT,
                      updated_at TEXT NOT NULL
                    )""");
            statement.execute("""
                    INSERT OR IGNORE INTO movie_cast_snapshot(movie_id,credit_count,updated_at)
                    SELECT movie_id,COUNT(*),MAX(updated_at) FROM movie_cast GROUP BY movie_id""");
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS movie_presentation (
                      movie_id INTEGER PRIMARY KEY REFERENCES movie(id) ON DELETE CASCADE,
                      poster_url TEXT,
                      overview TEXT,
                      overview_language TEXT,
                      updated_at TEXT NOT NULL
                    )""");
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS movie_video (
                      movie_id INTEGER NOT NULL REFERENCES movie(id) ON DELETE CASCADE,
                      provider TEXT NOT NULL,
                      video_key TEXT NOT NULL,
                      video_name TEXT,
                      video_type TEXT,
                      official INTEGER NOT NULL,
                      language_code TEXT,
                      country_code TEXT,
                      published_at TEXT,
                      updated_at TEXT NOT NULL,
                      PRIMARY KEY(movie_id,provider,video_key)
                    )""");
            statement.execute("CREATE INDEX IF NOT EXISTS movie_video_selection_idx ON movie_video(movie_id,provider,official,video_type,language_code)");
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS movie_title_variant (
                      movie_id INTEGER NOT NULL REFERENCES movie(id) ON DELETE CASCADE,
                      title TEXT NOT NULL,
                      title_kind TEXT NOT NULL,
                      language_code TEXT NOT NULL DEFAULT '',
                      country_code TEXT NOT NULL DEFAULT '',
                      source_kind TEXT NOT NULL,
                      updated_at TEXT NOT NULL,
                      PRIMARY KEY(movie_id,title,title_kind,language_code,country_code)
                    )""");
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS movie_title_snapshot (
                      movie_id INTEGER PRIMARY KEY REFERENCES movie(id) ON DELETE CASCADE,
                      variant_count INTEGER NOT NULL,
                      updated_at TEXT NOT NULL
                    )""");
            statement.execute("""
                    INSERT OR IGNORE INTO movie_title_variant(movie_id,title,title_kind,language_code,country_code,source_kind,updated_at)
                    SELECT id,canonical_title,'INVENTORY','','','CATALOG',created_at FROM movie""");
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS movie_award (
                      id INTEGER PRIMARY KEY,
                      movie_id INTEGER NOT NULL REFERENCES movie(id) ON DELETE CASCADE,
                      awarding_body TEXT NOT NULL,
                      award_name TEXT NOT NULL,
                      result TEXT NOT NULL,
                      source_kind TEXT NOT NULL,
                      source_reference TEXT,
                      note TEXT,
                      UNIQUE(movie_id, awarding_body, award_name, result)
                    )""");
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS movie_collection (
                      movie_id INTEGER PRIMARY KEY REFERENCES movie(id),
                      tmdb_collection_id INTEGER NOT NULL,
                      collection_name TEXT NOT NULL
                    )""");
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS collection_member (
                      tmdb_collection_id INTEGER NOT NULL,
                      tmdb_movie_id INTEGER NOT NULL,
                      title TEXT NOT NULL,
                      release_year INTEGER,
                      PRIMARY KEY(tmdb_collection_id,tmdb_movie_id)
                    )""");
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS collection_snapshot (
                      tmdb_collection_id INTEGER PRIMARY KEY,
                      member_count INTEGER NOT NULL,
                      poster_url TEXT,
                      updated_at TEXT NOT NULL
                    )""");
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS community_collection (
                      id INTEGER PRIMARY KEY,
                      display_name TEXT NOT NULL,
                      source_kind TEXT NOT NULL,
                      source_reference TEXT NOT NULL,
                      source_url TEXT,
                      description TEXT,
                      created_at TEXT NOT NULL,
                      updated_at TEXT NOT NULL,
                      UNIQUE(source_kind,source_reference)
                    )""");
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS community_collection_member (
                      collection_id INTEGER NOT NULL REFERENCES community_collection(id) ON DELETE CASCADE,
                      movie_id INTEGER NOT NULL REFERENCES movie(id) ON DELETE CASCADE,
                      position INTEGER,
                      note TEXT,
                      PRIMARY KEY(collection_id,movie_id)
                    )""");
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS editorial_collection (
                      collection_key TEXT PRIMARY KEY,
                      display_name TEXT NOT NULL,
                      source_label TEXT NOT NULL,
                      source_url TEXT NOT NULL,
                      edition TEXT NOT NULL,
                      captured_at TEXT NOT NULL,
                      selection_kind TEXT
                    )""");
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS editorial_collection_member (
                      collection_key TEXT NOT NULL REFERENCES editorial_collection(collection_key) ON DELETE CASCADE,
                      position INTEGER NOT NULL CHECK(position > 0),
                      title TEXT NOT NULL,
                      release_year INTEGER NOT NULL,
                      selection_year INTEGER NOT NULL,
                      tmdb_id INTEGER NOT NULL,
                      imdb_id TEXT,
                      source_url TEXT NOT NULL,
                      PRIMARY KEY(collection_key,position)
                    )""");
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS editorial_pending_member (
                      collection_key TEXT NOT NULL REFERENCES editorial_collection(collection_key) ON DELETE CASCADE,
                      position INTEGER NOT NULL CHECK(position > 0),
                      title TEXT NOT NULL,
                      release_year INTEGER,
                      source_url TEXT NOT NULL,
                      reason TEXT NOT NULL,
                      review_kind TEXT NOT NULL DEFAULT 'IDENTITY',
                      PRIMARY KEY(collection_key,position)
                    )""");
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS imdb_rating_snapshot (
                      movie_id INTEGER NOT NULL REFERENCES movie(id),
                      rating REAL NOT NULL,
                      vote_count INTEGER NOT NULL,
                      snapshot_date TEXT NOT NULL,
                      PRIMARY KEY(movie_id, snapshot_date)
                    )""");
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS tmdb_rating_snapshot (
                      movie_id INTEGER NOT NULL REFERENCES movie(id),
                      rating REAL NOT NULL,
                      vote_count INTEGER NOT NULL,
                      popularity REAL NOT NULL,
                      snapshot_date TEXT NOT NULL,
                      PRIMARY KEY(movie_id, snapshot_date)
                    )""");
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS director_profile (
                      director_name TEXT PRIMARY KEY,
                      tmdb_person_id INTEGER,
                      profile_image_url TEXT,
                      status TEXT NOT NULL,
                      updated_at TEXT NOT NULL
                    )""");
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS jellyfin_movie (
                      jellyfin_item_id TEXT PRIMARY KEY,
                      parent_id TEXT NOT NULL,
                      title TEXT NOT NULL,
                      production_year INTEGER,
                      tmdb_id INTEGER,
                      imdb_id TEXT,
                      media_path TEXT,
                      last_seen_at TEXT NOT NULL
                    )""");
            statement.execute("CREATE INDEX IF NOT EXISTS jellyfin_movie_parent_idx ON jellyfin_movie(parent_id)");
            statement.execute("CREATE INDEX IF NOT EXISTS jellyfin_movie_tmdb_idx ON jellyfin_movie(tmdb_id)");
            statement.execute("CREATE INDEX IF NOT EXISTS jellyfin_movie_imdb_idx ON jellyfin_movie(imdb_id)");
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS jellyfin_movie_quality (
                      jellyfin_item_id TEXT NOT NULL REFERENCES jellyfin_movie(jellyfin_item_id) ON DELETE CASCADE,
                      quality TEXT NOT NULL,
                      PRIMARY KEY(jellyfin_item_id,quality)
                    )""");
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS jellyfin_catalog_match (
                      movie_id INTEGER NOT NULL REFERENCES movie(id) ON DELETE CASCADE,
                      jellyfin_item_id TEXT NOT NULL REFERENCES jellyfin_movie(jellyfin_item_id) ON DELETE CASCADE,
                      match_method TEXT NOT NULL,
                      confidence REAL NOT NULL,
                      PRIMARY KEY(movie_id,jellyfin_item_id)
                    )""");
            statement.execute("CREATE INDEX IF NOT EXISTS jellyfin_catalog_match_item_idx ON jellyfin_catalog_match(jellyfin_item_id)");
        }
        boolean hasSelectionKind = false;
        try (Statement statement = connection.createStatement(); ResultSet columns = statement.executeQuery("PRAGMA table_info(editorial_collection)")) {
            while (columns.next()) if ("selection_kind".equals(columns.getString("name"))) hasSelectionKind = true;
        }
        if (!hasSelectionKind) try (Statement statement = connection.createStatement()) {
            statement.execute("ALTER TABLE editorial_collection ADD COLUMN selection_kind TEXT");
        }
        boolean hasReviewKind = false;
        try (Statement statement = connection.createStatement(); ResultSet columns = statement.executeQuery("PRAGMA table_info(editorial_pending_member)")) {
            while (columns.next()) if ("review_kind".equals(columns.getString("name"))) hasReviewKind = true;
        }
        if (!hasReviewKind) try (Statement statement = connection.createStatement()) {
            statement.execute("ALTER TABLE editorial_pending_member ADD COLUMN review_kind TEXT NOT NULL DEFAULT 'IDENTITY'");
        }
        MovieIdentitySchema.migrate(connection);
        LinksSchema.migrate(connection);
        boolean hasWriters = false;
        try (Statement statement = connection.createStatement(); ResultSet columns = statement.executeQuery("PRAGMA table_info(movie_metadata)")) {
            while (columns.next()) if ("writer_names".equals(columns.getString("name"))) hasWriters = true;
        }
        if (!hasWriters) try (Statement statement = connection.createStatement()) {
            statement.execute("ALTER TABLE movie_metadata ADD COLUMN writer_names TEXT");
        }
        boolean hasDirectorCredits = false;
        try (Statement statement = connection.createStatement(); ResultSet columns = statement.executeQuery("PRAGMA table_info(movie_metadata)")) {
            while (columns.next()) if ("director_credits".equals(columns.getString("name"))) hasDirectorCredits = true;
        }
        if (!hasDirectorCredits) try (Statement statement = connection.createStatement()) {
            statement.execute("ALTER TABLE movie_metadata ADD COLUMN director_credits TEXT");
        }
    }

    public long upsertMovie(MovieTitle movie) throws SQLException {
        Optional<Long> existing = movieIdForInventoryKey(movie.normalizedKey());
        if (existing.isPresent()) {
            long canonicalId = existing.get();
            preserveImportedInventoryAlias(canonicalId, movie);
            ensureMovieRecordIdentity(canonicalId);
            return canonicalId;
        }
        boolean registry = hasMovieRecordRegistry();
        long movieId;
        String insert = registry ? """
                INSERT INTO movie(id,canonical_title,release_label,release_year,normalized_key,normalized_title)
                VALUES((SELECT MAX(value)+1 FROM(SELECT COALESCE(MAX(id),0) AS value FROM movie
                         UNION ALL SELECT COALESCE(MAX(record_id),0) AS value FROM movie_record_identity)),?,?,?,?,?)
                RETURNING id""" : """
                INSERT INTO movie(canonical_title,release_label,release_year,normalized_key,normalized_title)
                VALUES(?,?,?,?,?) RETURNING id""";
        try (PreparedStatement statement = connection.prepareStatement(insert)) {
            statement.setString(1, movie.title());
            statement.setString(2, movie.releaseLabel());
            statement.setInt(3, movie.releaseYear());
            statement.setString(4, movie.normalizedKey());
            statement.setString(5, MovieIdentitySchema.normalizeTitle(movie.title()));
            try (ResultSet resultSet = statement.executeQuery()) { resultSet.next(); movieId = resultSet.getLong(1); }
        }
        saveInventoryTitle(movieId, movie.title());
        synchronizePrimaryTitles(movieId);
        ensureMovieRecordIdentity(movieId);
        return movieId;
    }

    public void upsertSourceLink(long movieId, String url, String sourceTitle) throws SQLException, IOException {
        movieId = canonicalMovieId(movieId);
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO links(link) VALUES (?) ON CONFLICT(link) DO NOTHING""")) {
            statement.setString(1, url); statement.executeUpdate();
        }
        long id = sourceLinkId(url);
        saveLinkTitle(id, sourceTitle);
        saveLinkMovie(id, movieId);
        saveSourceLinkMetadata(id, parseSourceLink(url, sourceTitle), methodFromSourceTitle(sourceTitle));
    }

    /** Retains a source independently of matching; importing it never creates a movie. */
    public long retainOriginalLink(String url, String title, Path source, int ordinal) throws SQLException, IOException {
        Long movieId = null;
        boolean existing;
        try (PreparedStatement s = connection.prepareStatement("SELECT id FROM links WHERE link=?")) {
            s.setString(1, url); try (ResultSet rows = s.executeQuery()) { existing = rows.next(); }
        }
        if (!existing) {
            String thread = threadId(url);
            Set<Long> movies = new HashSet<>();
            try (Statement s = connection.createStatement(); ResultSet rows = s.executeQuery("SELECT link,movie_id FROM links WHERE movie_id IS NOT NULL")) {
                while (rows.next()) if (thread != null && thread.equals(threadId(rows.getString(1)))) movies.add(rows.getLong(2));
            }
            if (movies.size() == 1) movieId = movies.iterator().next();
            try (PreparedStatement s = connection.prepareStatement("INSERT INTO links(link) VALUES(?)")) { s.setString(1, url); s.executeUpdate(); }
            long id = sourceLinkId(url);
            saveLinkMovie(id, movieId);
            if (MovieTitle.parse(title).isPresent()) saveSourceLinkMetadata(id, parseSourceLink(url, title), methodFromSourceTitle(title));
        }
        long id = sourceLinkId(url);
        try (PreparedStatement s = connection.prepareStatement("""
                INSERT INTO link_source_occurrence(link_id,source_file,anchor_ordinal,published_title) VALUES(?,?,?,?)
                ON CONFLICT(source_file,anchor_ordinal) DO UPDATE SET link_id=excluded.link_id,published_title=excluded.published_title""")) {
            s.setLong(1,id);s.setString(2,source.toAbsolutePath().normalize().toString());s.setInt(3,ordinal);s.setString(4,title);s.executeUpdate();
        }
        return id;
    }

    private static String threadId(String url) {
        Matcher match = Pattern.compile("(?:[./])(\\d+)/?$").matcher(url);
        return match.find() ? match.group(1) : null;
    }

    private void saveLinkTitle(long id, String title) throws SQLException {
        try (PreparedStatement s = connection.prepareStatement("""
                INSERT INTO link_source_occurrence(link_id,source_file,anchor_ordinal,published_title)
                VALUES(?,'repository:source_title',?,?)
                ON CONFLICT(source_file,anchor_ordinal) DO UPDATE SET published_title=excluded.published_title""")) {
            s.setLong(1,id);s.setLong(2,id);s.setString(3,title);s.executeUpdate();
        }
    }

    private void saveLinkMovie(long id, Long movieId) throws SQLException {
        try (PreparedStatement s = connection.prepareStatement("UPDATE links SET movie_id=? WHERE id=?")) {
            s.setObject(1,movieId);s.setLong(2,id);s.executeUpdate();
        }
    }

    public int refreshSourceLinkMetadata() throws SQLException, IOException {
        int updated = 0;
        try (Statement statement = connection.createStatement(); ResultSet resultSet = statement.executeQuery("SELECT l.id,l.link AS source_url,COALESCE(s.source_title,(SELECT published_title FROM link_source_occurrence o WHERE o.link_id=l.id ORDER BY source_file,anchor_ordinal LIMIT 1),l.extracted_title) AS source_title FROM links l LEFT JOIN source_link s ON s.id=l.id ORDER BY l.id")) {
            while (resultSet.next()) {
                if (MovieTitle.parse(resultSet.getString("source_title")).isEmpty()) continue;
                saveSourceLinkMetadata(resultSet.getLong("id"), parseSourceLink(resultSet.getString("source_url"), resultSet.getString("source_title")), methodFromSourceTitle(resultSet.getString("source_title")));
                updated++;
            }
        }
        return updated;
    }

    /** Backfills only missing variant/method values without changing identity or quality. */
    public int backfillSourceLinkDetails() throws SQLException, IOException {
        int changed=0;
        try(Statement s=connection.createStatement();ResultSet rows=s.executeQuery("""
                SELECT l.id,l.link,s.source_title,l.variant,l.method FROM links l JOIN source_link s ON s.id=l.id""");
            PreparedStatement update=connection.prepareStatement("UPDATE links SET variant=COALESCE(variant,?),method=COALESCE(method,?) WHERE id=?")) {
            while(rows.next()) {
                if(MovieTitle.parse(rows.getString("source_title")).isEmpty())continue;
                var parsed=parseSourceLink(rows.getString("link"),rows.getString("source_title"));
                String variant=linkVariant(parsed),method=methodFromSourceTitle(rows.getString("source_title"));
                if((rows.getString("variant")==null&&variant!=null)||(rows.getString("method")==null&&method!=null)) {
                    update.setString(1,variant);update.setString(2,method);update.setLong(3,rows.getLong("id"));changed+=update.executeUpdate();
                }
            }
        }
        return changed;
    }

    public Optional<SourceLinkMetadata> sourceLinkMetadata(String sourceUrl) throws SQLException, IOException {
        String sql = """
                SELECT metadata.parsed_title,metadata.release_year,metadata.quality,metadata.dual_audio,metadata.audio_languages,
                       metadata.subtitle_languages,metadata.version,metadata.edition
                FROM links link JOIN source_link_metadata metadata ON metadata.source_link_id=link.id
                WHERE link.link=?""";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, sourceUrl);
            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) return Optional.empty();
                return Optional.of(new SourceLinkMetadata(resultSet.getString("parsed_title"), resultSet.getInt("release_year"),
                        resultSet.getString("quality"), resultSet.getInt("dual_audio") != 0, readList(resultSet.getString("audio_languages")),
                        readList(resultSet.getString("subtitle_languages")), resultSet.getString("version"), resultSet.getString("edition")));
            }
        }
    }

    private long sourceLinkId(String sourceUrl) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT id FROM links WHERE link=?")) {
            statement.setString(1, sourceUrl);
            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) throw new SQLException("No se encontró el enlace recién guardado: " + sourceUrl);
                return resultSet.getLong(1);
            }
        }
    }

    private static String linkVariant(SourceLinkMetadata details) {
        return java.util.stream.Stream.of(details.version(),details.edition()).filter(Objects::nonNull)
                .filter(value->!value.isBlank()).reduce((left,right)->left+" / "+right).orElse(null);
    }

    static String methodFromSourceTitle(String title) {
        Matcher year=RELEASE_LABEL_PATTERN.matcher(title);
        String metadata=year.find()?title.substring(year.end()):title;
        Matcher tags=Pattern.compile("(?iu)(?<![\\p{L}\\p{N}])(?:blu[- ]?ray|bdrip|brrip|web[- ]?dl|webrip|streaming|hdtv|dvdrip|dvd|remux)(?![\\p{L}\\p{N}])").matcher(metadata);
        Set<String> methods=new LinkedHashSet<>();
        while(tags.find()) {
            String tag=tags.group().toUpperCase(Locale.ROOT).replace(" ","");
            methods.add(switch(tag) {case "BLURAY","BLU-RAY"->"Blu-ray";case "BDRIP"->"BDRip";case "BRRIP"->"BRRip";
                case "WEBDL","WEB-DL"->"WEB-DL";case "WEBRIP"->"WEBRip";case "STREAMING"->"Streaming";
                case "DVDRIP"->"DVDRip";default->tag;});
        }
        return methods.isEmpty()?null:String.join(" / ",methods);
    }

    private void saveSourceLinkMetadata(long id, SourceLinkMetadata details, String method) throws SQLException {
        try(PreparedStatement s=connection.prepareStatement("UPDATE links SET extracted_title=?,release_year=?,quality=?,variant=?,method=?,dual_audio=? WHERE id=?")) {
            s.setString(1,details.title());s.setInt(2,details.releaseYear());s.setString(3,details.quality());
            s.setString(4,linkVariant(details));s.setString(5,method);s.setInt(6,details.dualAudio()?1:0);s.setLong(7,id);s.executeUpdate();
        }
    }

    static SourceLinkMetadata parseSourceLink(String sourceUrl, String sourceTitle) {
        MovieTitle movie = MovieTitle.parse(sourceTitle)
                .orElseThrow(() -> new IllegalArgumentException("El enlace no contiene título y año: " + sourceUrl));
        return new SourceLinkMetadata(movie.title(), movie.releaseYear(), qualityFromSourceTitle(sourceTitle),
                DUAL_AUDIO_PATTERN.matcher(sourceTitle).find() || DUAL_AUDIO_PATTERN.matcher(sourceUrl).find(),
                linkLanguagesFromSourceTitle(sourceTitle), subtitleLanguagesFromSourceTitle(sourceTitle),
                declaredLinkTags(sourceTitle, LINK_VERSION_PATTERN), declaredLinkTags(sourceTitle, LINK_EDITION_PATTERN));
    }

    private static String declaredLinkTags(String sourceTitle, Pattern pattern) {
        Matcher year = RELEASE_LABEL_PATTERN.matcher(sourceTitle);
        if (!year.find()) return null;
        String metadata = SUBTITLE_BLOCK_PATTERN.matcher(sourceTitle.substring(year.end())).replaceAll(" ");
        Set<String> tags = new LinkedHashSet<>();
        Matcher declared = pattern.matcher(metadata);
        while (declared.find()) tags.add(declared.group());
        return tags.isEmpty() ? null : String.join(" / ", tags);
    }

    private static List<String> subtitleLanguagesFromSourceTitle(String sourceTitle) {
        Set<String> languages = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        Matcher year = RELEASE_LABEL_PATTERN.matcher(sourceTitle);
        if (!year.find()) return List.of();
        Matcher block = SUBTITLE_BLOCK_PATTERN.matcher(sourceTitle.substring(year.end()));
        while (block.find()) {
            String declaration = block.group();
            for (var language : LINK_LANGUAGE_PATTERNS.entrySet()) {
                String aliases = language.getValue();
                if (language.getKey().equals("Español")) aliases += "|esp|spa|spanish";
                else if (language.getKey().equals("Inglés")) aliases += "|eng|english";
                if (Pattern.compile("(?iu)(?<!\\p{L})(?:" + aliases + ")(?!\\p{L})").matcher(declaration).find()) languages.add(language.getKey());
            }
        }
        return List.copyOf(languages);
    }

    public int ensureCategory(String code, String displayName, int sortOrder) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO category(code, display_name, sort_order) VALUES (?, ?, ?)
                ON CONFLICT(code) DO UPDATE SET display_name=excluded.display_name, sort_order=excluded.sort_order
                RETURNING id""")) {
            statement.setString(1, code); statement.setString(2, displayName); statement.setInt(3, sortOrder);
            try (ResultSet resultSet = statement.executeQuery()) { resultSet.next(); return resultSet.getInt(1); }
        }
    }

    public int findOrCreateCategory(String code, String displayName, int sortOrder) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("INSERT INTO category(code, display_name, sort_order) VALUES (?, ?, ?) ON CONFLICT(code) DO NOTHING")) {
            statement.setString(1, code); statement.setString(2, displayName); statement.setInt(3, sortOrder); statement.executeUpdate();
        }
        try (PreparedStatement statement = connection.prepareStatement("SELECT id FROM category WHERE code=?")) {
            statement.setString(1, code);
            try (ResultSet resultSet = statement.executeQuery()) { resultSet.next(); return resultSet.getInt(1); }
        }
    }

    public boolean assignByDisplayName(String displayName, String categoryCode, String categoryDisplayName, String origin, String note, int sortOrder) throws SQLException {
        Optional<Long> movieId = findMovieId(displayName);
        if (movieId.isEmpty()) return false;
        int categoryId = ensureCategory(categoryCode, categoryDisplayName, sortOrder);
        assign(movieId.get(), categoryId, origin, "manual-v1", note, 1.0);
        return true;
    }

    public void assign(long movieId, int categoryId, String origin, String ruleVersion, String note, double confidence) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO movie_category(movie_id, category_id, origin, rule_version, note, confidence)
                VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT(movie_id, category_id, origin) DO UPDATE SET note=excluded.note, confidence=excluded.confidence, rule_version=excluded.rule_version""")) {
            statement.setLong(1, movieId); statement.setInt(2, categoryId); statement.setString(3, origin);
            statement.setString(4, ruleVersion); statement.setString(5, note); statement.setDouble(6, confidence); statement.executeUpdate();
        }
    }

    /** Removes only generated classifications; curated editorial assignments are preserved. */
    public void clearRuleAssignments(Collection<String> categoryCodes) throws SQLException {
        if (categoryCodes.isEmpty()) return;
        String placeholders = String.join(",", Collections.nCopies(categoryCodes.size(), "?"));
        String sql = "DELETE FROM movie_category WHERE origin='RULE' AND category_id IN (SELECT id FROM category WHERE code IN (" + placeholders + "))";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            int index = 1;
            for (String code : categoryCodes) statement.setString(index++, code);
            statement.executeUpdate();
        }
    }

    /**
     * Removes manual assignments but preserves the small, traceable set restored from a curated backup.
     * Those assignments are intentionally not inferred from TMDb or IMDb rules.
     */
    public int deleteNonRuleAssignments() throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("DELETE FROM movie_category WHERE origin NOT IN ('RULE', 'CURATED_VERIFIED')")) {
            return statement.executeUpdate();
        }
    }

    /**
     * Restores one explicitly selected curated category from an earlier database snapshot.
     * Movie IDs are remapped through their stable normalized key, never copied by row ID.
     */
    public RestoredCategory restoreCuratedCategoryFromBackup(Path backupDatabase, String categoryCode) throws SQLException {
        String alias = "curated_backup";
        String escapedPath = backupDatabase.toAbsolutePath().toString().replace("'", "''");
        try (Statement statement = connection.createStatement()) {
            statement.execute("ATTACH DATABASE '" + escapedPath + "' AS " + alias);
        }
        try {
            String displayName;
            int sortOrder;
            try (PreparedStatement statement = connection.prepareStatement("SELECT display_name, sort_order FROM " + alias + ".category WHERE code=?")) {
                statement.setString(1, categoryCode);
                try (ResultSet resultSet = statement.executeQuery()) {
                    if (!resultSet.next()) throw new SQLException("La categoría " + categoryCode + " no existe en el respaldo: " + backupDatabase);
                    displayName = resultSet.getString("display_name");
                    sortOrder = resultSet.getInt("sort_order");
                }
            }
            int categoryId = ensureCategory(categoryCode, displayName, sortOrder);
            List<RestoredAssignment> assignments = new ArrayList<>();
            int expected = 0;
            try (PreparedStatement statement = connection.prepareStatement("""
                    SELECT current_movie.id AS movie_id, backup_assignment.note, backup_assignment.confidence
                    FROM curated_backup.movie_category backup_assignment
                    JOIN curated_backup.category backup_category ON backup_category.id=backup_assignment.category_id
                    JOIN curated_backup.movie backup_movie ON backup_movie.id=backup_assignment.movie_id
                    LEFT JOIN movie current_movie ON current_movie.normalized_key=backup_movie.normalized_key
                    WHERE backup_category.code=?""")) {
                statement.setString(1, categoryCode);
                try (ResultSet resultSet = statement.executeQuery()) {
                    while (resultSet.next()) {
                        expected++;
                        long movieId = resultSet.getLong("movie_id");
                        if (!resultSet.wasNull()) {
                            assignments.add(new RestoredAssignment(movieId, resultSet.getString("note"), resultSet.getDouble("confidence")));
                        }
                    }
                }
            }
            for (RestoredAssignment assignment : assignments) {
                assign(assignment.movieId(), categoryId, "CURATED_VERIFIED", "backup-20261115", assignment.note(), assignment.confidence());
            }
            // SQLite exige cerrar la transacción antes de desacoplar la base de respaldo.
            connection.commit();
            return new RestoredCategory(displayName, expected, assignments.size());
        } finally {
            try (Statement statement = connection.createStatement()) {
                statement.execute("DETACH DATABASE " + alias);
            }
        }
    }

    public record RestoredCategory(String displayName, int expectedAssignments, int restoredAssignments) { }
    private record RestoredAssignment(long movieId, String note, double confidence) { }

    /** Clears automatic assignments so they can be recalculated from the current snapshots. */
    public int deleteRuleAssignments() throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("DELETE FROM movie_category WHERE origin='RULE'")) {
            return statement.executeUpdate();
        }
    }

    public int deleteEmptyCategories() throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                DELETE FROM category WHERE NOT EXISTS (
                  SELECT 1 FROM movie_category assignment WHERE assignment.category_id=category.id
                )""")) {
            return statement.executeUpdate();
        }
    }

    public Optional<Long> findMovieId(String displayName) throws SQLException {
        int closing = displayName.lastIndexOf(" (");
        if (closing < 1 || !displayName.endsWith(")")) return Optional.empty();
        String title = displayName.substring(0, closing);
        String label = displayName.substring(closing + 2, displayName.length() - 1);
        MovieTitle parsed = new MovieTitle(title, label, Integer.parseInt(label.substring(0, 4)));
        return movieIdForInventoryKey(parsed.normalizedKey());
    }

    /** Resolves retired IDs without recreating their movie rows; the registry is migration-owned. */
    public long canonicalMovieId(long recordId) throws SQLException {
        long canonical = recordId;
        if (hasMovieRecordRegistry()) {
            try (PreparedStatement statement = connection.prepareStatement("SELECT movie_id FROM movie_record_identity WHERE record_id=?")) {
                statement.setLong(1, recordId);
                try (ResultSet rows = statement.executeQuery()) { if (rows.next()) canonical = rows.getLong(1); }
            }
        }
        try (PreparedStatement statement = connection.prepareStatement("SELECT 1 FROM movie WHERE id=?")) {
            statement.setLong(1, canonical);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) throw new SQLException("UNKNOWN_OR_STALE_MOVIE_RECORD_ID:" + recordId);
            }
        }
        return canonical;
    }

    private Optional<Long> movieIdForInventoryKey(String key) throws SQLException {
        Long active = null, recorded = null;
        try (PreparedStatement statement = connection.prepareStatement("SELECT id FROM movie WHERE normalized_key=?")) {
            statement.setString(1, key);
            try (ResultSet rows = statement.executeQuery()) { if (rows.next()) active = rows.getLong(1); }
        }
        if (hasMovieRecordRegistry()) {
            try (PreparedStatement statement = connection.prepareStatement("SELECT movie_id FROM movie_record_identity WHERE normalized_key=?")) {
                statement.setString(1, key);
                try (ResultSet rows = statement.executeQuery()) { if (rows.next()) recorded = canonicalMovieId(rows.getLong(1)); }
            }
        }
        if (active != null) active = canonicalMovieId(active);
        if (active != null && recorded != null && !active.equals(recorded)) throw new SQLException("INVENTORY_KEY_REDIRECT_CONFLICT");
        return Optional.ofNullable(recorded != null ? recorded : active);
    }

    private void preserveImportedInventoryAlias(long canonicalId, MovieTitle imported) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT canonical_title,normalized_key FROM movie WHERE id=?")) {
            statement.setLong(1, canonicalId);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) throw new SQLException("CANONICAL_MOVIE_MISSING:" + canonicalId);
                if (Objects.equals(rows.getString("canonical_title"), imported.title())) return;
                String source = Objects.equals(rows.getString("normalized_key"), imported.normalizedKey()) ? "CATALOG_ALIAS" : "MERGED";
                try (PreparedStatement alias = connection.prepareStatement("""
                        INSERT INTO movie_title_variant(movie_id,title,title_kind,language_code,country_code,source_kind,updated_at)
                        VALUES(?,?,'INVENTORY','','',?,?)
                        ON CONFLICT(movie_id,title,title_kind,language_code,country_code) DO NOTHING""")) {
                    alias.setLong(1, canonicalId); alias.setString(2, imported.title()); alias.setString(3, source);
                    alias.setString(4, Instant.now().toString()); alias.executeUpdate();
                }
            }
        }
    }

    private boolean hasMovieRecordRegistry() throws SQLException {
        try (Statement statement = connection.createStatement(); ResultSet rows = statement.executeQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='movie_record_identity'")) {
            return rows.next();
        }
    }

    private void ensureMovieRecordIdentity(long movieId) throws SQLException {
        if (!hasMovieRecordRegistry()) return;
        try (PreparedStatement statement = connection.prepareStatement("SELECT movie_id,original_record_json,original_sha256 FROM movie_record_identity WHERE record_id=?")) {
            statement.setLong(1, movieId);
            try (ResultSet rows = statement.executeQuery()) {
                if (rows.next()) {
                    if (rows.getLong("movie_id") != movieId) throw new SQLException("CANONICAL_REGISTRY_ENTRY_IS_REDIRECT:" + movieId);
                    if (rows.getString("original_sha256") == null) {
                        String original = rows.getString("original_record_json");
                        try {
                            var captured = original == null ? null : objectMapper.readTree(original);
                            if (captured == null || !captured.isObject()) throw new IOException("Invalid registry snapshot");
                        } catch (IOException invalid) { throw new SQLException("INVALID_REGISTRY_ORIGINAL_JSON:" + movieId, invalid); }
                        try (PreparedStatement update = connection.prepareStatement("UPDATE movie_record_identity SET original_sha256=? WHERE record_id=? AND original_sha256 IS NULL")) {
                            update.setString(1, registrySha(original)); update.setLong(2, movieId); update.executeUpdate();
                        }
                    }
                    return;
                }
            }
        }
        try (PreparedStatement statement = connection.prepareStatement("SELECT * FROM movie WHERE id=?")) {
            statement.setLong(1, movieId);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) throw new SQLException("NEW_REGISTRY_MOVIE_MISSING:" + movieId);
                Map<String, Object> original = new LinkedHashMap<>();
                for (int column = 1; column <= rows.getMetaData().getColumnCount(); column++) original.put(rows.getMetaData().getColumnName(column), rows.getObject(column));
                String json;
                try { json = objectMapper.writeValueAsString(original); }
                catch (IOException failure) { throw new SQLException("REGISTRY_SNAPSHOT_SERIALIZATION_FAILED", failure); }
                try (PreparedStatement insert = connection.prepareStatement("""
                        INSERT INTO movie_record_identity(record_id,movie_id,normalized_key,inventory_title,release_label,release_year,original_record_json,original_sha256)
                        VALUES(?,?,?,?,?,?,?,?)""")) {
                    insert.setLong(1, movieId); insert.setLong(2, movieId); insert.setString(3, rows.getString("normalized_key"));
                    insert.setString(4, rows.getString("canonical_title")); insert.setString(5, rows.getString("release_label"));
                    insert.setInt(6, rows.getInt("release_year")); insert.setString(7, json); insert.setString(8, registrySha(json)); insert.executeUpdate();
                }
            }
        }
    }

    private static String registrySha(String json) {
        try {
            ObjectMapper canonical = new ObjectMapper().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
            Object parsed = canonical.readValue(json, Object.class);
            byte[] bytes = canonical.writeValueAsBytes(parsed);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (IOException invalid) { throw new IllegalArgumentException("INVALID_REGISTRY_ORIGINAL_JSON", invalid); }
        catch (java.security.NoSuchAlgorithmException unavailable) { throw new IllegalStateException(unavailable); }
    }

    public void saveMetadata(long movieId, List<String> countries, String language, List<String> genres,
                             List<String> companies, List<String> directors, List<String> keywords) throws SQLException, IOException {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO movie_metadata(movie_id,country_codes,original_language,genres,production_companies,director_names,keywords,updated_at)
                VALUES(?,?,?,?,?,?,?,?) ON CONFLICT(movie_id) DO UPDATE SET country_codes=excluded.country_codes,original_language=excluded.original_language,
                genres=excluded.genres,production_companies=excluded.production_companies,director_names=excluded.director_names,keywords=excluded.keywords,updated_at=excluded.updated_at""")) {
            statement.setLong(1, movieId); statement.setString(2, objectMapper.writeValueAsString(countries)); statement.setString(3, language);
            statement.setString(4, objectMapper.writeValueAsString(genres)); statement.setString(5, objectMapper.writeValueAsString(companies));
            statement.setString(6, objectMapper.writeValueAsString(directors)); statement.setString(7, objectMapper.writeValueAsString(keywords));
            statement.setString(8, Instant.now().toString()); statement.executeUpdate();
        }
    }

    public void saveWriters(long movieId, List<String> writers) throws SQLException, IOException {
        try (PreparedStatement statement = connection.prepareStatement("UPDATE movie_metadata SET writer_names=? WHERE movie_id=?")) {
            statement.setString(1, objectMapper.writeValueAsString(writers)); statement.setLong(2, movieId);
            if (statement.executeUpdate() != 1) throw new SQLException("Metadata de película no encontrada: " + movieId);
        }
    }

    public void saveDirectorCredits(long movieId, List<DirectorCredit> directors) throws SQLException, IOException {
        try (PreparedStatement statement = connection.prepareStatement("UPDATE movie_metadata SET director_credits=? WHERE movie_id=?")) {
            statement.setString(1, objectMapper.writeValueAsString(directors)); statement.setLong(2, movieId);
            if (statement.executeUpdate() != 1) throw new SQLException("Metadata de película no encontrada: " + movieId);
        }
    }

    public void saveCast(long movieId, List<CastCredit> credits) throws SQLException {
        Map<Integer, CastCredit> uniqueCredits = new LinkedHashMap<>();
        for (CastCredit credit : credits) {
            CastCredit existing = uniqueCredits.get(credit.personId());
            if (existing == null || credit.castOrder() < existing.castOrder()) uniqueCredits.put(credit.personId(), credit);
        }
        try (PreparedStatement delete = connection.prepareStatement("DELETE FROM movie_cast WHERE movie_id=?")) {
            delete.setLong(1, movieId);
            delete.executeUpdate();
        }
        try (PreparedStatement insert = connection.prepareStatement("""
                INSERT INTO movie_cast(movie_id,tmdb_person_id,person_name,character_name,cast_order,updated_at)
                VALUES(?,?,?,?,?,?)""")) {
            String updatedAt = Instant.now().toString();
            for (CastCredit credit : uniqueCredits.values()) {
                insert.setLong(1, movieId); insert.setInt(2, credit.personId()); insert.setString(3, credit.personName());
                insert.setString(4, credit.characterName()); insert.setInt(5, credit.castOrder()); insert.setString(6, updatedAt);
                insert.addBatch();
            }
            insert.executeBatch();
        }
        try (PreparedStatement profile = connection.prepareStatement("""
                INSERT INTO actor_profile(tmdb_person_id,person_name,profile_image_url,updated_at) VALUES(?,?,?,?)
                ON CONFLICT(tmdb_person_id) DO UPDATE SET person_name=excluded.person_name,
                profile_image_url=COALESCE(excluded.profile_image_url,actor_profile.profile_image_url),updated_at=excluded.updated_at""")) {
            String updatedAt = Instant.now().toString();
            for (CastCredit credit : uniqueCredits.values()) {
                profile.setInt(1, credit.personId()); profile.setString(2, credit.personName());
                profile.setString(3, credit.profileImageUrl()); profile.setString(4, updatedAt); profile.addBatch();
            }
            profile.executeBatch();
        }
        try (PreparedStatement snapshot = connection.prepareStatement("""
                INSERT INTO movie_cast_snapshot(movie_id,credit_count,updated_at) VALUES(?,?,?)
                ON CONFLICT(movie_id) DO UPDATE SET credit_count=excluded.credit_count,updated_at=excluded.updated_at""")) {
            snapshot.setLong(1, movieId); snapshot.setInt(2, uniqueCredits.size()); snapshot.setString(3, Instant.now().toString());
            snapshot.executeUpdate();
        }
        synchronizePrimaryTitles(movieId);
    }

    /** Stores only remote presentation references and text; image binaries are never downloaded. */
    public void savePresentation(long movieId, String posterUrl, String overview, String overviewLanguage) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO movie_presentation(movie_id,poster_url,overview,overview_language,updated_at) VALUES(?,?,?,?,?)
                ON CONFLICT(movie_id) DO UPDATE SET poster_url=excluded.poster_url,overview=excluded.overview,
                overview_language=excluded.overview_language,updated_at=excluded.updated_at""")) {
            statement.setLong(1, movieId); statement.setString(2, posterUrl); statement.setString(3, overview);
            statement.setString(4, overviewLanguage); statement.setString(5, Instant.now().toString()); statement.executeUpdate();
        }
    }

    public void saveVideos(long movieId, List<MovieVideoInput> videos) throws SQLException {
        try (PreparedStatement delete = connection.prepareStatement("DELETE FROM movie_video WHERE movie_id=?")) {
            delete.setLong(1, movieId); delete.executeUpdate();
        }
        try (PreparedStatement insert = connection.prepareStatement("""
                INSERT INTO movie_video(movie_id,provider,video_key,video_name,video_type,official,language_code,country_code,published_at,updated_at)
                VALUES(?,?,?,?,?,?,?,?,?,?)""")) {
            String updatedAt = Instant.now().toString();
            for (MovieVideoInput video : videos) {
                if (video.provider() == null || video.provider().isBlank() || video.videoKey() == null || video.videoKey().isBlank()) continue;
                insert.setLong(1, movieId); insert.setString(2, video.provider()); insert.setString(3, video.videoKey());
                insert.setString(4, video.name()); insert.setString(5, video.type()); insert.setInt(6, video.official() ? 1 : 0);
                insert.setString(7, video.languageCode()); insert.setString(8, video.countryCode()); insert.setString(9, video.publishedAt());
                insert.setString(10, updatedAt); insert.addBatch();
            }
            insert.executeBatch();
        }
    }

    private void saveInventoryTitle(long movieId, String title) throws SQLException {
        try (PreparedStatement update = connection.prepareStatement("""
                UPDATE movie_title_variant SET title=?,title_kind='INVENTORY',language_code='',country_code='',updated_at=?
                WHERE movie_id=? AND source_kind='CATALOG'""")) {
            update.setString(1, title);
            update.setString(2, Instant.now().toString());
            update.setLong(3, movieId);
            if (update.executeUpdate() > 0) return;
        }
        try (PreparedStatement insert = connection.prepareStatement("""
                INSERT INTO movie_title_variant(movie_id,title,title_kind,language_code,country_code,source_kind,updated_at)
                VALUES(?,?,'INVENTORY','','','CATALOG',?)""")) {
            insert.setLong(1, movieId);
            insert.setString(2, title);
            insert.setString(3, Instant.now().toString());
            insert.executeUpdate();
        }
    }

    public void saveTitleVariants(long movieId, List<TitleVariant> variants) throws SQLException {
        LinkedHashSet<TitleVariant> uniqueVariants = new LinkedHashSet<>();
        for (TitleVariant variant : variants) {
            if (variant.title() == null || variant.title().isBlank()) continue;
            uniqueVariants.add(variant);
        }
        try (PreparedStatement insert = connection.prepareStatement("""
                INSERT INTO movie_title_variant(movie_id,title,title_kind,language_code,country_code,source_kind,updated_at)
                VALUES(?,?,?,?,?,'TMDB',?)
                ON CONFLICT(movie_id,title,title_kind,language_code,country_code) DO UPDATE SET updated_at=excluded.updated_at""")) {
            String updatedAt = Instant.now().toString();
            for (TitleVariant variant : uniqueVariants) {
                insert.setLong(1, movieId); insert.setString(2, variant.title()); insert.setString(3, variant.kind());
                insert.setString(4, nullToEmpty(variant.languageCode())); insert.setString(5, nullToEmpty(variant.countryCode()));
                insert.setString(6, updatedAt); insert.addBatch();
            }
            insert.executeBatch();
        }
        try (PreparedStatement snapshot = connection.prepareStatement("""
                INSERT INTO movie_title_snapshot(movie_id,variant_count,updated_at) VALUES(?,?,?)
                ON CONFLICT(movie_id) DO UPDATE SET variant_count=excluded.variant_count,updated_at=excluded.updated_at""")) {
            snapshot.setLong(1, movieId); snapshot.setInt(2, titleVariantCount(movieId)); snapshot.setString(3, Instant.now().toString());
            snapshot.executeUpdate();
        }
        synchronizePrimaryTitles(movieId);
    }

    public int normalizeTitleVariants() throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate("DELETE FROM movie_title_snapshot");
            statement.executeUpdate("""
                    INSERT INTO movie_title_snapshot(movie_id,variant_count,updated_at)
                    SELECT movie_id,COUNT(*),CURRENT_TIMESTAMP FROM movie_title_variant GROUP BY movie_id""");
        }
        try (Statement statement = connection.createStatement(); ResultSet resultSet = statement.executeQuery("SELECT id FROM movie")) {
            while (resultSet.next()) synchronizePrimaryTitles(resultSet.getLong(1));
        }
        return Math.toIntExact(count("movie_title_variant"));
    }

    public Optional<PrimaryTitles> primaryTitles(long movieId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT inventory_title,international_title,original_title FROM movie_primary_title WHERE movie_id=?""")) {
            statement.setLong(1, movieId);
            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) return Optional.empty();
                return Optional.of(new PrimaryTitles(resultSet.getString(1), resultSet.getString(2), resultSet.getString(3)));
            }
        }
    }

    private int titleVariantCount(long movieId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT COUNT(*) FROM movie_title_variant WHERE movie_id=?")) {
            statement.setLong(1, movieId);
            try (ResultSet resultSet = statement.executeQuery()) { resultSet.next(); return resultSet.getInt(1); }
        }
    }

    private void synchronizePrimaryTitles(long movieId) throws SQLException {
        String inventoryTitle = null;
        String internationalTitle = null;
        String originalTitle = null;
        String englishTitle = null;
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT m.canonical_title,
                  (SELECT title FROM movie_title_variant title WHERE title.movie_id=m.id AND title.source_kind='TMDB' AND title.title_kind='INTERNATIONAL' ORDER BY title.updated_at DESC LIMIT 1),
                  (SELECT title FROM movie_title_variant title WHERE title.movie_id=m.id AND title.source_kind='TMDB' AND title.title_kind='ORIGINAL' ORDER BY title.updated_at DESC LIMIT 1)
                FROM movie m WHERE m.id=?""")) {
            statement.setLong(1, movieId);
            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) throw new SQLException("No se encontró la película: " + movieId);
                inventoryTitle = resultSet.getString(1);
                internationalTitle = resultSet.getString(2);
                originalTitle = resultSet.getString(3);
            }
        }
        try (PreparedStatement statement = connection.prepareStatement(MovieIdentitySchema.englishSelection("?"))) {
            statement.setLong(1, movieId);
            try (ResultSet resultSet = statement.executeQuery()) { if (resultSet.next()) englishTitle = resultSet.getString(1); }
        }
        try (PreparedStatement statement = connection.prepareStatement("""
                UPDATE movie SET normalized_title=?,international_title=COALESCE(?,international_title),
                  original_title=COALESCE(?,original_title),english_title=COALESCE(?,english_title),title_updated_at=? WHERE id=?""")) {
            statement.setString(1, MovieIdentitySchema.normalizeTitle(inventoryTitle)); statement.setString(2, internationalTitle);
            statement.setString(3, originalTitle); statement.setString(4, englishTitle); statement.setString(5, Instant.now().toString());
            statement.setLong(6, movieId); statement.executeUpdate();
        }
    }

    public void saveAward(long movieId, AwardRecord award) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO movie_award(movie_id,awarding_body,award_name,result,source_kind,source_reference,note)
                VALUES(?,?,?,?,?,?,?)
                ON CONFLICT(movie_id,awarding_body,award_name,result) DO UPDATE SET
                source_kind=excluded.source_kind,source_reference=excluded.source_reference,note=excluded.note""")) {
            statement.setLong(1, movieId); statement.setString(2, award.awardingBody()); statement.setString(3, award.awardName());
            statement.setString(4, award.result()); statement.setString(5, award.sourceKind());
            statement.setString(6, award.sourceReference()); statement.setString(7, award.note()); statement.executeUpdate();
        }
    }

    /** Returns only the user-facing, verified fields needed by the static catalog export. */
    public Map<Long, List<AwardExport>> awardsByMovie() throws SQLException {
        Map<Long, List<AwardExport>> awards = new LinkedHashMap<>();
        try (Statement statement = connection.createStatement(); ResultSet resultSet = statement.executeQuery("""
                SELECT movie_id,awarding_body,award_name,result
                FROM movie_award
                ORDER BY movie_id,awarding_body COLLATE NOCASE,award_name COLLATE NOCASE,result""")) {
            while (resultSet.next()) {
                awards.computeIfAbsent(resultSet.getLong("movie_id"), ignored -> new ArrayList<>())
                        .add(new AwardExport(resultSet.getString("awarding_body"), resultSet.getString("award_name"),
                                resultSet.getString("result")));
            }
        }
        return awards;
    }

    public void saveTmdbRating(long movieId, double rating, int voteCount, double popularity, LocalDate snapshotDate) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO tmdb_rating_snapshot(movie_id,rating,vote_count,popularity,snapshot_date) VALUES(?,?,?,?,?)
                ON CONFLICT(movie_id,snapshot_date) DO UPDATE SET rating=excluded.rating,vote_count=excluded.vote_count,popularity=excluded.popularity""")) {
            statement.setLong(1, movieId); statement.setDouble(2, rating); statement.setInt(3, voteCount);
            statement.setDouble(4, popularity); statement.setString(5, snapshotDate.toString()); statement.executeUpdate();
        }
    }

    public void saveExternalMatch(long movieId, Integer tmdbId, String imdbId, String matchedTitle, double confidence, String status) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                UPDATE movie SET tmdb_id=?,imdb_id=?,matched_title=?,match_confidence=?,match_status=?,match_updated_at=? WHERE id=?""")) {
            if (tmdbId == null) statement.setNull(1, Types.INTEGER); else statement.setInt(1, tmdbId);
            statement.setString(2, imdbId); statement.setString(3, matchedTitle); statement.setDouble(4, confidence);
            statement.setString(5, status); statement.setString(6, Instant.now().toString()); statement.setLong(7, movieId);
            if (statement.executeUpdate() != 1) throw new SQLException("No existe la película para guardar la identificación: " + movieId);
        }
    }

    public void saveManualOverride(long movieId, int tmdbId, String note) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO match_override(movie_id,tmdb_id,note,applied_at) VALUES(?,?,?,?)
                ON CONFLICT(movie_id) DO UPDATE SET tmdb_id=excluded.tmdb_id,note=excluded.note,applied_at=excluded.applied_at""")) {
            statement.setLong(1, movieId); statement.setInt(2, tmdbId); statement.setString(3, note);
            statement.setString(4, Instant.now().toString()); statement.executeUpdate();
        }
    }

    public void saveCollection(long movieId, Integer tmdbCollectionId, String collectionName) throws SQLException {
        if (tmdbCollectionId == null || collectionName == null || collectionName.isBlank()) {
            try (PreparedStatement statement = connection.prepareStatement("DELETE FROM movie_collection WHERE movie_id=?")) {
                statement.setLong(1, movieId); statement.executeUpdate();
            }
            return;
        }
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO movie_collection(movie_id,tmdb_collection_id,collection_name) VALUES(?,?,?)
                ON CONFLICT(movie_id) DO UPDATE SET tmdb_collection_id=excluded.tmdb_collection_id,collection_name=excluded.collection_name""")) {
            statement.setLong(1, movieId); statement.setInt(2, tmdbCollectionId); statement.setString(3, collectionName); statement.executeUpdate();
        }
    }

    /** Guarda una colección comunitaria sin alterar la pertenencia oficial de TMDb. */
    public long upsertCommunityCollection(String displayName, String sourceKind, String sourceReference, String sourceUrl, String description) throws SQLException {
        if (displayName == null || displayName.isBlank() || sourceKind == null || sourceKind.isBlank() || sourceReference == null || sourceReference.isBlank()) {
            throw new IllegalArgumentException("Una colección comunitaria requiere nombre, fuente y referencia");
        }
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO community_collection(display_name,source_kind,source_reference,source_url,description,created_at,updated_at)
                VALUES(?,?,?,?,?,?,?)
                ON CONFLICT(source_kind,source_reference) DO UPDATE SET display_name=excluded.display_name,source_url=excluded.source_url,
                description=excluded.description,updated_at=excluded.updated_at
                RETURNING id""")) {
            String now = Instant.now().toString();
            statement.setString(1, displayName); statement.setString(2, sourceKind); statement.setString(3, sourceReference);
            statement.setString(4, sourceUrl); statement.setString(5, description); statement.setString(6, now); statement.setString(7, now);
            try (ResultSet resultSet = statement.executeQuery()) { resultSet.next(); return resultSet.getLong(1); }
        }
    }

    /** Reemplaza los miembros de una colección comunitaria. Una película puede estar en cualquier cantidad de estas colecciones. */
    public void replaceCommunityCollectionMembers(long collectionId, List<CommunityCollectionMemberInput> members) throws SQLException {
        try (PreparedStatement delete = connection.prepareStatement("DELETE FROM community_collection_member WHERE collection_id=?")) {
            delete.setLong(1, collectionId); delete.executeUpdate();
        }
        try (PreparedStatement insert = connection.prepareStatement("""
                INSERT INTO community_collection_member(collection_id,movie_id,position,note) VALUES(?,?,?,?)""")) {
            for (CommunityCollectionMemberInput member : members) {
                insert.setLong(1, collectionId); insert.setLong(2, member.movieId());
                if (member.position() == null) insert.setNull(3, Types.INTEGER); else insert.setInt(3, member.position());
                insert.setString(4, member.note()); insert.addBatch();
            }
            insert.executeBatch();
        }
    }

    public List<CommunityCollectionMembership> communityCollectionsForMovie(long movieId) throws SQLException {
        String sql = """
                SELECT collection.id,collection.display_name,collection.source_kind,collection.source_reference,collection.source_url,member.position,member.note
                FROM community_collection_member member JOIN community_collection collection ON collection.id=member.collection_id
                WHERE member.movie_id=? ORDER BY collection.display_name COLLATE NOCASE""";
        List<CommunityCollectionMembership> memberships = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, movieId);
            try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) memberships.add(new CommunityCollectionMembership(resultSet.getLong(1), resultSet.getString(2), resultSet.getString(3),
                        resultSet.getString(4), resultSet.getString(5), resultSet.getObject(6) == null ? null : resultSet.getInt(6), resultSet.getString(7)));
            }
        }
        return memberships;
    }

    /** Replaces one sourced selection; external members survive even without a catalog link. */
    public void replaceEditorialCollection(EditorialCollectionInput collection) throws SQLException {
        try (PreparedStatement save = connection.prepareStatement("""
                INSERT INTO editorial_collection(collection_key,display_name,source_label,source_url,edition,captured_at,selection_kind)
                VALUES(?,?,?,?,?,?,?) ON CONFLICT(collection_key) DO UPDATE SET display_name=excluded.display_name,
                source_label=excluded.source_label,source_url=excluded.source_url,edition=excluded.edition,captured_at=excluded.captured_at,
                selection_kind=excluded.selection_kind""")) {
            save.setString(1, collection.key()); save.setString(2, collection.name()); save.setString(3, collection.sourceLabel());
            save.setString(4, collection.sourceUrl()); save.setString(5, collection.edition()); save.setString(6, collection.capturedAt());
            save.setString(7, collection.kind());
            save.executeUpdate();
        }
        try (PreparedStatement delete = connection.prepareStatement("DELETE FROM editorial_collection_member WHERE collection_key=?")) {
            delete.setString(1, collection.key()); delete.executeUpdate();
        }
        try (PreparedStatement delete = connection.prepareStatement("DELETE FROM editorial_pending_member WHERE collection_key=?")) {
            delete.setString(1, collection.key()); delete.executeUpdate();
        }
        try (PreparedStatement save = connection.prepareStatement("""
                INSERT INTO editorial_collection_member(collection_key,position,title,release_year,selection_year,tmdb_id,imdb_id,source_url)
                VALUES(?,?,?,?,?,?,?,?)""")) {
            for (EditorialMemberInput member : collection.members()) {
                save.setString(1, collection.key()); save.setInt(2, member.position()); save.setString(3, member.title());
                save.setInt(4, member.releaseYear()); save.setInt(5, member.selectionYear()); save.setInt(6, member.tmdbId());
                save.setString(7, member.imdbId()); save.setString(8, member.sourceUrl()); save.addBatch();
            }
            save.executeBatch();
        }
        try (PreparedStatement save = connection.prepareStatement("""
                INSERT INTO editorial_pending_member(collection_key,position,title,release_year,source_url,reason,review_kind)
                VALUES(?,?,?,?,?,?,?)""")) {
            for (EditorialPendingMemberInput member : collection.pendingMembers()) {
                save.setString(1, collection.key()); save.setInt(2, member.position()); save.setString(3, member.title());
                save.setObject(4, member.releaseYear()); save.setString(5, member.sourceUrl()); save.setString(6, member.reason());
                save.setString(7, member.reviewKind()); save.addBatch();
            }
            save.executeBatch();
        }
    }

    public List<EditorialCollectionInput> editorialCollections() throws SQLException {
        List<EditorialCollectionInput> collections = new ArrayList<>();
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT * FROM editorial_collection ORDER BY display_name COLLATE NOCASE")) {
            while (rows.next()) collections.add(new EditorialCollectionInput(rows.getString("collection_key"), rows.getString("display_name"),
                    rows.getString("source_label"), rows.getString("source_url"), rows.getString("edition"), rows.getString("captured_at"),
                    new ArrayList<>(), new ArrayList<>(), rows.getString("selection_kind")));
        }
        Map<String, EditorialCollectionInput> index = new HashMap<>();
        for (EditorialCollectionInput collection : collections) index.put(collection.key(), collection);
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT * FROM editorial_collection_member ORDER BY collection_key,position")) {
            while (rows.next()) index.get(rows.getString("collection_key")).members().add(new EditorialMemberInput(rows.getInt("position"),
                    rows.getString("title"), rows.getInt("release_year"), rows.getInt("selection_year"), rows.getInt("tmdb_id"),
                    rows.getString("imdb_id"), rows.getString("source_url")));
        }
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT * FROM editorial_pending_member ORDER BY collection_key,position")) {
            while (rows.next()) index.get(rows.getString("collection_key")).pendingMembers().add(new EditorialPendingMemberInput(rows.getInt("position"),
                    rows.getString("title"), rows.getObject("release_year") == null ? null : rows.getInt("release_year"),
                    rows.getString("source_url"), rows.getString("reason"), rows.getString("review_kind")));
        }
        return collections;
    }

    public List<Integer> collectionIdsMissingSnapshots() throws SQLException {
        List<Integer> collectionIds = new ArrayList<>();
        String sql = """
                SELECT DISTINCT collection.tmdb_collection_id FROM movie_collection collection
                LEFT JOIN collection_snapshot snapshot ON snapshot.tmdb_collection_id=collection.tmdb_collection_id
                WHERE snapshot.tmdb_collection_id IS NULL ORDER BY collection.tmdb_collection_id""";
        try (Statement statement = connection.createStatement(); ResultSet resultSet = statement.executeQuery(sql)) {
            while (resultSet.next()) collectionIds.add(resultSet.getInt(1));
        }
        return collectionIds;
    }

    public void replaceCollectionMembers(int collectionId, List<CollectionMemberInput> members, String posterUrl) throws SQLException {
        try (PreparedStatement delete = connection.prepareStatement("DELETE FROM collection_member WHERE tmdb_collection_id=?")) {
            delete.setInt(1, collectionId); delete.executeUpdate();
        }
        try (PreparedStatement insert = connection.prepareStatement("""
                INSERT INTO collection_member(tmdb_collection_id,tmdb_movie_id,title,release_year) VALUES(?,?,?,?)""")) {
            for (CollectionMemberInput member : members) {
                insert.setInt(1, collectionId); insert.setInt(2, member.tmdbMovieId()); insert.setString(3, member.title());
                if (member.releaseYear() == null) insert.setNull(4, Types.INTEGER); else insert.setInt(4, member.releaseYear());
                insert.addBatch();
            }
            insert.executeBatch();
        }
        try (PreparedStatement snapshot = connection.prepareStatement("""
                INSERT INTO collection_snapshot(tmdb_collection_id,member_count,poster_url,updated_at) VALUES(?,?,?,?)
                ON CONFLICT(tmdb_collection_id) DO UPDATE SET member_count=excluded.member_count,poster_url=excluded.poster_url,updated_at=excluded.updated_at""")) {
            snapshot.setInt(1, collectionId); snapshot.setInt(2, members.size()); snapshot.setString(3, posterUrl);
            snapshot.setString(4, Instant.now().toString()); snapshot.executeUpdate();
        }
    }

    public void saveDirectorProfile(String directorName, Integer tmdbPersonId, String profileImageUrl, String status) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO director_profile(director_name,tmdb_person_id,profile_image_url,status,updated_at) VALUES(?,?,?,?,?)
                ON CONFLICT(director_name) DO UPDATE SET tmdb_person_id=excluded.tmdb_person_id,
                profile_image_url=excluded.profile_image_url,status=excluded.status,updated_at=excluded.updated_at""")) {
            statement.setString(1, directorName); statement.setObject(2, tmdbPersonId); statement.setString(3, profileImageUrl);
            statement.setString(4, status); statement.setString(5, Instant.now().toString()); statement.executeUpdate();
        }
    }

    public Optional<DirectorProfile> directorProfile(String directorName) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT director_name,tmdb_person_id,profile_image_url,status FROM director_profile WHERE director_name=?""")) {
            statement.setString(1, directorName);
            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) return Optional.empty();
                Integer personId = resultSet.getObject("tmdb_person_id") == null ? null : resultSet.getInt("tmdb_person_id");
                return Optional.of(new DirectorProfile(resultSet.getString("director_name"), personId,
                        resultSet.getString("profile_image_url"), resultSet.getString("status")));
            }
        }
    }

    public List<CatalogMovie> movies() throws SQLException {
        String sql = """
                SELECT m.id, m.canonical_title || ' (' || m.release_label || ')' display_name, sl.source_url, sl.source_title, mm.original_language,mm.genres,slm.quality link_quality,rating.rating imdb_rating,
                slm.quality source_quality,slm.audio_languages source_audio_languages,
                em.imdb_id,presentation.poster_url,presentation.overview,presentation.overview_language,trailer.video_key youtube_trailer_key,
                EXISTS(SELECT 1 FROM jellyfin_catalog_match jcm JOIN jellyfin_movie_quality jq ON jq.jellyfin_item_id=jcm.jellyfin_item_id
                       WHERE jcm.movie_id=m.id AND jq.quality=slm.quality) jellyfin_available
                FROM movie m JOIN source_link sl ON sl.movie_id=m.id
                LEFT JOIN movie_metadata mm ON mm.movie_id=m.id
                LEFT JOIN source_link_metadata slm ON slm.source_link_id=sl.id
                LEFT JOIN imdb_rating_snapshot rating ON rating.movie_id=m.id AND rating.snapshot_date=(SELECT MAX(snapshot.snapshot_date) FROM imdb_rating_snapshot snapshot WHERE snapshot.movie_id=m.id)
                LEFT JOIN external_match em ON em.movie_id=m.id
                LEFT JOIN movie_presentation presentation ON presentation.movie_id=m.id
                LEFT JOIN movie_video trailer ON trailer.movie_id=m.id AND trailer.provider='YouTube' AND trailer.video_key=(
                    SELECT video.video_key FROM movie_video video WHERE video.movie_id=m.id AND video.provider='YouTube'
                    ORDER BY video.official DESC,CASE video.video_type WHEN 'Trailer' THEN 0 ELSE 1 END,
                    CASE video.language_code WHEN 'es' THEN 0 ELSE 1 END,video.published_at DESC LIMIT 1)
                ORDER BY m.canonical_title COLLATE NOCASE, m.release_year,sl.id""";
        List<CatalogMovie> result = new ArrayList<>();
        try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
            while (rs.next()) result.add(movieFromResult(rs));
        }
        return result;
    }

    /**
     * Agrupa los créditos de reparto disponibles por persona. Cada película se conserva una
     * sola vez por intérprete, aunque tenga varias variantes de enlace en el inventario.
     */
    public List<ActorGroupExport> actorGroups() throws SQLException {
        Map<Integer, ActorGroupExport> groups = new LinkedHashMap<>();
        String sql = """
                SELECT mc.tmdb_person_id,mc.person_name,mc.movie_id,mc.character_name,mc.cast_order,profile.profile_image_url
                FROM movie_cast mc
                JOIN (SELECT DISTINCT movie_id FROM source_link) source_movie ON source_movie.movie_id=mc.movie_id
                LEFT JOIN actor_profile profile ON profile.tmdb_person_id=mc.tmdb_person_id
                ORDER BY mc.person_name COLLATE NOCASE,mc.tmdb_person_id,mc.movie_id""";
        try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
            while (rs.next()) {
                long movieId = rs.getLong("movie_id");
                int personId = rs.getInt("tmdb_person_id");
                String personName = rs.getString("person_name");
                String profileImageUrl = rs.getString("profile_image_url");
                ActorGroupExport group = groups.computeIfAbsent(personId,
                        ignored -> new ActorGroupExport(personId, personName, profileImageUrl, new ArrayList<>()));
                group.movies().add(new ActorMovieExport(movieId, rs.getString("character_name"), rs.getInt("cast_order")));
            }
        }
        return new ArrayList<>(groups.values());
    }

    public List<CategoryExport> categoriesWithMovies() throws SQLException {
        Map<Integer, CategoryExport> categories = new LinkedHashMap<>();
        try (PreparedStatement statement = connection.prepareStatement("SELECT id, code, display_name FROM category ORDER BY sort_order, display_name"); ResultSet rs = statement.executeQuery()) {
            while (rs.next()) categories.put(rs.getInt("id"), new CategoryExport(rs.getString("code"), rs.getString("display_name"), new ArrayList<>()));
        }
        String sql = """
                SELECT DISTINCT mc.category_id,m.id,m.canonical_title || ' (' || m.release_label || ')' display_name,sl.source_url,sl.source_title,mm.original_language,mm.genres,slm.quality link_quality,rating.rating imdb_rating,
                slm.quality source_quality,slm.audio_languages source_audio_languages,
                em.imdb_id,presentation.poster_url,presentation.overview,presentation.overview_language,trailer.video_key youtube_trailer_key,
                EXISTS(SELECT 1 FROM jellyfin_catalog_match jcm JOIN jellyfin_movie_quality jq ON jq.jellyfin_item_id=jcm.jellyfin_item_id
                       WHERE jcm.movie_id=m.id AND jq.quality=slm.quality) jellyfin_available
                FROM movie_category mc JOIN movie m ON m.id=mc.movie_id JOIN source_link sl ON sl.movie_id=m.id
                LEFT JOIN movie_metadata mm ON mm.movie_id=m.id
                LEFT JOIN source_link_metadata slm ON slm.source_link_id=sl.id
                LEFT JOIN imdb_rating_snapshot rating ON rating.movie_id=m.id AND rating.snapshot_date=(SELECT MAX(snapshot.snapshot_date) FROM imdb_rating_snapshot snapshot WHERE snapshot.movie_id=m.id)
                LEFT JOIN external_match em ON em.movie_id=m.id
                LEFT JOIN movie_presentation presentation ON presentation.movie_id=m.id
                LEFT JOIN movie_video trailer ON trailer.movie_id=m.id AND trailer.provider='YouTube' AND trailer.video_key=(
                    SELECT video.video_key FROM movie_video video WHERE video.movie_id=m.id AND video.provider='YouTube'
                    ORDER BY video.official DESC,CASE video.video_type WHEN 'Trailer' THEN 0 ELSE 1 END,
                    CASE video.language_code WHEN 'es' THEN 0 ELSE 1 END,video.published_at DESC LIMIT 1)
                ORDER BY mc.category_id,m.canonical_title COLLATE NOCASE,m.release_year,sl.id""";
        try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
            while (rs.next()) {
                CategoryExport category = categories.get(rs.getInt("category_id"));
                if (category != null) category.movies().add(movieFromResult(rs));
            }
        }
        return new ArrayList<>(categories.values());
    }

    /**
     * Obtiene un enlace que declara de forma explícita una edición del director. No se infieren
     * versiones extendidas, unrated ni remasterizadas: deben contener "Director's Cut",
     * "Director Cut" o "Final Cut" en el título de la fuente.
     */
    public List<CatalogMovie> directorCutMovies() throws SQLException {
        List<CatalogMovie> movies = new ArrayList<>();
        String sql = """
                SELECT m.id,m.canonical_title || ' (' || m.release_label || ')' display_name,sl.source_url,sl.source_title,mm.original_language,mm.genres,slm.quality link_quality,slm.audio_languages source_audio_languages,rating.rating imdb_rating,
                EXISTS(SELECT 1 FROM jellyfin_catalog_match jcm JOIN jellyfin_movie_quality jq ON jq.jellyfin_item_id=jcm.jellyfin_item_id
                       WHERE jcm.movie_id=m.id AND jq.quality=slm.quality) jellyfin_available
                FROM movie m JOIN source_link sl ON sl.movie_id=m.id
                LEFT JOIN movie_metadata mm ON mm.movie_id=m.id
                LEFT JOIN source_link_metadata slm ON slm.source_link_id=sl.id
                LEFT JOIN imdb_rating_snapshot rating ON rating.movie_id=m.id AND rating.snapshot_date=(SELECT MAX(snapshot.snapshot_date) FROM imdb_rating_snapshot snapshot WHERE snapshot.movie_id=m.id)
                ORDER BY m.canonical_title COLLATE NOCASE,m.release_year,sl.id""";
        try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
            while (rs.next()) {
                String sourceTitle = rs.getString("source_title");
                if (DIRECTOR_CUT_PATTERN.matcher(sourceTitle).find()) {
                    movies.add(new CatalogMovie(rs.getLong("id"), rs.getString("display_name"),
                            rs.getString("source_url"), sourceTitle, rs.getObject("imdb_rating") == null ? null : rs.getDouble("imdb_rating"), rs.getString("original_language"), qualitiesFromStoredValues(rs.getString("link_quality")), linkLanguagesFromStoredValues(rs.getString("source_audio_languages")), genresFromJson(rs.getString("genres")), rs.getString("link_quality"), rs.getInt("jellyfin_available") != 0));
                }
            }
        }
        return movies;
    }

    /** Obtiene enlaces cuya fuente declara explícitamente un concierto o una actuación en vivo. */
    public List<CatalogMovie> concertMovies() throws SQLException {
        List<CatalogMovie> movies = new ArrayList<>();
        String sql = """
                SELECT m.id,m.canonical_title || ' (' || m.release_label || ')' display_name,sl.source_url,sl.source_title,mm.original_language,mm.genres,slm.quality link_quality,slm.audio_languages source_audio_languages,rating.rating imdb_rating,
                EXISTS(SELECT 1 FROM jellyfin_catalog_match jcm JOIN jellyfin_movie_quality jq ON jq.jellyfin_item_id=jcm.jellyfin_item_id
                       WHERE jcm.movie_id=m.id AND jq.quality=slm.quality) jellyfin_available
                FROM movie m JOIN source_link sl ON sl.movie_id=m.id
                LEFT JOIN movie_metadata mm ON mm.movie_id=m.id
                LEFT JOIN source_link_metadata slm ON slm.source_link_id=sl.id
                LEFT JOIN imdb_rating_snapshot rating ON rating.movie_id=m.id AND rating.snapshot_date=(SELECT MAX(snapshot.snapshot_date) FROM imdb_rating_snapshot snapshot WHERE snapshot.movie_id=m.id)
                ORDER BY m.canonical_title COLLATE NOCASE,m.release_year,sl.id""";
        try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
            while (rs.next()) {
                String sourceTitle = rs.getString("source_title");
                if (CONCERT_PATTERN.matcher(sourceTitle).find()) {
                    movies.add(new CatalogMovie(rs.getLong("id"), rs.getString("display_name"), rs.getString("source_url"), sourceTitle,
                            rs.getObject("imdb_rating") == null ? null : rs.getDouble("imdb_rating"), rs.getString("original_language"), qualitiesFromStoredValues(rs.getString("link_quality")), linkLanguagesFromStoredValues(rs.getString("source_audio_languages")), genresFromJson(rs.getString("genres")), rs.getString("link_quality"), rs.getInt("jellyfin_available") != 0));
                }
            }
        }
        return movies;
    }

    public List<CollectionExport> collectionsWithMovies() throws SQLException {
        Map<Integer, CollectionExport> collections = new LinkedHashMap<>();
        String collectionSql = """
                SELECT collection.tmdb_collection_id,MIN(collection.collection_name) collection_name,snapshot.poster_url
                FROM movie_collection collection LEFT JOIN collection_snapshot snapshot ON snapshot.tmdb_collection_id=collection.tmdb_collection_id
                GROUP BY collection.tmdb_collection_id, snapshot.poster_url ORDER BY collection_name COLLATE NOCASE""";
        try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery(collectionSql)) {
            while (rs.next()) {
                int collectionId = rs.getInt("tmdb_collection_id");
                collections.put(collectionId, new CollectionExport(collectionId, rs.getString("collection_name"), rs.getString("poster_url"), new ArrayList<>()));
            }
        }
        String memberSql = """
                SELECT member.tmdb_collection_id,member.tmdb_movie_id,member.title,member.release_year,
                movie.id,movie.canonical_title || ' (' || movie.release_label || ')' display_name,link.source_url,link.source_title,metadata.original_language,metadata.genres,link_metadata.quality link_quality,rating.rating imdb_rating,
                (SELECT GROUP_CONCAT(inner_link.source_title, char(31)) FROM source_link inner_link WHERE inner_link.movie_id=movie.id) source_titles,
                EXISTS(SELECT 1 FROM jellyfin_catalog_match jcm JOIN jellyfin_movie_quality jq ON jq.jellyfin_item_id=jcm.jellyfin_item_id
                       WHERE jcm.movie_id=movie.id AND jq.quality=link_metadata.quality) jellyfin_available
                FROM collection_member member
                LEFT JOIN external_match match ON match.tmdb_id=member.tmdb_movie_id AND match.status='MATCHED'
                  AND match.movie_id=(SELECT MIN(candidate.movie_id) FROM external_match candidate WHERE candidate.tmdb_id=member.tmdb_movie_id AND candidate.status='MATCHED')
                LEFT JOIN movie movie ON movie.id=match.movie_id
                LEFT JOIN source_link link ON link.movie_id=movie.id AND link.id=(SELECT MIN(inner_link.id) FROM source_link inner_link WHERE inner_link.movie_id=movie.id)
                LEFT JOIN movie_metadata metadata ON metadata.movie_id=movie.id
                LEFT JOIN source_link_metadata link_metadata ON link_metadata.source_link_id=link.id
                LEFT JOIN imdb_rating_snapshot rating ON rating.movie_id=movie.id AND rating.snapshot_date=(SELECT MAX(snapshot.snapshot_date) FROM imdb_rating_snapshot snapshot WHERE snapshot.movie_id=movie.id)
                ORDER BY member.tmdb_collection_id,member.release_year,member.title COLLATE NOCASE""";
        try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery(memberSql)) {
            while (rs.next()) {
                CollectionExport collection = collections.get(rs.getInt("tmdb_collection_id"));
                if (collection == null) continue;
                CatalogMovie availableMovie = rs.getObject("id") == null ? null : new CatalogMovie(rs.getLong("id"), rs.getString("display_name"),
                        rs.getString("source_url"), rs.getString("source_title"), rs.getObject("imdb_rating") == null ? null : rs.getDouble("imdb_rating"), rs.getString("original_language"), qualitiesFromSourceTitles(rs.getString("source_titles")), linkLanguagesFromSourceTitles(rs.getString("source_titles")), genresFromJson(rs.getString("genres")), rs.getString("link_quality"), rs.getInt("jellyfin_available") != 0);
                Integer releaseYear = rs.getObject("release_year") == null ? null : rs.getInt("release_year");
                collection.members().add(new CollectionMemberExport(rs.getInt("tmdb_movie_id"), rs.getString("title"), releaseYear, availableMovie));
            }
        }
        return collections.values().stream().sorted(Comparator.comparingInt(this::collectionStartYear)
                .thenComparing(CollectionExport::name, String.CASE_INSENSITIVE_ORDER)).toList();
    }

    private int collectionStartYear(CollectionExport collection) {
        return collection.members().stream().map(CollectionMemberExport::releaseYear).filter(Objects::nonNull).min(Integer::compareTo).orElse(Integer.MAX_VALUE);
    }

    public List<DirectorGroupExport> directorGroupsForCategory(String categoryCode) throws SQLException, IOException {
        Map<String, DirectorGroupExport> groups = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        String sql = """
                SELECT DISTINCT m.id,m.canonical_title || ' (' || m.release_label || ')' display_name,sl.source_url,sl.source_title,mm.director_names,mm.original_language,mm.genres,slm.quality link_quality,slm.audio_languages source_audio_languages,mc.note editorial_note,em.tmdb_id,
                rating.rating imdb_rating, EXISTS(SELECT 1 FROM jellyfin_catalog_match jcm JOIN jellyfin_movie_quality jq ON jq.jellyfin_item_id=jcm.jellyfin_item_id
                       WHERE jcm.movie_id=m.id AND jq.quality=slm.quality) jellyfin_available
                FROM movie_category mc JOIN category c ON c.id=mc.category_id JOIN movie m ON m.id=mc.movie_id
                JOIN source_link sl ON sl.movie_id=m.id LEFT JOIN movie_metadata mm ON mm.movie_id=m.id
                LEFT JOIN source_link_metadata slm ON slm.source_link_id=sl.id
                LEFT JOIN external_match em ON em.movie_id=m.id AND em.status='MATCHED'
                LEFT JOIN imdb_rating_snapshot rating ON rating.movie_id=m.id AND rating.snapshot_date=(SELECT MAX(inner_rating.snapshot_date) FROM imdb_rating_snapshot inner_rating WHERE inner_rating.movie_id=m.id)
                WHERE c.code=?
                ORDER BY m.canonical_title COLLATE NOCASE,m.release_year,sl.id""";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, categoryCode);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    String director = rs.getString("editorial_note");
                    if (director == null || director.isBlank()) director = "Dirección sin identificar";
                    if (director.equals("Dirección sin identificar") && rs.getString("director_names") != null) {
                        List<String> directors = readList(rs.getString("director_names"));
                        if (!directors.isEmpty()) director = String.join(" / ", directors);
                    }
                    Integer tmdbMovieId = rs.getObject("tmdb_id") == null ? null : rs.getInt("tmdb_id");
                    String directorName = director;
                    DirectorGroupExport group = groups.computeIfAbsent(directorName, ignored -> new DirectorGroupExport(directorName, tmdbMovieId, new ArrayList<>()));
                    Double imdbRating = rs.getObject("imdb_rating") == null ? null : rs.getDouble("imdb_rating");
                    group.movies().add(new CatalogMovie(rs.getLong("id"), rs.getString("display_name"), rs.getString("source_url"), rs.getString("source_title"), imdbRating, rs.getString("original_language"), qualitiesFromStoredValues(rs.getString("link_quality")), linkLanguagesFromStoredValues(rs.getString("source_audio_languages")), genresFromJson(rs.getString("genres")), rs.getString("link_quality"), rs.getInt("jellyfin_available") != 0));
                }
            }
        }
        return new ArrayList<>(groups.values());
    }

    private static String rsValue(ResultSet resultSet, String column) {
        try { return resultSet.getString(column); } catch (SQLException exception) { throw new IllegalStateException(exception); }
    }

    private CatalogMovie movieFromResult(ResultSet rs) throws SQLException {
        return new CatalogMovie(rs.getLong("id"), rs.getString("display_name"), rs.getString("source_url"), rs.getString("source_title"),
                rs.getObject("imdb_rating") == null ? null : rs.getDouble("imdb_rating"), rs.getString("original_language"),
                qualitiesFromStoredValues(rs.getString("source_quality")), linkLanguagesFromStoredValues(rs.getString("source_audio_languages")),
                genresFromJson(rs.getString("genres")), rs.getString("link_quality"), rs.getInt("jellyfin_available") != 0,
                rs.getString("imdb_id"), rs.getString("poster_url"), rs.getString("overview"),
                rs.getString("overview_language"), rs.getString("youtube_trailer_key"));
    }

    private static List<String> qualitiesFromSourceTitles(String sourceTitles) {
        if (sourceTitles == null || sourceTitles.isBlank()) return List.of();
        Set<String> qualities = new LinkedHashSet<>();
        for (String title : sourceTitles.split("\\u001F")) {
            String quality = qualityFromSourceTitle(title);
            if (quality != null) qualities.add(quality);
        }
        List<String> ordered = new ArrayList<>(QUALITY_ORDER.stream().filter(qualities::contains).toList());
        qualities.stream().filter(quality -> !QUALITY_ORDER.contains(quality)).sorted(String.CASE_INSENSITIVE_ORDER).forEach(ordered::add);
        return List.copyOf(ordered);
    }

    private static List<String> qualitiesFromStoredValues(String sourceQualities) {
        if (sourceQualities == null || sourceQualities.isBlank()) return List.of();
        Set<String> qualities = new LinkedHashSet<>();
        for (String quality : sourceQualities.split("\\u001F")) if (!quality.isBlank()) qualities.add(quality);
        List<String> ordered = new ArrayList<>(QUALITY_ORDER.stream().filter(qualities::contains).toList());
        qualities.stream().filter(quality -> !QUALITY_ORDER.contains(quality)).sorted(String.CASE_INSENSITIVE_ORDER).forEach(ordered::add);
        return List.copyOf(ordered);
    }

    private static String qualityFromSourceTitle(String sourceTitle) {
        String normalizedTitle = sourceTitle.toLowerCase(Locale.ROOT);
        if (normalizedTitle.contains("2160p") || normalizedTitle.matches(".*\\b4k\\b.*")) return "2160p / 4K";
        if (normalizedTitle.matches(".*\\b2k\\b.*")) return "2K";
        Matcher matcher = RESOLUTION_PATTERN.matcher(sourceTitle);
        if (!matcher.find()) {
            Matcher declaredResolution = DECLARED_RESOLUTION_PATTERN.matcher(sourceTitle);
            if (declaredResolution.find()) return declaredResolution.group(1) + declaredResolution.group(2).toLowerCase(Locale.ROOT);
            if (normalizedTitle.matches(".*\\bsd\\b.*")) return "SD (≤576p)";



            return null;
        }
        String resolution = matcher.group(1);
        String scanType = matcher.group(2);
        if ("1080".equals(resolution) && "i".equalsIgnoreCase(scanType)) return "1080i";
        return switch (resolution) {
            case "2160" -> "2160p / 4K";
            case "1440" -> "1440p";
            case "1080" -> "1080p";
            case "720" -> "720p";
            default -> "SD (≤576p)";
        };
    }

    static List<String> linkLanguagesFromSourceTitles(String sourceTitles) {
        if (sourceTitles == null || sourceTitles.isBlank()) return List.of();
        Set<String> languages = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (String title : sourceTitles.split("\\u001F")) {
            languages.addAll(linkLanguagesFromSourceTitle(title));
        }
        return List.copyOf(languages);
    }

    private static List<String> linkLanguagesFromStoredValues(String sourceAudioLanguages) {
        if (sourceAudioLanguages == null || sourceAudioLanguages.isBlank()) return List.of();
        Set<String> languages = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        Matcher matcher = JSON_STRING_VALUE_PATTERN.matcher(sourceAudioLanguages);
        while (matcher.find()) languages.add(matcher.group(1));
        return List.copyOf(languages);
    }

    private static List<String> linkLanguagesFromSourceTitle(String sourceTitle) {
        Matcher releaseLabel = RELEASE_LABEL_PATTERN.matcher(sourceTitle);
        String mediaInfo = releaseLabel.find() ? sourceTitle.substring(releaseLabel.end()) : sourceTitle;
        mediaInfo = SUBTITLE_BLOCK_PATTERN.matcher(mediaInfo).replaceAll(" ");
        Set<String> languages = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (Map.Entry<String, String> language : LINK_LANGUAGE_PATTERNS.entrySet()) {
            Pattern pattern = Pattern.compile("(?iu)(?<!\\p{L})(?:" + language.getValue() + ")(?!\\p{L})");
            if (pattern.matcher(mediaInfo).find()) languages.add(language.getKey());
        }
        return List.copyOf(languages);
    }

    public List<MetadataMovie> metadataMovies() throws SQLException, IOException {
        List<MetadataMovie> result = new ArrayList<>();
        try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery("SELECT m.id,mm.country_codes,mm.original_language,mm.genres,mm.production_companies,mm.keywords FROM movie m JOIN movie_metadata mm ON mm.movie_id=m.id")) {
            while (rs.next()) result.add(new MetadataMovie(rs.getLong("id"), readList(rs.getString("country_codes")), rs.getString("original_language"), readList(rs.getString("genres")), readList(rs.getString("production_companies")), readList(rs.getString("keywords"))));
        }
        return result;
    }

    public List<EnrichmentCandidate> pendingEnrichment(int limit) throws SQLException {
        String sql = """
                SELECT m.id,m.canonical_title,m.release_year
                FROM movie m LEFT JOIN external_match em ON em.movie_id=m.id
                WHERE em.movie_id IS NULL
                ORDER BY m.id LIMIT ?""";
        return enrichmentCandidates(sql, limit);
    }

    public List<EnrichmentCandidate> unresolvedEnrichment(int limit) throws SQLException {
        String sql = """
                SELECT m.id,m.canonical_title,m.release_year
                FROM movie m JOIN external_match em ON em.movie_id=m.id
                WHERE em.status IN ('AMBIGUOUS','NOT_FOUND')
                ORDER BY m.id LIMIT ?""";
        return enrichmentCandidates(sql, limit);
    }

    private List<EnrichmentCandidate> enrichmentCandidates(String sql, int limit) throws SQLException {
        List<EnrichmentCandidate> result = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setInt(1, limit);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) result.add(new EnrichmentCandidate(rs.getLong(1), rs.getString(2), rs.getInt(3)));
            }
        }
        return result;
    }

    public Map<String, List<Long>> matchedImdbMovieIds() throws SQLException {
        Map<String, List<Long>> result = new HashMap<>();
        String sql = "SELECT movie_id, imdb_id FROM external_match WHERE status='MATCHED' AND imdb_id IS NOT NULL";
        try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
            while (rs.next()) result.computeIfAbsent(rs.getString("imdb_id"), ignored -> new ArrayList<>()).add(rs.getLong("movie_id"));
        }
        return result;
    }

    public List<TmdbMatchedMovie> matchedTmdbMovies() throws SQLException {
        return matchedTmdbMovies("SELECT movie_id,tmdb_id FROM external_match WHERE status='MATCHED' AND tmdb_id IS NOT NULL ORDER BY movie_id", null);
    }

    public List<UnresolvedMovie> unresolvedMovies() throws SQLException {
        String sql = """
                SELECT m.canonical_title,m.release_label,m.release_year,em.status,em.confidence,sl.source_url,sl.source_title
                FROM movie m JOIN external_match em ON em.movie_id=m.id JOIN source_link sl ON sl.movie_id=m.id
                WHERE em.status <> 'MATCHED' AND sl.id=(SELECT MIN(inner_sl.id) FROM source_link inner_sl WHERE inner_sl.movie_id=m.id)
                ORDER BY em.status,m.canonical_title COLLATE NOCASE,m.release_year""";
        List<UnresolvedMovie> result = new ArrayList<>();
        try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
            while (rs.next()) result.add(new UnresolvedMovie(rs.getString(1), rs.getString(2), rs.getInt(3), rs.getString(4), rs.getDouble(5), rs.getString(6), rs.getString(7)));
        }
        return result;
    }

    public List<TmdbMatchedMovie> matchedTmdbMoviesMissingCast() throws SQLException {
        String sql = """
                SELECT em.movie_id,em.tmdb_id FROM external_match em
                LEFT JOIN movie_cast_snapshot snapshot ON snapshot.movie_id=em.movie_id
                WHERE em.status='MATCHED' AND em.tmdb_id IS NOT NULL AND snapshot.movie_id IS NULL
                ORDER BY em.movie_id""";
        List<TmdbMatchedMovie> result = new ArrayList<>();
        try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
            while (rs.next()) result.add(new TmdbMatchedMovie(rs.getLong(1), rs.getInt(2)));
        }
        return result;
    }

    public List<TmdbMatchedMovie> matchedTmdbMoviesMissingTitles() throws SQLException {
        String sql = """
                SELECT em.movie_id,em.tmdb_id FROM external_match em
                WHERE em.status='MATCHED' AND em.tmdb_id IS NOT NULL
                  AND (NOT EXISTS (SELECT 1 FROM movie_title_variant title WHERE title.movie_id=em.movie_id AND title.source_kind='TMDB' AND title.title_kind='INTERNATIONAL')
                    OR NOT EXISTS (SELECT 1 FROM movie_title_variant title WHERE title.movie_id=em.movie_id AND title.source_kind='TMDB' AND title.title_kind='ORIGINAL'))
                ORDER BY em.movie_id""";
        List<TmdbMatchedMovie> result = new ArrayList<>();
        try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
            while (rs.next()) result.add(new TmdbMatchedMovie(rs.getLong(1), rs.getInt(2)));
        }
        return result;
    }

    public List<TmdbMatchedMovie> matchedTmdbMoviesMissingRatings() throws SQLException {
        String sql = """
                SELECT em.movie_id,em.tmdb_id FROM external_match em
                LEFT JOIN tmdb_rating_snapshot rating ON rating.movie_id=em.movie_id
                WHERE em.status='MATCHED' AND em.tmdb_id IS NOT NULL AND rating.movie_id IS NULL
                ORDER BY em.movie_id""";
        List<TmdbMatchedMovie> result = new ArrayList<>();
        try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
            while (rs.next()) result.add(new TmdbMatchedMovie(rs.getLong(1), rs.getInt(2)));
        }
        return result;
    }

    public List<TmdbMatchedMovie> matchedTmdbMoviesUpdatedSince(Instant since) throws SQLException {
        return matchedTmdbMovies("SELECT movie_id,tmdb_id FROM external_match WHERE status='MATCHED' AND tmdb_id IS NOT NULL AND updated_at >= ? ORDER BY movie_id", since.toString());
    }

    private List<TmdbMatchedMovie> matchedTmdbMovies(String sql, String updatedSince) throws SQLException {
        List<TmdbMatchedMovie> result = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            if (updatedSince != null) statement.setString(1, updatedSince);
            try (ResultSet rs = statement.executeQuery()) {
                while (rs.next()) result.add(new TmdbMatchedMovie(rs.getLong("movie_id"), rs.getInt("tmdb_id")));
            }
        }
        return result;
    }

    public void saveImdbRating(long movieId, double rating, int voteCount, LocalDate snapshotDate) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO imdb_rating_snapshot(movie_id,rating,vote_count,snapshot_date) VALUES(?,?,?,?)
                ON CONFLICT(movie_id,snapshot_date) DO UPDATE SET rating=excluded.rating,vote_count=excluded.vote_count""")) {
            statement.setLong(1, movieId); statement.setDouble(2, rating); statement.setInt(3, voteCount);
            statement.setString(4, snapshotDate.toString()); statement.executeUpdate();
        }
    }

    public List<ImdbRatedMovie> latestImdbRatings() throws SQLException {
        String sql = """
                SELECT r.movie_id,r.rating,r.vote_count,r.snapshot_date
                FROM imdb_rating_snapshot r
                JOIN (SELECT movie_id,MAX(snapshot_date) latest_date FROM imdb_rating_snapshot GROUP BY movie_id) latest
                  ON latest.movie_id=r.movie_id AND latest.latest_date=r.snapshot_date""";
        List<ImdbRatedMovie> result = new ArrayList<>();
        try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
            while (rs.next()) result.add(new ImdbRatedMovie(rs.getLong(1), rs.getDouble(2), rs.getInt(3), LocalDate.parse(rs.getString(4))));
        }
        return result;
    }

    public List<TmdbRatedMovie> latestTmdbRatings() throws SQLException {
        String sql = """
                SELECT r.movie_id,r.rating,r.vote_count,r.popularity,r.snapshot_date
                FROM tmdb_rating_snapshot r
                JOIN (SELECT movie_id,MAX(snapshot_date) latest_date FROM tmdb_rating_snapshot GROUP BY movie_id) latest
                  ON latest.movie_id=r.movie_id AND latest.latest_date=r.snapshot_date""";
        List<TmdbRatedMovie> result = new ArrayList<>();
        try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
            while (rs.next()) result.add(new TmdbRatedMovie(rs.getLong(1), rs.getDouble(2), rs.getInt(3), rs.getDouble(4), LocalDate.parse(rs.getString(5))));
        }
        return result;
    }

    /** Reemplaza únicamente la instantánea de la biblioteca Jellyfin indicada. */
    public void replaceJellyfinLibrary(String parentId, List<JellyfinMovieInput> movies) throws SQLException {
        try (PreparedStatement delete = connection.prepareStatement("DELETE FROM jellyfin_movie WHERE parent_id=?")) {
            delete.setString(1, parentId); delete.executeUpdate();
        }
        try (PreparedStatement insert = connection.prepareStatement("""
                INSERT INTO jellyfin_movie(jellyfin_item_id,parent_id,title,production_year,tmdb_id,imdb_id,media_path,last_seen_at)
                VALUES(?,?,?,?,?,?,?,?)""")) {
            String now = Instant.now().toString();
            for (JellyfinMovieInput movie : movies) {
                insert.setString(1, movie.itemId()); insert.setString(2, parentId); insert.setString(3, movie.title());
                insert.setObject(4, movie.productionYear()); insert.setObject(5, movie.tmdbId()); insert.setString(6, movie.imdbId());
                insert.setString(7, movie.mediaPath()); insert.setString(8, now); insert.addBatch();
            }
            insert.executeBatch();
        }
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT OR IGNORE INTO jellyfin_movie_quality(jellyfin_item_id,quality) VALUES(?,?)")) {
            for (JellyfinMovieInput movie : movies) {
                for (String quality : movie.qualities()) {
                    insert.setString(1, movie.itemId()); insert.setString(2, quality); insert.addBatch();
                }
            }
            insert.executeBatch();
        }
    }

    public int matchJellyfinByTmdb(String parentId) throws SQLException { return matchJellyfinProvider(parentId, "tmdb_id", "TMDB"); }
    public int matchJellyfinByImdb(String parentId) throws SQLException { return matchJellyfinProvider(parentId, "imdb_id", "IMDB"); }

    private int matchJellyfinProvider(String parentId, String providerColumn, String method) throws SQLException {
        String sql = "INSERT OR IGNORE INTO jellyfin_catalog_match(movie_id,jellyfin_item_id,match_method,confidence) "
                + "SELECT em.movie_id,jm.jellyfin_item_id,?,1.0 "
                + "FROM jellyfin_movie jm JOIN external_match em ON em.status='MATCHED' AND jm." + providerColumn + "=em." + providerColumn + " "
                + "WHERE jm.parent_id=? AND jm." + providerColumn + " IS NOT NULL "
                + (method.equals("TMDB") ? "AND (jm.imdb_id IS NULL OR trim(jm.imdb_id)='') " : "")
                + "AND NOT EXISTS (SELECT 1 FROM jellyfin_catalog_match current WHERE current.jellyfin_item_id=jm.jellyfin_item_id)";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, method); statement.setString(2, parentId); return statement.executeUpdate();
        }
    }

    /** Título+año sólo se acepta cuando hay exactamente una película del inventario con ese par. */
    public int matchJellyfinByUniqueTitleYear(String parentId) throws SQLException {
        int matched = 0;
        String input = "SELECT jellyfin_item_id,title,production_year FROM jellyfin_movie jm WHERE parent_id=? AND production_year IS NOT NULL " +
                "AND NOT EXISTS (SELECT 1 FROM jellyfin_catalog_match current WHERE current.jellyfin_item_id=jm.jellyfin_item_id)";
        try (PreparedStatement select = connection.prepareStatement(input); PreparedStatement candidates = connection.prepareStatement(
                "SELECT id FROM movie WHERE canonical_title=? COLLATE NOCASE AND release_year=?");
             PreparedStatement save = connection.prepareStatement("INSERT OR IGNORE INTO jellyfin_catalog_match(movie_id,jellyfin_item_id,match_method,confidence) VALUES(?,?,?,?)")) {
            select.setString(1, parentId);
            try (ResultSet rs = select.executeQuery()) {
                while (rs.next()) {
                    candidates.setString(1, rs.getString("title")); candidates.setInt(2, rs.getInt("production_year"));
                    Long movieId = null; int count = 0;
                    try (ResultSet candidateRows = candidates.executeQuery()) { while (candidateRows.next()) { movieId = candidateRows.getLong(1); count++; } }
                    if (count != 1) continue;
                    save.setLong(1, movieId); save.setString(2, rs.getString("jellyfin_item_id")); save.setString(3, "TITLE_YEAR"); save.setDouble(4, .80);
                    matched += save.executeUpdate();
                }
            }
        }
        return matched;
    }

    public JellyfinMatchSummary jellyfinMatchSummary(String parentId) throws SQLException {
        int items = countJellyfin("SELECT COUNT(*) FROM jellyfin_movie WHERE parent_id=?", parentId);
        int tmdb = countJellyfin("SELECT COUNT(*) FROM jellyfin_catalog_match m JOIN jellyfin_movie j ON j.jellyfin_item_id=m.jellyfin_item_id WHERE j.parent_id=? AND m.match_method='TMDB'", parentId);
        int imdb = countJellyfin("SELECT COUNT(*) FROM jellyfin_catalog_match m JOIN jellyfin_movie j ON j.jellyfin_item_id=m.jellyfin_item_id WHERE j.parent_id=? AND m.match_method='IMDB'", parentId);
        int titleYear = countJellyfin("SELECT COUNT(*) FROM jellyfin_catalog_match m JOIN jellyfin_movie j ON j.jellyfin_item_id=m.jellyfin_item_id WHERE j.parent_id=? AND m.match_method='TITLE_YEAR'", parentId);
        int catalogMovies = Math.toIntExact(count("movie"));
        int catalogAvailable = countJellyfin("SELECT COUNT(DISTINCT m.movie_id) FROM jellyfin_catalog_match m JOIN jellyfin_movie j ON j.jellyfin_item_id=m.jellyfin_item_id WHERE j.parent_id=?", parentId);
        return new JellyfinMatchSummary(items, tmdb, imdb, titleYear, catalogAvailable, catalogMovies - catalogAvailable);
    }

    private int countJellyfin(String sql, String parentId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) { statement.setString(1, parentId); try (ResultSet rs = statement.executeQuery()) { rs.next(); return rs.getInt(1); } }
    }

    public Statistics statistics() throws SQLException {
        return new Statistics(
                count("movie"),
                count("links"),
                count("source_link_metadata"),
                count("category"),
                count("movie_category"),
                count("movie_metadata"),
                count("external_match"),
                count("movie_cast"),
                count("movie_award"),
                count("movie_title_variant"),
                count("tmdb_rating_snapshot"));
    }

    public String integrityCheck() throws SQLException {
        try (Statement statement = connection.createStatement(); ResultSet resultSet = statement.executeQuery("PRAGMA integrity_check")) {
            return resultSet.next() ? resultSet.getString(1) : "sin resultado";
        }
    }

    private long count(String table) throws SQLException {
        try (Statement statement = connection.createStatement(); ResultSet resultSet = statement.executeQuery("SELECT COUNT(*) FROM " + table)) {
            resultSet.next();
            return resultSet.getLong(1);
        }
    }

    private static String nullToEmpty(String value) { return value == null ? "" : value; }

    private List<String> readList(String json) throws IOException { return objectMapper.readValue(json, new TypeReference<>() {}); }
    private List<String> genresFromJson(String json) {
        if (json == null || json.isBlank()) return List.of();
        try { return readList(json); }
        catch (IOException exception) { throw new IllegalStateException("Géneros TMDb inválidos", exception); }
    }
    public void commit() throws SQLException { connection.commit(); }
    public void rollback() throws SQLException { connection.rollback(); }
    public record CategoryExport(String code, String displayName, List<CatalogMovie> movies) { }
    public record ActorMovieExport(long movieId, String characterName, int castOrder) { }
    public record ActorGroupExport(int tmdbPersonId, String personName, String profileImageUrl, List<ActorMovieExport> movies) { }
    public record MovieVideoInput(String provider, String videoKey, String name, String type, boolean official,
                                  String languageCode, String countryCode, String publishedAt) { }
    public record JellyfinMovieInput(String itemId, String title, Integer productionYear, Integer tmdbId, String imdbId,
                                    String mediaPath, List<String> qualities) {
        public JellyfinMovieInput {
            qualities = List.copyOf(qualities);
        }
        public JellyfinMovieInput(String itemId, String title, Integer productionYear, Integer tmdbId, String imdbId, String mediaPath) {
            this(itemId, title, productionYear, tmdbId, imdbId, mediaPath, List.of());
        }
    }
    public record JellyfinMatchSummary(int jellyfinItems, int tmdbMatches, int imdbMatches, int titleYearMatches, int catalogAvailable, int catalogMissing) { }
    public record CollectionMemberInput(int tmdbMovieId, String title, Integer releaseYear) { }
    public record CommunityCollectionMemberInput(long movieId, Integer position, String note) { }
    public record EditorialMemberInput(int position, String title, int releaseYear, int selectionYear,
                                       int tmdbId, String imdbId, String sourceUrl) { }
    public record EditorialPendingMemberInput(int position, String title, Integer releaseYear, String sourceUrl, String reason, String reviewKind) {
        public EditorialPendingMemberInput(int position, String title, Integer releaseYear, String sourceUrl, String reason) {
            this(position, title, releaseYear, sourceUrl, reason, "IDENTITY");
        }
    }
    public record EditorialCollectionInput(String key, String name, String sourceLabel, String sourceUrl,
                                           String edition, String capturedAt, List<EditorialMemberInput> members,
                                           List<EditorialPendingMemberInput> pendingMembers, String kind) {
        public EditorialCollectionInput {
            if (kind == null) kind = key.startsWith("afi-") ? "RANKED" : "AWARD";
        }
        public EditorialCollectionInput(String key, String name, String sourceLabel, String sourceUrl,
                                        String edition, String capturedAt, List<EditorialMemberInput> members) {
            this(key, name, sourceLabel, sourceUrl, edition, capturedAt, members, new ArrayList<>(), null);
        }
    }
    public record CommunityCollectionMembership(long collectionId, String displayName, String sourceKind, String sourceReference,
                                                String sourceUrl, Integer position, String note) { }
    public record CollectionMemberExport(int tmdbMovieId, String title, Integer releaseYear, CatalogMovie availableMovie) { }
    public record CollectionExport(int tmdbCollectionId, String name, String posterUrl, List<CollectionMemberExport> members) { }
    public record DirectorProfile(String directorName, Integer tmdbPersonId, String profileImageUrl, String status) { }
    public record DirectorGroupExport(String director, Integer tmdbMovieId, List<CatalogMovie> movies) {
        public DirectorGroupExport(String director) { this(director, null, new ArrayList<>()); }
    }
    public record MetadataMovie(long id, List<String> countries, String originalLanguage, List<String> genres, List<String> companies, List<String> keywords) { }
    public record EnrichmentCandidate(long id, String title, int releaseYear) { }
    public record ImdbRatedMovie(long movieId, double rating, int voteCount, LocalDate snapshotDate) { }
    public record TmdbRatedMovie(long movieId, double rating, int voteCount, double popularity, LocalDate snapshotDate) { }
    public record TmdbMatchedMovie(long movieId, int tmdbId) { }
    public record UnresolvedMovie(String title, String releaseLabel, int releaseYear, String status, double confidence, String sourceUrl, String sourceTitle) { }
    public record SourceLinkMetadata(String title, int releaseYear, String quality, boolean dualAudio, List<String> audioLanguages,
                                     List<String> subtitleLanguages, String version, String edition) {
        public SourceLinkMetadata(String title, int releaseYear, String quality, boolean dualAudio, List<String> audioLanguages) {
            this(title, releaseYear, quality, dualAudio, audioLanguages, List.of(), null, null);
        }
    }
    public record PrimaryTitles(String inventoryTitle, String internationalTitle, String originalTitle) { }
    public record AwardRecord(String awardingBody, String awardName, String result, String sourceKind, String sourceReference, String note) { }
    public record AwardExport(String awardingBody, String awardName, String result) { }
    public record Statistics(long movies, long sourceLinks, long sourceLinkMetadata, long categories, long assignments, long metadata, long externalMatches,
                             long castCredits, long awards, long titleVariants, long tmdbRatings) { }
    @Override public void close() throws SQLException { connection.close(); }
}
