package com.clubhd.catalog.service;

import com.clubhd.catalog.domain.MovieTitle;
import com.clubhd.catalog.infrastructure.SqliteCatalogRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ImdbRatingsImporterTest {
    @Test
    void importsOnlyRatingsMappedToCatalogMovies(@TempDir Path directory) throws Exception {
        Path database = directory.resolve("catalog.db");
        Path ratings = directory.resolve("title.ratings.tsv.gz");
        try (SqliteCatalogRepository repository = new SqliteCatalogRepository(database)) {
            long movieId = repository.upsertMovie(new MovieTitle("Sample Movie", "2020", 2020));
            repository.saveExternalMatch(movieId, 101, "tt0000101", "Sample Movie", 1.0, "MATCHED");
            long duplicateMovieId = repository.upsertMovie(new MovieTitle("Sample Movie Alias", "2020", 2020));
            repository.saveExternalMatch(duplicateMovieId, 101, "tt0000101", "Sample Movie", 1.0, "MATCHED");
            repository.commit();

            try (BufferedWriter writer = new BufferedWriter(new java.io.OutputStreamWriter(
                    new GZIPOutputStream(Files.newOutputStream(ratings)), StandardCharsets.UTF_8))) {
                writer.write("tconst\taverageRating\tnumVotes\n");
                writer.write("tt0000101\t7.8\t1234\n");
                writer.write("tt9999999\t9.9\t8\n");
            }

            var result = new ImdbRatingsImporter().importFile(ratings, repository);
            repository.commit();
            assertEquals(2, result.scannedRows());
            assertEquals(1, result.candidateMovies());
            assertEquals(2, result.importedRatings());
            assertEquals(2, repository.latestImdbRatings().size());
            assertEquals(7.8, repository.latestImdbRatings().getFirst().rating());
        }
    }
}
