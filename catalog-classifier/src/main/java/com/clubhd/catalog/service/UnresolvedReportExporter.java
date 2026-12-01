package com.clubhd.catalog.service;

import com.clubhd.catalog.infrastructure.SqliteCatalogRepository;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;

/** Exporta pendientes TMDb para corrección manual reproducible. */
public final class UnresolvedReportExporter {
    public int export(Path output, SqliteCatalogRepository repository) throws IOException, SQLException {
        StringBuilder csv = new StringBuilder("title,release_label,release_year,status,confidence,source_url,source_title\n");
        var movies = repository.unresolvedMovies();
        for (SqliteCatalogRepository.UnresolvedMovie movie : movies) {
            appendRow(csv, movie.title(), movie.releaseLabel(), String.valueOf(movie.releaseYear()), movie.status(),
                    String.valueOf(movie.confidence()), movie.sourceUrl(), movie.sourceTitle());
        }
        Path parent = output.toAbsolutePath().getParent();
        if (parent != null) Files.createDirectories(parent);
        Files.writeString(output, csv.toString(), StandardCharsets.UTF_8);
        return movies.size();
    }

    private static void appendRow(StringBuilder csv, String... values) {
        for (int index = 0; index < values.length; index++) {
            if (index > 0) csv.append(',');
            csv.append('"').append(values[index] == null ? "" : values[index].replace("\"", "\"\"")).append('"');
        }
        csv.append('\n');
    }
}
