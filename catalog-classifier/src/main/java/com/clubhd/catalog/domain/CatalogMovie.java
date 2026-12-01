package com.clubhd.catalog.domain;

import java.util.List;

/** Movie data intended for a lightweight static HTML export. */
public record CatalogMovie(long id, String displayName, String url, String sourceTitle, Double imdbRating, String originalLanguage,
                           List<String> qualities, List<String> linkLanguages, List<String> genres, String linkQuality,
                           boolean jellyfinAvailable, String imdbId, String posterUrl, String overview,
                           String overviewLanguage, String trailerYouTubeKey) {
    public CatalogMovie(long id, String displayName, String url, String sourceTitle, Double imdbRating, String originalLanguage,
                        List<String> qualities, List<String> linkLanguages, List<String> genres, String linkQuality,
                        boolean jellyfinAvailable) {
        this(id, displayName, url, sourceTitle, imdbRating, originalLanguage, qualities, linkLanguages, genres, linkQuality,
                jellyfinAvailable, null, null, null, null, null);
    }
    public CatalogMovie(long id, String displayName, String url, String sourceTitle, Double imdbRating, String originalLanguage,
                        List<String> qualities, List<String> linkLanguages, List<String> genres, String linkQuality) {
        this(id, displayName, url, sourceTitle, imdbRating, originalLanguage, qualities, linkLanguages, genres, linkQuality, false);
    }
    public CatalogMovie(long id, String displayName, String url, String sourceTitle) {
        this(id, displayName, url, sourceTitle, null, null, List.of(), List.of(), List.of(), null);
    }
    public CatalogMovie(long id, String displayName, String url, String sourceTitle, Double imdbRating) {
        this(id, displayName, url, sourceTitle, imdbRating, null, List.of(), List.of(), List.of(), null);
    }
    public CatalogMovie(long id, String displayName, String url, String sourceTitle, Double imdbRating, String originalLanguage) {
        this(id, displayName, url, sourceTitle, imdbRating, originalLanguage, List.of(), List.of(), List.of(), null);
    }

    public CatalogMovie(long id, String displayName, String url, String sourceTitle, Double imdbRating,
                        String originalLanguage, List<String> qualities) {
        this(id, displayName, url, sourceTitle, imdbRating, originalLanguage, qualities, List.of(), List.of(), null);
    }

    public CatalogMovie(long id, String displayName, String url, String sourceTitle, Double imdbRating,
                        String originalLanguage, List<String> qualities, List<String> linkLanguages) {
        this(id, displayName, url, sourceTitle, imdbRating, originalLanguage, qualities, linkLanguages, List.of(), null);
    }

    public CatalogMovie(long id, String displayName, String url, String sourceTitle, Double imdbRating,
                        String originalLanguage, List<String> qualities, List<String> linkLanguages, List<String> genres) {
        this(id, displayName, url, sourceTitle, imdbRating, originalLanguage, qualities, linkLanguages, genres, null);
    }
}
