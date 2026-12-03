package com.clubhd.catalog.domain;

/** TMDB identity and presentation for a movie's credited director. */
public record DirectorCredit(int personId, String name, String profileImageUrl) { }
