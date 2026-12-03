package com.clubhd.catalog.infrastructure;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class LinkLanguageExtractionTest {

    @Test
    void extractsOnlyAudioLanguagesDeclaredAfterTheReleaseLabel() {
        String sourceTitles = String.join("\u001F",
                "Klass (2007) 720p BDRip Dual Estonio-Español [Subt. Esp] (Drama)",
                "Example (2020) 1080p WEB-DL Latino-Inglés [Subt. Español]");

        assertEquals(List.of("Español", "Estonio", "Inglés", "Latino"),
                SqliteCatalogRepository.linkLanguagesFromSourceTitles(sourceTitles));
    }

    @Test
    void doesNotClassifyLanguagesMentionedOnlyInTheMovieTitleOrSubtitles() {
        String sourceTitle = "English Patient (1996) 1080p BDRip Latino [Subt. Español]";

        assertEquals(List.of("Latino"), SqliteCatalogRepository.linkLanguagesFromSourceTitles(sourceTitle));
    }
}
