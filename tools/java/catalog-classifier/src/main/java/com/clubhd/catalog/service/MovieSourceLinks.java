package com.clubhd.catalog.service;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** Offline validation of movie inventory entries, never forum navigation or replies. */
public final class MovieSourceLinks {
    private static final Pattern THREAD = Pattern.compile("https://club-hd\\.com/threads/(?:[^/?#]+\\.)?(?<threadId>\\d+)/?");
    private static final Pattern NON_MOVIE = Pattern.compile("(?iu)(?:4k\\s+clips\\s+collection|\\bdemo\\s+2160p\\b|lista\\s+de\\s+(?:pel[ií]culas|series)|membres[ií]as|cuentas\\s+premium)");
    // These complete seasons were published inside the movie inventory.
    // Match immutable thread IDs so a renamed slug cannot reimport them.
    private static final Set<String> EXCLUDED_TV_SEASONS = Set.of("35588", "25151");

    private MovieSourceLinks() { }

    public static List<Entry> read(Path source) throws IOException {
        String filename = source.getFileName().toString().toLowerCase(Locale.ROOT);
        if (filename.contains("series") || filename.contains("resubidos"))
            throw new IOException("The source must be a movie inventory, not a series or mixed forum list: " + source);
        Document document = Jsoup.parse(source.toFile(), StandardCharsets.UTF_8.name());
        Element scope = document.selectFirst(".message-body .bbWrapper");
        if (scope == null) {
            if (document.selectFirst(".p-body") != null) throw new IOException("Movie message body not found: " + source);
            scope = document.body();
        }
        // The alphabetical table is only the navigation index in the saved forum
        // markup; the actual movie entries are siblings elsewhere in bbWrapper.
        var anchors = scope.select("a[href]");
        List<Entry> entries = new ArrayList<>();
        int ordinal = 0;
        for (Element anchor : anchors) {
            ordinal++;
            String url = anchor.attr("href");
            String title = anchor.text().trim().replaceAll("\\s+", " ");
            var thread = THREAD.matcher(url);
            String reason = !thread.matches() ? "not_movie_thread_url" :
                    EXCLUDED_TV_SEASONS.contains(thread.group("threadId")) ? "excluded_tv_season" :
                    title.isBlank() ? "empty_or_image_anchor" : NON_MOVIE.matcher(title).find() ? "index_membership_or_demo" : null;
            entries.add(new Entry(url, title, ordinal, reason == null, reason));
        }
        return List.copyOf(entries);
    }

    public record Entry(String url, String title, int ordinal, boolean accepted, String reason) { }
}
