package com.clubhd.catalog.service;

import com.clubhd.catalog.infrastructure.SqliteCatalogRepository;

import java.io.IOException;
import java.util.List;

/** Sincroniza una instantánea local; no modifica la biblioteca Jellyfin. */
public final class JellyfinSyncService {
    public SqliteCatalogRepository.JellyfinMatchSummary sync(SqliteCatalogRepository repository, String baseUrl, String parentId, String token)
            throws IOException, InterruptedException, java.sql.SQLException {
        List<SqliteCatalogRepository.JellyfinMovieInput> movies = new JellyfinClient(baseUrl, token).movies(parentId);
        repository.replaceJellyfinLibrary(parentId, movies);
        repository.matchJellyfinByTmdb(parentId);
        repository.matchJellyfinByImdb(parentId);
        repository.matchJellyfinByUniqueTitleYear(parentId);
        return repository.jellyfinMatchSummary(parentId);
    }
}
