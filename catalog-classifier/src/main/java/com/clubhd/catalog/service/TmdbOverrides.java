package com.clubhd.catalog.service;

import com.clubhd.catalog.infrastructure.SqliteCatalogRepository;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Flujo explícito para correcciones humanas de identidad TMDb. */
public final class TmdbOverrides {
    public int exportTemplate(Path output, SqliteCatalogRepository repository) throws IOException, SQLException {
        StringBuilder csv = new StringBuilder("title,release_label,tmdb_id,note\n");
        for (SqliteCatalogRepository.UnresolvedMovie movie : repository.unresolvedMovies()) {
            appendRow(csv, movie.title(), movie.releaseLabel(), "", "");
        }
        Path parent = output.toAbsolutePath().getParent();
        if (parent != null) Files.createDirectories(parent);
        Files.writeString(output, csv.toString(), StandardCharsets.UTF_8);
        return repository.unresolvedMovies().size();
    }

    public ApplyResult apply(Path input, SqliteCatalogRepository repository, String token) throws IOException, SQLException, InterruptedException {
        List<List<String>> rows = readCsv(input);
        if (rows.isEmpty()) return new ApplyResult(0, 0, 0);
        Map<String, Integer> columns = columnIndexes(rows.getFirst());
        require(columns, "title"); require(columns, "release_label"); require(columns, "tmdb_id");
        TmdbClient client = new TmdbClient(token);
        int applied = 0, skipped = 0, unresolved = 0;
        for (int index = 1; index < rows.size(); index++) {
            List<String> row = rows.get(index);
            String idValue = value(row, columns.get("tmdb_id")).trim();
            if (idValue.isBlank()) { skipped++; continue; }
            Optional<Long> movieId = repository.findMovieId(value(row, columns.get("title")) + " (" + value(row, columns.get("release_label")) + ")");
            if (movieId.isEmpty()) { unresolved++; continue; }
            int tmdbId;
            try { tmdbId = Integer.parseInt(idValue); } catch (NumberFormatException exception) { unresolved++; continue; }
            TmdbClient.LookupResult result = client.lookupTmdbId(tmdbId);
            repository.saveExternalMatch(movieId.get(), result.tmdbId(), result.imdbId(), result.matchedTitle(), result.confidence(), result.status());
            repository.saveMetadata(movieId.get(), result.countries(), result.originalLanguage(), result.genres(), result.companies(), result.directors(), result.keywords());
            repository.saveWriters(movieId.get(), result.writers());
            repository.saveDirectorCredits(movieId.get(), result.directorCredits());
            repository.saveCast(movieId.get(), result.cast());
            repository.saveTitleVariants(movieId.get(), result.titleVariants());
            repository.saveCollection(movieId.get(), result.collectionId(), result.collectionName());
            repository.saveManualOverride(movieId.get(), tmdbId, columns.containsKey("note") ? value(row, columns.get("note")) : null);
            applied++;
        }
        return new ApplyResult(applied, skipped, unresolved);
    }

    private static Map<String, Integer> columnIndexes(List<String> header) {
        Map<String, Integer> result = new java.util.HashMap<>();
        for (int index = 0; index < header.size(); index++) result.put(header.get(index).trim(), index);
        return result;
    }
    private static void require(Map<String, Integer> columns, String name) { if (!columns.containsKey(name)) throw new IllegalArgumentException("Falta columna " + name); }
    private static String value(List<String> row, int index) { return index < row.size() ? row.get(index) : ""; }
    private static List<List<String>> readCsv(Path input) throws IOException {
        List<List<String>> rows = new ArrayList<>();
        for (String line : Files.readAllLines(input, StandardCharsets.UTF_8)) rows.add(parseRow(line));
        return rows;
    }
    private static List<String> parseRow(String line) {
        List<String> values = new ArrayList<>(); StringBuilder value = new StringBuilder(); boolean quoted = false;
        for (int index = 0; index < line.length(); index++) {
            char character = line.charAt(index);
            if (character == '"' && quoted && index + 1 < line.length() && line.charAt(index + 1) == '"') { value.append(character); index++; }
            else if (character == '"') quoted = !quoted;
            else if (character == ',' && !quoted) { values.add(value.toString()); value.setLength(0); }
            else value.append(character);
        }
        values.add(value.toString()); return values;
    }
    private static void appendRow(StringBuilder csv, String... values) {
        for (int index = 0; index < values.length; index++) {
            if (index > 0) csv.append(',');
            csv.append('"').append(values[index] == null ? "" : values[index].replace("\"", "\"\"")).append('"');
        }
        csv.append('\n');
    }
    public record ApplyResult(int applied, int skipped, int unresolved) { }
}
