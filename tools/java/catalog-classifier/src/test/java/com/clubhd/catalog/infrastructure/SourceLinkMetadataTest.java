package com.clubhd.catalog.infrastructure;

import com.clubhd.catalog.domain.MovieTitle;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertNull;

class SourceLinkMetadataTest {

    @Test
    void persistsTitleYearQualityDualFlagAndAudioLanguagesPerUrl(@TempDir Path directory) throws Exception {
        String url = "https://club-hd.com/threads/1917-2019-2160p-hdr-bdrip-dual-latino-ingles-subt-esp-belico-drama.20329/";
        String sourceTitle = "1917 (2019) 2160p HDR BDRip Dual Latino-Inglés [Subt. Esp] (Bélico. Drama)";
        try (SqliteCatalogRepository repository = new SqliteCatalogRepository(directory.resolve("catalog.db"))) {
            long movieId = repository.upsertMovie(MovieTitle.parse(sourceTitle).orElseThrow());
            repository.upsertSourceLink(movieId, url, sourceTitle);
            repository.commit();

            var details = repository.sourceLinkMetadata(url).orElseThrow();
            assertEquals("1917", details.title());
            assertEquals(2019, details.releaseYear());
            assertEquals("2160p / 4K", details.quality());
            assertTrue(details.dualAudio());
            assertTrue(details.audioLanguages().isEmpty());
        }
    }

    @Test
    void normalizesAbbreviatedAudioLanguagesAndInterlacedQuality() {
        var details = SqliteCatalogRepository.parseSourceLink(
                "https://club-hd.com/threads/example-2001-1080i-dual-lat-ing-subt-esp.1/",
                "Example (2001) 1080i Dual Lat-Ing [Subt. Esp]");

        assertEquals("1080i", details.quality());
        assertTrue(details.dualAudio());
        assertEquals(List.of("Inglés", "Latino"), details.audioLanguages());
    }

    @Test
    void preservesAtypicalResolutionInsteadOfDroppingTheDeclaredQuality() {
        var details = SqliteCatalogRepository.parseSourceLink(
                "https://club-hd.com/threads/example-2020-2060p-web-dl-latino.1/",
                "Example (2020) 2060p WEB-DL Latino");

        assertEquals("2060p", details.quality());
        assertEquals(List.of("Latino"), details.audioLanguages());
    }

    @Test void separatesExplicitSubtitlesVersionAndEditionFromAudioAndTheMovieTitle() {
        var details = SqliteCatalogRepository.parseSourceLink("https://club-hd.com/example", "Example (2001) IMAX 1080p Latino [Subt. Esp-Ing] Director's Cut");
        assertEquals(List.of("Latino"), details.audioLanguages());
        assertEquals(List.of("Español", "Inglés"), details.subtitleLanguages());
        assertEquals("IMAX", details.version()); assertEquals("Director's Cut", details.edition());
        var ordinary = SqliteCatalogRepository.parseSourceLink("https://club-hd.com/example", "The Uncut Director (2001) 720p Latino [No.Subt]");
        assertTrue(ordinary.subtitleLanguages().isEmpty()); assertNull(ordinary.version()); assertNull(ordinary.edition());
        var bracketYear = SqliteCatalogRepository.parseSourceLink("https://club-hd.com/example", "Example [2001] 720p OpenMatte [Subt. Esp]");
        assertEquals("OpenMatte", bracketYear.version()); assertEquals(List.of("Español"), bracketYear.subtitleLanguages());
    }

    @Test void backfillsOnlyNewColumnsAndKeepsDifferentVariantsOnTheirOwnLinks(@TempDir Path directory) throws Exception {
        Path file = directory.resolve("backfill.db");
        String first = "https://club-hd.com/one", second = "https://club-hd.com/two";
        try (SqliteCatalogRepository repository = new SqliteCatalogRepository(file)) {
            long movieId = repository.upsertMovie(new MovieTitle("Example", "2001", 2001));
            repository.upsertSourceLink(movieId, first, "Example (2001) IMAX 1080p Latino [Subt. Esp] Director's Cut");
            repository.upsertSourceLink(movieId, second, "Example (2001) 720p Castellano [No.Subt] Open Matte Unrated");
            repository.commit();
        }
        List<List<Object>> old;
        try(Connection db=DriverManager.getConnection("jdbc:sqlite:"+file);Statement sql=db.createStatement()) {
            old=legacySourceFields(db);
            sql.execute("UPDATE links SET variant=NULL,method=NULL");
        }
        try(var repository=new SqliteCatalogRepository(file)) {
            assertEquals(2,repository.backfillSourceLinkDetails());repository.commit();
            assertEquals(0,repository.backfillSourceLinkDetails());repository.commit();
            var a=repository.sourceLinkMetadata(first).orElseThrow();var b=repository.sourceLinkMetadata(second).orElseThrow();
            assertEquals("IMAX / Director's Cut",a.edition());assertEquals("Open Matte / Unrated",b.edition());
            assertTrue(a.audioLanguages().isEmpty());assertTrue(a.subtitleLanguages().isEmpty());
            assertTrue(b.audioLanguages().isEmpty());assertTrue(b.subtitleLanguages().isEmpty());
        }
        try(Connection db=DriverManager.getConnection("jdbc:sqlite:"+file);Statement sql=db.createStatement()) {
            assertEquals(old,legacySourceFields(db));
            sql.execute("UPDATE links SET variant='Reviewed variant',method='WEB-DL'");
        }
        try(var repository=new SqliteCatalogRepository(file)) {
            assertEquals(0,repository.backfillSourceLinkDetails());
            assertEquals("Reviewed variant",repository.sourceLinkMetadata(first).orElseThrow().edition());
        }
    }

    @Test void separatesMethodFromResolutionAndTitle() {
        assertEquals("BDRip",SqliteCatalogRepository.methodFromSourceTitle("Example (2000) 1080p BDRip"));
        assertEquals("WEB-DL",SqliteCatalogRepository.methodFromSourceTitle("Example (2000) WEB-DL"));
        assertNull(SqliteCatalogRepository.parseSourceLink("https://club-hd.com/threads/example.1/","Example (2000) WEB-DL").quality());
        assertNull(SqliteCatalogRepository.methodFromSourceTitle("Streaming Wars (2000) 1080p"));
    }

    @Test void preservesTheOldRecordConstructor() {
        var metadata = new SqliteCatalogRepository.SourceLinkMetadata("Example", 2001, "1080p", true, List.of("Latino"));
        assertTrue(metadata.subtitleLanguages().isEmpty()); assertNull(metadata.version()); assertNull(metadata.edition());
    }

    private static List<List<Object>> legacySourceFields(Connection db) throws Exception {
        List<List<Object>> values = new ArrayList<>();
        try (Statement sql = db.createStatement(); ResultSet rows = sql.executeQuery("SELECT source_link_id,parsed_title,release_year,quality,dual_audio FROM source_link_metadata ORDER BY source_link_id")) {
            while (rows.next()) { List<Object> row = new ArrayList<>(); for (int i=1;i<=5;i++) row.add(rows.getObject(i)); values.add(row); }
        }
        return values;
    }
}
