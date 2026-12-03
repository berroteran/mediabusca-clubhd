package com.clubhd.catalog.service;

import com.clubhd.catalog.infrastructure.SqliteCatalogRepository;

import java.io.IOException;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public final class RuleClassifier {
    private static final Set<String> ASIAN_COUNTRIES = Set.of("AF", "AM", "AZ", "BH", "BD", "BT", "BN", "KH", "CN", "GE", "HK", "IN", "ID", "IR", "IQ", "IL", "JP", "JO", "KZ", "KW", "KG", "LA", "LB", "MO", "MY", "MV", "MN", "MM", "NP", "KP", "OM", "PK", "PS", "PH", "QA", "SA", "SG", "KR", "LK", "SY", "TW", "TJ", "TH", "TL", "TR", "TM", "AE", "UZ", "VN", "YE");
    private static final Set<String> LATIN_AMERICAN_COUNTRIES = Set.of("AR", "BO", "BR", "CL", "CO", "CR", "CU", "DO", "EC", "SV", "GT", "HN", "MX", "NI", "PA", "PY", "PE", "PR", "UY", "VE");
    private static final Set<String> LATIN_AMERICAN_LANGUAGES = Set.of("es", "pt", "ay", "gn", "nah", "qu");
    private static final Set<String> EUROPEAN_COUNTRIES = Set.of("AL", "AD", "AT", "BE", "BA", "BG", "HR", "CZ", "DK", "EE", "FI", "FR", "DE", "GR", "HU", "IS", "IE", "IT", "LV", "LI", "LT", "LU", "MT", "MD", "MC", "ME", "NL", "MK", "NO", "PL", "PT", "RO", "SM", "RS", "SK", "SI", "ES", "SE", "CH", "UA", "GB", "VA");
    public int classify(SqliteCatalogRepository repository) throws SQLException, IOException {
        int korean = repository.findOrCreateCategory("PELICULAS_COREANAS", "Películas coreanas", 110);
        int asian = repository.findOrCreateCategory("PELICULAS_ASIATICAS", "Películas asiáticas", 111);
        int anime = repository.findOrCreateCategory("ANIME", "Anime", 112);
        int disney = repository.findOrCreateCategory("DISNEY", "Disney", 113);
        int imdbHigh = repository.findOrCreateCategory("IMDB_7_5", "IMDb >= 7.5", 114);
        int imdbLow = repository.findOrCreateCategory("IMDB_2", "IMDb < 2", 115);
        int latin = repository.ensureCategory("PELICULAS_LATINAS", "Cine latinoamericano", 116);
        int european = repository.findOrCreateCategory("PELICULAS_EUROPEAS", "Películas europeas", 117);
        int usaAnimation = repository.findOrCreateCategory("ANIMADAS_DE_ESTADOS_UNIDOS", "Animadas de Estados Unidos", 118);
        int dc = repository.findOrCreateCategory("DC", "DC", 119);
        int marvel = repository.findOrCreateCategory("MARVEL", "Marvel", 120);
        int comics = repository.findOrCreateCategory("BASADAS_EN_COMICS", "Basadas en cómics", 121);
        int directorsCut = repository.findOrCreateCategory("DIRECTORS_CUT", "Director's Cut", 122);
        int latinCoProductions = repository.ensureCategory("COPRODUCCIONES_LATINOAMERICANAS", "Coproducciones latinoamericanas", 123);
        int tmdbHigh = repository.ensureCategory("TMDB_7_5", "TMDb >= 7.5", 124);
        int concerts = repository.ensureCategory("CONCIERTOS_MUSICALES", "Conciertos musicales", 125);
        repository.deleteRuleAssignments();
        int assignments = 0;
        for (SqliteCatalogRepository.MetadataMovie movie : repository.metadataMovies()) {
            Set<String> countries = Set.copyOf(movie.countries());
            String companies = String.join(" ", movie.companies()).toLowerCase(Locale.ROOT);
            String genres = String.join(" ", movie.genres()).toLowerCase(Locale.ROOT);
            String keywords = String.join(" ", movie.keywords()).toLowerCase(Locale.ROOT);
            boolean onlyAsianCountries = !countries.isEmpty() && countries.stream().allMatch(ASIAN_COUNTRIES::contains);
            boolean onlyEuropeanCountries = !countries.isEmpty() && countries.stream().allMatch(EUROPEAN_COUNTRIES::contains);
            if (onlyAsianCountries && countries.contains("KR") && "ko".equalsIgnoreCase(movie.originalLanguage())) {
                repository.assign(movie.id(), korean, "RULE", "geographic-identity-v2", "Korean original language and Asian production countries", 1.0); assignments++;
            }
            if (onlyAsianCountries) { repository.assign(movie.id(), asian, "RULE", "geographic-identity-v2", "Asian production countries only", 1.0); assignments++; }
            boolean hasLatinAmericanCountry = countries.stream().anyMatch(LATIN_AMERICAN_COUNTRIES::contains);
            boolean onlyLatinAmericanCountries = !countries.isEmpty() && countries.stream().allMatch(LATIN_AMERICAN_COUNTRIES::contains);
            boolean hasNonLatinAmericanCoProducer = countries.stream().anyMatch(country -> !LATIN_AMERICAN_COUNTRIES.contains(country));
            boolean hasLatinAmericanOriginalLanguage = LATIN_AMERICAN_LANGUAGES.contains(movie.originalLanguage().toLowerCase(Locale.ROOT));
            if (onlyLatinAmericanCountries && hasLatinAmericanOriginalLanguage) {
                repository.assign(movie.id(), latin, "RULE", "latin-identity-v2", "Latin American production countries and original language", 1.0);
                assignments++;
            }
            if (hasLatinAmericanCountry && hasNonLatinAmericanCoProducer) {
                repository.assign(movie.id(), latinCoProductions, "RULE", "latin-coproduction-v1", "Latin American and non-Latin American production countries", 1.0);
                assignments++;
            }
            if (onlyEuropeanCountries) { repository.assign(movie.id(), european, "RULE", "geographic-identity-v2", "European production countries only", 1.0); assignments++; }
            if ("ja".equalsIgnoreCase(movie.originalLanguage()) && genres.contains("animation")) { repository.assign(movie.id(), anime, "RULE", "anime-v1", "language=ja and genre=Animation", 0.9); assignments++; }
            if (companies.contains("walt disney") || companies.contains("pixar")) { repository.assign(movie.id(), disney, "RULE", "companies-v1", "Disney/Pixar company", 0.95); assignments++; }
            if (countries.contains("US") && genres.contains("animation")) { repository.assign(movie.id(), usaAnimation, "RULE", "countries-genres-v1", "country=US and genre=Animation", 0.95); assignments++; }
            boolean isDc = containsAny(companies + " " + keywords, "dc comics", "dc entertainment", "dc extended universe", "dc universe");
            boolean isMarvel = containsAny(companies + " " + keywords, "marvel studios", "marvel entertainment", "marvel comic", "marvel cinematic universe");
            boolean isComicAdaptation = isDc || isMarvel || containsAny(keywords, "based on comic", "comic book", "graphic novel");
            if (isDc) { repository.assign(movie.id(), dc, "RULE", "tmdb-keywords-v1", "TMDb DC company/keyword", 0.9); assignments++; }
            if (isMarvel) { repository.assign(movie.id(), marvel, "RULE", "tmdb-keywords-v1", "TMDb Marvel company/keyword", 0.9); assignments++; }
            if (isComicAdaptation) { repository.assign(movie.id(), comics, "RULE", "tmdb-keywords-v1", "TMDb comic adaptation keyword", 0.9); assignments++; }
        }
        for (SqliteCatalogRepository.ImdbRatedMovie movie : repository.latestImdbRatings()) {
            if (movie.rating() >= 7.5) {
                repository.assign(movie.movieId(), imdbHigh, "RULE", "imdb-ratings-v1", "IMDb=" + movie.rating() + ", votes=" + movie.voteCount() + ", snapshot=" + movie.snapshotDate(), 1.0);
                assignments++;
            }
            if (movie.rating() < 2.0) {
                repository.assign(movie.movieId(), imdbLow, "RULE", "imdb-ratings-v1", "IMDb=" + movie.rating() + ", votes=" + movie.voteCount() + ", snapshot=" + movie.snapshotDate(), 1.0);
                assignments++;
            }
        }
        for (SqliteCatalogRepository.TmdbRatedMovie movie : repository.latestTmdbRatings()) {
            if (movie.rating() >= 7.5) {
                repository.assign(movie.movieId(), tmdbHigh, "RULE", "tmdb-ratings-v1",
                        "TMDb=" + movie.rating() + ", votes=" + movie.voteCount() + ", popularity=" + movie.popularity() + ", snapshot=" + movie.snapshotDate(), 1.0);
                assignments++;
            }
        }
        for (var movie : repository.directorCutMovies()) {
            repository.assign(movie.id(), directorsCut, "RULE", "source-edition-v1",
                    "Fuente declara una edición Director's Cut o Final Cut", 1.0);
            assignments++;
        }
        for (var movie : repository.concertMovies()) {
            repository.assign(movie.id(), concerts, "RULE", "source-concert-v1",
                    "Fuente declara concierto, concert o actuación en vivo", 1.0);
            assignments++;
        }
        return assignments;
    }

    private static boolean containsAny(String source, String... terms) {
        for (String term : terms) if (source.contains(term)) return true;
        return false;
    }
}
