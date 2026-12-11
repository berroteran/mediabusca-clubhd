package com.clubhd.catalog.service;

import com.clubhd.catalog.infrastructure.SqliteCatalogRepository.JellyfinMovieInput;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashSet;
import java.util.Set;

/** Cliente de sólo lectura para una colección de películas de Jellyfin. */
public final class JellyfinClient {
    private final URI baseUri;
    private final String token;
    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build();
    private final ObjectMapper objectMapper = new ObjectMapper();

    public JellyfinClient(String baseUrl, String token) {
        if (baseUrl == null || baseUrl.isBlank()) throw new IllegalArgumentException("La URL de Jellyfin es obligatoria");
        if (token == null || token.isBlank()) throw new IllegalArgumentException("El token de Jellyfin está vacío");
        this.baseUri = URI.create(baseUrl.endsWith("/") ? baseUrl : baseUrl + "/");
        this.token = token.trim();
    }

    public List<JellyfinMovieInput> movies(String parentId) throws IOException, InterruptedException {
        List<JellyfinMovieInput> values = new ArrayList<>();
        int start = 0, total = Integer.MAX_VALUE;
        while (start < total) {
            String query = "Items?ParentId=" + encode(parentId) + "&IncludeItemTypes=Movie&Recursive=true&CollapseBoxSetItems=false"
                    + "&Fields=ProviderIds,Path,ProductionYear,MediaSources,MediaStreams&StartIndex=" + start + "&Limit=100";
            JsonNode page = get(query);
            total = page.path("TotalRecordCount").asInt(0);
            int before = values.size();
            for (JsonNode item : page.path("Items")) {
                if (item.hasNonNull("Type") && !"Movie".equals(item.path("Type").asText()))
                    throw new IOException("Jellyfin devolvió un elemento que no es una película; no se reemplazará la instantánea.");
                String id = item.path("Id").asText();
                String title = item.path("Name").asText();
                if (id.isBlank() || title.isBlank()) continue;
                JsonNode providers = item.path("ProviderIds");
                values.add(new JellyfinMovieInput(id, title, nullableInt(item, "ProductionYear"), nullableInt(providers, "Tmdb"),
                        nullableText(providers, "Imdb"), nullableText(item, "Path"), qualities(item)));
            }
            start += 100;
            if (values.size() == before && start < total) throw new IOException("Jellyfin devolvió una página vacía antes de completar la colección");
        }
        return values;
    }

    /** Uses probed video dimensions, never a filename, track title or transcoded playback profile. */
    static List<String> qualities(JsonNode item) {
        if ("Virtual".equalsIgnoreCase(item.path("LocationType").asText())) return List.of();
        Set<String> qualities = new LinkedHashSet<>();
        for (JsonNode source : item.path("MediaSources")) addStreamQualities(source.path("MediaStreams"), qualities);
        // Items may expose the default source's streams only at the top level.
        addStreamQualities(item.path("MediaStreams"), qualities);
        return List.copyOf(qualities);
    }

    private static void addStreamQualities(JsonNode streams, Set<String> qualities) {
        for (JsonNode stream : streams) {
            if (!"Video".equalsIgnoreCase(stream.path("Type").asText()) || stream.path("IsExternal").asBoolean()) continue;
            int width = stream.path("Width").asInt(), height = stream.path("Height").asInt();
            if (width <= 0 || height <= 0) continue;
            boolean interlaced = stream.path("IsInterlaced").asBoolean();
            // Match Jellyfin's resolution bands, including video cropped to remove black bars:
            // MediaBrowser.Model/Entities/MediaStream.cs, GetResolutionText().
            if (width <= 1024 && height <= 576) qualities.add("SD (≤576p)");
            else if (width <= 1280 && height <= 962) qualities.add(interlaced ? "720i" : "720p");
            else if (width <= 2560 && height <= 1440) qualities.add(interlaced ? "1080i" : "1080p");
            else if (width <= 4096 && height <= 3072) qualities.add("2160p / 4K");
            else if (width <= 8192 && height <= 6144) qualities.add("8K");
        }
    }

    private JsonNode get(String pathAndQuery) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(baseUri.resolve(pathAndQuery)).header("Authorization", "MediaBrowser Token=\"" + token + "\"")
                .header("Accept", "application/json").timeout(Duration.ofSeconds(30)).GET().build();
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() / 100 != 2) throw new IOException("Jellyfin respondió HTTP " + response.statusCode());
        return objectMapper.readTree(response.body());
    }

    private static String encode(String value) { return URLEncoder.encode(value, StandardCharsets.UTF_8); }
    private static String nullableText(JsonNode node, String field) { String value = node.path(field).asText("").trim(); return value.isEmpty() ? null : value; }
    private static Integer nullableInt(JsonNode node, String field) {
        String value = nullableText(node, field);
        if (value == null) return null;
        try { return Integer.valueOf(value); } catch (NumberFormatException ignored) { return null; }
    }
}
