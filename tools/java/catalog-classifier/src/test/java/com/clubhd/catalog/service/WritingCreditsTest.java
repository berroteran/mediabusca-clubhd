package com.clubhd.catalog.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class WritingCreditsTest {
    @Test void includesScreenwritersOnceAndExcludesOtherWritingRoles() throws Exception {
        var crew = new ObjectMapper().readTree("""
                [{"id":1,"name":"Writer A","job":"Screenplay"},
                 {"id":1,"name":"Writer A","job":"Writer"},
                 {"id":2,"name":"Writer B","job":"Teleplay"},
                 {"id":3,"name":"Original author","job":"Novel"},
                 {"id":4,"name":"Story author","job":"Story"},
                 {"id":5,"name":"Song author","job":"Lyricist"},
                 {"id":6,"name":"Director","job":"Director"},
                 {"id":7,"name":"  ","job":"Writer"},
                 {"name":"Missing person ID","job":"Writer"}]
                """);
        assertEquals(List.of("Writer A", "Writer B"), WritingCredits.names(crew));
        assertTrue(WritingCredits.names(new ObjectMapper().readTree("[]")).isEmpty());
    }
}
