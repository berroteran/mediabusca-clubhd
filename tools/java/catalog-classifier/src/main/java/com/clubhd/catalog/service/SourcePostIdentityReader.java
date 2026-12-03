package com.clubhd.catalog.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.jsoup.Jsoup;
import org.jsoup.nodes.*;
import org.jsoup.select.NodeTraversor;
import org.jsoup.select.NodeVisitor;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.text.Normalizer;
import java.time.Duration;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Bibliographic evidence from the first Club-HD post, never an identity decision. */
public final class SourcePostIdentityReader {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private static final Pattern THREAD = Pattern.compile("/threads/(?:[^/?#]+\\.)?(\\d+)/?");
    private static final Pattern IMDB = Pattern.compile("^/(?:[a-z]{2}(?:-[a-z]{2})?/)?title/(tt[0-9]{5,12})(?:/|$)", Pattern.CASE_INSENSITIVE);
    private static final Pattern TMDB = Pattern.compile("^/(?:[a-z]{2}(?:-[a-z]{2})?/)?(movie|tv)/([0-9]+)(?:[-/]|$)", Pattern.CASE_INSENSITIVE);
    private static final Pattern VISIBLE_URL = Pattern.compile("https?://[^\\s<>\"']+", Pattern.CASE_INSENSITIVE);
    private static final Pattern LABELLED_IMDB = Pattern.compile("(?iu)\\bIMDB(?:[ \\t]+ID)?\\s*[:#=–-]?\\s*(tt[0-9]{5,12})\\b");
    private static final Pattern YEAR = Pattern.compile("(?<![0-9])((?:18|19|20)[0-9]{2})(?![0-9])");
    private static final Pattern HEADER_YEAR = Pattern.compile("[\\[(]((?:18|19|20)[0-9]{2})(?:[ \\t]*[-–/][ \\t]*(?:18|19|20)?[0-9]{2})?[\\])]");
    private static final String LABELS = "T[ií]tulo\\s+original|T[ií]tulos?\\s+alternativos?|Otros?\\s+t[ií]tulos?|"
            + "T[ií]tulo(?:\\s+en\\s+latino)?|Original\\s+title|Also\\s+known\\s+as|A[nñ]o|Year|"
            + "Direcci[oó]n|Director(?:es|s)?|Reparto|Int[eé]rpretes|Actores|Cast|Actors|Duraci[oó]n|Runtime|Running\\s+time|"
            + "Sinopsis|Argumento|Synopsis|Plot|Pa[ií]s(?:es)?|G[eé]neros?|Tipo|Guion|Gui[oó]n|Writer(?:s)?|M[uú]sica|Fotograf[ií]a|"
            + "Productoras?|Distribuidoras?|Compa[nñ][ií]as?|Companies|Production\\s+companies|Producci[oó]n|Production|Coproducci[oó]n|"
            + "Premios|Cr[ií]ticas|Calidad|Formato|Idiomas?|Subt[ií]tulos|Tama[nñ]o|Peso|Resoluci[oó]n|Enlaces|Capturas|Trailer|Tr[aá]iler|IMDB";
    private static final Pattern FIELD = Pattern.compile("(?iu)(?<![\\p{L}\\p{N}])(" + LABELS + ")(?:[ \\t]*:[ \\t]*|[ \\t]*\\R[ \\t]*)");
    private static final Pattern FIELD_ONLY = Pattern.compile("(?iu)^(?:" + LABELS + ")$");
    private static final Pattern TECHNICAL = Pattern.compile("(?imu)^[ \\t]*(?:(?:Spoiler[ \\t]*:[ \\t]*)?Media[ _-]*Info|"
            + "Datos[ \\t]+t[eé]cnicos|Informaci[oó]n[ \\t]+t[eé]cnica|Capturas|Descargas?|Enlaces)[ \\t]*(?::|\\R|$)");
    private static final Set<String> BLOCKS = Set.of("div", "p", "li", "tr", "h1", "h2", "h3", "h4", "center", "section", "dt", "dd");
    private static final String UNSAFE = "blockquote,.bbCodeBlock--quote,.quote,.message-signature,.signature,.related,"
            + ".relatedThreads,.related-threads,script,style,nav,aside,footer,form,[hidden]";
    private static final String CODE = "pre,code,.bbCodeBlock--code,.bbCodeCode";

    private SourcePostIdentityReader() { }

    public static JsonNode parse(String url, String html) {
        ObjectNode result = empty(url, html, "PARSE_NO_MAIN_POST", "FIRST_POST_NOT_FOUND");
        URI requested = threadUri(url);
        if (requested == null) return reason(result, "INVALID_SOURCE_URL", "HTTPS_CLUB_HD_FIRST_THREAD_PAGE_REQUIRED");
        Document document = Jsoup.parse(html == null ? "" : html, requested.toString());
        Element canonical = document.selectFirst("link[rel=canonical][href]");
        if (canonical != null) {
            URI target = threadUri(canonical.absUrl("href"));
            if (target == null || !threadId(requested).equals(threadId(target)))
                return reason(result, "PARSE_NO_MAIN_POST", "CANONICAL_THREAD_OR_PAGE_MISMATCH");
        }
        for (Element page : document.select(".pageNav-page--current,.pageNavSimple-el--current,[aria-current=page]")) {
            Matcher number = Pattern.compile("[0-9]+").matcher(page.text());
            if (number.find() && !"1".equals(number.group()))
                return reason(result, "PARSE_NO_MAIN_POST", "NOT_FIRST_THREAD_PAGE");
        }
        Element article = document.selectFirst("article.message--post,article.message[data-content^=post-],article[data-content^=post-]");
        if (article == null || !isFirstPost(article)) {
            if (document.selectFirst("form[action*=login],form[action*=signin],form#login") != null)
                return reason(result, "LOGIN_REQUIRED", "LOGIN_FORM_WITHOUT_FIRST_POST");
            return result;
        }
        Element main = article.selectFirst(".message-body .bbWrapper");
        if (main == null) return reason(result, "PARSE_NO_MAIN_POST", "FIRST_POST_BODY_WRAPPER_MISSING");
        Element body = main.clone(); body.select(UNSAFE).remove();
        Element identity = body.clone(); identity.select(CODE).remove();
        String fullText = structuredText(body), identityText = structuredText(identity);
        Set<String> aliases = new LinkedHashSet<>(), directors = new LinkedHashSet<>(), actors = new LinkedHashSet<>(), imdb = new LinkedHashSet<>();
        Set<Integer> years = new LinkedHashSet<>(), tmdb = new LinkedHashSet<>(), tmdbTv = new LinkedHashSet<>();
        Element heading = document.selectFirst("h1.p-title-value");
        String title = heading == null ? "" : heading.text().strip();
        if (!title.isBlank()) {
            result.put("heading", title);
            Matcher headerYear = HEADER_YEAR.matcher(title);
            if (headerYear.find()) { years.add(Integer.parseInt(headerYear.group(1))); title = title.substring(0, headerYear.start()).strip(); }
            if (!title.isBlank()) aliases.add(title);
        }
        for (Element link : identity.select("a[href]")) extractIds(link.absUrl("href"), imdb, tmdb, tmdbTv);
        Matcher urls = VISIBLE_URL.matcher(identityText);
        while (urls.find()) extractIds(urls.group().replaceAll("[),.;!?]+$", ""), imdb, tmdb, tmdbTv);
        Matcher plaintext = LABELLED_IMDB.matcher(identityText);
        while (plaintext.find()) imdb.add(plaintext.group(1).toLowerCase(Locale.ROOT));

        Matcher end = TECHNICAL.matcher(identityText);
        String bibliographic = end.find() ? identityText.substring(0, end.start()) : identityText;
        List<FieldValue> fields = fields(bibliographic);
        Integer runtime = null; String narrative = null;
        for (FieldValue field : fields) {
            String key = normalized(field.label()), value = field.value().strip();
            if (value.isBlank()) continue;
            if (key.startsWith("titulo") || key.startsWith("otro") || key.equals("original title") || key.equals("also known as")) {
                for (String alias : value.split("\\R", 2)[0].split("\\s+[|/]\\s+|;")) if (!alias.isBlank()) aliases.add(alias.strip());
                if (title.isBlank()) title = value.split("\\R", 2)[0].strip();
            } else if (key.equals("ano") || key.equals("year")) {
                Matcher year = YEAR.matcher(value.split("\\R", 2)[0]);
                while (year.find()) years.add(Integer.parseInt(year.group(1)));
            } else if (key.startsWith("director") || key.equals("direccion")) directors.addAll(names(value));
            else if (Set.of("reparto", "interpretes", "actores", "cast", "actors").contains(key)) actors.addAll(names(value));
            else if (Set.of("duracion", "runtime", "running time").contains(key) && runtime == null) runtime = minutes(value.split("\\R", 2)[0]);
            else if (Set.of("sinopsis", "argumento", "synopsis", "plot").contains(key)) narrative = value;
        }
        if (runtime != null) result.put("runtimeSource", "BIBLIOGRAPHIC");
        else {
            Matcher duration = Pattern.compile("(?imu)^[ \\t]*(?:Duration|Duraci[oó]n)[ \\t]*:[ \\t]*([^\\r\\n]+)").matcher(fullText);
            while (duration.find() && runtime == null) runtime = minutes(duration.group(1));
            if (runtime != null) result.put("runtimeSource", "MEDIAINFO");
        }
        if (narrative == null && fields.isEmpty()) {
            String plain = bibliographic.replaceAll("(?iu)\\[/?prebreak]", "").replaceAll("(?imu)^Spoiler\\s*$", "").strip();
            if (plain.length() >= 80 && !plain.matches("(?s).*https?://.*")) narrative = plain;
        }
        result.put("title", title);
        if (narrative != null && !narrative.isBlank()) { result.put("overview", narrative.strip()); result.put("narrative", narrative.strip()); }
        if (runtime != null) result.put("runtimeMinutes", runtime);
        result.set("aliases", JSON.valueToTree(aliases)); result.set("years", JSON.valueToTree(years));
        result.set("directors", JSON.valueToTree(directors)); result.set("actors", JSON.valueToTree(actors));
        result.set("imdbIds", JSON.valueToTree(imdb)); result.set("tmdbIds", JSON.valueToTree(tmdb));
        result.set("tmdbTvIds", JSON.valueToTree(tmdbTv)); result.put("mainPostId", article.attr("data-content"));
        return reason(result, "PARSED", null);
    }

    /** Fetches once per URL unless a transient failure warrants one retry; records raw evidence only in the auxiliary store. */
    public static JsonNode fetch(IdentityWorkStore store, IdentityWorkStore.WorkItem item, String url)
            throws SQLException, InterruptedException {
        URI original = threadUri(url);
        if (original == null) return loggedParse(store, item, url, empty(url, null, "INVALID_SOURCE_URL", "HTTPS_CLUB_HD_FIRST_THREAD_PAGE_REQUIRED"));
        ObjectNode failure = null;
        for (int attempt = 1; attempt <= 2; attempt++) {
            URI current = original;
            try {
                for (int redirects = 0; redirects <= 5; redirects++) {
                    HttpRequest request = HttpRequest.newBuilder(current).timeout(Duration.ofSeconds(25))
                            .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/132.0.0.0 Safari/537.36")
                            .header("Accept", "text/html,application/xhtml+xml").GET().build();
                    HttpResponse<String> response = HTTP.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                    int status = response.statusCode(); String html = response.body();
                    store.logAttempt(item.key(), "CLUB_HD_POST", current.toString(), "HTTP_" + status, html);
                    if (Set.of(301, 302, 303, 307, 308).contains(status)) {
                        String location = response.headers().firstValue("Location").orElse("");
                        URI target;
                        try { target = current.resolve(location); } catch (IllegalArgumentException badLocation) { target = null; }
                        URI safe = target == null ? null : threadUri(target.toString());
                        if (safe == null || !threadId(original).equals(threadId(safe))) {
                            boolean login = target != null && allowedHost(target) && target.getPath() != null && target.getPath().matches(".*/(?:login|signin)(?:/.*)?");
                            return loggedParse(store, item, url, empty(url, html, login ? "LOGIN_REQUIRED" : "UNSAFE_REDIRECT", "REDIRECT_OUTSIDE_THE_REQUESTED_FIRST_THREAD_PAGE"));
                        }
                        if (redirects == 5) return loggedParse(store, item, url, empty(url, html, "REDIRECT_LIMIT", "TOO_MANY_REDIRECTS"));
                        current = safe; continue;
                    }
                    if (status == 200) {
                        ObjectNode parsed = (ObjectNode) parse(url, html); parsed.put("finalUrl", current.toString()); parsed.put("httpStatus", status);
                        return loggedParse(store, item, url, parsed);
                    }
                    failure = empty(url, html, "HTTP_" + status, "SOURCE_HTTP_REQUEST_FAILED"); failure.put("httpStatus", status);
                    if (attempt == 1 && Set.of(408, 429, 500, 502, 503, 504).contains(status)) {
                        Thread.sleep(retryDelay(response)); break;
                    }
                    return loggedParse(store, item, url, failure);
                }
            } catch (IOException error) {
                store.logAttempt(item.key(), "CLUB_HD_POST", current.toString(), "NETWORK_ERROR", error.getClass().getSimpleName() + ": " + error.getMessage());
                failure = empty(url, null, "NETWORK_ERROR", error.getClass().getSimpleName());
                if (attempt == 1) Thread.sleep(300);
            }
        }
        return loggedParse(store, item, url, Objects.requireNonNull(failure));
    }

    private static JsonNode loggedParse(IdentityWorkStore store, IdentityWorkStore.WorkItem item, String url, ObjectNode parsed) throws SQLException {
        store.logAttempt(item.key(), "POST_PARSED", url, parsed.path("status").asText(), parsed.toString());
        return parsed;
    }
    private static long retryDelay(HttpResponse<?> response) {
        try { return Math.max(300, Math.min(5000, Long.parseLong(response.headers().firstValue("Retry-After").orElse("1")) * 1000)); }
        catch (NumberFormatException ignored) { return 1000; }
    }
    private static ObjectNode empty(String url, String html, String status, String reason) {
        ObjectNode result = JSON.createObjectNode().put("sourceUrl", url).put("title", "").put("bodySha256", sha(html == null ? "" : html));
        for (String field : List.of("aliases", "years", "directors", "actors", "imdbIds", "tmdbIds", "tmdbTvIds")) result.putArray(field);
        return reason(result, status, reason);
    }
    private static ObjectNode reason(ObjectNode result, String status, String reason) {
        result.put("status", status); if (reason == null) result.putNull("reason"); else result.put("reason", reason); return result;
    }
    private static URI threadUri(String url) {
        try {
            URI uri = URI.create(url);
            if (!"https".equalsIgnoreCase(uri.getScheme()) || !allowedHost(uri) || uri.getRawUserInfo() != null
                    || (uri.getPort() != -1 && uri.getPort() != 443) || !THREAD.matcher(uri.getPath()).matches()) return null;
            String query = uri.getRawQuery();
            if (query != null && !query.isEmpty() && !query.matches("(?:page|_page)=1")) return null;
            return new URI("https", null, uri.getHost().toLowerCase(Locale.ROOT), -1, uri.getPath(), query, null);
        } catch (Exception ignored) { return null; }
    }
    private static boolean allowedHost(URI uri) { return "club-hd.com".equalsIgnoreCase(uri.getHost()) || "www.club-hd.com".equalsIgnoreCase(uri.getHost()); }
    private static String threadId(URI uri) { Matcher matcher = THREAD.matcher(uri.getPath()); return matcher.matches() ? matcher.group(1) : ""; }
    private static boolean isFirstPost(Element article) {
        if (article.hasClass("message-threadStarter") || article.hasClass("message--threadStarter")
                || article.attr("data-thread-starter").equals("true") || article.attr("data-position").equals("0") || article.attr("data-post-position").equals("0")) return true;
        String postId = article.attr("data-content");
        return article.select(".message-attribution-opposite a,.message-attribution a").stream().anyMatch(link ->
                link.text().strip().matches("#\\s*1") && (postId.isBlank() || link.attr("href").contains(postId)));
    }
    private static void extractIds(String url, Set<String> imdb, Set<Integer> tmdb, Set<Integer> tv) {
        try {
            URI uri = URI.create(url); String host = uri.getHost();
            if (host == null || uri.getRawUserInfo() != null || !("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))) return;
            Matcher match;
            if (Set.of("imdb.com", "www.imdb.com", "m.imdb.com").contains(host.toLowerCase(Locale.ROOT)) && (match = IMDB.matcher(uri.getPath())).find()) imdb.add(match.group(1).toLowerCase(Locale.ROOT));
            else if (Set.of("themoviedb.org", "www.themoviedb.org").contains(host.toLowerCase(Locale.ROOT)) && (match = TMDB.matcher(uri.getPath())).find()) {
                int id = Integer.parseInt(match.group(2)); if (id > 0) (match.group(1).equalsIgnoreCase("movie") ? tmdb : tv).add(id);
            }
        } catch (IllegalArgumentException ignored) { /* Invalid and lookalike links are not provider evidence. */ }
    }
    private record FieldValue(String label, String value) { }
    private static List<FieldValue> fields(String text) {
        List<FieldValue> result = new ArrayList<>(); Matcher matcher = FIELD.matcher(text); String label = null; int start = 0;
        while (matcher.find()) { if (label != null) result.add(new FieldValue(label, text.substring(start, matcher.start()).strip())); label = matcher.group(1); start = matcher.end(); }
        if (label != null) result.add(new FieldValue(label, text.substring(start).strip())); return result;
    }
    private static List<String> names(String value) {
        Set<String> result = new LinkedHashSet<>();
        for (String part : value.split("[,;\\r\\n|·]+")) {
            String name = part.replaceAll("(?iu)\\s+(?:como|as)\\s+.*$", "").replaceAll("\\.{3,}.*$", "").strip();
            if (!name.isBlank() && name.length() <= 160 && !name.matches("(?s).*https?://.*")
                    && !Set.of("animacion", "animation", "documental", "documentary").contains(normalized(name))) result.add(name);
        }
        return List.copyOf(result);
    }
    private static Integer minutes(String value) {
        Matcher hours = Pattern.compile("(?iu)([0-9]{1,3})\\s*(?:horas?|hours?|h)(?:\\b|(?=[0-9]))").matcher(value);
        Matcher mins = Pattern.compile("(?iu)([0-9]{1,4})\\s*(?:minutos?|minutes?|min|mn|m)(?:\\b|$)").matcher(value);
        int total = 0; boolean found = false;
        if (hours.find()) { total += Integer.parseInt(hours.group(1)) * 60; found = true; }
        if (mins.find()) { total += Integer.parseInt(mins.group(1)); found = true; }
        return found && total > 0 ? total : null;
    }
    private static String structuredText(Element body) {
        StringBuilder text = new StringBuilder();
        NodeTraversor.traverse(new NodeVisitor() {
            @Override public void head(Node node, int depth) {
                if (node instanceof TextNode value) text.append(value.getWholeText());
                else if (node instanceof Element element && element.tagName().equals("br")) text.append('\n');
            }
            @Override public void tail(Node node, int depth) {
                if (node instanceof Element element && BLOCKS.contains(element.tagName())) text.append('\n');
                else if (node instanceof Element element && Set.of("td", "th").contains(element.tagName())) text.append(' ');
                else if (node instanceof Element element && Set.of("b", "strong").contains(element.tagName()) && FIELD_ONLY.matcher(element.text().strip().replaceAll(":$", "")).matches()) text.append(": ");
            }
        }, body);
        return text.toString().replace('\u00a0', ' ');
    }
    private static String normalized(String value) { return Normalizer.normalize(value, Normalizer.Form.NFD).replaceAll("\\p{M}+", "").toLowerCase(Locale.ROOT).strip(); }
    private static String sha(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
