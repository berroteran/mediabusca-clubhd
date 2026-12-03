package com.clubhd.catalog.service;

import com.clubhd.catalog.domain.CatalogMovie;
import com.clubhd.catalog.infrastructure.SqliteCatalogRepository;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.text.Collator;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * Generates an offline, file:// compatible catalog application. The SQLite database remains
 * the source of truth; this exporter writes normalized JavaScript data chunks for the browser.
 */
public final class StaticSiteExporter {
    private static final int MOVIE_CHUNK_COUNT = 32;

    private final ObjectMapper objectMapper = new ObjectMapper();

    public void export(Path output, SqliteCatalogRepository repository) throws IOException, SQLException {
        Path assets = output.resolve("assets");
        Path data = output.resolve("data");
        Files.createDirectories(assets);
        Files.createDirectories(data);

        List<CatalogMovie> sourceLinks = repository.movies();
        Map<Long, CatalogMovie> movies = canonicalMovies(sourceLinks);
        Map<Long, List<CatalogMovie>> linksByMovie = linksByMovie(sourceLinks);
        List<SqliteCatalogRepository.ActorGroupExport> actors = repository.actorGroups();
        Map<Long, List<Map<String, Object>>> castByMovie = castByMovie(actors);
        Map<Long, List<SqliteCatalogRepository.AwardExport>> awardsByMovie = repository.awardsByMovie();

        write(output.resolve("index.html"), indexHtml());
        write(assets.resolve("styles.css"), styles());
        write(assets.resolve("overrides.css"), overrides());
        write(assets.resolve("app.js"), appV2());
        write(data.resolve("bootstrap.js"), script("bootstrap", bootstrap(movies, linksByMovie, actors, repository)));
        write(data.resolve("collections.js"), script("collections", collections(repository.collectionsWithMovies())));
        write(data.resolve("directors.js"), script("directors", directors(repository)));
        writeActorChunks(data, actors);
        writeMovieChunks(data, movies, linksByMovie, castByMovie, awardsByMovie);
        write(data.resolve("manifest.js"), script("manifest", Map.of("movieChunkCount", MOVIE_CHUNK_COUNT,
                "generatedBy", "MediaBusca Club HD", "schemaVersion", 1)));
    }

    private Map<String, Object> bootstrap(Map<Long, CatalogMovie> movies, Map<Long, List<CatalogMovie>> linksByMovie,
                                          List<SqliteCatalogRepository.ActorGroupExport> actors,
                                          SqliteCatalogRepository repository) throws SQLException, IOException {
        Map<String, Object> payload = new LinkedHashMap<>();
        Map<String, Object> movieValues = new TreeMap<>();
        for (CatalogMovie movie : movies.values()) movieValues.put(Long.toString(movie.id()), movieSummary(movie));
        payload.put("movies", movieValues);

        List<Map<String, Object>> links = new ArrayList<>();
        int sequence = 0;
        for (CatalogMovie link : flatten(linksByMovie.values())) {
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("id", "l" + (++sequence));
            value.put("movieId", link.id());
            value.put("url", link.url());
            value.put("sourceTitle", link.sourceTitle());
            put(value, "quality", compactQuality(link.linkQuality()));
            put(value, "languages", link.linkLanguages());
            links.add(value);
        }
        payload.put("links", links);

        List<Map<String, Object>> categories = new ArrayList<>();
        categories.add(Map.of("code", "ALL", "name", "Todas", "movieIds", new ArrayList<>(movies.keySet())));
        for (SqliteCatalogRepository.CategoryExport category : repository.categoriesWithMovies()) {
            if ("OBRAS_CUMBRE_DE_SUS_DIRECTORES".equals(category.code())) continue;
            Collection<CatalogMovie> categoryMovies = "DIRECTORS_CUT".equals(category.code())
                    ? repository.directorCutMovies() : category.movies();
            categories.add(category(category.code(), category.displayName(), categoryMovies));
        }
        categories.sort(categoryComparator());
        payload.put("categories", categories);

        Map<String, Object> actorLookup = new TreeMap<>();
        Map<String, Integer> actorInitialCounts = new TreeMap<>();
        for (SqliteCatalogRepository.ActorGroupExport actor : actors) {
            String initial = initial(actor.personName());
            actorLookup.put(Integer.toString(actor.tmdbPersonId()), initial);
            actorInitialCounts.merge(initial, 1, Integer::sum);
        }
        payload.put("actorLookup", actorLookup);
        payload.put("actorInitialCounts", actorInitialCounts);
        return payload;
    }

    private void writeActorChunks(Path data, List<SqliteCatalogRepository.ActorGroupExport> actors) throws IOException {
        Map<String, List<Map<String, Object>>> byInitial = new TreeMap<>();
        for (SqliteCatalogRepository.ActorGroupExport actor : actors) {
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("id", actor.tmdbPersonId());
            value.put("name", actor.personName());
            put(value, "profileImageUrl", actor.profileImageUrl());
            List<Map<String, Object>> credits = actor.movies().stream().map(credit -> {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("movieId", credit.movieId());
                put(item, "character", credit.characterName());
                item.put("castOrder", credit.castOrder());
                return item;
            }).toList();
            value.put("movies", credits);
            byInitial.computeIfAbsent(initial(actor.personName()), ignored -> new ArrayList<>()).add(value);
        }
        for (Map.Entry<String, List<Map<String, Object>>> entry : byInitial.entrySet()) {
            entry.getValue().sort(Comparator.comparing(value -> String.valueOf(value.get("name")), String.CASE_INSENSITIVE_ORDER));
            write(data.resolve("actors-" + entry.getKey() + ".js"), script("actors-" + entry.getKey(), Map.of("actors", entry.getValue())));
        }
    }

    private void writeMovieChunks(Path data, Map<Long, CatalogMovie> movies, Map<Long, List<CatalogMovie>> linksByMovie,
                                  Map<Long, List<Map<String, Object>>> castByMovie,
                                  Map<Long, List<SqliteCatalogRepository.AwardExport>> awardsByMovie) throws IOException {
        Map<Integer, Map<String, Object>> chunks = new TreeMap<>();
        for (CatalogMovie movie : movies.values()) {
            Map<String, Object> detail = new LinkedHashMap<>();
            put(detail, "overview", movie.overview());
            put(detail, "overviewLanguage", movie.overviewLanguage());
            put(detail, "trailerYouTubeKey", movie.trailerYouTubeKey());
            detail.put("links", linksByMovie.getOrDefault(movie.id(), List.of()).stream().map(this::linkValue).toList());
            detail.put("cast", castByMovie.getOrDefault(movie.id(), List.of()));
            detail.put("awards", awardsByMovie.getOrDefault(movie.id(), List.of()).stream().map(award -> Map.of(
                    "body", award.awardingBody(), "name", award.awardName(), "result", award.result())).toList());
            chunks.computeIfAbsent(movieBucket(movie.id()), ignored -> new TreeMap<>()).put(Long.toString(movie.id()), detail);
        }
        for (int bucket = 0; bucket < MOVIE_CHUNK_COUNT; bucket++) {
            write(data.resolve("movies-" + bucket + ".js"), script("movies-" + bucket,
                    Map.of("movies", chunks.getOrDefault(bucket, Map.of()))));
        }
    }

    private List<Map<String, Object>> collections(List<SqliteCatalogRepository.CollectionExport> collections) {
        return collections.stream().map(collection -> {
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("id", collection.tmdbCollectionId());
            value.put("name", collection.name());
            put(value, "posterUrl", collection.posterUrl());
            value.put("members", collection.members().stream().map(member -> {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("title", member.title());
                put(item, "year", member.releaseYear());
                if (member.availableMovie() != null) item.put("movieId", member.availableMovie().id());
                return item;
            }).toList());
            return value;
        }).toList();
    }

    private List<Map<String, Object>> directors(SqliteCatalogRepository repository) throws SQLException, IOException {
        List<Map<String, Object>> result = new ArrayList<>();
        for (SqliteCatalogRepository.DirectorGroupExport group : repository.directorGroupsForCategory("OBRAS_CUMBRE_DE_SUS_DIRECTORES")) {
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("director", group.director());
            put(value, "profileImageUrl", repository.directorProfile(group.director())
                    .filter(profile -> "MATCHED".equals(profile.status())).map(SqliteCatalogRepository.DirectorProfile::profileImageUrl).orElse(null));
            value.put("movieIds", group.movies().stream().map(CatalogMovie::id).distinct().toList());
            result.add(value);
        }
        return result;
    }

    private Map<Long, List<Map<String, Object>>> castByMovie(List<SqliteCatalogRepository.ActorGroupExport> actors) {
        Map<Long, List<Map<String, Object>>> result = new LinkedHashMap<>();
        for (SqliteCatalogRepository.ActorGroupExport actor : actors) for (SqliteCatalogRepository.ActorMovieExport credit : actor.movies()) {
            Map<String, Object> member = new LinkedHashMap<>();
            member.put("actorId", actor.tmdbPersonId());
            member.put("name", actor.personName());
            put(member, "character", credit.characterName());
            member.put("castOrder", credit.castOrder());
            put(member, "profileImageUrl", actor.profileImageUrl());
            result.computeIfAbsent(credit.movieId(), ignored -> new ArrayList<>()).add(member);
        }
        result.values().forEach(members -> members.sort(Comparator.comparingInt(member -> ((Number) member.get("castOrder")).intValue())));
        return result;
    }

    private Map<Long, CatalogMovie> canonicalMovies(List<CatalogMovie> links) {
        Map<Long, CatalogMovie> result = new LinkedHashMap<>();
        for (CatalogMovie movie : links) result.putIfAbsent(movie.id(), movie);
        return result;
    }

    private Map<Long, List<CatalogMovie>> linksByMovie(List<CatalogMovie> links) {
        Map<Long, List<CatalogMovie>> result = new LinkedHashMap<>();
        for (CatalogMovie link : links) result.computeIfAbsent(link.id(), ignored -> new ArrayList<>()).add(link);
        return result;
    }

    private Map<String, Object> movieSummary(CatalogMovie movie) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("id", movie.id());
        value.put("title", movie.displayName());
        value.put("year", releaseYear(movie.displayName()));
        put(value, "imdbRating", movie.imdbRating());
        put(value, "imdbId", movie.imdbId());
        put(value, "posterUrl", movie.posterUrl());
        put(value, "originalLanguage", movie.originalLanguage());
        put(value, "genres", canonicalGenres(movie.genres()));
        value.put("jellyfinAvailable", movie.jellyfinAvailable());
        return value;
    }

    private Map<String, Object> linkValue(CatalogMovie link) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("url", link.url());
        value.put("sourceTitle", link.sourceTitle());
        put(value, "quality", compactQuality(link.linkQuality()));
        put(value, "languages", link.linkLanguages());
        return value;
    }

    private Map<String, Object> category(String code, String name, Collection<CatalogMovie> movies) {
        return Map.of("code", code, "name", name,
                "movieIds", movies.stream().map(CatalogMovie::id).collect(LinkedHashSet::new, LinkedHashSet::add, LinkedHashSet::addAll).stream().toList());
    }

    private Comparator<Map<String, Object>> categoryComparator() {
        Collator collator = Collator.getInstance(Locale.forLanguageTag("es"));
        collator.setStrength(Collator.PRIMARY);
        return (left, right) -> "ALL".equals(left.get("code")) ? -1 : "ALL".equals(right.get("code")) ? 1
                : collator.compare(String.valueOf(left.get("name")), String.valueOf(right.get("name")));
    }

    private List<String> canonicalGenres(List<String> genres) {
        return genres.stream().filter(Objects::nonNull).map(this::canonicalGenre).distinct().sorted(String.CASE_INSENSITIVE_ORDER).toList();
    }

    private String canonicalGenre(String genre) {
        return switch (genre) {
            case "Action" -> "Acción"; case "Adventure" -> "Aventura"; case "Animation" -> "Animación";
            case "Comedy" -> "Comedia"; case "Crime" -> "Crimen"; case "Documentary" -> "Documental";
            case "Family" -> "Familia"; case "Fantasy" -> "Fantasía"; case "History" -> "Historia";
            case "Horror" -> "Terror"; case "Music" -> "Música"; case "Mystery" -> "Misterio";
            case "Romance" -> "Romance"; case "Science Fiction" -> "Ciencia ficción"; case "TV Movie" -> "Película para TV";
            case "Thriller" -> "Suspenso"; case "War" -> "Bélica"; default -> genre;
        };
    }

    private String compactQuality(String quality) {
        if (quality == null || quality.isBlank()) return null;
        return switch (quality) { case "2160p / 4K" -> "4K"; case "SD (≤576p)" -> "SD"; default -> quality.replace(" (sin resolución)", ""); };
    }

    private Integer releaseYear(String title) {
        java.util.regex.Matcher match = java.util.regex.Pattern.compile("\\((\\d{4})").matcher(title == null ? "" : title);
        return match.find() ? Integer.valueOf(match.group(1)) : null;
    }

    private int movieBucket(long movieId) { return Math.floorMod(movieId, MOVIE_CHUNK_COUNT); }
    private String initial(String name) {
        if (name == null || name.isBlank()) return "#";
        String initial = name.substring(0, 1).toUpperCase(Locale.ROOT);
        return initial.matches("[A-ZÑ]") ? initial : "#";
    }
    private List<CatalogMovie> flatten(Collection<List<CatalogMovie>> values) { return values.stream().flatMap(Collection::stream).toList(); }
    private void put(Map<String, Object> target, String key, Object value) { if (value != null && (!(value instanceof String text) || !text.isBlank())) target.put(key, value); }
    private String script(String name, Object payload) throws IOException { return "window.MediaBusca.register(" + json(name) + "," + json(payload) + ");\n"; }
    private String json(Object value) throws IOException { return objectMapper.writeValueAsString(value).replace("</", "<\\/"); }
    private void write(Path path, String content) throws IOException { Files.writeString(path, content, StandardCharsets.UTF_8); }

    private String indexHtml() {
        return """
                <!doctype html>
                <html lang="es"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
                <meta name="author" content="Omar Berroterán Silva"><link rel="author" href="https://github.com/berroteran">
                <title>MediaBusca Club HD</title><link rel="stylesheet" href="assets/styles.css"><link rel="stylesheet" href="assets/overrides.css">
                <script>window.MediaBusca=window.MediaBusca||{chunks:new Map(),waiters:new Map(),register(name,payload){this.chunks.set(name,payload);const waiter=this.waiters.get(name);if(waiter){waiter.resolve(payload);this.waiters.delete(name)}},load(name,src){if(this.chunks.has(name))return Promise.resolve(this.chunks.get(name));const waiting=this.waiters.get(name);if(waiting)return waiting.promise;let resolve,reject;const promise=new Promise((ok,no)=>{resolve=ok;reject=no});this.waiters.set(name,{promise,resolve,reject});const script=document.createElement('script');script.src=src;script.async=true;script.onerror=()=>{this.waiters.delete(name);reject(new Error('No se pudo cargar '+src))};document.head.append(script);return promise}};</script>
                <script src="data/bootstrap.js" defer></script><script src="data/manifest.js" defer></script><script src="assets/app.js" defer></script></head>
                <body><header class="site-header"><a class="brand" href="#/catalogo">MediaBusca Club HD</a><p>Catálogo local de películas</p></header><nav id="navigation" aria-label="Secciones"></nav><main id="app" tabindex="-1"></main></body></html>
                """;
    }

    private String styles() {
        return """
                :root{color-scheme:dark;--bg:#101114;--surface:#191c21;--surface2:#20252c;--text:#f4f6f8;--muted:#b7bec9;--line:#38404b;--accent:#f3b83d;--blue:#337fb2;--chip:#152536}*{box-sizing:border-box}body{margin:0;background:var(--bg);color:var(--text);font:17px/1.5 system-ui,sans-serif}.site-header,nav,main{width:min(94rem,calc(100% - 3rem));margin:auto}.site-header{padding:1.4rem 0 .85rem}.brand{color:var(--text);font-size:1.65rem;font-weight:750;text-decoration:none}.site-header p{margin:.1rem 0 0;color:var(--muted)}nav{display:flex;flex-wrap:wrap;gap:.5rem;padding:.75rem 0;border-block:1px solid var(--line)}a,button,select{font:inherit}.nav-link,.button,select{border:1px solid var(--line);border-radius:.45rem;background:var(--surface);color:var(--text);padding:.48rem .75rem;text-decoration:none;cursor:pointer}.nav-link:hover,.button:hover{border-color:var(--accent)}.nav-link.active,.button.primary{background:var(--accent);border-color:var(--accent);color:#231a06;font-weight:700}.button.secondary{background:#1b3145;border-color:#37698d}.button.link{padding:.25rem .45rem;color:#c9ddff}.filters,.toolbar{display:flex;flex-wrap:wrap;gap:.7rem;align-items:end;margin:1rem 0}.filters label{display:grid;gap:.18rem;color:var(--muted);font-size:.9rem}select{min-width:11rem}main{padding:1.15rem 0 3rem}h1,h2,h3{line-height:1.2}.muted{color:var(--muted)}.grid{display:grid;grid-template-columns:repeat(auto-fill,minmax(13.5rem,1fr));gap:1rem}.movie-card,.collection-card,.actor-card,.movie-detail,.actor-profile{background:var(--surface);border:1px solid var(--line);border-radius:.75rem;overflow:hidden}.movie-card{display:grid;grid-template-rows:auto 1fr}.poster,.poster-placeholder{display:block;width:100%;aspect-ratio:2/3;object-fit:cover;background:var(--surface2)}.poster-placeholder{display:grid;place-items:center;color:var(--muted)}.card-body{padding:.75rem}.card-body h3{margin:0 0 .35rem;font-size:1rem}.chips{display:flex;flex-wrap:wrap;gap:.4rem;margin:.5rem 0}.chip{border:1px solid #40526a;border-radius:999px;padding:.08rem .48rem;background:var(--chip);font-size:.82rem}.owned{display:inline-flex;align-items:center;border:1px solid #15905e;border-radius:999px;padding:.08rem .48rem;background:#0d3b2b;color:#c7f8df;font-size:.82rem;font-weight:650}.pager{display:flex;gap:.55rem;align-items:center;margin:1rem 0}.movie-detail{display:grid;grid-template-columns:minmax(12rem,18rem) minmax(0,1fr);gap:1.25rem;padding:1rem}.movie-detail .poster{border-radius:.4rem}.detail-body h1{margin:.1rem 0 .6rem}.detail-body p{max-width:70ch}.link-list{display:flex;flex-wrap:wrap;gap:.5rem}.section{margin-top:1rem;padding-top:1rem;border-top:1px solid var(--line)}.cast-grid{display:flex;flex-wrap:wrap;gap:.55rem}.person-card{display:flex;align-items:center;gap:.45rem;border:1px solid var(--line);background:var(--surface2);border-radius:.45rem;padding:.3rem .5rem;color:var(--text);text-decoration:none}.person-card img,.person-placeholder{width:2.4rem;height:2.4rem;border-radius:50%;object-fit:cover;background:var(--chip)}.actor-profile{display:grid;grid-template-columns:minmax(12rem,17rem) minmax(0,1fr);gap:1.25rem;padding:1rem}.actor-profile .poster{border-radius:.4rem}.collection-list{display:grid;grid-template-columns:repeat(auto-fill,minmax(18rem,1fr));gap:.8rem}.collection-card{display:flex;gap:.75rem;padding:.7rem;color:var(--text);text-decoration:none;text-align:left}.collection-card .poster,.collection-card .poster-placeholder{width:5rem;flex:0 0 5rem;height:7.5rem}.empty{padding:1rem;border:1px dashed var(--line);border-radius:.6rem;color:var(--muted)}@media(max-width:44rem){.site-header,nav,main{width:min(100% - 1.25rem,94rem)}.movie-detail,.actor-profile{grid-template-columns:1fr}.movie-detail .poster,.actor-profile .poster{max-width:15rem}.grid{grid-template-columns:repeat(auto-fill,minmax(10.5rem,1fr))}}
                """;
    }

    private String overrides() {
        return """
                .owned{display:inline-flex;align-items:center;border:1px solid #15905e;border-radius:999px;padding:.08rem .48rem;background:#0d3b2b;color:#c7f8df;font-size:.82rem;font-weight:650}
                .catalog-header{display:grid;grid-template-columns:auto minmax(0,1fr);align-items:end;gap:1.25rem;margin-bottom:1rem}.catalog-header h1,.catalog-header .filters{margin:0}.catalog-header .filters{display:grid;grid-template-columns:repeat(7,minmax(0,1fr));gap:.55rem}.catalog-header select{width:100%;min-width:0}.movie-grid{grid-template-columns:repeat(auto-fill,minmax(10rem,12.5rem));justify-content:start;gap:.75rem}.movie-grid .card-body{padding:.6rem}.movie-grid .card-body h3{font-size:.95rem}@media(max-width:72rem){.catalog-header{grid-template-columns:1fr}.catalog-header .filters{grid-template-columns:repeat(3,minmax(0,1fr)}}@media(max-width:44rem){.catalog-header .filters{grid-template-columns:1fr}}
                .catalog-initials {
                  display: flex;
                  flex-wrap: wrap;
                  gap: .3rem;
                  margin-bottom: 1rem;
                }

                .catalog-initials .button {
                  min-width: 1.95rem;
                  padding: .24rem .4rem;
                  background: #162a2b;
                  border-color: #335656;
                  color: #ddf3f0;
                }
                .catalog-initials .button:hover { border-color: #78c2b8; }
                .catalog-initials .button[aria-pressed="true"] {
                  background: #246e67;
                  border-color: #4caaa1;
                  color: #fff;
                  font-weight: 700;
                }
                .catalog-initials .button:focus-visible { outline: 2px solid var(--accent); outline-offset: 2px; }

                .catalog-pagination { justify-content: center; flex-wrap: wrap; }
                .catalog-pagination .button:disabled { opacity: .5; cursor: default; }

                .quality-links {
                  display: flex;
                  flex-wrap: wrap;
                  align-items: flex-start;
                  gap: .3rem;
                  margin: .5rem 0;
                }

                .quality-group { min-width: 0; }
                .quality-group[open] { flex-basis: 100%; }
                .quality-group > summary::-webkit-details-marker { display: none; }

                .quality-badge {
                  display: inline-flex;
                  align-items: center;
                  gap: .22rem;
                  min-height: 2.25rem;
                  padding: .12rem .28rem .12rem .12rem;
                  border: 1px solid #d8a62f;
                  border-radius: .35rem;
                  background: #f6c545;
                  color: #251b06;
                  font-weight: 800;
                  text-decoration: none;
                  white-space: nowrap;
                  list-style: none;
                  cursor: pointer;
                }

                .quality-mark {
                  display: grid;
                  min-width: 2.25rem;
                  text-align: center;
                }

                .quality-resolution {
                  display: grid;
                  place-items: center;
                  min-height: 1.42rem;
                  padding: 0 .23rem;
                  border-radius: .2rem;
                  background: #17191d;
                  color: #ffe176;
                  font-size: .88rem;
                  font-weight: 850;
                  line-height: 1.05;
                }

                .quality-subtitle {
                  padding: .08rem .12rem 0;
                  font-size: .56rem;
                  letter-spacing: .035em;
                  line-height: 1.15;
                }

                .quality-badge:hover,
                .quality-group[open] > .quality-badge { background: #ffe176; }
                .quality-badge:focus-visible,
                .quality-choices a:focus-visible { outline: 2px solid var(--accent); outline-offset: 2px; }

                .quality-single {
                  display: grid;
                  justify-items: start;
                  gap: .15rem;
                  min-width: 0;
                  max-width: 100%;
                }
                .quality-edition { color: #ffe0a0; font-size: .72rem; line-height: 1.25; }

                .quality-count {
                  min-width: 1em;
                  border-radius: .2rem;
                  background: #17191d;
                  color: #ffe176;
                  text-align: center;
                  font-size: .7rem;
                }

                .quality-indicator { font-size: .68rem; }
                .quality-group[open] .quality-indicator { transform: rotate(180deg); }

                .quality-choices {
                  display: grid;
                  gap: .22rem;
                  margin: .3rem 0 .15rem;
                  padding: 0;
                  list-style: none;
                }

                .quality-choices a {
                  display: block;
                  padding: .25rem .35rem;
                  border: 1px solid var(--line);
                  border-radius: .3rem;
                  color: #d6eaff;
                  font-size: .78rem;
                  overflow-wrap: anywhere;
                  text-decoration: none;
                }

                .quality-choices a:hover { background: var(--surface2); text-decoration: underline; }
                """;
    }

    private String appV2() {
        return """
                (() => {
                  const root = document.querySelector('#app');
                  const nav = document.querySelector('#navigation');
                  const catalog = window.MediaBusca.chunks.get('bootstrap');
                  const manifest = window.MediaBusca.chunks.get('manifest');
                  const format = new Intl.NumberFormat('es');
                  const collator = new Intl.Collator('es', {sensitivity: 'base', numeric: true});
                  const qualitySubtitles = new Map([['720p', 'HD'], ['1080p', 'FULL HD'], ['4K', 'ULTRA HD']]);
                  const editionRules = [
                    ['Director’s Cut', /\\b(?:directors? cut|corte del director|montaje del director)\\b/],
                    ['Versión de cine', /\\b(?:theatrical|version (?:de cine|cinematografica)|corte cinematografico)\\b/],
                    ['Versión extendida', /\\b(?:extended|(?:version|edicion) (?:extendida|ampliada))\\b/],
                    ['Final Cut', /\\bfinal cut\\b/],
                    ['Super Duper Cut', /\\bsuper duper cut\\b/],
                    ['Edición especial', /\\b(?:special edition|edicion especial)\\b/],
                    ['Remasterizada', /\\b(?:remastered|remasterizada|remasterizado|remasterizacion)\\b/],
                    ['Unrated', /\\b(?:unrated|sin clasificacion)\\b/],
                    ['Sin cortes', /\\b(?:uncut|sin cortes)\\b/],
                    ['Sin censura', /\\b(?:uncensored|sin censura)\\b/],
                    ['Edición IMAX', /\\b(?:imax edition|edicion imax)\\b/],
                  ];
                  const formatRules = [
                    ['3D H-SBS', /\\b3d h sbs\\b/],
                    ['3D', /\\b3d\\b/],
                    ['BDRemux', /\\b(?:bdremux|remux)\\b/],
                    ['BDRip', /\\bbdrip\\b/],
                    ['BluRay', /\\bblu ray\\b|\\bbluray\\b/],
                    ['WEB-DL', /\\bweb dl\\b/],
                    ['WEBRip', /\\b(?:webrip|web rip)\\b/],
                    ['HDTV', /\\bhdtv\\b/],
                    ['DVDRip', /\\b(?:dvdrip|dvd rip)\\b/],
                  ];
                  const catalogInitials = ['', '#', ...'ABCDEFGHIJKLMNÑOPQRSTUVWXYZ'];
                  const catalogPageSize = 48;
                  const state = {category: 'ALL', page: 0, initial: '', edition: '', quality: '', language: '', genre: '', rating: '', library: ''};
                  const movies = Object.values(catalog.movies);
                  const linksByMovie = new Map();
                  const publicationInfoByLink = new WeakMap();
                  const sourceLinks = movie => linksByMovie.get(Number(movie.id)) || [];
                  for (const link of catalog.links) {
                    const links = linksByMovie.get(link.movieId) || [];
                    links.push(link);
                    linksByMovie.set(link.movieId, links);
                  }
                  const element = (tag, properties = {}, ...children) => {
                    const node = document.createElement(tag);
                    for (const [name, value] of Object.entries(properties)) {
                      if (value == null) continue;
                      if (name === 'class') node.className = value;
                      else if (name === 'text') node.textContent = value;
                      else if (name.startsWith('on')) node.addEventListener(name.slice(2), value);
                      else node.setAttribute(name, value);
                    }
                    node.append(...children.flat().filter(Boolean));
                    return node;
                  };
                  const poster = (url, alt, className = 'poster') => {
                    if (!url) return element('div', {class: className + '-placeholder', text: 'Sin imagen'});
                    const image = element('img', {class: className, src: url, alt, loading: 'lazy'});
                    image.onerror = () => image.replaceWith(element('div', {class: className + '-placeholder', text: 'Sin imagen'}));
                    return image;
                  };
                  const route = () => location.hash.replace(/^#/, '') || '/catalogo';
                  const query = () => new URLSearchParams(route().split('?')[1] || '');
                  const navigate = value => { location.hash = value; };
                  const category = code => catalog.categories.find(item => item.code === code);
                  const setView = (...nodes) => { root.replaceChildren(...nodes); };
                  const load = (name, source) => window.MediaBusca.load(name, source);
                  function linkButtons(links) {
                    return publicationLabels(links, true).map(({link, text}) => element('a', {
                      class: 'button primary', ...clubDestination(link), title: link.sourceTitle,
                      text: 'Abrir en Club HD · ' + text,
                    }));
                  }
                  function renderNavigation() {
                    const current = route();
                    const item = (label, href, active) => element('a', {class: 'nav-link ' + (active ? 'active' : ''), href, text: label});
                    nav.replaceChildren(item('Catálogo', '#/catalogo', current.startsWith('/catalogo')), item('Lo tengo', '#/jellyfin', current.startsWith('/jellyfin')), item('Actores', '#/actores', current.startsWith('/actor')), item('Colecciones', '#/colecciones', current.startsWith('/colecciones')), item('Obras cumbre', '#/directores', current.startsWith('/directores')));
                  }
                  function select(label, values, value, onChange, allLabel = 'Todos') {
                    const input = element('select', {onchange: event => onChange(event.target.value)});
                    input.append(element('option', {value: '', text: allLabel}), ...values.map(item => element('option', {value: item, text: item})));
                    input.value = value;
                    return element('label', {text: label}, input);
                  }
                  function controls() {
                    const categorySelect = element('select', {onchange: event => { state.category = event.target.value; state.page = 0; render(); }});
                    categorySelect.append(...catalog.categories.map(item => element('option', {value: item.code, text: item.name})));
                    categorySelect.value = state.category;
                    const qualities = [...new Set(catalog.links.map(link => link.quality).filter(Boolean))].sort(collator.compare);
                    const languages = [...new Set(catalog.links.flatMap(link => link.languages || []))].sort(collator.compare);
                    const genres = [...new Set(movies.flatMap(movie => movie.genres || []))].sort(collator.compare);
                    const reset = field => value => { state[field] = value; state.category = 'ALL'; state.page = 0; render(); };
                    return element('div', {class: 'filters'},
                      element('label', {text: 'Categoría'}, categorySelect),
                      select('Idioma del enlace', languages, state.language, reset('language')),
                      select('Calidad / resolución', qualities, state.quality, reset('quality')),
                      select('Ediciones', editionOptions, state.edition, reset('edition'), 'Todas las ediciones'),
                      select('Género', genres, state.genre, reset('genre')),
                      select('Rating IMDb', ['0–1.9', '2–2.9', '3–3.9', '4–4.9', '5–5.9', '6–6.9', '7–7.9', '8–8.9', '9–10'], state.rating, reset('rating')),
                      select('Biblioteca', ['Disponible', 'No disponible'], state.library, reset('library')));
                  }
                  function matchesLinkFilters(link) {
                    return (!state.quality || link.quality === state.quality)
                      && (!state.language || (link.languages || []).includes(state.language))
                      && (!state.edition || publicationInfo(link).editions.includes(state.edition));
                  }

                  function titleInitial(title) {
                    const normalized = title.toLocaleUpperCase('es').normalize('NFD')
                      .replace(/N\\u0303/g, 'Ñ')
                      .replace(/\\p{M}/gu, '')
                      .replace(/^[^\\p{L}\\p{N}]+/u, '');
                    return /^[A-ZÑ]/.test(normalized) ? normalized[0] : '#';
                  }

                  function visibleMovies() {
                    const selected = category(state.category) || category('ALL');
                    const allowed = new Set(selected.movieIds.map(Number));
                    const linkFilterActive = state.edition || state.quality || state.language;
                    return movies.filter(movie => {
                      if (!allowed.has(Number(movie.id))) return false;
                      if (state.initial && titleInitial(movie.title) !== state.initial) return false;
                      if (linkFilterActive && !sourceLinks(movie).some(matchesLinkFilters)) return false;
                      if (state.genre && !(movie.genres || []).includes(state.genre)) return false;
                      if (state.library === 'Disponible' && !movie.jellyfinAvailable) return false;
                      if (state.library === 'No disponible' && movie.jellyfinAvailable) return false;
                      if (state.rating) { const [minimum, maximum] = state.rating.split('–').map(Number); if (typeof movie.imdbRating !== 'number' || movie.imdbRating < minimum || movie.imdbRating > maximum) return false; }
                      return true;
                    }).sort((left, right) => collator.compare(left.title, right.title));
                  }
                  const clubDestination = link => ({href: link.url, target: '_blank', rel: 'noopener noreferrer'});

                  function publicationInfo(link) {
                    const cached = publicationInfoByLink.get(link);
                    if (cached) return cached;
                    const title = link.sourceTitle || '';
                    const declared = title.match(/^(.*?)\\((?:18|19|20)\\d{2}(?:-(?:18|19|20)\\d{2})?\\)(.*)$/);
                    const slug = link.url.match(/\\/threads\\/[^/]*?-(?:18|19|20)\\d{2}(?:-(?:18|19|20)\\d{2})?-(.*?)\\.\\d+\\/?$/i);
                    const namedCut = declared?.[1].trim().match(/:\\s*(?:the\\s+)?final\\s+cut$/i);
                    const metadata = [declared?.[2], slug?.[1], namedCut?.[0]].filter(Boolean).join(' ')
                      .toLowerCase().normalize('NFD').replace(/\\p{M}/gu, '').replace(/['’´]/g, '').replace(/[\\W_]+/g, ' ');
                    const editions = editionRules.filter(([, pattern]) => pattern.test(metadata)).map(([label]) => label);
                    const format = formatRules.find(([, pattern]) => pattern.test(metadata))?.[0];
                    const platform = format === 'WEB-DL' && metadata.match(/\\b(amzn|nf|dsnp|hmax|atvp|it|pcok|pmtp) web dl\\b/)?.[1];
                    const labels = [...editions];
                    if (!editions.includes('Edición IMAX') && /\\bimax\\b/.test(metadata)) labels.push('IMAX');
                    const info = {
                      editions,
                      edition: labels.join(' · '),
                      format: platform ? (platform === 'it' ? 'iT' : platform.toUpperCase()) + ' ' + format : format,
                      languages: link.languages?.join('/') || '',
                    };
                    publicationInfoByLink.set(link, info);
                    return info;
                  }

                  const editionOptions = [...new Set(catalog.links.flatMap(link => publicationInfo(link).editions))].sort(collator.compare);

                  function publicationLabels(links, includeQuality = false) {
                    const entries = links.map(link => {
                      const {edition, format, languages} = publicationInfo(link);
                      const base = [includeQuality && link.quality, edition || format || link.sourceTitle || 'Club HD'].filter(Boolean);
                      return {link, base, edition, format, languages};
                    });
                    const counts = new Map();
                    for (const entry of entries) {
                      entry.text = [...entry.base, entry.languages].filter(Boolean).join(' · ');
                      counts.set(entry.text, (counts.get(entry.text) || 0) + 1);
                    }

                    const refinedCounts = new Map();
                    for (const entry of entries) {
                      if (counts.get(entry.text) > 1 && entry.edition && entry.format) {
                        entry.text = [...entry.base, entry.format, entry.languages].filter(Boolean).join(' · ');
                      }
                      refinedCounts.set(entry.text, (refinedCounts.get(entry.text) || 0) + 1);
                    }
                    for (const entry of entries) {
                      if (refinedCounts.get(entry.text) > 1) {
                        const thread = entry.link.url.match(/\\.(\\d+)\\/?$/)?.[1];
                        entry.text += ' · ' + (thread ? 'Hilo ' + thread : entry.link.url);
                      }
                    }
                    return entries;
                  }

                  function qualityLinks(links) {
                    if (!links.length) return null;
                    const groups = new Map();
                    for (const link of links) {
                      const label = link.quality || 'Sin calidad';
                      if (!groups.has(label)) groups.set(label, []);
                      groups.get(label).push(link);
                    }

                    const badges = [...groups].sort(([left], [right]) => collator.compare(left, right)).map(([label, entries]) => {
                      const subtitle = qualitySubtitles.get(label);
                      const mark = element('span', {class: 'quality-mark', 'aria-hidden': 'true'},
                        element('span', {class: 'quality-resolution', text: label}),
                        subtitle && element('span', {class: 'quality-subtitle', text: subtitle}));
                      if (entries.length === 1) {
                        const [link] = entries;
                        const {edition, languages} = publicationInfo(link);
                        const description = ['Abrir en Club HD', label, edition, languages].filter(Boolean).join(' · ');
                        return element('div', {class: 'quality-single'},
                          element('a', {class: 'quality-badge', ...clubDestination(link), title: link.sourceTitle || description, 'aria-label': description},
                            mark, element('span', {class: 'quality-indicator', 'aria-hidden': 'true', text: '↗'})),
                          edition && element('span', {class: 'quality-edition', text: edition}));
                      }

                      const summary = element('summary', {
                        class: 'quality-badge',
                        title: 'Elegir enlace de Club HD · ' + label,
                        'aria-label': label + ' · ' + entries.length + ' enlaces de Club HD',
                      }, mark, element('span', {class: 'quality-count', text: String(entries.length)}),
                      element('span', {class: 'quality-indicator', 'aria-hidden': 'true', text: '▾'}));
                      const choices = publicationLabels(entries).map(({link, text}) => element('li', {}, element('a', {
                        ...clubDestination(link), title: link.sourceTitle, text,
                      })));
                      return element('details', {class: 'quality-group'}, summary, element('ul', {class: 'quality-choices'}, ...choices));
                    });
                    return element('div', {class: 'quality-links', role: 'group', 'aria-label': 'Calidades en Club HD'}, ...badges);
                  }
                  function movieCard(movie, character, links = sourceLinks(movie)) {
                    const genres = (movie.genres || []).slice(0, 3).map(genre => element('span', {class: 'chip', text: genre}));
                    const rating = movie.imdbRating != null && element('span', {class: 'chip', text: 'IMDb ' + movie.imdbRating.toFixed(1)});
                    const owned = movie.jellyfinAvailable && element('span', {
                      class: 'owned', title: 'Disponible en mi Biblioteca', text: '✓ La tengo',
                    });
                    return element('article', {class: 'movie-card'},
                      poster(movie.posterUrl, 'Póster de ' + movie.title),
                      element('div', {class: 'card-body'},
                        element('h3', {text: movie.title}),
                        character && element('p', {class: 'muted', text: character}),
                        qualityLinks(links),
                        element('div', {class: 'chips'}, ...genres, rating, owned),
                        element('button', {class: 'button secondary', text: 'Ver ficha', onclick: () => navigate('/pelicula/' + movie.id)})));
                  }
                  function catalogInitialFilter() {
                    return element('div', {class: 'catalog-initials', role: 'group', 'aria-label': 'Filtrar por inicial'},
                      ...catalogInitials.map(initial => element('button', {
                        type: 'button',
                        class: 'button',
                        text: initial || 'Todas',
                        title: initial === '#' ? 'Títulos numéricos y otras iniciales' : null,
                        'aria-pressed': String(initial === state.initial),
                        onclick: () => {
                          if (initial === state.initial) return;
                          state.initial = initial;
                          state.page = 0;
                          render();
                        },
                      })));
                  }

                  function catalogPager(totalPages) {
                    const count = element('span', {
                      class: 'muted',
                      text: 'Página ' + format.format(state.page + 1) + ' de ' + format.format(totalPages),
                    });
                    if (totalPages === 1) return element('div', {class: 'pager catalog-pagination'}, count);

                    const pageButton = (label, offset, disabled) => element('button', {
                      type: 'button',
                      class: 'button',
                      text: label,
                      disabled: disabled ? '' : null,
                      onclick: () => { state.page += offset; render(); },
                    });
                    return element('div', {class: 'pager catalog-pagination', role: 'group', 'aria-label': 'Páginas del catálogo'},
                      pageButton('← Anterior', -1, state.page === 0),
                      count,
                      pageButton('Siguiente →', 1, state.page + 1 === totalPages));
                  }

                  function renderCatalog() {
                    const result = visibleMovies();
                    const start = state.page * catalogPageSize;
                    const shown = result.slice(start, start + catalogPageSize);
                    const selected = category(state.category);
                    const header = element('section', {class: 'catalog-header'},
                      element('h1', {text: (selected?.name || 'Catálogo') + ' (' + format.format(result.length) + ' películas)'}),
                      controls());
                    const cards = shown.map(movie => {
                      const links = sourceLinks(movie);
                      return movieCard(movie, null, state.edition ? links.filter(matchesLinkFilters) : links);
                    });
                    const content = cards.length ? element('div', {class: 'grid movie-grid'}, ...cards)
                      : element('p', {class: 'empty', text: 'No hay películas que coincidan con los filtros.'});
                    const nodes = [header, catalogInitialFilter(), content];
                    if (result.length) nodes.push(catalogPager(Math.ceil(result.length / catalogPageSize)));
                    setView(...nodes);
                  }
                  function castSections(members) {
                    if (!members.length) {
                      return [element('section', {class: 'section'},
                        element('h2', {text: 'Reparto registrado'}),
                        element('p', {class: 'muted', text: 'Sin reparto registrado.'}))];
                    }

                    const principal = [];
                    const remaining = [];
                    for (const member of members) {
                      // Las primeras ocho posiciones de los créditos son el reparto principal.
                      const {castOrder} = member;
                      const group = Number.isInteger(castOrder) && castOrder >= 0 && castOrder < 8 ? principal : remaining;
                      const label = member.character ? member.name + ' — ' + member.character : member.name;
                      group.push(element('a', {class: 'person-card', href: '#/actor/' + member.actorId},
                        poster(member.profileImageUrl, 'Retrato de ' + member.name, 'person'),
                        element('span', {text: label})));
                    }

                    return [
                      ['Reparto principal', principal],
                      ['Resto del reparto', remaining],
                    ].filter(([, cards]) => cards.length).map(([heading, cards]) => element('section', {class: 'section'},
                      element('h2', {text: heading}),
                      element('div', {class: 'cast-grid'}, ...cards)));
                  }

                  async function renderMovie(id) {
                    const movie = catalog.movies[id]; if (!movie) return setView(element('p', {class: 'empty', text: 'Película no encontrada.'}));
                    const name = 'movies-' + (Number(id) % manifest.movieChunkCount); const chunk = await load(name, 'data/' + name + '.js'); const detail = chunk.movies[id] || {};
                    const imdb = movie.imdbId && element('a', {class: 'button', href: 'https://www.imdb.com/title/' + movie.imdbId + '/', target: '_blank', rel: 'noopener noreferrer', text: 'IMDb'});
                    const trailer = detail.trailerYouTubeKey && element('a', {class: 'button', href: 'https://www.youtube.com/watch?v=' + detail.trailerYouTubeKey, target: '_blank', rel: 'noopener noreferrer', text: 'Tráiler en YouTube'});
                    setView(element('button', {class: 'button', text: '← Volver', onclick: () => history.back()}), element('article', {class: 'movie-detail'}, poster(movie.posterUrl, 'Póster de ' + movie.title), element('div', {class: 'detail-body'}, element('h1', {text: movie.title}), movie.imdbRating != null && element('p', {class: 'muted', text: 'IMDb ' + movie.imdbRating.toFixed(1)}), movie.jellyfinAvailable && element('span', {class: 'owned', title: 'Disponible en mi Biblioteca', text: '✓ La tengo'}), element('p', {text: detail.overview || 'Sin sinopsis registrada.'}), element('div', {class: 'link-list'}, ...linkButtons(detail.links || []), imdb, trailer), element('section', {class: 'section'}, element('h2', {text: 'Géneros'}), element('div', {class: 'chips'}, ...(movie.genres || []).map(genre => element('span', {class: 'chip', text: genre})))), element('section', {class: 'section'}, element('h2', {text: 'Premios'}), (detail.awards || []).length ? element('div', {class: 'chips'}, ...detail.awards.map(award => element('span', {class: 'chip', text: award.body + ' · ' + award.name + ' (' + award.result + ')'}))) : element('p', {class: 'muted', text: 'Sin premios registrados.'})), ...castSections(detail.cast || []))));
                  }
                  async function actorData(id) { const initial = catalog.actorLookup[id]; if (!initial) return null; const chunk = await load('actors-' + initial, 'data/actors-' + initial + '.js'); return (chunk.actors || []).find(actor => String(actor.id) === String(id)) || null; }
                  async function renderActors() { const initial = query().get('inicial') || 'A'; const page = Math.max(0, Number(query().get('pagina') || 0)); const chunk = await load('actors-' + initial, 'data/actors-' + initial + '.js'); const actors = chunk.actors || []; const buttons = Object.keys(catalog.actorInitialCounts).map(letter => element('a', {class: 'button ' + (letter === initial ? 'primary' : ''), href: '#/actores?inicial=' + encodeURIComponent(letter), text: letter + ' (' + format.format(catalog.actorInitialCounts[letter]) + ')'})); const start = page * 300; const pager = element('div', {class: 'pager'}); if (page > 0) pager.append(element('a', {class: 'button', href: '#/actores?inicial=' + encodeURIComponent(initial) + '&pagina=' + (page - 1), text: '← Anterior'})); if (start + 300 < actors.length) pager.append(element('a', {class: 'button', href: '#/actores?inicial=' + encodeURIComponent(initial) + '&pagina=' + (page + 1), text: 'Mostrar más'})); setView(element('h1', {text: 'Actores (' + format.format(actors.length) + ')'}), element('div', {class: 'toolbar'}, ...buttons), pager, element('div', {class: 'collection-list'}, ...actors.slice(start, start + 300).map(actor => element('a', {class: 'collection-card', href: '#/actor/' + actor.id}, poster(actor.profileImageUrl, 'Retrato de ' + actor.name), element('div', {}, element('h3', {text: actor.name}), element('p', {class: 'muted', text: format.format(actor.movies.length) + ' películas'})))))); }
                  async function renderActor(id) { const actor = await actorData(id); if (!actor) return setView(element('p', {class: 'empty', text: 'Actor no encontrado.'})); const cards = actor.movies.map(credit => ({movie: catalog.movies[credit.movieId], character: credit.character})).filter(item => item.movie); setView(element('button', {class: 'button', text: '← Actores', onclick: () => history.back()}), element('article', {class: 'actor-profile'}, poster(actor.profileImageUrl, 'Retrato de ' + actor.name), element('div', {}, element('h1', {text: actor.name}), element('p', {class: 'muted', text: format.format(cards.length) + ' películas registradas en Club HD'}), element('p', {class: 'muted', text: 'Datos biográficos pendientes de enriquecimiento verificable.'}), element('h2', {text: 'Filmografía disponible'}), element('div', {class: 'grid'}, ...cards.map(item => movieCard(item.movie, item.character)))))); }
                  function renderJellyfin() { const available = movies.filter(movie => movie.jellyfinAvailable).sort((left, right) => collator.compare(left.title, right.title)); const page = Math.max(0, Number(query().get('pagina') || 0)); const start = page * 48; const pager = element('div', {class: 'pager'}); if (page > 0) pager.append(element('a', {class: 'button', href: '#/jellyfin?pagina=' + (page - 1), text: '← Anterior'})); if (start + 48 < available.length) pager.append(element('a', {class: 'button', href: '#/jellyfin?pagina=' + (page + 1), text: 'Mostrar más'})); setView(element('h1', {text: 'Lo tengo (' + format.format(available.length) + ' películas)'}), pager, element('div', {class: 'grid movie-grid'}, ...available.slice(start, start + 48).map(movie => movieCard(movie)))); }
                  async function renderCollections() { const collections = await load('collections', 'data/collections.js'); const id = query().get('id'); if (id) { const current = collections.find(item => String(item.id) === id); if (!current) return setView(element('p', {class: 'empty', text: 'Colección no encontrada.'})); return setView(element('button', {class: 'button', text: '← Colecciones', onclick: () => navigate('/colecciones')}), element('h1', {text: current.name + ' (' + current.members.filter(item => item.movieId).length + '/' + current.members.length + ')'}), element('div', {class: 'grid'}, ...current.members.map(member => member.movieId ? movieCard(catalog.movies[member.movieId]) : element('article', {class: 'movie-card'}, element('div', {class: 'poster-placeholder', text: 'Falta'}), element('div', {class: 'card-body'}, element('h3', {text: member.title}), element('span', {class: 'chip', text: 'Falta'})))))); } setView(element('h1', {text: 'Colecciones (' + format.format(collections.length) + ')'}), element('div', {class: 'collection-list'}, ...collections.map(item => element('a', {class: 'collection-card', href: '#/colecciones?id=' + item.id}, poster(item.posterUrl, 'Póster de ' + item.name), element('div', {}, element('h3', {text: item.name}), element('p', {class: 'muted', text: item.members.filter(member => member.movieId).length + '/' + item.members.length + ' películas disponibles'})))))); }
                  async function renderDirectors() { const groups = await load('directors', 'data/directors.js'); setView(element('h1', {text: 'Obras cumbre de sus directores'}), element('div', {class: 'collection-list'}, ...groups.map(group => element('article', {class: 'collection-card'}, poster(group.profileImageUrl, 'Retrato de ' + group.director), element('div', {}, element('h3', {text: group.director}), element('div', {class: 'chips'}, ...group.movieIds.map(id => element('a', {class: 'chip', href: '#/pelicula/' + id, text: catalog.movies[id]?.title || String(id)})))))))); }
                  async function render() { renderNavigation(); try { const path = route().split('?')[0]; if (path === '/catalogo' || !path) renderCatalog(); else if (path === '/jellyfin') renderJellyfin(); else if (path === '/actores') await renderActors(); else if (path.startsWith('/actor/')) await renderActor(path.slice(7)); else if (path === '/colecciones') await renderCollections(); else if (path === '/directores') await renderDirectors(); else if (path.startsWith('/pelicula/')) await renderMovie(path.slice(10)); else renderCatalog(); } catch (error) { console.error(error); setView(element('p', {class: 'empty', text: 'No se pudo cargar esta vista. ' + error.message})); } }
                  window.addEventListener('hashchange', render); render();
                })();
                """;
    }

    private String app() {
        return """
                (()=>{const app=document.querySelector('#app'),nav=document.querySelector('#navigation'),catalog=window.MediaBusca.chunks.get('bootstrap'),manifest=window.MediaBusca.chunks.get('manifest'),fmt=new Intl.NumberFormat('es'),collator=new Intl.Collator('es',{sensitivity:'base',numeric:true}),state={category:'ALL',page:0,quality:'',language:'',genre:'',rating:'',jellyfin:''};const movieList=Object.values(catalog.movies),links=catalog.links,byMovie=new Map();for(const link of links){const list=byMovie.get(link.movieId)||[];list.push(link);byMovie.set(link.movieId,list)}const el=(tag,props={},...children)=>{const node=document.createElement(tag);for(const [key,value] of Object.entries(props)){if(value==null)continue;if(key==='class')node.className=value;else if(key==='text')node.textContent=value;else if(key.startsWith('on'))node.addEventListener(key.slice(2),value);else node.setAttribute(key,value)}node.append(...children.flat().filter(Boolean));return node};const image=(url,alt,klass='poster')=>{if(!url)return el('div',{class:klass+'-placeholder',text:'Sin imagen'});const node=el('img',{class:klass,src:url,alt,loading:'lazy'});node.onerror=()=>node.replaceWith(el('div',{class:klass+'-placeholder',text:'Sin imagen'}));return node};const route=()=>location.hash.replace(/^#/,'')||'/catalogo';const go=hash=>location.hash=hash;const params=()=>new URLSearchParams(route().split('?')[1]||'');const categoryByCode=code=>catalog.categories.find(category=>category.code===code);function mount(...nodes){app.replaceChildren(...nodes);app.focus({preventScroll:false})}function activeNav(){nav.replaceChildren(...[el('a',{class:'nav-link '+(route().startsWith('/catalogo')?'active':'') ,href:'#/catalogo',text:'Catálogo'}),el('a',{class:'nav-link '+(route().startsWith('/actores')||route().startsWith('/actor/')?'active':'') ,href:'#/actores',text:'Actores'}),el('a',{class:'nav-link '+(route().startsWith('/colecciones')?'active':'') ,href:'#/colecciones',text:'Colecciones'}),el('a',{class:'nav-link '+(route().startsWith('/directores')?'active':'') ,href:'#/directores',text:'Obras cumbre'} )])}function select(label,values,value,change){const input=el('select',{onchange:event=>change(event.target.value)});input.append(el('option',{value:'',text:'Todos'}),...values.map(item=>el('option',{value:item,text:item})));input.value=value;return el('label',{text:label},input)}function catalogControls(){const qualities=[...new Set(links.map(link=>link.quality).filter(Boolean))].sort(collator.compare),languages=[...new Set(links.flatMap(link=>link.languages||[]))].sort(collator.compare),genres=[...new Set(movieList.flatMap(movie=>movie.genres||[]))].sort(collator.compare);const categories=catalog.categories.map(category=>category.code);const categorySelect=el('select',{onchange:event=>{state.category=event.target.value;state.page=0;render()}});categorySelect.append(...catalog.categories.map(category=>el('option',{value:category.code,text:category.name})));categorySelect.value=state.category;return el('div',{class:'filters'},el('label',{text:'Categoría'},categorySelect),select('Idioma del enlace',languages,state.language,value=>{state.language=value;state.category='ALL';state.page=0;render()}),select('Calidad / resolución',qualities,state.quality,value=>{state.quality=value;state.category='ALL';state.page=0;render()}),select('Género',genres,state.genre,value=>{state.genre=value;state.category='ALL';state.page=0;render()}),select('Rating IMDb',['0–1.9','2–2.9','3–3.9','4–4.9','5–5.9','6–6.9','7–7.9','8–8.9','9–10'],state.rating,value=>{state.rating=value;state.category='ALL';state.page=0;render()}),select('Biblioteca',['Disponible','No disponible'],state.jellyfin,value=>{state.jellyfin=value;state.category='ALL';state.page=0;render()}))}function visibleMovies(){const category=categoryByCode(state.category)||categoryByCode('ALL'),allowed=new Set(category.movieIds);return movieList.filter(movie=>{if(!allowed.has(Number(movie.id)))return false;const movieLinks=byMovie.get(Number(movie.id))||[];if(state.quality&&!movieLinks.some(link=>link.quality===state.quality))return false;if(state.language&&!movieLinks.some(link=>(link.languages||[]).includes(state.language)))return false;if(state.genre&&!(movie.genres||[]).includes(state.genre))return false;if(state.jellyfin==='Disponible'&&!movie.jellyfinAvailable)return false;if(state.jellyfin==='No disponible'&&movie.jellyfinAvailable)return false;if(state.rating){const [minimum]=state.rating.split('–').map(Number);if(typeof movie.imdbRating!=='number'||movie.imdbRating<minimum||movie.imdbRating>=minimum+2)return false}return true}).sort((a,b)=>collator.compare(a.title,b.title))}function movieCard(movie,character){const linksForMovie=byMovie.get(Number(movie.id))||[];return el('article',{class:'movie-card'},image(movie.posterUrl,'Póster de '+movie.title),el('div',{class:'card-body'},el('h3',{text:movie.title}),character&&el('p',{class:'muted',text:character}),el('div',{class:'chips'},...(movie.genres||[]).slice(0,3).map(genre=>el('span',{class:'chip',text:genre})),movie.imdbRating!=null&&el('span',{class:'chip',text:'IMDb '+movie.imdbRating.toFixed(1)})),el('button',{class:'button secondary',text:'Ver ficha',onclick:()=>go('/pelicula/'+movie.id)}),linksForMovie[0]&&el('a',{class:'button link',href:linksForMovie[0].url,target:'_blank',rel:'noopener noreferrer',text:'Club HD'})))}function renderCatalog(){const movies=visibleMovies(),perPage=48,start=state.page*perPage,shown=movies.slice(start,start+perPage),category=categoryByCode(state.category);const heading=el('h1',{text:(category?.name||'Catálogo')+' ('+fmt.format(movies.length)+' películas)'}),grid=el('div',{class:'grid'},...shown.map(movie=>movieCard(movie))),pager=el('div',{class:'pager'});if(state.page>0)pager.append(el('button',{class:'button',text:'← Anterior',onclick:()=>{state.page--;render()}}));if(start+perPage<movies.length)pager.append(el('button',{class:'button',text:'Cargar más',onclick:()=>{state.page++;render()}}));mount(heading,catalogControls(),pager,grid,shown.length?null:el('p',{class:'empty',text:'No hay películas que coincidan con los filtros.'}))}async function detail(movieId){const movie=catalog.movies[movieId];if(!movie)return mount(el('p',{class:'empty',text:'Película no encontrada. '}));const name='movies-'+(Number(movieId)%manifest.movieChunkCount),chunk=await window.MediaBusca.load(name,'data/'+name+'.js'),detail=chunk.movies[movieId]||{},back=el('button',{class:'button',text:'← Catálogo',onclick:()=>history.back()}),clubLinks=(detail.links||[]).map(link=>el('a',{class:'button primary',href:link.url,target:'_blank',rel:'noopener noreferrer',text:'Abrir en Club HD'+(link.quality?' · '+link.quality:'')+(link.languages?.length?' · '+link.languages.join('/'):'')}));const cast=el('div',{class:'cast-grid'},...(detail.cast||[]).map(member=>el('a',{class:'person-card',href:'#/actor/'+member.actorId},member.profileImageUrl?image(member.profileImageUrl,'Retrato de '+member.name,'person'):el('span',{class:'person-placeholder',text:member.name.slice(0,1)}),el('span',{text:member.name+(member.character?' — '+member.character:'')}))));mount(back,el('article',{class:'movie-detail'},image(movie.posterUrl,'Póster de '+movie.title),el('div',{class:'detail-body'},el('h1',{text:movie.title}),movie.imdbRating!=null&&el('p',{class:'muted',text:'IMDb '+movie.imdbRating.toFixed(1)}),el('p',{text:detail.overview||'Sin sinopsis registrada.'}),el('div',{class:'link-list'},clubLinks,movie.imdbId&&el('a',{class:'button',href:'https://www.imdb.com/title/'+movie.imdbId+'/',target:'_blank',rel:'noopener noreferrer',text:'IMDb'}),detail.trailerYouTubeKey&&el('a',{class:'button',href:'https://www.youtube.com/watch?v='+detail.trailerYouTubeKey,target:'_blank',rel:'noopener noreferrer',text:'Tráiler en YouTube'})),el('section',{class:'section'},el('h2',{text:'Géneros'}),el('div',{class:'chips'},...(movie.genres||[]).map(genre=>el('span',{class:'chip',text:genre})))),el('section',{class:'section'},el('h2',{text:'Premios'}),(detail.awards||[]).length?el('div',{class:'chips'},...detail.awards.map(award=>el('span',{class:'chip',text:award.body+' · '+award.name+' ('+award.result+')'}))):el('p',{class:'muted',text:'Sin premios registrados.'})),el('section',{class:'section'},el('h2',{text:'Reparto registrado'}),cast))))}async function actors(){const selected=params().get('inicial')||'A',name='actors-'+selected,chunk=await window.MediaBusca.load(name,'data/'+name+'.js'),list=chunk.actors||[],buttons=Object.keys(catalog.actorInitialCounts).map(initial=>el('a',{class:'button '+(initial===selected?'primary':''),href:'#/actores?inicial='+encodeURIComponent(initial),text:initial+' ('+fmt.format(catalog.actorInitialCounts[initial])+')'}));mount(el('h1',{text:'Actores ('+fmt.format(Object.values(catalog.actorInitialCounts).reduce((total,count)=>total+count,0))+')'}),el('div',{class:'toolbar'},...buttons),el('div',{class:'collection-list'},...list.slice(0,300).map(actor=>el('a',{class:'collection-card',href:'#/actor/'+actor.id},image(actor.profileImageUrl,'Retrato de '+actor.name),el('div',{},el('h3',{text:actor.name}),el('p',{class:'muted',text:fmt.format(actor.movies.length)+' películas'}))))))}async function actor(actorId){const initial=catalog.actorLookup[actorId];if(!initial)return mount(el('p',{class:'empty',text:'Actor no encontrado.'}));const chunk=await window.MediaBusca.load('actors-'+initial,'data/actors-'+initial+'.js'),actor=(chunk.actors||[]).find(item=>String(item.id)===String(actorId));if(!actor)return mount(el('p',{class:'empty',text:'Actor no encontrado.'}));const credits=[...actor.movies].sort((a,b)=>Number(a.castOrder)-Number(b.castOrder)),movies=credits.map(credit=>({movie:catalog.movies[credit.movieId],character:credit.character})).filter(item=>item.movie);mount(el('button',{class:'button',text:'← Actores',onclick:()=>history.back()}),el('article',{class:'actor-profile'},image(actor.profileImageUrl,'Retrato de '+actor.name),el('div',{},el('h1',{text:actor.name}),el('p',{class:'muted',text:fmt.format(movies.length)+' películas registradas en Club HD'}),el('p',{class:'muted',text:'Datos biográficos pendientes de enriquecimiento verificable.'}),el('h2',{text:'Filmografía disponible'}),el('div',{class:'grid'},...movies.map(item=>movieCard(item.movie,item.character))))))}async function collections(){const chunk=await window.MediaBusca.load('collections','data/collections.js'),collections=chunk||[];const collectionId=params().get('id');if(collectionId){const current=collections.find(collection=>String(collection.id)===collectionId);if(!current)return mount(el('p',{class:'empty',text:'Colección no encontrada.'}));return mount(el('button',{class:'button',text:'← Colecciones',onclick:()=>go('/colecciones')}),el('h1',{text:current.name+' ('+current.members.filter(member=>member.movieId).length+'/'+current.members.length+')'}),el('div',{class:'grid'},...current.members.map(member=>member.movieId?movieCard(catalog.movies[member.movieId]):el('article',{class:'movie-card'},el('div',{class:'poster-placeholder',text:'Falta'}),el('div',{class:'card-body'},el('h3',{text:member.title+(member.year?' ('+member.year+')':'')}),el('span',{class:'chip',text:'Falta'}))))))}mount(el('h1',{text:'Colecciones ('+fmt.format(collections.length)+')'}),el('div',{class:'collection-list'},...collections.map(collection=>el('a',{class:'collection-card',href:'#/colecciones?id='+collection.id},image(collection.posterUrl,'Póster de '+collection.name),el('div',{},el('h3',{text:collection.name}),el('p',{class:'muted',text:collection.members.filter(member=>member.movieId).length+'/'+collection.members.length+' películas disponibles'}))))))}async function directors(){const groups=await window.MediaBusca.load('directors','data/directors.js');mount(el('h1',{text:'Obras cumbre de sus directores'}),el('div',{class:'collection-list'},...groups.map(group=>el('article',{class:'collection-card'},image(group.profileImageUrl,'Retrato de '+group.director),el('div',{},el('h3',{text:group.director}),el('div',{class:'chips'},...group.movieIds.map(id=>el('a',{class:'chip',href:'#/pelicula/'+id,text:catalog.movies[id]?.title||String(id)})))))))}async function render(){activeNav();try{const path=route().split('?')[0];if(path==='/catalogo'||path==='')return renderCatalog();if(path==='/actores')return actors();if(path.startsWith('/actor/'))return actor(path.slice(7));if(path==='/colecciones')return collections();if(path==='/directores')return directors();if(path.startsWith('/pelicula/'))return detail(path.slice(10));return renderCatalog()}catch(error){console.error(error);mount(el('p',{class:'empty',text:'No se pudo cargar esta vista. '+error.message}))}}window.addEventListener('hashchange',render);render()})();
                """;
    }
}
