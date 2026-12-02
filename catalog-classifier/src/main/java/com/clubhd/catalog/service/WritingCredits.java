package com.clubhd.catalog.service;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Screenwriting credits, excluding authors of source works and other crew. */
public final class WritingCredits {
    private static final Set<String> JOBS = Set.of("Writer", "Screenplay", "Teleplay", "Co-Writer", "Scenario Writer");

    private WritingCredits() { }

    public static List<String> names(JsonNode crew) {
        Map<Integer, String> people = new LinkedHashMap<>();
        for (JsonNode member : crew) {
            String name = member.path("name").asText("").strip();
            int id = member.path("id").asInt(0);
            if (id > 0 && !name.isBlank() && JOBS.contains(member.path("job").asText()))
                people.putIfAbsent(id, name);
        }
        return people.values().stream().distinct().toList();
    }
}
