package com.clubhd.catalog.service;

import com.clubhd.catalog.infrastructure.SqliteCatalogRepository;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.Map;
import java.util.zip.GZIPInputStream;

/** Carga ratings desde title.ratings.tsv.gz publicado oficialmente por IMDb. */
public final class ImdbRatingsImporter {
    public ImportResult importFile(Path ratingsFile, SqliteCatalogRepository repository) throws IOException, SQLException {
        Map<String, java.util.List<Long>> moviesByImdbId = repository.matchedImdbMovieIds();
        if (moviesByImdbId.isEmpty()) return new ImportResult(0, 0, 0, LocalDate.now());

        int scanned = 0;
        int imported = 0;
        LocalDate snapshotDate = LocalDate.now();
        try (BufferedReader reader = new BufferedReader(new java.io.InputStreamReader(
                new GZIPInputStream(Files.newInputStream(ratingsFile)), StandardCharsets.UTF_8))) {
            String line = reader.readLine();
            if (!"tconst\taverageRating\tnumVotes".equals(line)) throw new IOException("Encabezado IMDb inesperado: " + line);
            while ((line = reader.readLine()) != null) {
                scanned++;
                String[] columns = line.split("\\t", -1);
                if (columns.length != 3) continue;
                java.util.List<Long> movieIds = moviesByImdbId.get(columns[0]);
                if (movieIds == null) continue;
                try {
                    double rating = Double.parseDouble(columns[1]);
                    int votes = Integer.parseInt(columns[2]);
                    for (Long movieId : movieIds) {
                        repository.saveImdbRating(movieId, rating, votes, snapshotDate);
                        imported++;
                    }
                } catch (NumberFormatException ignored) {
                    // No se persiste una fila corrupta; la fuente se puede volver a cargar.
                }
            }
        }
        return new ImportResult(scanned, moviesByImdbId.size(), imported, snapshotDate);
    }

    public record ImportResult(int scannedRows, int candidateMovies, int importedRatings, LocalDate snapshotDate) { }
}
