package com.clubhd.catalog.domain;

/** A billed performer in a TMDb movie credit list. */
public record CastCredit(int personId, String personName, String characterName, int castOrder, String profileImageUrl) {
    public CastCredit(int personId, String personName, String characterName, int castOrder) {
        this(personId, personName, characterName, castOrder, null);
    }
}
