package com.clubhd.catalog.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class JellyfinClientTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void readsEverySourceAndClassifiesCroppedVideoInsteadOfFilenameOrAudio() throws Exception {
        var item = mapper.readTree("""
                {"Name":"Example 4K", "Path":"/movies/1080p.mkv", "MediaSources":[
                  {"MediaStreams":[{"Type":"Video","Width":1280,"Height":688}]},
                  {"MediaStreams":[{"Type":"Video","Width":1920,"Height":800}]},
                  {"MediaStreams":[{"Type":"Video","Width":3840,"Height":1600},
                    {"Type":"Audio","Width":8192,"Height":4320}]}],
                 "MediaStreams":[{"Type":"Video","Width":1280,"Height":688}]}
                """);
        assertEquals(List.of("720p", "1080p", "2160p / 4K"), JellyfinClient.qualities(item));
    }

    @Test
    void distinguishesInterlacedVideoAndGroupsSdWithoutGuessingUnknownResolution() throws Exception {
        assertEquals(List.of("SD (≤576p)", "1080i"), JellyfinClient.qualities(mapper.readTree("""
                {"MediaStreams":[{"Type":"Video","Width":720,"Height":480},
                  {"Type":"Video","Width":1920,"Height":1080,"IsInterlaced":true}]}
                """)));
        assertEquals(List.of(), JellyfinClient.qualities(mapper.readTree("""
                {"Path":"/movies/4K.mkv","MediaStreams":[
                  {"Type":"Video","DisplayTitle":"1080p","Width":1920},
                  {"Type":"Video","Width":0,"Height":1080},
                  {"Type":"Video","Width":3840,"Height":2160,"IsExternal":true}]}
                """)));
        assertEquals(List.of(), JellyfinClient.qualities(mapper.readTree("""
                {"LocationType":"Virtual","MediaStreams":[{"Type":"Video","Width":1920,"Height":1080}]}
                """)));
    }

    @Test
    void requestsStreamMetadataAndPassesResolutionsToTheSnapshot() throws Exception {
        AtomicReference<String> query = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/Items", exchange -> {
            if (!"MediaBrowser Token=\"test-token\"".equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                exchange.sendResponseHeaders(401, -1);
                exchange.close();
                return;
            }
            query.set(exchange.getRequestURI().getRawQuery());
            byte[] response = """
                    {"TotalRecordCount":1,"Items":[{"Id":"movie","Name":"Example","ProductionYear":2000,
                     "ProviderIds":{"Tmdb":"100","Imdb":"tt123"},"Path":"/movies/example.mkv",
                     "MediaSources":[{"MediaStreams":[{"Type":"Video","Width":1920,"Height":800}]}]}]}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            try (var output = exchange.getResponseBody()) { output.write(response); }
        });
        server.start();
        try {
            var movies = new JellyfinClient("http://127.0.0.1:" + server.getAddress().getPort(), "test-token").movies("library");
            assertTrue(query.get().contains("MediaSources,MediaStreams"));
            assertTrue(query.get().contains("CollapseBoxSetItems=false"));
            assertFalse(query.get().contains("test-token"));
            assertEquals(100, movies.getFirst().tmdbId());
            assertEquals(List.of("1080p"), movies.getFirst().qualities());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rejectsCollapsedCollectionsInsteadOfReplacingMoviesWithBoxSets() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/Items", exchange -> {
            byte[] response = """
                    {"TotalRecordCount":1,"Items":[{"Id":"collection","Name":"Example Collection","Type":"BoxSet"}]}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            try (var output = exchange.getResponseBody()) { output.write(response); }
        });
        server.start();
        try {
            assertThrows(IOException.class, () -> new JellyfinClient(
                    "http://127.0.0.1:" + server.getAddress().getPort(), "test-token").movies("library"));
        } finally {
            server.stop(0);
        }
    }
}
