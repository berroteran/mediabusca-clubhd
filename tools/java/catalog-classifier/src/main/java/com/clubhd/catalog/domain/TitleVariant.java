package com.clubhd.catalog.domain;

/** A normalized title supplied by TMDb for one movie. */
public record TitleVariant(String title, String kind, String languageCode, String countryCode) { }
