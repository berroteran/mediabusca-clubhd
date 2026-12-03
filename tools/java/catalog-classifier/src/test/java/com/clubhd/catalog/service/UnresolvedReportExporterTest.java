package com.clubhd.catalog.service;

import com.clubhd.catalog.domain.MovieTitle;
import com.clubhd.catalog.infrastructure.SqliteCatalogRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UnresolvedReportExporterTest {
    @Test
    void exportsEscapedCsvForUnresolvedMovies(@TempDir Path directory) throws Exception {
        Path output = directory.resolve("unresolved.csv");
        try (SqliteCatalogRepository repository = new SqliteCatalogRepository(directory.resolve("catalog.db"))) {
            long movieId = repository.upsertMovie(new MovieTitle("A \"Quoted\" Movie", "2020", 2020));
            repository.upsertSourceLink(movieId, "https://club-hd.com/threads/quoted", "A \"Quoted\" Movie (2020)");
            repository.saveExternalMatch(movieId, null, null, null, 0.0, "NOT_FOUND");
            repository.commit();

            assertEquals(1, new UnresolvedReportExporter().export(output, repository));
        }
        var lines = Files.readAllLines(output);
        assertEquals(2, lines.size());
        assertTrue(lines.get(1).contains("A \"\"Quoted\"\" Movie"));
    }
}
