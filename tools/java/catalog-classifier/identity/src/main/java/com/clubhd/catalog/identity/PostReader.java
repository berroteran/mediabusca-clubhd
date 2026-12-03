package com.clubhd.catalog.identity;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;
import org.jsoup.nodes.TextNode;
import org.jsoup.select.NodeTraversor;
import org.jsoup.select.NodeVisitor;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Extracts identity evidence only from a thread's main post, never its replies. */
public final class PostReader {
    private static final Pattern YEAR = Pattern.compile("(?<!\\d)((?:18|19|20)\\d{2})(?!\\d)");
    private static final Pattern HEADER_YEAR = Pattern.compile("[\\[(]((?:18|19|20)\\d{2})(?:\\s*[-–/]\\s*(?:18|19|20)?\\d{2})?[\\])]");
    private static final String LABELS = "T[ií]tulo\\s+original|T[ií]tulos?\\s+alternativos?|Otros?\\s+t[ií]tulos?|T[ií]tulo|A[nñ]o|"
            + "Direcci[oó]n|Directores?|Director(?:es)?|Reparto|Int[eé]rpretes|Actores|Pa[ií]s(?:es)?|G[eé]nero(?:s)?|"
            + "Tipo|Duraci[oó]n|Sinopsis|Argumento|Productoras?|Distribuidoras?|Compa[nñ][ií]as?|Companies|"
            + "Production\\s+companies|Producci[oó]n|Production|Coproducci[oó]n|Empresas?|Guion|Gui[oó]n|M[uú]sica|Fotograf[ií]a|"
            + "Premios|Cr[ií]ticas|Calidad|Formato|Idioma(?:s)?|Subt[ií]tulos|Tama[nñ]o|Peso|Resoluci[oó]n|Enlaces|Capturas";
    private static final Pattern LABEL = Pattern.compile("(?iu)(?<![\\p{L}\\p{N}])(" + LABELS + ")(?:[ \\t]*:[ \\t]*|[ \\t]*\\R[ \\t]*)");
    private static final Pattern IMDB_PATH = Pattern.compile("^/(?:[a-z]{2}(?:-[a-z]{2})?/)?title/(tt\\d{7,})(?:/|$)", Pattern.CASE_INSENSITIVE);
    private static final Pattern TMDB_PATH = Pattern.compile("^/(?:[a-z]{2}(?:-[A-Z]{2})?/)?(movie|tv)/(\\d+)(?:[-/]|$)");
    private static final Set<String> BLOCKS = Set.of("div", "p", "li", "tr", "h1", "h2", "h3", "h4", "center", "section", "dt", "dd");
    private static final Pattern LABEL_ONLY = Pattern.compile("(?iu)^(?:" + LABELS + ")$");
    private static final Pattern IDENTITY_SECTION_END = Pattern.compile(
            "(?imu)^[ \\t]*(?:Sinopsis|Argumento|(?:Spoiler[ \\t]*:[ \\t]*)?Media[ \\t]*Info|"
                    + "Datos[ \\t]+t[eé]cnicos|Informaci[oó]n[ \\t]+t[eé]cnica|Capturas|Descargas?|Enlaces)"
                    + "[ \\t]*(?::|\\R|$)");
    private static final Pattern CINEMA_EDITION = Pattern.compile(
            "(?imu)^[ \\t]*(?:adaptaci[oó]n[ \\t]+para[ \\t]+el[ \\t]+cine|versi[oó]n[ \\t]+cinematogr[aá]fica)[^\\r\\n]{0,220}");
    private final EvidenceStore store;

    public PostReader(EvidenceStore store) { this.store = store; }

    public Post read(String url) throws Exception {
        EvidenceStore.Fetch fetched = store.fetch(url, Map.of());
        if (fetched.httpStatus() != 200 || fetched.error() != null) {
            return empty(url, fetched.snapshotPath(), fetched.httpStatus(), fetched.error() == null ? "HTTP_" + fetched.httpStatus() : fetched.error());
        }
        Post parsed = parse(url, fetched.bodyString(), fetched.snapshotPath());
        return new Post(parsed.url(), parsed.snapshotPath(), fetched.httpStatus(), parsed.error(), parsed.facts(),
                parsed.imdbIds(), parsed.tmdbIds(), parsed.aliases(), parsed.years(), parsed.directors(), parsed.actors(), parsed.contentType());
    }

    public Post parse(String url, String html, String snapshotPath) {
        Document document = Jsoup.parse(html == null ? "" : html, url);
        Element main = mainPost(document, url);
        if (main == null) return empty(url, snapshotPath, 200, "PARSE_NO_MAIN_POST");
        Element body = main.clone();
        body.select("blockquote, .bbCodeBlock--quote, .quote, .message-signature, .signature, .related, .relatedThreads, .related-threads, script, style").remove();
        String path = main.cssSelector();
        List<Fact> facts = new ArrayList<>();
        Set<String> aliases = new LinkedHashSet<>(), imdb = new LinkedHashSet<>();
        Set<Integer> tmdb = new LinkedHashSet<>(), bodyYears = new LinkedHashSet<>(), headerYears = new LinkedHashSet<>();
        Set<String> directors = new LinkedHashSet<>(), actors = new LinkedHashSet<>();
        Element heading = document.selectFirst("h1.p-title-value");
        if (heading == null) heading = document.select("h1").stream()
                .filter(element -> element.closest(".notices, .notice, .banner-oferta, .banner-oferta-container, .message-signature") == null)
                .findFirst().orElse(null);
        String headingText = heading == null ? "" : heading.text().trim();
        if (!headingText.isBlank()) {
            facts.add(new Fact("header_title", headingText, heading.cssSelector()));
            Matcher matcher = HEADER_YEAR.matcher(headingText);
            if (matcher.find()) {
                headerYears.add(Integer.valueOf(matcher.group(1)));
                facts.add(new Fact("header_year", matcher.group(1), heading.cssSelector()));
                addTitleHypotheses(headingText.substring(0, matcher.start()).trim(), heading.cssSelector(), facts, aliases);
            } else addTitleHypotheses(headingText, heading.cssSelector(), facts, aliases);
        }
        for (Element link : body.select("a[href]")) extractId(link.attr("abs:href"), path + " a[href='" + link.attr("href") + "']", facts, imdb, tmdb);
        Element identityText = body.clone();
        identityText.select("pre, code, .bbCodeBlock--code, .bbCodeCode").remove();
        String fullText = structuredText(identityText);
        String text = fullText;
        Matcher sectionEnd = IDENTITY_SECTION_END.matcher(text);
        if (sectionEnd.find()) text = text.substring(0, sectionEnd.start());
        Matcher labels = LABEL.matcher(text);
        List<LabelValue> fields = new ArrayList<>();
        int previousStart = -1;
        String previousLabel = null;
        while (labels.find()) {
            if (previousLabel != null) fields.add(new LabelValue(previousLabel, text.substring(previousStart, labels.start()).trim()));
            previousLabel = labels.group(1);
            previousStart = labels.end();
        }
        if (previousLabel != null) fields.add(new LabelValue(previousLabel, text.substring(previousStart).trim()));
        List<String> typeDeclarations = new ArrayList<>();
        for (LabelValue field : fields) {
            String key = Titles.normalizeAccentPermissive(field.label());
            String value = field.value();
            if (value.isBlank()) continue;
            String sourcePath = path + " / label[" + field.label() + "]";
            if (key.equals("ano")) {
                String yearLine = value.split("\\R", 2)[0].trim();
                facts.add(new Fact("body_year_text", yearLine, sourcePath));
                Matcher year = YEAR.matcher(yearLine);
                while (year.find()) {
                    bodyYears.add(Integer.valueOf(year.group(1)));
                    facts.add(new Fact("body_year", year.group(1), sourcePath));
                }
            } else if (key.startsWith("titulo") || key.startsWith("otro titulo") || key.startsWith("otros titulos")) {
                String firstLine = value.split("\\R", 2)[0].trim();
                facts.add(new Fact(key.equals("titulo original") ? "original_title" : "alternate_title", firstLine, sourcePath));
                addTitleHypotheses(firstLine, sourcePath, facts, aliases);
            } else if (key.equals("direccion") || key.startsWith("director")) {
                facts.add(new Fact("director_text", value, sourcePath));
                for (String name : names(value)) { directors.add(name); facts.add(new Fact("director", name, sourcePath)); }
            } else if (Set.of("reparto", "interpretes", "actores").contains(key)) {
                if (Set.of("animation", "animacion", "documental", "documentary").contains(Titles.normalizeAccentPermissive(value))) {
                    facts.add(new Fact("cast_type_indicator", value, sourcePath));
                    typeDeclarations.add(value);
                } else {
                    for (String name : names(value)) {
                        actors.add(name);
                        facts.add(new Fact("actor", name, sourcePath));
                    }
                }
            } else if (key.startsWith("compania") || key.startsWith("productora") || key.startsWith("distribuidora")
                    || Set.of("companies", "production companies", "produccion", "production", "coproduccion", "empresa", "empresas").contains(key)) {
                facts.add(new Fact("production_companies_text", value, sourcePath));
            } else if (key.equals("tipo") || key.startsWith("genero")) {
                String declaration = value.lines().map(String::trim).filter(line -> !line.isEmpty()).findFirst().orElse("");
                facts.add(new Fact(key.startsWith("genero") ? "genre_text" : "type_text", value, sourcePath));
                facts.add(new Fact("content_type_declared", declaration, sourcePath));
                typeDeclarations.add(declaration);
            }
        }
        String type = contentType(headingText, typeDeclarations);
        Matcher cinemaEdition = CINEMA_EDITION.matcher(fullText);
        String cinemaDeclaration = cinemaEdition.find() ? cinemaEdition.group().trim() : null;
        boolean movieHeading = Titles.normalizeAccentPermissive(headingText).matches(".*\\bthe movie\\b.*");
        if (type.equals("TV") && (movieHeading || cinemaDeclaration != null)) {
            if (cinemaDeclaration != null) facts.add(new Fact("cinema_edition_text", cinemaDeclaration, path + " / cinema-edition-declaration"));
            facts.add(new Fact("type_conflict", "TV/miniseries declaration conflicts with "
                    + (movieHeading ? "source heading: " + headingText : "cinema edition: " + cinemaDeclaration), path + " / content-type-context"));
            type = "CONFLICT";
        }
        bodyYears.addAll(headerYears);
        return new Post(url, snapshotPath, 200, null, List.copyOf(facts), Collections.unmodifiableSet(new LinkedHashSet<>(imdb)), Collections.unmodifiableSet(new LinkedHashSet<>(tmdb)),
                List.copyOf(aliases), List.copyOf(bodyYears), List.copyOf(directors), List.copyOf(actors), type);
    }

    static Element mainPost(Document document, String url) {
        if (isLaterPage(url)) return null;
        Element canonical = document.selectFirst("link[rel=canonical][href]");
        if (canonical != null && isLaterPage(canonical.absUrl("href"))) return null;
        for (Element current : document.select(".pageNav-page--current, .pageNavSimple-el--current, [aria-current=page]")) {
            Matcher number = Pattern.compile("\\d+").matcher(current.text());
            if (number.find() && Integer.parseInt(number.group()) > 1) return null;
        }
        Element article = document.selectFirst("article.message-threadStarter, article.message--threadStarter, article[data-thread-starter=true]");
        if (article == null) {
            article = document.selectFirst("article.message, article[data-content^=post-]");
            if (article == null || !isFirstPost(article)) return null;
            if (!isThreadFirstPageUrl(url) && (canonical == null || !isThreadFirstPageUrl(canonical.absUrl("href")))) return null;
        }
        Element body = article.selectFirst(".message-body .bbWrapper");
        return body == null ? article.selectFirst(".message-body") : body;
    }

    private static boolean isFirstPost(Element article) {
        if (article.attr("data-position").equals("0") || article.attr("data-post-position").equals("0")) return true;
        return article.select(".message-attribution-opposite a").stream().anyMatch(link -> link.text().trim().matches("#\\s*1"));
    }

    private static boolean isThreadFirstPageUrl(String url) {
        try { return URI.create(url).getPath().matches("/threads/[^/]+/?") && !isLaterPage(url); }
        catch (IllegalArgumentException ignored) { return false; }
    }

    private static boolean isLaterPage(String url) {
        try {
            URI uri = URI.create(url);
            Matcher pagePath = Pattern.compile("/page-(\\d+)(?:/|$)").matcher(uri.getPath());
            if (pagePath.find() && Integer.parseInt(pagePath.group(1)) > 1) return true;
            String query = uri.getRawQuery();
            if (query != null) {
                Matcher pageQuery = Pattern.compile("(?:^|&)(?:page|_page)=(\\d+)(?:&|$)").matcher(query);
                while (pageQuery.find()) if (Integer.parseInt(pageQuery.group(1)) > 1) return true;
            }
        } catch (IllegalArgumentException ignored) { return true; }
        return false;
    }

    private static void extractId(String url, String path, List<Fact> facts, Set<String> imdb, Set<Integer> tmdb) {
        try {
            URI uri = URI.create(url);
            String host = uri.getHost();
            if (host == null || !("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))) return;
            Matcher match;
            if ((host.equalsIgnoreCase("imdb.com") || host.equalsIgnoreCase("www.imdb.com")) && (match = IMDB_PATH.matcher(uri.getPath())).find()) {
                imdb.add(match.group(1)); facts.add(new Fact("imdb_id", match.group(1), path));
            } else if ((host.equalsIgnoreCase("themoviedb.org") || host.equalsIgnoreCase("www.themoviedb.org")) && (match = TMDB_PATH.matcher(uri.getPath())).find()) {
                int id = Integer.parseInt(match.group(2));
                if (id <= 0) return;
                if (match.group(1).equals("movie")) tmdb.add(id);
                facts.add(new Fact(match.group(1).equals("movie") ? "tmdb_id" : "tmdb_tv_id", Integer.toString(id), path));
            }
        } catch (IllegalArgumentException ignored) { /* Invalid links are not identity evidence. */ }
    }

    private static List<String> names(String value) {
        Set<String> names = new LinkedHashSet<>();
        for (String token : value.split("[,;\\r\\n|·]+")) {
            String name = token.replaceAll("(?iu)\\s+(?:como|as)\\s+.*$", "").replaceAll("\\.{3,}.*$", "").trim();
            name = name.replaceAll("(?iu)\\bver\\s+(?:el\\s+)?reparto\\s+completo.*$", "").trim();
            if (!name.isBlank() && name.length() <= 160 && !name.matches(".*https?://.*")) names.add(name);
        }
        return List.copyOf(names);
    }

    private static void addTitleHypotheses(String literal, String path, List<Fact> facts, Set<String> aliases) {
        for (Titles.Variant variant : Titles.variants(literal)) {
            aliases.add(variant.value());
            if (!variant.rule().equals("LITERAL")) {
                facts.add(new Fact("title_candidate_hypothesis", variant.value(), path + " / " + variant.rule()));
                facts.add(new Fact("title_candidate_rule", variant.rule() + ": " + literal + " => " + variant.value(), path));
            }
        }
        for (String tag : Titles.editionTags(literal)) facts.add(new Fact("source_edition_text", tag, path));
    }

    static String structuredText(Element body) {
        StringBuilder text = new StringBuilder();
        NodeTraversor.traverse(new NodeVisitor() {
            @Override public void head(Node node, int depth) {
                if (node instanceof TextNode value) text.append(value.getWholeText());
                else if (node instanceof Element element && element.tagName().equals("br")) text.append('\n');
                else if (node instanceof Element element && element.tagName().equals("img")) {
                    // Section banners may carry the only HTML marker before a
                    // plot. Recognise the marker, never transcribe image pixels
                    // or treat an image's filename as creative/title metadata.
                    String marker = imageSectionMarker(element);
                    if (marker != null) text.append('\n').append(marker).append('\n');
                }
            }
            @Override public void tail(Node node, int depth) {
                if (node instanceof Element element && BLOCKS.contains(element.tagName())) text.append('\n');
                else if (node instanceof Element element && Set.of("td", "th").contains(element.tagName())) text.append(' ');
                else if (node instanceof Element element && Set.of("b", "strong").contains(element.tagName())
                        && LABEL_ONLY.matcher(element.text().trim()).matches()) text.append(": ");
            }
        }, body);
        return text.toString().replace('\u00a0', ' ');
    }

    private static String imageSectionMarker(Element image) {
        for (String attribute : List.of("alt", "src", "data-src")) {
            String value = image.attr(attribute);
            if (attribute.equals("alt") && value.strip().matches("(?iu)Sinopsis|Argumento|Media[ _-]*Info")) return value.strip();
            String basename;
            try {
                String sourcePath = URI.create(value).getPath();
                if (sourcePath == null) continue;
                basename = sourcePath.substring(sourcePath.lastIndexOf('/') + 1);
            } catch (IllegalArgumentException invalid) { continue; }
            Matcher marker = Pattern.compile("(?iu)^(?:\\d+[ _-]*)?(sinopsis|argumento|media[ _-]*info)\\.(?:png|jpe?g|gif|webp)$").matcher(basename);
            if (marker.matches()) return marker.group(1).replaceAll("[ _-]", "");
        }
        return null;
    }

    private static String contentType(String heading, List<String> declarations) {
        String declared = Titles.normalizeAccentPermissive(String.join("\n", declarations));
        if (Pattern.compile("\\b(?:coleccion|collection|saga completa|trilogia|duologia|pack)\\b").matcher(declared).find()) return "COLLECTION";
        if (Pattern.compile("\\b(?:serie de tv|tv series|miniserie|miniseries|serie de television|serie online|serie web|web series|webserie)\\b").matcher(declared).find()) return "TV";
        String key = Titles.normalizeAccentPermissive(heading);
        if (key.matches(".*\\b(?:coleccion completa|saga completa|trilogia completa|duologia completa|complete collection|complete saga)\\b.*")) return "COLLECTION";
        boolean yearRange = Pattern.compile("[\\[(](?:18|19|20)\\d{2}\\s*[-–/]\\s*(?:18|19|20)?\\d{2}[\\])]").matcher(heading).find();
        if (yearRange && Pattern.compile("\\b(?:coleccion|collection|saga|trilogia|duologia|pack)\\b").matcher(key).find()) return "COLLECTION";
        if (key.matches(".*\\b(?:temporada|season)\\s+\\d{1,2}\\b.*")
                || key.matches(".*\\bcomplete (?:first|second|third|fourth|fifth|sixth|seventh|eighth|ninth|tenth) season\\b.*")
                || key.matches(".*\\b(?:serie de tv|tv series|miniserie|miniseries|serie de television)\\b.*")) return "TV";
        if (Pattern.compile("\\b(?:largometraje|pelicula|feature film)\\b").matcher(declared).find()) return "MOVIE";
        return "UNKNOWN";
    }

    private static Post empty(String url, String snapshotPath, int status, String error) {
        return new Post(url, snapshotPath, status, error, List.of(), Set.of(), Set.of(), List.of(), List.of(), List.of(), List.of(), "UNKNOWN");
    }

    private record LabelValue(String label, String value) { }
    public record Fact(String field, String value, String path) { }
    public record Post(String url, String snapshotPath, int httpStatus, String error, List<Fact> facts,
                       Set<String> imdbIds, Set<Integer> tmdbIds, List<String> aliases, List<Integer> years,
                       List<String> directors, List<String> actors, String contentType) { }
}
