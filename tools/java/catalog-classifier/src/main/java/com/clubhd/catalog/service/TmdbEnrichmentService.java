package com.clubhd.catalog.service;

import com.clubhd.catalog.infrastructure.SqliteCatalogRepository;

import java.io.IOException;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/** Persiste solo coincidencias TMDb verificadas por título y año. */
public final class TmdbEnrichmentService {
    public EnrichmentSummary enrich(SqliteCatalogRepository repository, String token, int limit)
            throws SQLException, IOException, InterruptedException {
        if (limit < 1 || limit > 6_678) throw new IllegalArgumentException("--limit debe estar entre 1 y 6678");
        return enrich(repository, token, repository.pendingEnrichment(limit));
    }

    public EnrichmentSummary retryUnresolved(SqliteCatalogRepository repository, String token, int limit)
            throws SQLException, IOException, InterruptedException {
        if (limit < 1 || limit > 6_678) throw new IllegalArgumentException("--limit debe estar entre 1 y 6678");
        return enrich(repository, token, repository.unresolvedEnrichment(limit));
    }

    private EnrichmentSummary enrich(SqliteCatalogRepository repository, String token, java.util.List<SqliteCatalogRepository.EnrichmentCandidate> candidates)
            throws SQLException, IOException, InterruptedException {
        TmdbClient client = new TmdbClient(token);
        int matched = 0, ambiguous = 0, notFound = 0, processed = 0;
        for (SqliteCatalogRepository.EnrichmentCandidate movie : candidates) {
            TmdbClient.LookupResult result = client.lookup(movie);
            repository.saveExternalMatch(movie.id(), result.tmdbId(), result.imdbId(), result.matchedTitle(), result.confidence(), result.status());
            switch (result.status()) {
                case "MATCHED" -> {
                    persistMatchedMetadata(repository, movie.id(), result);
                    matched++;
                }
                case "AMBIGUOUS" -> ambiguous++;
                default -> notFound++;
            }
            processed++;
            if (processed % 100 == 0) {
                repository.commit();
                System.out.printf("TMDb progreso: %d procesadas, %d coincidencias, %d ambiguas, %d no encontradas.%n", processed, matched, ambiguous, notFound);
            }
            Thread.sleep(150);
        }
        repository.commit();
        return new EnrichmentSummary(matched, ambiguous, notFound);
    }

    public int refreshCollections(SqliteCatalogRepository repository, String token) throws SQLException, IOException, InterruptedException {
        return refreshCollections(repository, token, repository.matchedTmdbMovies());
    }

    /** Loads complete official TMDb collection membership, including titles absent from this catalog. */
    public int refreshCollectionMembers(SqliteCatalogRepository repository, String token) throws SQLException, IOException, InterruptedException {
        TmdbClient client = new TmdbClient(token);
        int processed = 0;
        for (int collectionId : repository.collectionIdsMissingSnapshots()) {
            TmdbClient.CollectionDetails details = client.collectionDetails(collectionId);
            List<SqliteCatalogRepository.CollectionMemberInput> members = details.members().stream()
                    .map(member -> new SqliteCatalogRepository.CollectionMemberInput(member.tmdbMovieId(), member.title(),
                            member.releaseYear() == 0 ? null : member.releaseYear()))
                    .toList();
            repository.replaceCollectionMembers(collectionId, members, details.posterUrl());
            processed++;
            if (processed % 100 == 0) {
                repository.commit();
                System.out.printf("Colecciones TMDb: %d colecciones completas actualizadas.%n", processed);
            }
            Thread.sleep(150);
        }
        repository.commit();
        return processed;
    }

    /** Refreshes metadata only for verified TMDb movies without an existing cast snapshot. */
    public int refreshMetadata(SqliteCatalogRepository repository, String token) throws SQLException, IOException, InterruptedException {
        return refreshMetadata(repository, token, repository.matchedTmdbMoviesMissingCast());
    }

    /** Refreshes full cast, presentation text, remote poster URL and TMDb video references for all verified matches. */
    public int refreshPresentation(SqliteCatalogRepository repository, String token) throws SQLException, IOException, InterruptedException {
        return refreshMetadata(repository, token, repository.matchedTmdbMovies());
    }

    /** Fetches international, original and localized TMDb titles for verified matches. */
    public int refreshTitles(SqliteCatalogRepository repository, String token) throws SQLException, IOException, InterruptedException {
        TmdbClient client = new TmdbClient(token);
        int processed = 0;
        for (SqliteCatalogRepository.TmdbMatchedMovie movie : repository.matchedTmdbMoviesMissingTitles()) {
            TmdbClient.LookupResult result = client.lookupTmdbId(movie.tmdbId());
            repository.saveTitleVariants(movie.movieId(), result.titleVariants());
            processed++;
            if (processed % 100 == 0) {
                repository.commit();
                System.out.printf("TMDb títulos: %d películas actualizadas.%n", processed);
            }
            Thread.sleep(150);
        }
        repository.commit();
        return processed;
    }

    /** Fetches TMDb community rating, vote count and popularity without mixing them with IMDb. */
    public int refreshRatings(SqliteCatalogRepository repository, String token) throws SQLException, IOException, InterruptedException {
        TmdbClient client = new TmdbClient(token);
        int processed = 0;
        LocalDate snapshotDate = LocalDate.now();
        for (SqliteCatalogRepository.TmdbMatchedMovie movie : repository.matchedTmdbMoviesMissingRatings()) {
            TmdbClient.RatingSnapshot rating = client.lookupRating(movie.tmdbId());
            repository.saveTmdbRating(movie.movieId(), rating.rating(), rating.voteCount(), rating.popularity(), snapshotDate);
            processed++;
            if (processed % 100 == 0) {
                repository.commit();
                System.out.printf("TMDb ratings: %d películas actualizadas.%n", processed);
            }
            Thread.sleep(150);
        }
        repository.commit();
        return processed;
    }

    /** Retrieves portrait URLs only for the directors curated in the summit category. */
    public int refreshSummitDirectorProfiles(SqliteCatalogRepository repository, String token) throws SQLException, IOException, InterruptedException {
        TmdbClient client = new TmdbClient(token);
        int processed = 0;
        for (SqliteCatalogRepository.DirectorGroupExport group : repository.directorGroupsForCategory("OBRAS_CUMBRE_DE_SUS_DIRECTORES")) {
            if (repository.directorProfile(group.director()).filter(profile -> "MATCHED".equals(profile.status())).isPresent()) continue;
            TmdbClient.DirectorProfile profile = client.lookupDirectorProfile(group.director());
            if (!profile.matched() && group.tmdbMovieId() != null) {
                profile = client.lookupDirectorProfileFromMovie(group.tmdbMovieId(), group.director());
            }
            repository.saveDirectorProfile(group.director(), profile.tmdbPersonId(), profile.profileImageUrl(),
                    profile.matched() ? "MATCHED" : "NOT_FOUND");
            processed++;
            Thread.sleep(150);
        }
        repository.commit();
        return processed;
    }

    private int refreshMetadata(SqliteCatalogRepository repository, String token, java.util.List<SqliteCatalogRepository.TmdbMatchedMovie> movies) throws SQLException, IOException, InterruptedException {
        TmdbClient client = new TmdbClient(token);
        int processed = 0;
        for (SqliteCatalogRepository.TmdbMatchedMovie movie : movies) {
            TmdbClient.LookupResult result = client.lookupTmdbId(movie.tmdbId());
            persistMatchedMetadata(repository, movie.movieId(), result);
            repository.saveExternalMatch(movie.movieId(), result.tmdbId(), result.imdbId(), result.matchedTitle(), result.confidence(), result.status());
            processed++;
            if (processed % 100 == 0) {
                repository.commit();
                System.out.printf("TMDb metadata: %d películas actualizadas.%n", processed);
            }
            Thread.sleep(150);
        }
        repository.commit();
        return processed;
    }

    private void persistMatchedMetadata(SqliteCatalogRepository repository, long movieId, TmdbClient.LookupResult result) throws SQLException, IOException {
        repository.saveMetadata(movieId, result.countries(), result.originalLanguage(), result.genres(), result.companies(), result.directors(), result.keywords());
        repository.saveWriters(movieId, result.writers());
        repository.saveDirectorCredits(movieId, result.directorCredits());
        repository.saveCast(movieId, result.cast());
        repository.saveTitleVariants(movieId, result.titleVariants());
        if (result.presentation() != null) {
            repository.savePresentation(movieId, result.presentation().posterUrl(), result.presentation().overview(), result.presentation().overviewLanguage());
        }
        repository.saveVideos(movieId, result.videos().stream()
                .map(video -> new SqliteCatalogRepository.MovieVideoInput(video.provider(), video.videoKey(), video.name(), video.type(),
                        video.official(), video.languageCode(), video.countryCode(), video.publishedAt()))
                .toList());
        repository.saveTmdbRating(movieId, result.tmdbRating(), result.tmdbVoteCount(), result.tmdbPopularity(), LocalDate.now());
        repository.saveCollection(movieId, result.collectionId(), result.collectionName());
    }

    public int refreshCollectionsUpdatedSince(SqliteCatalogRepository repository, String token, Instant since) throws SQLException, IOException, InterruptedException {
        return refreshCollections(repository, token, repository.matchedTmdbMoviesUpdatedSince(since));
    }

    private int refreshCollections(SqliteCatalogRepository repository, String token, java.util.List<SqliteCatalogRepository.TmdbMatchedMovie> movies) throws SQLException, IOException, InterruptedException {
        TmdbClient client = new TmdbClient(token);
        int processed = 0;
        for (SqliteCatalogRepository.TmdbMatchedMovie movie : movies) {
            TmdbClient.CollectionReference collection = client.collectionForMovie(movie.tmdbId());
            repository.saveCollection(movie.movieId(), collection.id(), collection.name());
            processed++;
            if (processed % 100 == 0) {
                repository.commit();
                System.out.printf("Colecciones TMDb: %d películas actualizadas.%n", processed);
            }
            Thread.sleep(150);
        }
        repository.commit();
        return processed;
    }

    public record EnrichmentSummary(int matched, int ambiguous, int notFound) { }
}
