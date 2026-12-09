package com.clubhd.catalog.service;

import com.clubhd.catalog.infrastructure.CompactCatalogRepository;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class JellyfinImdbSyncTest {
    @TempDir Path temporary;

    private static final String LIBRARY = """
            {"TotalRecordCount":7,"Items":[
              {"Id":"imdb-wins","Name":"Correct","ProductionYear":2000,
               "ProviderIds":{"Tmdb":"202","Imdb":"tt1111111"},
               "MediaStreams":[{"Type":"Video","Width":1920,"Height":800}]},
              {"Id":"tmdb-only","Name":"Wrong","ProductionYear":2000,
               "ProviderIds":{"Tmdb":"202"},
               "MediaStreams":[{"Type":"Video","Width":1920,"Height":1080}]},
              {"Id":"title-only","Name":"Title fallback","ProductionYear":2002,
               "MediaStreams":[{"Type":"Video","Width":1920,"Height":1080}]},
              {"Id":"wrong-imdb","Name":"Title fallback","ProductionYear":2002,
               "ProviderIds":{"Tmdb":"404","Imdb":"tt9999999"},
               "MediaStreams":[{"Type":"Video","Width":1920,"Height":1080}]},
              {"Id":"imdb-only","Name":"IMDb only","ProductionYear":2001,
               "ProviderIds":{"Imdb":"tt3333333"},
               "MediaStreams":[{"Type":"Video","Width":1280,"Height":720}]},
              {"Id":"duplicate-low","Name":"Correct","ProductionYear":2000,
               "ProviderIds":{"Imdb":"tt1111111"},
               "MediaStreams":[{"Type":"Video","Width":1280,"Height":720}]},
              {"Id":"tmdb-blank-imdb","Name":"Wrong","ProductionYear":2000,
               "ProviderIds":{"Tmdb":"202","Imdb":"   "},
               "MediaStreams":[{"Type":"Video","Width":1280,"Height":720}]}
            ]}
            """;

    private Path catalog() throws Exception {
        Path file = temporary.resolve("catalog.sqlite");
        Path schema = Path.of(System.getProperty("basedir"), "..", "..", "..", "docs", "SCHEMA_CURRENT.sql");
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + file);
             var statement = connection.createStatement()) {
            for (String sql : Files.readString(schema).replace("\r\n", "\n").split("\n[\t ]*\n")) {
                if (!sql.isBlank()) statement.execute(sql);
            }
            statement.execute("""
                    INSERT INTO movie(id,canonical_title,release_label,release_year,tmdb_id,imdb_id,match_status) VALUES
                    (1,'Correct','2000',2000,101,'tt1111111','MATCHED'),
                    (2,'Wrong','2000',2000,202,'tt2222222','MATCHED'),
                    (3,'IMDb only','2001',2001,NULL,'tt3333333','IDENTIFIED_IMDB_ONLY'),
                    (4,'Title fallback','2002',2002,404,'tt4444444','MATCHED')
                    """);
            statement.execute("""
                    INSERT INTO links(id,link,extracted_title,release_year,quality,movie_id) VALUES
                    (1,'https://example.test/720','Correct',2000,'720p',1),
                    (2,'https://example.test/1080','Correct',2000,'1080p',1),
                    (3,'https://example.test/4k','Correct',2000,'2160p / 4K',1),
                    (4,'https://example.test/wrong','Wrong',2000,'1080p',2),
                    (5,'https://example.test/imdb-only','IMDb only',2001,'720p',3),
                    (6,'https://example.test/title-only','Title fallback',2002,'1080p',4)
                    """);
        }
        return file;
    }

    private HttpServer server(AtomicInteger status) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/Items", exchange -> {
            byte[] response = LIBRARY.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status.get(), response.length);
            try (var output = exchange.getResponseBody()) { output.write(response); }
        });
        server.start();
        return server;
    }

    @Test void prefersImdbAndFallsBackToTmdbOnlyWhenImdbIsMissing() throws Exception {
        Path file = catalog();
        HttpServer server = server(new AtomicInteger(200));
        try (var repository = new CompactCatalogRepository(file)) {
            var service = new JellyfinSyncService();
            String url = "http://127.0.0.1:" + server.getAddress().getPort();
            for (int run = 0; run < 2; run++) {
                var result = service.sync(repository, url, "library", "test-token");
                repository.commit();
                assertEquals(7, result.jellyfinItems());
                assertEquals(2, result.tmdbMatches());
                assertEquals(3, result.imdbMatches());
                assertEquals(0, result.titleYearMatches());
                assertEquals(3, result.catalogAvailable());
                assertEquals(List.of("1/duplicate-low", "1/imdb-wins", "2/tmdb-blank-imdb", "2/tmdb-only", "3/imdb-only"),
                        values(file, "SELECT movie_id||'/'||jellyfin_item_id FROM jellyfin_catalog_match ORDER BY 1"));
                assertEquals(List.of("1", "2", "4", "5"), values(file, """
                        SELECT CAST(l.id AS TEXT) FROM links l
                        WHERE EXISTS(SELECT 1 FROM jellyfin_catalog_match j
                          JOIN jellyfin_movie_quality q USING(jellyfin_item_id)
                          WHERE j.movie_id=l.movie_id AND q.quality=l.quality)
                        ORDER BY l.id
                        """));
                assertEquals(List.of("4"), values(file, "SELECT count(*) FROM movie"));
                assertEquals(List.of("6"), values(file, "SELECT count(*) FROM links"));
            }
        } finally { server.stop(0); }
    }

    @Test void failedJellyfinReadPreservesTheCommittedSnapshot() throws Exception {
        Path file = catalog();
        AtomicInteger status = new AtomicInteger(200);
        HttpServer server = server(status);
        try (var repository = new CompactCatalogRepository(file)) {
            var service = new JellyfinSyncService();
            String url = "http://127.0.0.1:" + server.getAddress().getPort();
            service.sync(repository, url, "library", "test-token");
            repository.commit();
            List<String> before = values(file, "SELECT movie_id||'/'||jellyfin_item_id FROM jellyfin_catalog_match ORDER BY 1");
            status.set(500);
            assertThrows(IOException.class, () -> service.sync(repository, url, "library", "test-token"));
            assertEquals(before, values(file, "SELECT movie_id||'/'||jellyfin_item_id FROM jellyfin_catalog_match ORDER BY 1"));
            assertEquals(List.of("7"), values(file, "SELECT count(*) FROM jellyfin_movie"));
        } finally { server.stop(0); }
    }

    private static List<String> values(Path file, String sql) throws Exception {
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + file);
             var statement = connection.createStatement(); var rows = statement.executeQuery(sql)) {
            List<String> result = new ArrayList<>();
            while (rows.next()) result.add(rows.getString(1));
            return result;
        }
    }
}
