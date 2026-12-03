package com.clubhd.catalog.identity;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.zip.GZIPInputStream;

/** Small, explicitly scoped IMDb title index. It never fetches or scrapes IMDb pages. */
public final class ImdbIndex implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String SCHEMA = "imdb-selective-index-v1";
    private final Path indexPath;
    private final Connection connection;
    private final Set<String> coveredAliases;
    private final Set<String> coveredIds;
    private final Map<String, String> metadata;

    public ImdbIndex(Path index) throws Exception {
        if (!Files.isRegularFile(index)) throw new IllegalArgumentException("IMDb index does not exist");
        indexPath = index.toAbsolutePath().normalize();
        connection = DriverManager.getConnection("jdbc:sqlite:file:" + indexPath.toString().replace('\\', '/') + "?mode=ro");
        metadata = new java.util.LinkedHashMap<>();
        try (var statement = connection.createStatement(); var rows = statement.executeQuery("SELECT key,value FROM metadata")) {
            while (rows.next()) metadata.put(rows.getString(1), rows.getString(2));
        }
        if (!SCHEMA.equals(metadata.get("schema")) || !"COMPLETE".equals(metadata.get("status"))) {
            connection.close();
            throw new IllegalArgumentException("IMDb index is incomplete or has an unsupported schema");
        }
        coveredAliases = Set.copyOf(JSON.readValue(metadata.get("aliases_json"), new TypeReference<List<String>>() { }));
        coveredIds=Set.copyOf(JSON.readValue(metadata.getOrDefault("direct_ids_json","[]"),new TypeReference<List<String>>(){}));
    }

    public record ImdbTitle(String id, String primaryTitle, String originalTitle, String type, Integer year,
                            List<String> matchedAliases, List<String> rawRows, List<String> evidence) { }

    public record BuildResult(String indexPath, long basicsRowsScanned, long akasRowsScanned,
                              long matchedTitles, String basicsSha256, String akasSha256,
                              int normalizedAliases, boolean reused) { }

    /** Builds only the aliases requested; changing the seed set requires rebuilding to another path. */
    public static BuildResult build(Path basics, Path akas, Path index, Set<String> neededAliases) throws Exception {return build(basics,akas,index,neededAliases,Set.of());}
    public static BuildResult build(Path basics, Path akas, Path index, Set<String> neededAliases,Set<String> explicitIds) throws Exception {
        Set<String>requestedIds=new TreeSet<>();for(String id:explicitIds){if(!id.matches("tt[0-9]+"))throw new IllegalArgumentException("Invalid explicit IMDb ID");requestedIds.add(id);}
        var needles = new TreeSet<String>();
        for (String alias : neededAliases) {
            String normalized = Titles.normalize(alias);
            if (!normalized.isBlank()) needles.add(normalized);
        }
        if (needles.isEmpty()) throw new IllegalArgumentException("IMDb index requires nonempty aliases");
        if (!Files.isRegularFile(basics) || !Files.isRegularFile(akas)) {
            throw new IllegalArgumentException("Both official IMDb title.basics and title.akas local datasets are required");
        }
        if (Files.exists(index)) {
            try (var existing = new ImdbIndex(index)) {
                if (!existing.coveredAliases.containsAll(needles)||!existing.coveredIds.containsAll(requestedIds)) {
                    throw new IllegalArgumentException("Existing IMDb index does not cover the requested aliases; use a new path");
                }
                if (!sha256(basics).equals(existing.metadata.get("basics_sha256"))
                        || !sha256(akas).equals(existing.metadata.get("akas_sha256"))) {
                    throw new IllegalArgumentException("IMDb datasets differ from the existing immutable index; use a new path");
                }
                return existing.buildResult(true);
            }
        }
        Path absolute = index.toAbsolutePath().normalize();
        if (absolute.getParent() != null) Files.createDirectories(absolute.getParent());
        Path temporary = absolute.resolveSibling(absolute.getFileName() + ".building");
        if (Files.exists(temporary)) throw new IllegalArgumentException("Incomplete IMDb index exists; inspect it before restarting");
        long basicsCount;
        long akasCount;
        String basicsHash;
        String akasHash;
        var selectedIds = new LinkedHashSet<String>();
        try (Connection db = DriverManager.getConnection("jdbc:sqlite:" + temporary)) {
            db.setAutoCommit(false);
            try (var statement = db.createStatement()) {
                statement.execute("CREATE TABLE metadata(key TEXT PRIMARY KEY,value TEXT NOT NULL)");
                statement.execute("CREATE TABLE title(id TEXT PRIMARY KEY,primary_title TEXT NOT NULL,original_title TEXT NOT NULL,type TEXT NOT NULL,start_year INTEGER,raw_row TEXT NOT NULL,line_number INTEGER NOT NULL)");
                statement.execute("CREATE TABLE alias(title_id TEXT NOT NULL,title TEXT NOT NULL,normalized_title TEXT NOT NULL,source TEXT NOT NULL,raw_row TEXT NOT NULL,line_number INTEGER NOT NULL,UNIQUE(title_id,title,source))");
                statement.execute("CREATE INDEX alias_normalized ON alias(normalized_title)");
            }
            setMetadata(db, "schema", SCHEMA);
            setMetadata(db, "status", "BUILDING");
            setMetadata(db, "aliases_json", JSON.writeValueAsString(needles));
            setMetadata(db,"direct_ids_json",JSON.writeValueAsString(requestedIds));
            setMetadata(db, "basics_path", basics.toAbsolutePath().normalize().toString());
            setMetadata(db, "akas_path", akas.toAbsolutePath().normalize().toString());
            MessageDigest basicsDigest = MessageDigest.getInstance("SHA-256");
            try (var titleInsert = db.prepareStatement("INSERT OR IGNORE INTO title VALUES(?,?,?,?,?,?,?)");
                 var aliasInsert = db.prepareStatement("INSERT OR IGNORE INTO alias VALUES(?,?,?,?,?,?)");
                 var reader = reader(basics, basicsDigest)) {
                requireHeader(reader.readLine(), "tconst\ttitleType\tprimaryTitle\toriginalTitle\tisAdult\tstartYear\tendYear\truntimeMinutes\tgenres");
                String line;
                basicsCount = 0;
                while ((line = reader.readLine()) != null) {
                    basicsCount++;
                    String[] fields = line.split("\t", -1);
                    if (fields.length < 9 || !fields[0].matches("tt[0-9]+")) continue;
                    if (requestedIds.contains(fields[0]) || needles.contains(datasetTitleKey(fields[2])) || needles.contains(datasetTitleKey(fields[3]))) {
                        selectedIds.add(fields[0]);
                        insertTitle(titleInsert, fields, line, basicsCount + 1);
                        insertBasicAliases(aliasInsert, fields, line, basicsCount + 1, requestedIds.contains(fields[0])?null:needles);
                    }
                    if (basicsCount % 500_000 == 0) db.commit();
                }
            }
            basicsHash = HexFormat.of().formatHex(basicsDigest.digest());
            MessageDigest akasDigest = MessageDigest.getInstance("SHA-256");
            try (var aliasInsert = db.prepareStatement("INSERT OR IGNORE INTO alias VALUES(?,?,?,?,?,?)");
                 var reader = reader(akas, akasDigest)) {
                requireHeader(reader.readLine(), "titleId\tordering\ttitle\tregion\tlanguage\ttypes\tattributes\tisOriginalTitle");
                String line;
                akasCount = 0;
                while ((line = reader.readLine()) != null) {
                    akasCount++;
                    String[] fields = line.split("\t", -1);
                    if (fields.length < 8 || !fields[0].matches("tt[0-9]+")) continue;
                    if (requestedIds.contains(fields[0]) || needles.contains(datasetTitleKey(fields[2]))) {
                        selectedIds.add(fields[0]);
                        insertAlias(aliasInsert, fields[0], fields[2], "title.akas", line, akasCount + 1);
                    }
                    if (akasCount % 500_000 == 0) db.commit();
                }
            }
            akasHash = HexFormat.of().formatHex(akasDigest.digest());
            // Some matches exist only in localized aliases, so retrieve their basics rows in a second stream.
            MessageDigest basicsSecondDigest = MessageDigest.getInstance("SHA-256");
            try (var titleInsert = db.prepareStatement("INSERT OR IGNORE INTO title VALUES(?,?,?,?,?,?,?)");
                 var aliasInsert = db.prepareStatement("INSERT OR IGNORE INTO alias VALUES(?,?,?,?,?,?)");
                 var reader = reader(basics, basicsSecondDigest)) {
                reader.readLine();
                String line;
                long lineNumber = 1;
                while ((line = reader.readLine()) != null) {
                    lineNumber++;
                    int firstTab = line.indexOf('\t');
                    if (firstTab <= 0 || !selectedIds.contains(line.substring(0, firstTab))) continue;
                    String[] fields = line.split("\t", -1);
                    if (fields.length < 9) continue;
                    insertTitle(titleInsert, fields, line, lineNumber);
                    insertBasicAliases(aliasInsert, fields, line, lineNumber, requestedIds.contains(fields[0])?null:needles);
                }
            }
            if (!basicsHash.equals(HexFormat.of().formatHex(basicsSecondDigest.digest()))) {
                throw new IllegalStateException("IMDb basics dataset changed while the selective index was being built");
            }
            setMetadata(db, "basics_sha256", basicsHash);
            setMetadata(db, "akas_sha256", akasHash);
            setMetadata(db, "basics_rows_scanned", Long.toString(basicsCount));
            setMetadata(db, "akas_rows_scanned", Long.toString(akasCount));
            setMetadata(db, "created_at_utc", java.time.Instant.now().toString());
            setMetadata(db, "status", "COMPLETE");
            db.commit();
            try (var statement = db.createStatement(); var rows = statement.executeQuery("PRAGMA integrity_check")) {
                if (!rows.next() || !"ok".equals(rows.getString(1))) throw new IllegalStateException("IMDb index integrity check failed");
            }
        }
        Files.move(temporary, absolute);
        try (var completed = new ImdbIndex(absolute)) { return completed.buildResult(false); }
    }

    public boolean covers(Collection<String> aliases) {
        return aliases.stream().map(Titles::normalize).filter(s -> !s.isBlank()).allMatch(coveredAliases::contains);
    }

    public List<ImdbTitle> lookup(Collection<String> aliases) throws Exception {
        if (!covers(aliases)) throw new IllegalArgumentException("IMDb index does not cover every requested normalized alias");
        var ids = new LinkedHashSet<String>();
        var normalized = new LinkedHashSet<String>();
        for (String alias : aliases) if (!Titles.normalize(alias).isBlank()) normalized.add(Titles.normalize(alias));
        try (var lookup = connection.prepareStatement("SELECT DISTINCT title_id FROM alias WHERE normalized_title=? ORDER BY title_id")) {
            for (String alias : normalized) {
                lookup.setString(1, alias);
                try (var rows = lookup.executeQuery()) { while (rows.next()) ids.add(rows.getString(1)); }
            }
        }
        var result = new ArrayList<ImdbTitle>();
        for(String id:new TreeSet<>(ids))result.add(readTitle(id,normalized).orElseThrow(()->new IllegalStateException("IMDb alias points to a missing basics row: "+id)));
        return List.copyOf(result);
    }
    public java.util.Optional<ImdbTitle> byId(String id)throws Exception {
        if(!coveredIds.contains(id))throw new IllegalArgumentException("Explicit IMDb ID outside index coverage: "+id);
        return readTitle(id,null);
    }
    private java.util.Optional<ImdbTitle>readTitle(String id,Set<String>normalized)throws Exception {
        try(var query=connection.prepareStatement("SELECT * FROM title WHERE id=?")) {
            query.setString(1,id);try(var title=query.executeQuery()) {
                if(!title.next())return java.util.Optional.empty();
                var matched=new LinkedHashSet<String>();var raw=new LinkedHashSet<String>();var evidence=new LinkedHashSet<String>();
                raw.add(title.getString("raw_row"));evidence.add(reference("basics",title.getLong("line_number")));
                try(var aq=connection.prepareStatement("SELECT * FROM alias WHERE title_id=? ORDER BY source,line_number,title")) {
                    aq.setString(1,id);try(var values=aq.executeQuery()){while(values.next())if(normalized==null||normalized.contains(values.getString("normalized_title"))) {
                        matched.add(values.getString("title"));raw.add(values.getString("raw_row"));evidence.add(reference(values.getString("source").equals("title.akas")?"akas":"basics",values.getLong("line_number")));
                    }}
                }
                Object year=title.getObject("start_year");return java.util.Optional.of(new ImdbTitle(id,title.getString("primary_title"),title.getString("original_title"),title.getString("type"),year==null?null:((Number)year).intValue(),List.copyOf(matched),List.copyOf(raw),List.copyOf(evidence)));
            }
        }
    }

    public Map<String, String> metadata() { return Map.copyOf(metadata); }

    private BuildResult buildResult(boolean reused) throws Exception {
        long count;
        try (var statement = connection.createStatement(); var rows = statement.executeQuery("SELECT COUNT(*) FROM title")) {
            count = rows.next() ? rows.getLong(1) : 0;
        }
        return new BuildResult(indexPath.toString(), Long.parseLong(metadata.get("basics_rows_scanned")),
                Long.parseLong(metadata.get("akas_rows_scanned")), count,
                metadata.get("basics_sha256"), metadata.get("akas_sha256"), coveredAliases.size(), reused);
    }

    private String reference(String source, long line) {
        return "imdb-dataset:sha256:" + metadata.get(source + "_sha256") + "#title." + source + ".tsv:line=" + line;
    }

    private static BufferedReader reader(Path path, MessageDigest digest) throws Exception {
        InputStream stream = Files.newInputStream(path);
        if (digest != null) stream = new DigestInputStream(stream, digest);
        if (path.getFileName().toString().endsWith(".gz")) stream = new GZIPInputStream(stream, 1 << 17);
        return new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8), 1 << 17);
    }

    private static void requireHeader(String actual, String expected) {
        if (!expected.equals(actual)) throw new IllegalArgumentException("Unexpected IMDb dataset header");
    }

    private static void insertTitle(PreparedStatement statement, String[] fields, String raw, long line) throws Exception {
        statement.setString(1, fields[0]); statement.setString(2, fields[2]); statement.setString(3, fields[3]);
        statement.setString(4, fields[1]);
        if (fields[5].matches("[12][0-9]{3}")) statement.setInt(5, Integer.parseInt(fields[5]));
        else statement.setNull(5, java.sql.Types.INTEGER);
        statement.setString(6, raw); statement.setLong(7, line); statement.executeUpdate();
    }

    private static void insertBasicAliases(PreparedStatement statement, String[] fields, String raw, long line,
                                           Set<String> needles) throws Exception {
        if ((needles==null||needles.contains(datasetTitleKey(fields[2])))&&!datasetTitleKey(fields[2]).isBlank()) insertAlias(statement, fields[0], fields[2], "title.basics.primaryTitle", raw, line);
        if ((needles==null||needles.contains(datasetTitleKey(fields[3])))&&!datasetTitleKey(fields[3]).isBlank()) insertAlias(statement, fields[0], fields[3], "title.basics.originalTitle", raw, line);
    }

    private static void insertAlias(PreparedStatement statement, String id, String title, String source,
                                    String raw, long line) throws Exception {
        statement.setString(1, id); statement.setString(2, title); statement.setString(3, Titles.normalize(title));
        statement.setString(4, source); statement.setString(5, raw); statement.setLong(6, line); statement.executeUpdate();
    }

    private static void setMetadata(Connection connection, String key, String value) throws Exception {
        try (var statement = connection.prepareStatement("INSERT OR REPLACE INTO metadata VALUES(?,?)")) {
            statement.setString(1, key); statement.setString(2, value); statement.executeUpdate();
        }
    }

    private static String datasetTitleKey(String value) {
        return "\\N".equals(value) ? "" : Titles.normalize(value);
    }

    private static String sha256(Path file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream stream = new DigestInputStream(Files.newInputStream(file), digest)) {
            stream.transferTo(java.io.OutputStream.nullOutputStream());
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    @Override public void close() throws Exception { connection.close(); }
}
