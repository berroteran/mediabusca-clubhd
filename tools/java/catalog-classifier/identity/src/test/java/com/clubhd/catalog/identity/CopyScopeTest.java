package com.clubhd.catalog.identity;

import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class CopyScopeTest {
    @TempDir Path temp;
    private CopyScope scope()throws Exception {
        Path copy=temp.resolve("copy.db"),live=temp.resolve("live.db");Files.writeString(copy,"copy");Files.writeString(live,"live");
        var j=EvidenceStore.JSON.createObjectNode().put("scope","COPY_ONLY").put("ruleVersion",IdentityApplication.VERSION).put("copyDatabase",copy.toString()).put("liveDatabase",live.toString()).put("allowedRunId","pilot");j.putArray("allowedMovieIds").add(1).add(2);Path file=temp.resolve("scope.json");Files.writeString(file,j.toString());return CopyScope.load(file);
    }
    @Test void rejectsLiveBeforeAnyDatabaseConnection()throws Exception {
        var s=scope();byte[]before=Files.readAllBytes(temp.resolve("live.db"));assertThrows(IllegalArgumentException.class,()->s.database(temp.resolve("live.db")));assertArrayEquals(before,Files.readAllBytes(temp.resolve("live.db")));s.database(temp.resolve("copy.db"));
    }
    @Test void rejectsAnySelectionOutsideTheExactPilot()throws Exception {
        var s=scope();s.selected(Set.of(1L,2L));assertThrows(IllegalArgumentException.class,()->s.selected(Set.of(1L,3L)));assertThrows(IllegalArgumentException.class,()->s.selected(Set.of(1L)));assertThrows(IllegalArgumentException.class,()->s.run("different"));
    }
    @Test void requiresApprovalPinnedToTheCopyScope()throws Exception {
        var s=scope();var j=EvidenceStore.JSON.createObjectNode().put("scope","LIVE").put("approvedForLiveDatabase",true).put("approvedScopeSha256",s.sha());assertThrows(IllegalArgumentException.class,()->s.approval(j));j.put("scope","COPY_ONLY").put("approvedForLiveDatabase",false);s.approval(j);
    }
}
