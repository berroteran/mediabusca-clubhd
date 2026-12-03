package com.clubhd.catalog.identity;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class TitlesTest {
    @Test void preservesNonLatinLettersAndSeparatesPunctuation() {
        assertEquals("베테랑 veteran 2", Titles.normalize("베테랑 (Veteran) ２"));
        assertEquals("été", Titles.normalize("Été"));
        assertEquals("ete", Titles.normalizeAccentPermissive("Été"));
    }

    @Test void generatesSegmentsWithoutDiscardingTheLiteralTitle() {
        assertEquals(List.of("Beterang (Veteran)", "Beterang", "Veteran"), Titles.aliases("Beterang (Veteran)"));
        assertTrue(Titles.aliases("Birdman (or The Unexpected Virtue of Ignorance)")
                .contains("Birdman (or The Unexpected Virtue of Ignorance)"));
    }

    @Test void editionTagsAreNotSuggestedAsFilmTitlesAndSequelNumbersRemain() {
        assertTrue(Titles.aliases("Alien III (Director's Cut)").containsAll(List.of("Alien III (Director's Cut)", "Alien III", "Alien 3")));
        assertFalse(Titles.exactAny(List.of("Alien III"), List.of("Alien")));
        assertFalse(Titles.exactAny(List.of("Été"), List.of("Ete")));
    }

    @Test void comparisonUsesExplicitNormalizationAndNeverMatchesEmptyStrings() {
        assertTrue(Titles.exactAny(List.of("Beterang", "Veteran"), List.of("VETERAN!")));
        assertFalse(Titles.exactAny(List.of("???"), List.of("")));
        assertEquals(List.of(), Titles.aliases(null));
    }

    @Test void proposesExplicitDashAndAkaSegmentsWithoutDroppingTheSourceTitle() {
        assertEquals(List.of("Cold Blood Legacy - The Last Step", "Cold Blood Legacy", "The Last Step"),
                Titles.aliases("Cold Blood Legacy - The Last Step"));
        assertEquals(List.of("The Abyss — Avgrunden", "The Abyss", "Avgrunden"),
                Titles.aliases("The Abyss — Avgrunden"));
        assertEquals(List.of("The Promised Land aka Bastarden", "The Promised Land", "Bastarden"),
                Titles.aliases("The Promised Land aka Bastarden"));
        assertEquals(List.of("The Promised Land AKA Bastarden", "The Promised Land", "Bastarden"),
                Titles.aliases("The Promised Land AKA Bastarden"));
    }

    @Test void preservesTheEntireAlternativeAfterTheFirstSeparator() {
        assertEquals(List.of("Horror Express - Panic in the Trans - Siberian Train", "Horror Express", "Panic in the Trans - Siberian Train"),
                Titles.aliases("Horror Express - Panic in the Trans - Siberian Train"));
        assertEquals(List.of("Terra Willy: Unexplored Planet - Astro Kid", "Terra Willy: Unexplored Planet", "Astro Kid"),
                Titles.aliases("Terra Willy: Unexplored Planet - Astro Kid"));
    }

    @Test void neverSplitsHyphensWithinWords() {
        assertEquals(List.of("The Trans-Siberian Train"), Titles.aliases("The Trans-Siberian Train"));
        assertEquals(List.of("The Trans-Siberian Train II", "The Trans-Siberian Train 2"), Titles.aliases("The Trans-Siberian Train II"));
        assertEquals(List.of("Waka Waka"), Titles.aliases("Waka Waka"));
    }

    @Test void generatesRomanAndDecimalVariantsOnlyForLabelledPartsOneThroughTen() {
        List<String> roman = List.of("I", "II", "III", "IV", "V", "VI", "VII", "VIII", "IX", "X");
        for (int i = 0; i < roman.size(); i++) {
            assertEquals(List.of("Film Part " + roman.get(i), "Film Part " + (i + 1)), Titles.aliases("Film Part " + roman.get(i)));
            assertEquals(List.of("Film Parte " + (i + 1), "Film Parte " + roman.get(i)), Titles.aliases("Film Parte " + (i + 1)));
        }
        assertTrue(Titles.aliases("Harry Potter and the Deathly Hallows Part I").contains("Harry Potter and the Deathly Hallows Part 1"));
    }

    @Test void doesNotReinterpretPronounsNamesOrInvalidPartNumbers() {
        for (String title : List.of("I Am Legend", "Malcolm X", "Part XI", "Part IC", "Part IIIrd", "Part 0", "Part 01", "Part 1.5")) {
            assertEquals(List.of(title), Titles.aliases(title), title);
        }
    }

    @Test void removesOnlyTerminalTechnicalTagsWhileRetainingTheSourceAndEdition() {
        assertEquals(List.of("How to Train Your Dragon 4K", "How to Train Your Dragon"),
                Titles.aliases("How to Train Your Dragon 4K"));
        assertTrue(Titles.aliases("A Film 1080p WEB-DL HDR10").contains("A Film"));
        assertEquals(List.of("1080p WEB-DL HDR10"), Titles.editionTags("A Film 1080p WEB-DL HDR10"));
        assertEquals(List.of("4K"), Titles.aliases("4K"));
        assertEquals(List.of("The 4K Experiment"), Titles.aliases("The 4K Experiment"));
        assertEquals(List.of("A Film Unrated", "A Film"), Titles.aliases("A Film Unrated"));
        assertEquals(List.of("Unrated"), Titles.editionTags("A Film Unrated"));
        assertEquals("REMOVE_TRAILING_TECHNICAL_TAGS", Titles.variants("A Film 4K").get(1).rule());
        assertEquals("REMOVE_TRAILING_EDITION_TAG", Titles.variants("A Film Unrated").get(1).rule());
    }

    @Test void generatesContextualAkaHintsWithoutChangingLegitimateWordEndings() {
        String malformed = "Rebel Moon - Chapter Two: Curse of Forgivenessaka";
        assertEquals(malformed, Titles.aliases(malformed).getFirst());
        assertTrue(Titles.variants(malformed).stream().anyMatch(v ->
                v.value().equals("Rebel Moon - Chapter Two: Curse of Forgiveness")
                        && v.rule().equals("ATTACHED_AKA_QUERY_HYPOTHESIS")));
        for (String title : List.of("Tanaka", "Waka Waka", "Forgivenessaka", "A Film: Tanaka")) {
            assertEquals(List.of(title), Titles.aliases(title), title);
        }
        assertTrue(Titles.aliases("Original aka: Alternate").containsAll(List.of("Original", "Alternate")));
    }

    @Test void numeralAndSubtitleHyphenVariantsRemainExplicitQueryHypotheses() {
        assertTrue(Titles.variants("Die Hard II").stream().anyMatch(v ->
                v.value().equals("Die Hard 2") && v.rule().equals("SEQUEL_NUMERAL_QUERY_HYPOTHESIS")));
        assertTrue(Titles.aliases("Gantz II: Perfect Answer").contains("Gantz 2: Perfect Answer"));
        assertTrue(Titles.aliases("Alvin and the Chipmunks: Chip-Wrecked")
                .contains("Alvin and the Chipmunks: ChipWrecked"));
        assertFalse(Titles.exactAny(List.of("Die Hard II"), List.of("Die Hard 2")));
        assertFalse(Titles.exactAny(List.of("Chip-Wrecked"), List.of("Chipwrecked")));
        assertFalse(Titles.aliases("The Trans-Siberian Train").contains("Siberian Train"));
        assertEquals(List.of("District 10"), Titles.aliases("District 10"));
    }
}
