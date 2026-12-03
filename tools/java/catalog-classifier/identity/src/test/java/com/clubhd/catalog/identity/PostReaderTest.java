package com.clubhd.catalog.identity;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class PostReaderTest {
    private final PostReader reader = new PostReader(null);

    @Test void distinguishesDaddioHeaderYearFromTheFilmYearAndRetainsItsExplicitId() {
        var post = reader.parse("https://club-hd.com/threads/daddio.37800/", """
                <h1 class="p-title-value">Daddio (2026) 1080p AMZN WEB-DL Latino (Drama)</h1>
                <article class="message message-threadStarter"><div class="message-body"><div class="bbWrapper">
                <b>Título original:</b> Daddio<br><b>Año:</b> 2023<br>
                <b>Dirección:</b> Christy Hall<br><b>Reparto:</b> Dakota Johnson, Sean Penn<br>
                <b>Género:</b> Drama<br><b>Sinopsis:</b> Un viaje en taxi.
                <a href="https://www.imdb.com/title/tt7461686/">IMDb</a>
                </div></div></article>
                """, "snapshot.json");
        assertNull(post.error());
        assertEquals(Set.of("tt7461686"), post.imdbIds());
        assertEquals(List.of(2023, 2026), post.years());
        assertEquals(List.of("Christy Hall"), post.directors());
        assertEquals(List.of("Dakota Johnson", "Sean Penn"), post.actors());
        assertTrue(post.facts().stream().anyMatch(f -> f.field().equals("body_year") && f.value().equals("2023")));
        assertTrue(post.facts().stream().anyMatch(f -> f.field().equals("header_year") && f.value().equals("2026")));
        assertTrue(post.facts().stream().allMatch(f -> f.path() != null && !f.path().isBlank()));
    }

    @Test void extractsBeterangAliasesAndIgnoresQuotesSignaturesAndReplies() {
        var post = reader.parse("https://club-hd.com/threads/veteran.123/", """
                <h1>Beterang (Veteran) (2015) 1080p</h1>
                <article class="message message-threadStarter"><div class="message-body"><div class="bbWrapper">
                Título original<br>Beterang<br>Año<br>2015<br>Dirección<br>Ryoo Seung-wan<br>
                Reparto<br>Hwang Jung-min, Yoo Ah-in<br>Género<br>Acción<br>
                <a href="https://www.imdb.com/title/tt4768764/?ref_=x">IMDb</a>
                <a href="https://www.themoviedb.org/movie/346646-veteran">TMDB</a>
                <blockquote><a href="https://www.imdb.com/title/tt9999999/">quoted</a>Año: 2029</blockquote>
                <div class="message-signature"><a href="https://www.imdb.com/title/tt8888888/">signature</a></div>
                </div></div></article>
                <article class="message"><div class="message-body"><div class="bbWrapper">
                <a href="https://www.imdb.com/title/tt7777777/">reply</a>Año: 2027
                </div></div></article>
                """, "snapshot.json");
        assertEquals(Set.of("tt4768764"), post.imdbIds());
        assertEquals(Set.of(346646), post.tmdbIds());
        assertTrue(post.aliases().containsAll(List.of("Beterang (Veteran)", "Beterang", "Veteran")));
        assertEquals(List.of(2015), post.years());
        assertEquals(List.of("Ryoo Seung-wan"), post.directors());
        assertEquals(List.of("Hwang Jung-min", "Yoo Ah-in"), post.actors());
    }

    @Test void doesNotTreatPersonnelIdsOrImpostorDomainsAsMovieIds() {
        var post = reader.parse("https://club-hd.com/threads/test/", """
                <h1>Example (2020)</h1><article class="message-threadStarter"><div class="message-body"><div class="bbWrapper">
                <a href="https://www.imdb.com/name/nm0000001/">Person</a>
                <a href="https://imdb.com.evil.example/title/tt0000001/">Impostor</a>
                <a href="https://evilimdb.com/title/tt0000002/">Impostor</a>
                <a href="https://www.themoviedb.org/person/99">Person</a>
                <a href="https://www.themoviedb.org/tv/42-test">TV</a>
                <a href="https://www.imdb.com/es-es/title/tt12345678/">Localized IMDb</a>
                </div></div></article>
                """, "snapshot.json");
        assertEquals(Set.of("tt12345678"), post.imdbIds());
        assertTrue(post.tmdbIds().isEmpty());
        assertTrue(post.facts().stream().anyMatch(f -> f.field().equals("tmdb_tv_id") && f.value().equals("42")));
    }

    @Test void refusesToReadTheWholePageWhenTheMainPostCannotBeLocated() {
        var post = reader.parse("https://club-hd.com/threads/test/", """
                <h1>Missing</h1><main>Año: 2020<a href="https://www.imdb.com/title/tt0000001/">Link</a></main>
                """, "snapshot.json");
        assertEquals("PARSE_NO_MAIN_POST", post.error());
        assertTrue(post.imdbIds().isEmpty());
        assertTrue(post.facts().isEmpty());
    }

    @Test void neverFallsThroughToAReplyIfTheFirstArticleHasNoPostBody() {
        var post = reader.parse("https://club-hd.com/threads/test/", """
                <article class="message">Deleted starter</article>
                <article class="message"><div class="message-body"><a href="https://www.imdb.com/title/tt0000001/">Reply</a></div></article>
                """, "snapshot.json");
        assertEquals("PARSE_NO_MAIN_POST", post.error());
        assertTrue(post.imdbIds().isEmpty());
    }

    @Test void recognizesCollectionsAndTvFromSourceDeclarations() {
        var collection = reader.parse("https://club-hd.com/threads/test/", "<h1>007 James Bond - Colección (1962-2021)</h1>" + starter("Género: Acción"), "s");
        assertEquals("COLLECTION", collection.contentType());
        var tv = reader.parse("https://club-hd.com/threads/test/", "<h1>Ballard: Season 1 (2025)</h1>" + starter("Género: Thriller"), "s");
        assertEquals("TV", tv.contentType());
        var movie = reader.parse("https://club-hd.com/threads/test/", "<h1>Example (2020)</h1>" + starter("Formato: 1080p Blu-ray"), "s");
        assertEquals("UNKNOWN", movie.contentType());
    }

    @Test void supportsInlineBoldLabelsWithoutColonAndKeepsAdjacentTextOutOfYear() {
        var post = reader.parse("https://club-hd.com/threads/test/", """
                <h1>Sample (2024)</h1><article class="message-threadStarter"><div class="message-body">
                <b>Título original</b> Sample<br><b>Año</b> 2023<br>
                Publicado en el foro en 2026<br><b>Dirección</b> Director Example<br>
                <b>Reparto</b> Actor One, Actor Two<br><b>Sinopsis</b> Story
                </div></article>
                """, "s");
        assertEquals(List.of(2023, 2024), post.years());
        assertEquals(List.of("Director Example"), post.directors());
        assertEquals(List.of("Actor One", "Actor Two"), post.actors());
        assertTrue(post.aliases().contains("Sample"));
    }

    @Test void prioritizesThreadHeadingOverPromotionalH1AndDoesNotReadMediaInfoAsTitles() {
        var post = reader.parse("https://club-hd.com/threads/boxer/", """
                <div class="notices"><h1>PROMO MEMBRESÍA VIP 25% EXTRA</h1></div>
                <h1 class="p-title-value">Bokser (Boxer) (2024) 1080p NF WEB-DL Latino</h1>
                <article class="message message-threadStarter"><div class="message-body"><div class="bbWrapper">
                <img src="https://example.com/Boxer.png" alt="Boxer.png">
                Sinopsis<br>Una joven promesa del boxeo.<br>MEDIAINFO
                <pre><code>Título : AC3 2.0
                Año : 2001
                Formato : Matroska</code></pre>
                </div></div></article>
                """, "s");
        assertEquals(List.of(2024), post.years());
        assertEquals(List.of("Bokser (Boxer)", "Bokser", "Boxer"), post.aliases());
        assertTrue(post.directors().isEmpty());
        assertTrue(post.actors().isEmpty());
        assertTrue(post.facts().stream().noneMatch(f -> f.value().contains("PROMO") || f.value().contains("AC3")));
        assertTrue(post.facts().stream().anyMatch(f -> f.field().equals("header_title") && f.value().startsWith("Bokser")));
    }

    @Test void doesNotUseAdvertisementAsFallbackHeading() {
        var post = reader.parse("https://club-hd.com/threads/test/", """
                <div class="notices"><h1>PROMO</h1></div><h1>Movie (2020)</h1>
                <article class="message-threadStarter"><div class="message-body">Año: 2020</div></article>
                """, "s");
        assertEquals(List.of("Movie"), post.aliases());
        assertEquals(List.of(2020), post.years());
    }

    @Test void acceptsXenforoFirstPostPositionButNotAReplyOnlyPage() {
        String post = """
                <article class="message" data-content="post-123"><header class="message-attribution-opposite">
                <a href="/threads/test/post-123">#1</a></header><div class="message-body">Año: 2020</div></article>
                """;
        assertNull(reader.parse("https://club-hd.com/threads/test/", post, "s").error());
        assertEquals("PARSE_NO_MAIN_POST", reader.parse("https://club-hd.com/threads/test/", post.replace("#1", "#21"), "s").error());
        assertEquals("PARSE_NO_MAIN_POST", reader.parse("https://club-hd.com/threads/test/", "<div class='message-body'>Año: 2020</div>", "s").error());
    }

    @Test void rejectsLaterUrlCanonicalAndCurrentPaginationEvenWithApparentStarter() {
        String html = starter("Año: 2020");
        for (String suffix : List.of("page-2", "?page=2", "?_page=2")) {
            assertEquals("PARSE_NO_MAIN_POST", reader.parse("https://club-hd.com/threads/test/" + suffix, html, "s").error());
        }
        assertEquals("PARSE_NO_MAIN_POST", reader.parse("https://club-hd.com/threads/test/", "<link rel='canonical' href='https://club-hd.com/threads/test/page-3'>" + html, "s").error());
        assertEquals("PARSE_NO_MAIN_POST", reader.parse("https://club-hd.com/threads/test/", "<li class='pageNav-page--current'>2</li>" + html, "s").error());
    }

    @Test void doesNotMistakeMovieTitlesContainingPackOrCollectionForMultiFilmEntries() {
        for (String title : List.of("The Pack", "The Collection")) {
            var post = reader.parse("https://club-hd.com/threads/test/", "<h1>" + title + " (2015)</h1>" + starter("Tipo: Película<br>Género: Terror"), "s");
            assertEquals("MOVIE", post.contentType());
        }
        var explicitCollection = reader.parse("https://club-hd.com/threads/test/", "<h1>Example (2020)</h1>" + starter("Tipo: Colección de películas"), "s");
        assertEquals("COLLECTION", explicitCollection.contentType());
        var completeCollection = reader.parse("https://club-hd.com/threads/test/", "<h1>InuYasha The Movie: The Complete Collection (2013)</h1>"
                + starter("Género: Animación"), "s");
        assertEquals("COLLECTION", completeCollection.contentType());
    }

    @Test void doesNotParseFreeTextMediaInfoTitlesAfterTheFilmSynopsis() {
        var post = reader.parse("https://club-hd.com/threads/test/", "<h1>The Villainess (2017)</h1>" + starter("""
                Título original: The Villainess<br>Año: 2017<br>Director: Jung Byung-Gil<br>
                Reparto: Kim Ok-Bin, Shin Ha-Kyun<br>Productora: Next Entertainment World<br>
                Sinopsis: An assassin starts a new life.<br>
                General<br>Formato: Matroska<br>Título: The Villainess (2017) 1080p<br>
                Audio #1<br>Título: AC3 2.0<br>Audio #2<br>Título: DTS<br>
                Texto #1<br>Título: Subtitulos_Completos<br>Año: 2029<br>
                <a href="https://www.imdb.com/title/tt6777338/">IMDb after synopsis</a>
                """), "s");
        assertEquals(List.of("The Villainess"), post.aliases());
        assertEquals(List.of(2017), post.years());
        assertEquals(List.of("Kim Ok-Bin", "Shin Ha-Kyun"), post.actors());
        assertEquals(Set.of("tt6777338"), post.imdbIds());
        assertTrue(post.facts().stream().noneMatch(f -> f.value().contains("AC3") || f.value().contains("DTS")));
    }

    @Test void delimitsCompaniesFromCastAndPreservesTheirLiteralValues() {
        var post = reader.parse("https://club-hd.com/threads/test/", "<h1>Daddio (2026)</h1>" + starter("""
                Título original: Daddio<br>Año: 2023<br>Dirección: Christy Hall<br>
                Reparto: Dakota Johnson, Sean Penn, Art Film<br>
                Compañías: Rhea Films, TeaTime Pictures, Projected Picture Works, Creative Artists Agency.<br>
                Distribuidora: Sony Pictures Classics<br>Género: Drama<br>
                Spoiler: MediaInfo<br>Título: AC3 2.0<br>Año: 2026
                """), "s");
        assertEquals(List.of("Dakota Johnson", "Sean Penn", "Art Film"), post.actors());
        assertTrue(post.facts().stream().anyMatch(f -> f.field().equals("production_companies_text")
                && f.value().equals("Rhea Films, TeaTime Pictures, Projected Picture Works, Creative Artists Agency.")));
        assertTrue(post.facts().stream().anyMatch(f -> f.field().equals("production_companies_text") && f.value().equals("Sony Pictures Classics")));
        assertEquals(List.of("Daddio"), post.aliases());
        assertEquals(List.of(2023, 2026), post.years());
    }

    @Test void recognizesAnAnimationCastPlaceholderWithoutInventingAnActor() {
        for (String placeholder : List.of("Animation", "Animación")) {
            var post = reader.parse("https://club-hd.com/threads/test/", "<h1>Ponyo (2008)</h1>" + starter(
                    "Título original: Gake no Ue no Ponyo<br>Año: 2008<br>Dirección: Hayao Miyazaki<br>"
                            + "Fotografía: Animation<br>Reparto: " + placeholder + "<br>Productora: Studio Ghibli<br>Género: Animación"), "s");
            assertTrue(post.actors().isEmpty());
            assertEquals(List.of("Hayao Miyazaki"), post.directors());
            assertTrue(post.facts().stream().anyMatch(f -> f.field().equals("cast_type_indicator") && f.value().equals(placeholder)));
        }
    }

    @Test void delimitsAlternateProductionLabelsWithoutFilteringActorNamesByCompanyWords() {
        for (String label : List.of("Compañía", "Producción", "Companies", "Production companies")) {
            var post = reader.parse("https://club-hd.com/threads/test/", "<h1>Sample (2020)</h1>" + starter(
                    "Reparto: Art Film, Actor Two<br>" + label + ": Penguin Empire, Campfire Studios<br>Género: Drama"), "s");
            assertEquals(List.of("Art Film", "Actor Two"), post.actors());
            assertTrue(post.facts().stream().anyMatch(f -> f.field().equals("production_companies_text") && f.value().equals("Penguin Empire, Campfire Studios")));
        }
    }

    @Test void retainsLiteralDirectorFieldWithoutJoiningCommaSeparatedNames() {
        for (String literal : List.of("Cyprian, T. Olencki", "Jay Oliva, Frank Paur")) {
            var post = reader.parse("https://club-hd.com/threads/test/", "<h1>Sample (2020)</h1>" + starter(
                    "Título original: Sample<br>Dirección: " + literal + "<br>Reparto: Actor One, Actor Two"), "s");
            assertEquals(List.of(literal.split(", ")), post.directors());
            var fact = post.facts().stream().filter(f -> f.field().equals("director_text")).findFirst().orElseThrow();
            assertEquals(literal, fact.value());
            assertTrue(fact.path().contains("label[Dirección]"));
        }
    }

    @Test void doesNotClassifyAnEvangelionMovieByATvReferenceInItsSynopsis() {
        var post = reader.parse("https://club-hd.com/threads/test/", "<h1>Evangelion 1.11 You Are (Not) Alone (2007)</h1>" + starter("""
                Título original: Evangelion Shin Gekijôban: Jo<br>Año: 2007<br>Dirección: Hideaki Anno<br>
                Género: Animación. Ciencia ficción. Drama. Acción | Remake. Robots<br><br>
                <img src="https://example.com/SINOPSIS.PNG" alt="SINOPSIS.PNG"><br>
                Un proyecto que se inició en 1995 como serie de televisión regresa a la gran pantalla.
                """), "s");
        assertEquals("UNKNOWN", post.contentType());
        assertEquals("Animación. Ciencia ficción. Drama. Acción | Remake. Robots", post.facts().stream()
                .filter(f -> f.field().equals("content_type_declared")).findFirst().orElseThrow().value());
        assertEquals("Animación. Ciencia ficción. Drama. Acción | Remake. Robots", post.facts().stream()
                .filter(f -> f.field().equals("genre_text")).findFirst().orElseThrow().value());
    }

    @Test void doesNotTreatAnIndividualTrilogyEntryAsACollectionBecauseOfItsSynopsis() {
        var post = reader.parse("https://club-hd.com/threads/test/", "<h1>Sympathy For Lady Vengeance (2005)</h1>" + starter("""
                Título original: Chinjeolhan geumjassi<br>Año: 2005<br>Dirección: Park Chan-wook<br>
                Género: Thriller | Amistad. Drama carcelario. Crimen.<br><br>
                <img src="https://example.com/SINOPSIS.PNG" alt="SINOPSIS.PNG"><br>
                Última parte de la trilogía de la venganza, tras dos películas anteriores.
                """), "s");
        assertEquals("UNKNOWN", post.contentType());
        assertEquals("Thriller | Amistad. Drama carcelario. Crimen.", post.facts().stream()
                .filter(f -> f.field().equals("genre_text")).findFirst().orElseThrow().value());
        assertTrue(post.facts().stream().filter(f -> f.field().equals("content_type_declared")).noneMatch(f -> f.value().contains("trilogía")));
    }

    @Test void neverUsesAReleaseYearAsASeasonNumber() {
        var movie = reader.parse("https://club-hd.com/threads/test/", "<h1>Hurricane Season (2009) 1080p</h1>" + starter("Género: Drama. Deporte"), "s");
        assertEquals("UNKNOWN", movie.contentType());
        var season = reader.parse("https://club-hd.com/threads/test/", "<h1>Example: Season 12 (2009)</h1>" + starter("Género: Drama"), "s");
        assertEquals("TV", season.contentType());
        var completeFirst = reader.parse("https://club-hd.com/threads/test/", "<h1>The Witcher: A Look Inside the Episodes: The Complete First Season (2020)</h1>" + starter("Género: Documental"), "s");
        assertEquals("TV", completeFirst.contentType());
        var onlineSeries = reader.parse("https://club-hd.com/threads/test/", "<h1>Halo 4: Forward Unto Dawn (2012)</h1>" + starter("Género: Ciencia ficción. Acción | Videojuego. Serie Online"), "s");
        assertEquals("TV", onlineSeries.contentType());
    }

    @Test void retainsAConflictingCinemaEditionDeclarationWithoutChoosingMovieOrTv() {
        var post = reader.parse("https://club-hd.com/threads/test/", "<h1>Salem's Lot: The Movie (1979)</h1>" + starter("""
                Título original: Salem's Lot: The Movie<br>Año: 1979<br>Dirección: Tobe Hooper<br>
                Género: Terror. Intriga | Vampiros. Miniserie de TV<br><br>
                Adaptación para el cine (183 minutos) de la Miniserie Salem's Lot.
                """), "s");
        assertEquals("CONFLICT", post.contentType());
        assertTrue(post.facts().stream().anyMatch(f -> f.field().equals("type_conflict")));
        assertTrue(post.facts().stream().anyMatch(f -> f.field().equals("cinema_edition_text") && f.value().startsWith("Adaptación para el cine")));
        var television = reader.parse("https://club-hd.com/threads/test/", "<h1>A Television Show (2020)</h1>" + starter("""
                Género: Miniserie de TV<br><br>Un cineasta crea una adaptación para el cine dentro de la historia.
                """), "s");
        assertEquals("TV", television.contentType());
    }

    @Test void treatsOnlyEntireGenericDocumentaryCastFieldsAsIndicators() {
        for (String placeholder : List.of("Documental", "Documentary")) {
            var post = reader.parse("https://club-hd.com/threads/test/", "<h1>Documentary Film (2020)</h1>" + starter(
                    "Reparto: " + placeholder + "<br>Género: Documental"), "s");
            assertTrue(post.actors().isEmpty());
            assertTrue(post.facts().stream().anyMatch(f -> f.field().equals("cast_type_indicator") && f.value().equals(placeholder)));
        }
        var mixed = reader.parse("https://club-hd.com/threads/test/", "<h1>Example (2020)</h1>" + starter("Reparto: Documentary, Actor Two<br>Género: Drama"), "s");
        assertEquals(List.of("Documentary", "Actor Two"), mixed.actors());
    }

    @Test void retainsRawTitleEditionAndTheRulesBehindQueryHypotheses() {
        var post = reader.parse("https://club-hd.com/threads/test/",
                "<h1>How to Train Your Dragon 4K (2025) 1080p WEB-DL</h1>" + starter("""
                Título original: How to Train Your Dragon 4K<br>Año: 2025<br>
                Sinopsis: Un relato.
                """), "s");
        assertTrue(post.aliases().containsAll(List.of("How to Train Your Dragon 4K", "How to Train Your Dragon")));
        assertTrue(post.facts().stream().anyMatch(f -> f.field().equals("original_title")
                && f.value().equals("How to Train Your Dragon 4K")));
        assertTrue(post.facts().stream().anyMatch(f -> f.field().equals("source_edition_text") && f.value().equals("4K")));
        assertTrue(post.facts().stream().anyMatch(f -> f.field().equals("title_candidate_rule")
                && f.value().contains("REMOVE_TRAILING_TECHNICAL_TAGS")));
        assertTrue(post.facts().stream().filter(f -> f.field().equals("title_candidate_hypothesis"))
                .allMatch(f -> f.path().contains("REMOVE_TRAILING_TECHNICAL_TAGS")));
        assertTrue(post.directors().isEmpty());
        assertTrue(post.actors().isEmpty());
    }

    @Test void synopsisImageBannerEndsMetadataWithoutTranscribingTheImage() {
        var post = reader.parse("https://club-hd.com/threads/test/", "<h1>3 Metros sobre el cielo (2010)</h1>" + starter("""
                <img src="https://example.org/poster.jpg" alt="poster.jpg">
                <img src="https://example.org/s16000/3_-_sinopsis.png" alt="3_-_sinopsis.png">
                Una historia cuyo personaje escribe Dirección: A Fictional Name<br>Reparto: Invented One, Invented Two<br>
                MEDIAINFO<br>Title: Castellano<br>Encoded date: 2021<br>Director: Encoding Name
                """), "s");
        assertTrue(post.directors().isEmpty());
        assertTrue(post.actors().isEmpty());
        assertEquals(List.of(2010), post.years());
        assertFalse(post.facts().stream().anyMatch(f -> f.field().equals("body_year")));
        assertFalse(post.aliases().contains("Castellano"));
    }

    @Test void posterAndSynopsisOnlyHtmlDoesNotInventMissingCreditsOrReadImageFilenames() {
        var post = reader.parse("https://club-hd.com/threads/test/", "<h1>Balle Perdue [Lost Bullet] (2020)</h1>" + starter("""
                <img src="https://example.org/Lost%20Bullet.png" alt="Director: Unobserved Name">
                Sinopsis<br>Un delincuente trata de defender su inocencia.<br>
                MEDIAINFO<br><code>Title: Latino<br>Encoded date: 2022</code>
                """), "s");
        assertTrue(post.directors().isEmpty());
        assertTrue(post.actors().isEmpty());
        assertTrue(post.imdbIds().isEmpty());
        assertEquals(List.of(2020), post.years());
        assertTrue(post.aliases().containsAll(List.of("Balle Perdue", "Lost Bullet")));
    }

    private static String starter(String body) {
        return "<article class='message message-threadStarter'><div class='message-body'>" + body + "</div></article>";
    }
}
