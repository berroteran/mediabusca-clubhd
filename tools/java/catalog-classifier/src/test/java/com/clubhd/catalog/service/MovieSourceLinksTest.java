package com.clubhd.catalog.service;

import com.clubhd.catalog.infrastructure.SqliteCatalogRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class MovieSourceLinksTest {
    @TempDir Path directory;

    @Test
    void excludesTheTwoAuditedSeasonsFromMovieInventory() throws Exception {
        Path source = source("""
                <a href="https://club-hd.com/threads/ballard-season-1-2025-1080p-hevc-amzn-web-dl-latino-serie-de-tv-thriller.35588/">Ballard: Season 1 (2025)</a>
                <a href="https://club-hd.com/threads/d-p-s01-2021-1080p-nf-web-dl-latino-ingles-koreano-sub-esp-serie-de-tv-accion-drama.25151/">D.P. : S01 (2021)</a>
                """);

        var entries = MovieSourceLinks.read(source);

        assertEquals(2, entries.size());
        assertTrue(entries.stream().noneMatch(MovieSourceLinks.Entry::accepted));
        assertTrue(entries.stream().allMatch(entry -> "excluded_tv_season".equals(entry.reason())));
    }

    @Test
    void excludesThreadIdsAfterSlugChangesAndWithoutSlugs() throws Exception {
        Path source = source("""
                <a href="https://club-hd.com/threads/new-title-2030.35588/">Renamed title (2030)</a>
                <a href="https://club-hd.com/threads/another-title.25151">Another title (2021)</a>
                <a href="https://club-hd.com/threads/35588/">Ballard (2025)</a>
                <a href="https://club-hd.com/threads/25151">D.P. (2021)</a>
                """);

        var entries = MovieSourceLinks.read(source);

        assertEquals(4, entries.size());
        assertTrue(entries.stream().allMatch(entry -> !entry.accepted()
                && "excluded_tv_season".equals(entry.reason())));
    }

    @Test
    void retainsTheDeathstrokeFeatureDespiteItsSeriesSlugAndOtherThreadIds() throws Exception {
        Path source = source("""
                <a href="https://club-hd.com/threads/deathstroke-knights-and-dragons-2020-1080p-web-dl-dual-latino-ingles-sub-lat-ing-serie-de-tv-animacion-dc-comics.21500/">Deathstroke: Knights and Dragons (2020) 1080p</a>
                <a href="https://club-hd.com/threads/unrelated.135588/">Unrelated (2020)</a>
                <a href="https://club-hd.com/threads/unrelated.251510/">Unrelated (2020)</a>
                """);

        var entries = MovieSourceLinks.read(source);

        assertEquals(3, entries.size());
        assertTrue(entries.stream().allMatch(MovieSourceLinks.Entry::accepted));
        assertTrue(entries.stream().allMatch(entry -> entry.reason() == null));
    }

    @Test
    void htmlImporterDoesNotRecreateExcludedSeasons() throws Exception {
        Path source = source("""
                <a href="https://club-hd.com/threads/renamed-ballard.35588/">Ballard: Season 1 (2025)</a>
                <a href="https://club-hd.com/threads/renamed-dp.25151/">D.P. : S01 (2021)</a>
                <a href="https://club-hd.com/threads/deathstroke-serie-de-tv.21500/">Deathstroke: Knights and Dragons (2020) 1080p</a>
                """);

        try (var repository = new SqliteCatalogRepository(directory.resolve("test-catalog.db"))) {
            var result = new HtmlCatalogImporter().importFile(source, repository);

            assertEquals(1, result.sourceLinks());
            assertEquals(1, result.importedLinks());
            assertEquals(0, result.skippedLinks());
            assertEquals(1, repository.movies().size());
            assertEquals("Deathstroke: Knights and Dragons (2020)", repository.movies().getFirst().displayName());
        }
    }

    private Path source(String anchors) throws Exception {
        Path source = directory.resolve("movie-inventory.html");
        Files.writeString(source, "<html><body><div class='message-body'><div class='bbWrapper'>"
                + anchors + "</div></div></body></html>");
        return source;
    }
}
