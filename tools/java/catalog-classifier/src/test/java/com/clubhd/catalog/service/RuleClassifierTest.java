package com.clubhd.catalog.service;

import com.clubhd.catalog.domain.MovieTitle;
import com.clubhd.catalog.infrastructure.SqliteCatalogRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RuleClassifierTest {
    @Test
    void derivesGeographicStudioAndComicCategoriesFromMetadata(@TempDir Path directory) throws Exception {
        try (SqliteCatalogRepository repository = new SqliteCatalogRepository(directory.resolve("catalog.db"))) {
            long anime = addMovie(repository, "Sample Anime", 2019, "anime");
            repository.saveMetadata(anime, List.of("JP"), "ja", List.of("Animation"), List.of(), List.of(), List.of());

            long disneyMarvel = addMovie(repository, "Sample Studio", 2020, "studio");
            repository.saveMetadata(disneyMarvel, List.of("US"), "en", List.of("Animation"), List.of("Pixar"), List.of(), List.of("marvel comic"));

            long european = addMovie(repository, "Sample European", 2021, "european");
            repository.saveMetadata(european, List.of("FR"), "fr", List.of("Drama"), List.of(), List.of(), List.of());

            long mixedAsian = addMovie(repository, "Sample Mixed Asian Co-production", 2021, "mixed-asian");
            repository.saveMetadata(mixedAsian, List.of("US", "IN"), "en", List.of("Drama"), List.of(), List.of(), List.of());

            long mixedEuropean = addMovie(repository, "Sample Mixed European Co-production", 2021, "mixed-european");
            repository.saveMetadata(mixedEuropean, List.of("US", "FR"), "en", List.of("Drama"), List.of(), List.of(), List.of());

            long mexican = addMovie(repository, "Sample Mexican", 2022, "mexican");
            repository.saveMetadata(mexican, List.of("MX"), "es", List.of("Drama"), List.of(), List.of(), List.of());

            long usMexicanCoProduction = addMovie(repository, "Sample US Mexican Co-production", 2023, "us-mexican-co-production");
            repository.saveMetadata(usMexicanCoProduction, List.of("US", "MX"), "en", List.of("Action"), List.of(), List.of(), List.of());

            long directorCut = addMovie(repository, "Sample Cut", 2022, "sample-cut-theatrical");
            repository.upsertSourceLink(directorCut, "https://club-hd.com/threads/sample-cut-directors-cut",
                    "Sample Cut (2022) Director's Cut 1080p");
            repository.saveTmdbRating(directorCut, 8.0, 1000, 15.5, LocalDate.of(2026, 11, 15));

            long concert = addMovie(repository, "Sample Concert", 2022, "sample-concert");
            repository.upsertSourceLink(concert, "https://club-hd.com/threads/sample-concert-live",
                    "Sample Concert (2022) 1080p (Concierto)");

            new RuleClassifier().classify(repository);
            var categories = repository.categoriesWithMovies();
            assertContains(categories, "PELICULAS_ASIATICAS", "Sample Anime (2019)");
            assertContains(categories, "ANIME", "Sample Anime (2019)");
            assertContains(categories, "DISNEY", "Sample Studio (2020)");
            assertContains(categories, "ANIMADAS_DE_ESTADOS_UNIDOS", "Sample Studio (2020)");
            assertContains(categories, "MARVEL", "Sample Studio (2020)");
            assertContains(categories, "BASADAS_EN_COMICS", "Sample Studio (2020)");
            assertContains(categories, "PELICULAS_EUROPEAS", "Sample European (2021)");
            assertNotContains(categories, "PELICULAS_ASIATICAS", "Sample Mixed Asian Co-production (2021)");
            assertNotContains(categories, "PELICULAS_EUROPEAS", "Sample Mixed European Co-production (2021)");
            assertContains(categories, "PELICULAS_LATINAS", "Sample Mexican (2022)");
            assertNotContains(categories, "PELICULAS_LATINAS", "Sample US Mexican Co-production (2023)");
            assertContains(categories, "COPRODUCCIONES_LATINOAMERICANAS", "Sample US Mexican Co-production (2023)");
            assertContains(categories, "DIRECTORS_CUT", "Sample Cut (2022)");
            assertContains(categories, "TMDB_7_5", "Sample Cut (2022)");
            assertContains(categories, "CONCIERTOS_MUSICALES", "Sample Concert (2022)");
            var cutMovies = repository.directorCutMovies();
            assertEquals(1, cutMovies.size());
            assertTrue(cutMovies.getFirst().sourceTitle().contains("Director's Cut"));
        }
    }

    private static long addMovie(SqliteCatalogRepository repository, String title, int year, String path) throws Exception {
        long id = repository.upsertMovie(new MovieTitle(title, String.valueOf(year), year));
        repository.upsertSourceLink(id, "https://club-hd.com/threads/" + path, title + " (" + year + ")");
        return id;
    }

    private static void assertContains(List<SqliteCatalogRepository.CategoryExport> categories, String code, String title) {
        boolean found = categories.stream().filter(category -> category.code().equals(code))
                .flatMap(category -> category.movies().stream()).anyMatch(movie -> movie.displayName().equals(title));
        assertTrue(found, () -> code + " debe incluir " + title);
    }

    private static void assertNotContains(List<SqliteCatalogRepository.CategoryExport> categories, String code, String title) {
        boolean found = categories.stream().filter(category -> category.code().equals(code))
                .flatMap(category -> category.movies().stream()).anyMatch(movie -> movie.displayName().equals(title));
        assertTrue(!found, () -> code + " no debe incluir " + title);
    }
}
