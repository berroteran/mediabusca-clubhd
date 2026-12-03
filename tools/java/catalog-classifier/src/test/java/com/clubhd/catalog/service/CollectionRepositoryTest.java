package com.clubhd.catalog.service;

import com.clubhd.catalog.domain.MovieTitle;
import com.clubhd.catalog.infrastructure.SqliteCatalogRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CollectionRepositoryTest {
    @Test
    void groupsOnlyCatalogMoviesByTmdbCollection(@TempDir Path directory) throws Exception {
        try (SqliteCatalogRepository repository = new SqliteCatalogRepository(directory.resolve("catalog.db"))) {
            long first = movie(repository, "Alien", 1979, "alien");
            long second = movie(repository, "Aliens", 1986, "aliens");
            repository.saveCollection(first, 8091, "Alien Collection");
            repository.saveCollection(second, 8091, "Alien Collection");
            repository.saveExternalMatch(first, 101, "tt0078748", "Alien", 1.0, "MATCHED");
            repository.saveExternalMatch(second, 102, "tt0090605", "Aliens", 1.0, "MATCHED");
            repository.replaceCollectionMembers(8091, List.of(
                    new SqliteCatalogRepository.CollectionMemberInput(101, "Alien", 1979),
                    new SqliteCatalogRepository.CollectionMemberInput(102, "Aliens", 1986),
                    new SqliteCatalogRepository.CollectionMemberInput(103, "Alien 3", 1992)), null);

            var collections = repository.collectionsWithMovies();
            assertEquals(1, collections.size());
            assertEquals("Alien Collection", collections.getFirst().name());
            assertEquals(3, collections.getFirst().members().size());
            assertEquals("Alien (1979)", collections.getFirst().members().getFirst().availableMovie().displayName());
            assertEquals("Alien 3", collections.getFirst().members().get(2).title());
            assertEquals(null, collections.getFirst().members().get(2).availableMovie());
        }
    }

    @Test
    void permitsOneMovieInMultipleCommunityCollectionsAlongsideItsOfficialCollection(@TempDir Path directory) throws Exception {
        try (SqliteCatalogRepository repository = new SqliteCatalogRepository(directory.resolve("catalog.db"))) {
            long alien = movie(repository, "Alien", 1979, "alien");
            repository.saveCollection(alien, 8091, "Alien Collection");
            long sciFi = repository.upsertCommunityCollection("Ciencia ficción esencial", "TMDB_LIST", "123", "https://www.themoviedb.org/list/123", null);
            long creatureFeature = repository.upsertCommunityCollection("Monstruos espaciales", "CURATED", "monstruos-espaciales-v1", null, "Selección comunitaria");

            repository.replaceCommunityCollectionMembers(sciFi, List.of(new SqliteCatalogRepository.CommunityCollectionMemberInput(alien, 1, null)));
            repository.replaceCommunityCollectionMembers(creatureFeature, List.of(new SqliteCatalogRepository.CommunityCollectionMemberInput(alien, 2, "Cruce temático")));

            var memberships = repository.communityCollectionsForMovie(alien);
            assertEquals(2, memberships.size());
            assertEquals("TMDB_LIST", memberships.get(0).sourceKind());
            assertEquals("CURATED", memberships.get(1).sourceKind());
        }
    }

    private static long movie(SqliteCatalogRepository repository, String title, int year, String path) throws Exception {
        long id = repository.upsertMovie(new MovieTitle(title, String.valueOf(year), year));
        repository.upsertSourceLink(id, "https://club-hd.com/threads/" + path, title + " (" + year + ")");
        return id;
    }
}
