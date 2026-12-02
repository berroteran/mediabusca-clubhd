package com.clubhd.catalog.service;

import com.clubhd.catalog.domain.DirectorCredit;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class DirectingCredits {
    private DirectingCredits() { }

    public static List<DirectorCredit> fromCrew(JsonNode crew) {
        Map<Integer, DirectorCredit> directors = new LinkedHashMap<>();
        for (JsonNode member : crew) {
            if (!"Director".equals(member.path("job").asText())) continue;
            int id = member.path("id").asInt(0);
            String name = member.path("name").asText("").strip();
            if (id <= 0 || name.isBlank()) continue;
            String path = member.path("profile_path").asText("");
            String image = path.startsWith("/") ? "https://image.tmdb.org/t/p/w342" + path : null;
            directors.putIfAbsent(id, new DirectorCredit(id, name, image));
        }
        return List.copyOf(directors.values());
    }
}
