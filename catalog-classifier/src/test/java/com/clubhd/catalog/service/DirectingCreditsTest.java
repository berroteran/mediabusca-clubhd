package com.clubhd.catalog.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class DirectingCreditsTest {
    @Test void keepsCodirectorsAndHomonymsSeparateById() throws Exception {
        var crew = new ObjectMapper().readTree("""
                [{"id":1,"name":"Same name","job":"Director","profile_path":"/one.jpg"},
                 {"id":2,"name":"Same name","job":"Director","profile_path":null},
                 {"id":1,"name":"Name variation","job":"Director"},
                 {"id":3,"name":"Cinematographer","job":"Director of Photography"},
                 {"id":4,"name":"Writer","job":"Screenplay"},
                 {"name":"Missing identity","job":"Director"}]
                """);
        var directors = DirectingCredits.fromCrew(crew);
        assertEquals(List.of(1, 2), directors.stream().map(d -> d.personId()).toList());
        assertEquals("Same name", directors.get(0).name());
        assertEquals("https://image.tmdb.org/t/p/w342/one.jpg", directors.get(0).profileImageUrl());
        assertNull(directors.get(1).profileImageUrl());
    }
}
