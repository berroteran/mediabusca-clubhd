package com.clubhd.catalog.service;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class SourcePostIdentityReaderTest {
    private static final String URL = "https://club-hd.com/threads/a-movie.77/";

    @Test
    void extractsOnlyFirstPostProviderIdsIgnoringQuotesRepliesAndSignatures() throws Exception {
        String html = """
                <html><head><link rel='canonical' href='https://club-hd.com/threads/a-movie.77/'></head><body>
                <nav><a href='https://imdb.com/title/tt9999991/'>navigation</a></nav><h1 class='p-title-value'>A Movie (2020) 1080p</h1>
                <article class='message message--post' data-position='0' data-content='post-101'><div class='message-body'><div class='bbWrapper'>
                <a href='https://www.imdb.com/title/tt1234567/'>IMDb</a><a href='https://www.themoviedb.org/movie/555-a-movie'>TMDB</a>
                <blockquote><a href='https://imdb.com/title/tt9999992/'>quote</a></blockquote>
                <div class='bbCodeBlock--quote'>IMDb: tt9999993</div><div class='related'>IMDb: tt9999994</div>
                <div class='signature'>IMDb: tt9999995</div><script>IMDb: tt9999996</script>
                </div></div></article>
                <article class='message message--post' data-position='1'><div class='message-body'><div class='bbWrapper'>IMDb: tt9999997</div></div></article>
                </body></html>
                """;
        JsonNode parsed = SourcePostIdentityReader.parse(URL, html);
        assertEquals("PARSED", parsed.path("status").asText());
        assertEquals("[\"tt1234567\"]", parsed.path("imdbIds").toString());
        assertEquals("[555]", parsed.path("tmdbIds").toString());
        assertEquals("A Movie", parsed.path("title").asText());
        assertEquals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(html.getBytes(StandardCharsets.UTF_8))), parsed.path("bodySha256").asText());
    }

    @Test
    void acceptsLabelledPlaintextAndVisibleOfficialUrlsButNotBareIdsOrLookalikeHosts() {
        JsonNode parsed = SourcePostIdentityReader.parse(URL, page("""
                <p>IMDb: tt1234567</p><p>https://www.imdb.com/title/tt2345678/</p>
                <p>Unlabelled number tt9999991</p><a href='https://imdb.com.evil.example/title/tt9999992/'>untrusted</a>
                <p>https://themoviedb.org/movie/444-example</p><a href='https://themoviedb.org/tv/777-example'>series</a>
                """));
        assertEquals(2, parsed.path("imdbIds").size());
        assertEquals(Set.of("tt1234567", "tt2345678"), Set.of(parsed.path("imdbIds").get(0).asText(), parsed.path("imdbIds").get(1).asText()));
        assertEquals("[444]", parsed.path("tmdbIds").toString());
        assertEquals("[777]", parsed.path("tmdbTvIds").toString());
    }

    @Test
    void neverFallsBackToWholePageWhenTheFirstPostIsUnavailable() {
        JsonNode absent = SourcePostIdentityReader.parse(URL, "<html><body>IMDb: tt1234567</body></html>");
        assertEquals("PARSE_NO_MAIN_POST", absent.path("status").asText());
        assertTrue(absent.path("imdbIds").isEmpty());
        JsonNode login = SourcePostIdentityReader.parse(URL, "<form action='/login/login'>IMDb: tt1234567</form>");
        assertEquals("LOGIN_REQUIRED", login.path("status").asText());
        assertTrue(login.path("imdbIds").isEmpty());
        JsonNode replyOnly = SourcePostIdentityReader.parse(URL, "<article class='message--post' data-position='1'><div class='message-body'><div class='bbWrapper'>IMDb: tt1234567</div></div></article>");
        assertEquals("PARSE_NO_MAIN_POST", replyOnly.path("status").asText());
    }

    @Test
    void extractsStructuredAliasesPeopleYearAndBibliographicDurationBeforeMediaInfo() {
        JsonNode parsed = SourcePostIdentityReader.parse(URL, page("""
                <p><strong>Título original</strong> The Original</p>
                <p>Otros títulos: First Alias / Second Alias</p><p>Año: 2022</p>
                <p>Dirección: José Pérez</p><p>Reparto: Amy Actor como Hero, Bob Actor</p>
                <p>Duración: 95 min.</p><p>Sinopsis: A complete independently described narrative about two people.</p>
                <p>MediaInfo</p><pre>Duration : 1 h 39 min\nEncoded date : 2025-01-01\nIMDb: tt9999999</pre>
                """));
        assertEquals("The Original", parsed.path("title").asText());
        assertEquals("[\"The Original\",\"First Alias\",\"Second Alias\"]", parsed.path("aliases").toString());
        assertEquals("[2022]", parsed.path("years").toString());
        assertEquals("[\"José Pérez\"]", parsed.path("directors").toString());
        assertEquals("[\"Amy Actor\",\"Bob Actor\"]", parsed.path("actors").toString());
        assertEquals(95, parsed.path("runtimeMinutes").asInt());
        assertEquals("BIBLIOGRAPHIC", parsed.path("runtimeSource").asText());
        assertTrue(parsed.path("narrative").asText().startsWith("A complete independently"));
        assertTrue(parsed.path("imdbIds").isEmpty());
    }

    @Test
    void usesMediaInfoOnlyWhenThereIsNoBibliographicDuration() {
        JsonNode parsed = SourcePostIdentityReader.parse(URL, page("<pre>General\nDuration : 1h 32mn\nIMDb: tt9999999</pre>"));
        assertEquals(92, parsed.path("runtimeMinutes").asInt());
        assertEquals("MEDIAINFO", parsed.path("runtimeSource").asText());
        assertTrue(parsed.path("imdbIds").isEmpty());
    }

    @Test
    void rejectsLaterPagesDifferentCanonicalThreadsAndUnapprovedHosts() {
        assertEquals("INVALID_SOURCE_URL", SourcePostIdentityReader.parse(URL + "page-2", page("IMDb: tt1234567")).path("status").asText());
        assertEquals("INVALID_SOURCE_URL", SourcePostIdentityReader.parse(URL + "?page=2", page("IMDb: tt1234567")).path("status").asText());
        assertEquals("INVALID_SOURCE_URL", SourcePostIdentityReader.parse("https://club-hd.com.evil.example/threads/a-movie.77/", page("IMDb: tt1234567")).path("status").asText());
        assertEquals("PARSE_NO_MAIN_POST", SourcePostIdentityReader.parse(URL,
                "<link rel='canonical' href='https://club-hd.com/threads/different.88/'>" + page("IMDb: tt1234567")).path("status").asText());
        assertEquals("PARSE_NO_MAIN_POST", SourcePostIdentityReader.parse(URL,
                "<span aria-current='page'>2</span>" + page("IMDb: tt1234567")).path("status").asText());
    }

    @Test
    void requiresAnActualFirstPostMarkerAndTheBodyWrapper() {
        String numbered = "<article class='message--post' data-content='post-501'><div class='message-attribution-opposite'><a href='#post-501'>#1</a></div><div class='message-body'><div class='bbWrapper'>IMDb: tt1234567</div></div></article>";
        assertEquals("PARSED", SourcePostIdentityReader.parse(URL, numbered).path("status").asText());
        assertEquals("PARSE_NO_MAIN_POST", SourcePostIdentityReader.parse(URL, numbered.replace("#post-501", "#post-999")).path("status").asText());
        assertEquals("PARSE_NO_MAIN_POST", SourcePostIdentityReader.parse(URL,
                "<article class='message--post' data-position='0'><div class='message-body'>IMDb: tt1234567</div></article>").path("status").asText());
    }

    private static String page(String body) {
        return "<article class='message message--post' data-position='0' data-content='post-101'><div class='message-body'><div class='bbWrapper'>"
                + body + "</div></div></article>";
    }
}
