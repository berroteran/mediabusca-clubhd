package com.clubhd.catalog.service;

import com.clubhd.catalog.domain.MovieTitle;
import com.clubhd.catalog.infrastructure.SqliteCatalogRepository;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.SQLException;

public final class HtmlCatalogImporter {
    public ImportResult importFile(Path source, SqliteCatalogRepository repository) throws IOException, SQLException {
        int links = 0, imported = 0, skipped = 0;
        for (var entry : MovieSourceLinks.read(source)) {
            if (!entry.accepted()) continue;
            links++;
            String sourceTitle = entry.title();
            var title = MovieTitle.parse(sourceTitle);
            if (title.isEmpty()) {
                repository.retainOriginalLink(entry.url(), sourceTitle, source, entry.ordinal());
                skipped++; continue;
            }
            long movieId = repository.upsertMovie(title.get());
            repository.upsertSourceLink(movieId, entry.url(), sourceTitle);
            repository.retainOriginalLink(entry.url(), sourceTitle, source, entry.ordinal());
            imported++;
        }
        return new ImportResult(links, imported, skipped);
    }
    public record ImportResult(int sourceLinks, int importedLinks, int skippedLinks) { }
}
