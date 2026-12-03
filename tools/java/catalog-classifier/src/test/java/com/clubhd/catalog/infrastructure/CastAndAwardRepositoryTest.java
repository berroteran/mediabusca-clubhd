package com.clubhd.catalog.infrastructure;

import com.clubhd.catalog.domain.CastCredit;
import com.clubhd.catalog.domain.MovieTitle;
import com.clubhd.catalog.domain.TitleVariant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CastAndAwardRepositoryTest {
    @Test
    void groupsActorsByTmdbIdAndKeepsMovieVariantsTogether(@TempDir Path directory) throws Exception {
        try (SqliteCatalogRepository repository = new SqliteCatalogRepository(directory.resolve("catalog.db"))) {
            long firstMovie = repository.upsertMovie(new MovieTitle("First", "2020", 2020));
            repository.upsertSourceLink(firstMovie, "https://club-hd.com/first-720", "First (2020) 720p");
            repository.upsertSourceLink(firstMovie, "https://club-hd.com/first-1080", "First (2020) 1080p");
            long secondMovie = repository.upsertMovie(new MovieTitle("Second", "2021", 2021));
            repository.upsertSourceLink(secondMovie, "https://club-hd.com/second", "Second (2021) 1080p");
            repository.saveCast(firstMovie, List.of(new CastCredit(7, "Actor Example", "First role", 0)));
            repository.saveCast(secondMovie, List.of(
                    new CastCredit(7, "Actor Example", "Second role", 0),
                    new CastCredit(8, "Another Actor", "Guest", 1)));

            var groups = repository.actorGroups();

            assertEquals(2, groups.size());
            var actor = groups.stream().filter(group -> group.tmdbPersonId() == 7).findFirst().orElseThrow();
            assertEquals(2, actor.movies().size());
            assertEquals("First role", actor.movies().getFirst().characterName());
            assertEquals(0, actor.movies().getFirst().castOrder());
        }
    }

    @Test
    void replacesCastSnapshotAndUpsertsAward(@TempDir Path directory) throws Exception {
        try (SqliteCatalogRepository repository = new SqliteCatalogRepository(directory.resolve("catalog.db"))) {
            long movieId = repository.upsertMovie(new MovieTitle("Sample", "2020", 2020));
            repository.upsertSourceLink(movieId, "https://club-hd.com/sample", "Sample (2020) 1080p");
            repository.saveCast(movieId, List.of(
                    new CastCredit(1, "First Actor", "Lead", 0),
                    new CastCredit(1, "First Actor", "Second role", 1),
                    new CastCredit(2, "Second Actor", "Support", 2)));
            repository.saveAward(movieId, new SqliteCatalogRepository.AwardRecord(
                    "Academy Awards", "Best Picture", "WIN", "EDITORIAL", "test", "verified"));
            repository.saveTitleVariants(movieId, List.of(
                    new TitleVariant("Sample", "INTERNATIONAL", "en", ""),
                    new TitleVariant("Sample Original", "ORIGINAL", "ja", ""),
                    new TitleVariant("Ejemplo", "LOCALIZED", "es", "MX")));
            repository.saveCast(movieId, List.of(new CastCredit(3, "Replacement Actor", "Lead", 0,
                    "https://image.tmdb.org/t/p/w185/replacement.jpg")));

            var stats = repository.statistics();
            assertEquals(1, stats.castCredits());
            assertEquals(1, stats.awards());
            var award = repository.awardsByMovie().get(movieId).getFirst();
            assertEquals("Academy Awards", award.awardingBody());
            assertEquals("Best Picture", award.awardName());
            assertEquals("WIN", award.result());
            var actor = repository.actorGroups().getFirst();
            assertEquals("https://image.tmdb.org/t/p/w185/replacement.jpg", actor.profileImageUrl());
            assertEquals(4, stats.titleVariants());
            assertEquals(4, repository.normalizeTitleVariants());
            assertEquals(4, repository.statistics().titleVariants());
            var primaryTitles = repository.primaryTitles(movieId).orElseThrow();
            assertEquals("Sample", primaryTitles.inventoryTitle());
            assertEquals("Sample", primaryTitles.internationalTitle());
            assertEquals("Sample Original", primaryTitles.originalTitle());
        }
    }
}
