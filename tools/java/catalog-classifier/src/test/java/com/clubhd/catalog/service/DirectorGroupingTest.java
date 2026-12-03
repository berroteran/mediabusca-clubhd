package com.clubhd.catalog.service;

import com.clubhd.catalog.domain.MovieTitle;
import com.clubhd.catalog.infrastructure.SqliteCatalogRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DirectorGroupingTest {
    @Test
    void groupsSummitMoviesByStoredDirector(@TempDir Path directory) throws Exception {
        try (SqliteCatalogRepository repository = new SqliteCatalogRepository(directory.resolve("catalog.db"))) {
            int category = repository.ensureCategory("OBRAS_CUMBRE_DE_SUS_DIRECTORES", "Obras cumbre de sus directores", 1);
            long kubrick = movie(repository, "2001: A Space Odyssey", 1968, "2001");
            long lynch = movie(repository, "Mulholland Drive", 2001, "mulholland");
            repository.saveMetadata(kubrick, List.of("US"), "en", List.of("Science Fiction"), List.of(), List.of("Stanley Kubrick"), List.of());
            repository.saveMetadata(lynch, List.of("US"), "en", List.of("Drama"), List.of(), List.of("David Lynch"), List.of());
            repository.assign(kubrick, category, "EDITORIAL", "manual-v1", null, 1.0);
            repository.assign(lynch, category, "EDITORIAL", "manual-v1", null, 1.0);

            var groups = repository.directorGroupsForCategory("OBRAS_CUMBRE_DE_SUS_DIRECTORES");
            assertEquals(2, groups.size());
            assertEquals("David Lynch", groups.getFirst().director());
            assertEquals("Stanley Kubrick", groups.get(1).director());
        }
    }

    private static long movie(SqliteCatalogRepository repository, String title, int year, String path) throws Exception {
        long id = repository.upsertMovie(new MovieTitle(title, String.valueOf(year), year));
        repository.upsertSourceLink(id, "https://club-hd.com/threads/" + path, title + " (" + year + ")");
        return id;
    }
}
