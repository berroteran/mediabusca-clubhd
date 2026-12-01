package com.clubhd.catalog.domain;

import java.text.Normalizer;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public record MovieTitle(String title, String releaseLabel, Integer releaseYear) {
    private static final String YEAR = "(?:19|20)\\d{2}(?:\\s*(?:[-–/]\\s*(?:19|20)?\\d{2})+)?";
    private static final Pattern[] PATTERNS = {
            Pattern.compile("\\((" + YEAR + ")\\)"),
            Pattern.compile("\\[(" + YEAR + ")\\]"),
            Pattern.compile("\\((" + YEAR + ")(?=\\s+(?:\\d{3,4}p|HDR|AMZN|WEB|BDRip))"),
            Pattern.compile("\\b(" + YEAR + ")\\b(?=\\s+(?:\\d{3,4}p|HDR|AMZN|WEB|BDRip))")
    };

    public static Optional<MovieTitle> parse(String sourceTitle) {
        for (Pattern pattern : PATTERNS) {
            Matcher matcher = pattern.matcher(sourceTitle);
            if (matcher.find()) {
                String title = sourceTitle.substring(0, matcher.start()).trim();
                String label = matcher.group(1).replaceAll("\\s*([\\-–/])\\s*", "$1").replace('–', '-');
                Matcher yearMatcher = Pattern.compile("(19|20)\\d{2}").matcher(label);
                if (!title.isBlank() && yearMatcher.find()) {
                    return Optional.of(new MovieTitle(title, label, Integer.valueOf(yearMatcher.group())));
                }
            }
        }
        return Optional.empty();
    }

    public String displayName() { return title + " (" + releaseLabel + ")"; }

    public String normalizedKey() {
        // La clave debe identificar exactamente el título publicado. Normalizar
        // puntuación fusionaría películas distintas, por ejemplo "Gantz: O" y
        // "Gantz-O", que aparecen separadas en el catálogo de origen.
        String normalized = Normalizer.normalize(title, Normalizer.Form.NFKC)
                .replaceAll("\\s+", " ").trim().toLowerCase(Locale.ROOT);
        return normalized + "|" + releaseLabel;
    }
}
