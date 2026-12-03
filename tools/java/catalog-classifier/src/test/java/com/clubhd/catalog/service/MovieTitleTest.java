package com.clubhd.catalog.service;

import com.clubhd.catalog.domain.MovieTitle;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MovieTitleTest {
    @Test void parsesStandardAndAlternateReleaseYears() {
        var standard = MovieTitle.parse("The Matrix (1999) 1080p BDRip").orElseThrow();
        assertEquals("The Matrix", standard.title()); assertEquals(1999, standard.releaseYear());
        var alternate = MovieTitle.parse("Hackers [1995] 720p BDRip").orElseThrow();
        assertEquals("Hackers", alternate.title()); assertEquals("1995", alternate.releaseLabel());
    }
    @Test void preservesCollectionYearRanges() {
        var collection = MovieTitle.parse("Saga de Austin Powers (1997-1999-2002) 1080p WEB-DL").orElseThrow();
        assertEquals("1997-1999-2002", collection.releaseLabel()); assertEquals(1997, collection.releaseYear());
    }
    @Test void keepsPunctuationVariantsAsSeparateMovies() {
        var first = MovieTitle.parse("Gantz: O (2016) 1080p").orElseThrow();
        var second = MovieTitle.parse("Gantz-O (2016) 1080p").orElseThrow();
        assertNotEquals(first.normalizedKey(), second.normalizedKey());
    }
}
