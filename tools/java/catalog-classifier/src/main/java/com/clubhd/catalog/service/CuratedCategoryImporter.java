package com.clubhd.catalog.service;

import com.clubhd.catalog.infrastructure.SqliteCatalogRepository;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class CuratedCategoryImporter {
    private static final Pattern HEADING = Pattern.compile("^## (.+)$");
    private static final Pattern ENTRY = Pattern.compile("^- \\*\\*(.+?)\\*\\* — (.+)$");

    public ImportResult importFile(Path source, SqliteCatalogRepository repository) throws IOException, SQLException {
        String category = null; int categorySort = 0; int nextSort = 10; int imported = 0; int unresolved = 0;
        for (String line : Files.readAllLines(source)) {
            Matcher heading = HEADING.matcher(line);
            if (heading.matches()) {
                category = heading.group(1);
                categorySort = nextSort++;
                if (!category.equals("Criterios y fuentes de referencia") && !category.equals("Todas")) {
                    repository.ensureCategory(categoryCode(category), category, categorySort);
                }
                continue;
            }
            Matcher entry = ENTRY.matcher(line);
            if (category == null || !entry.matches() || category.equals("Criterios y fuentes de referencia")) continue;
            String code = categoryCode(category);
            repository.ensureCategory(code, category, categorySort);
            if (repository.assignByDisplayName(entry.group(1), code, category, "EDITORIAL", entry.group(2), categorySort)) {
                imported++;
                saveVerifiedCuratedAward(repository, category, entry.group(1), entry.group(2));
            } else unresolved++;
        }
        return new ImportResult(imported, unresolved);
    }

    private static String categoryCode(String category) {
        return Normalizer.normalize(category, Normalizer.Form.NFD).replaceAll("\\p{M}", "")
                .toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]+", "_").replaceAll("^_|_$", "");
    }

    private static void saveVerifiedCuratedAward(SqliteCatalogRepository repository, String category, String displayName, String note) throws SQLException {
        if (!category.equals("Premiadas") || !note.equals("Oscar a Mejor Película")) return;
        repository.findMovieId(displayName).ifPresent(movieId -> {
            try {
                repository.saveAward(movieId, new SqliteCatalogRepository.AwardRecord(
                        "Academy Awards", "Best Picture", "WIN", "EDITORIAL", "clasificacion-curada-peliculas.md", note));
            } catch (SQLException exception) {
                throw new IllegalStateException("No se pudo guardar el premio editorial de " + displayName, exception);
            }
        });
    }
    public record ImportResult(int imported, int unresolved) { }
}
