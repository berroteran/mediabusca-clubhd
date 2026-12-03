package com.clubhd.catalog.identity;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Candidate-generation helpers. These never replace inventory titles or keys. */
public final class Titles {
    private static final Pattern GROUP = Pattern.compile("\\(([^()]*)\\)|\\[([^\\[\\]]*)]");
    private static final Pattern ALIAS_SEPARATOR = Pattern.compile("(?iu)\\s+(?:-|—|–|aka[:.]?)\\s+");
    private static final Pattern LABELLED_PART = Pattern.compile(
            "(?iu)(?<![\\p{L}\\p{N}])(Part|Parte)(\\s+)(I|II|III|IV|V|VI|VII|VIII|IX|X|[1-9]|10)(?![\\p{L}\\p{N}]|[.,]\\d)");
    private static final List<String> ROMAN_PARTS = List.of("I", "II", "III", "IV", "V", "VI", "VII", "VIII", "IX", "X");
    private static final Pattern EDITION = Pattern.compile(
            "(?iu)^(?:director['’]?s?\\s+cut|final\\s+cut|theatrical(?:\\s+cut)?|extended(?:\\s+(?:cut|edition))?|"
                    + "unrated|uncut|remaster(?:ed|izada)?|special\\s+edition|edici[oó]n\\s+especial|"
                    + "TV|DC|\\d{3,4}[pi]|4K|UHD|HDR(?:10\\+?)?|HEVC|Blu[- ]?ray|BDRip|WEB[- ]?DL)$");
    private static final String TECHNICAL_TAG = "(?:\\d{3,4}[pi]|[48]K|UHD|HDR(?:10\\+?)?|HEVC|[Hx]\\.?26[45]|Blu[- ]?ray|BDRip|WEB[- ]?DL|WEBRip)";
    private static final Pattern TRAILING_TECHNICAL = Pattern.compile(
            "(?iu)^(.+?)(?:\\s+[-–—]\\s+|\\s+)((?:" + TECHNICAL_TAG + "\\s+)*" + TECHNICAL_TAG + ")$");
    private static final Pattern TRAILING_EDITION = Pattern.compile(
            "(?iu)^(.+?)\\s+(unrated|uncut|director['’]?s?\\s+cut|extended(?:\\s+(?:cut|edition))?|final\\s+cut|theatrical\\s+cut)$");
    private static final Pattern ATTACHED_AKA = Pattern.compile("(?u)^(.+\\s[-–—]\\s.+:\\s*.+\\p{L})aka$");
    private static final Pattern SEQUEL = Pattern.compile("(?u)^(.+\\p{L})\\s+(II|III|IV|V|VI|VII|VIII|IX|[2-9])(?=\\s*:|$)(.*)$");

    /** A query hypothesis, never an assertion that two work titles are equivalent. */
    public record Variant(String value, String rule) { }

    private Titles() { }

    public static String normalize(String input) {
        if (input == null) return "";
        return Normalizer.normalize(input, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)
                .replaceAll("[^\\p{L}\\p{N}\\p{M}]+", " ").replaceAll("\\s+", " ").trim();
    }

    /** More permissive search key only; do not use as proof of identity. */
    public static String normalizeAccentPermissive(String input) {
        return normalize(Normalizer.normalize(input == null ? "" : input, Normalizer.Form.NFKD)
                .replaceAll("\\p{M}+", ""));
    }

    /** Full title is retained; generated segments are hypotheses for searches. */
    public static List<String> aliases(String input) {
        return variants(input).stream().map(Variant::value).toList();
    }

    /** Retains the rule behind each generated query, including edition removal. */
    public static List<Variant> variants(String input) {
        if (input == null || input.isBlank()) return List.of();
        Map<String, Variant> values = new LinkedHashMap<>();
        String title = input.replaceAll("\\s+", " ").trim();
        add(values, title, "LITERAL");
        Matcher matcher = GROUP.matcher(title);
        StringBuilder withoutEditions = new StringBuilder();
        List<String> alternateGroups = new ArrayList<>();
        StringBuilder outside = new StringBuilder();
        int cursor = 0;
        while (matcher.find()) {
            String group = matcher.group(1) == null ? matcher.group(2) : matcher.group(1);
            withoutEditions.append(title, cursor, matcher.start());
            outside.append(title, cursor, matcher.start()).append(' ');
            if (!EDITION.matcher(group.trim()).matches()) {
                withoutEditions.append(matcher.group());
                if (!group.isBlank() && !group.trim().matches("(?:18|19|20)\\d{2}")) alternateGroups.add(group.trim());
            }
            cursor = matcher.end();
        }
        withoutEditions.append(title.substring(cursor));
        outside.append(title.substring(cursor));
        add(values, withoutEditions.toString(), "REMOVE_BRACKETED_EDITION");
        if (!alternateGroups.isEmpty()) {
            add(values, outside.toString(), "OUTSIDE_ALIAS_GROUP");
            alternateGroups.forEach(value -> add(values, value, "PARENTHESIZED_ALIAS"));
        }
        for (Variant variant : new ArrayList<>(values.values())) {
            String candidate = variant.value();
            Matcher technical = TRAILING_TECHNICAL.matcher(candidate);
            if (technical.matches()) {
                candidate = technical.group(1).trim();
                add(values, candidate, "REMOVE_TRAILING_TECHNICAL_TAGS");
            }
            Matcher edition = TRAILING_EDITION.matcher(candidate);
            if (edition.matches()) add(values, edition.group(1), "REMOVE_TRAILING_EDITION_TAG");
            Matcher attached = ATTACHED_AKA.matcher(candidate);
            if (attached.matches()) add(values, attached.group(1), "ATTACHED_AKA_QUERY_HYPOTHESIS");
        }
        // Split only the first explicit separator in each literal candidate. A
        // later spaced hyphen may belong to the alternative title itself.
        for (Variant variant : new ArrayList<>(values.values())) {
            String candidate = variant.value();
            Matcher separator = ALIAS_SEPARATOR.matcher(candidate);
            if (separator.find()) {
                add(values, candidate.substring(0, separator.start()), "EXPLICIT_ALIAS_PREFIX");
                add(values, candidate.substring(separator.end()), "EXPLICIT_ALIAS_SUFFIX");
            }
            int subtitle = candidate.indexOf(':');
            if (subtitle >= 0) add(values, candidate.substring(0, subtitle + 1)
                    + candidate.substring(subtitle + 1).replaceAll("(?<=\\p{L})-(?=\\p{L})", ""), "SUBTITLE_HYPHEN_QUERY_HYPOTHESIS");
        }
        // Only an explicit Part/Parte label licenses numeral variants. Bare I
        // and X remain literal words/names; inventory titles are never changed.
        for (Variant variant : new ArrayList<>(values.values())) {
            String candidate = variant.value();
            Matcher part = LABELLED_PART.matcher(candidate);
            StringBuilder converted = new StringBuilder();
            boolean changed = false;
            while (part.find()) {
                String numeral = part.group(3).toUpperCase(Locale.ROOT);
                int romanIndex = ROMAN_PARTS.indexOf(numeral);
                String alternative = romanIndex >= 0 ? Integer.toString(romanIndex + 1)
                        : ROMAN_PARTS.get(Integer.parseInt(numeral) - 1);
                part.appendReplacement(converted, Matcher.quoteReplacement(part.group(1) + part.group(2) + alternative));
                changed = true;
            }
            if (changed) {
                part.appendTail(converted);
                add(values, converted.toString(), "LABELLED_PART_NUMERAL");
            }
            // Bare II-IX are search hints only. I and X can be pronouns/names;
            // changing either requires external title evidence, not this helper.
            Matcher sequel = SEQUEL.matcher(candidate);
            if (sequel.matches()) {
                int roman = ROMAN_PARTS.indexOf(sequel.group(2));
                String numeral = roman >= 0 ? Integer.toString(roman + 1)
                        : ROMAN_PARTS.get(Integer.parseInt(sequel.group(2)) - 1);
                add(values, sequel.group(1) + " " + numeral + sequel.group(3), "SEQUEL_NUMERAL_QUERY_HYPOTHESIS");
            }
        }
        return List.copyOf(values.values());
    }

    /** Source literals of recognised edition/format tags; no inferred metadata. */
    public static List<String> editionTags(String input) {
        if (input == null || input.isBlank()) return List.of();
        Set<String> tags = new LinkedHashSet<>();
        Matcher group = GROUP.matcher(input);
        while (group.find()) {
            String value = group.group(1) == null ? group.group(2) : group.group(1);
            if (EDITION.matcher(value.trim()).matches()) tags.add(value.trim());
        }
        String remaining = input.replaceAll("\\s+", " ").trim();
        Matcher technical = TRAILING_TECHNICAL.matcher(remaining);
        if (technical.matches()) { tags.add(technical.group(2)); remaining = technical.group(1).trim(); }
        Matcher edition = TRAILING_EDITION.matcher(remaining);
        if (edition.matches()) tags.add(edition.group(2));
        return List.copyOf(tags);
    }

    private static void add(Map<String, Variant> values, String value, String rule) {
        String cleaned = value.replaceAll("\\s+", " ").trim();
        if (!cleaned.isBlank()) values.putIfAbsent(cleaned, new Variant(cleaned, rule));
    }

    /** Exact under the documented Unicode/punctuation comparison profile. */
    public static boolean exactAny(Collection<String> left, Collection<String> right) {
        if (left == null || right == null) return false;
        Set<String> keys = new LinkedHashSet<>();
        for (String value : left) {
            String key = normalize(value);
            if (!key.isEmpty()) keys.add(key);
        }
        for (String value : right) {
            String key = normalize(value);
            if (!key.isEmpty() && keys.contains(key)) return true;
        }
        return false;
    }
}
