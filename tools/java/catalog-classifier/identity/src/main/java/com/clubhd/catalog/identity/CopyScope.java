package com.clubhd.catalog.identity;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.*;
import java.util.*;

/** Enforces the user's copy-only pilot boundary before opening a write connection. */
final class CopyScope {
    private final JsonNode data;
    private final Path source;
    private final Set<Long> ids;
    private CopyScope(Path source,JsonNode data) {
        this.source=source.toAbsolutePath().normalize();this.data=data;ids=new TreeSet<>();data.path("allowedMovieIds").forEach(n->ids.add(n.asLong()));
        if(!"COPY_ONLY".equals(data.path("scope").asText())||!IdentityApplication.VERSION.equals(data.path("ruleVersion").asText())||ids.isEmpty()||ids.contains(0L))throw new IllegalArgumentException("INVALID_COPY_SCOPE");
    }
    static CopyScope load(Path file)throws Exception{return new CopyScope(file,EvidenceStore.JSON.readTree(file.toFile()));}
    String sha()throws Exception{return EvidenceStore.sha(Files.readAllBytes(source));}
    Set<Long> ids(){return Set.copyOf(ids);}
    void database(Path target)throws Exception {
        Path actual=target.toRealPath(),copy=Path.of(data.path("copyDatabase").asText()).toRealPath(),live=Path.of(data.path("liveDatabase").asText()).toRealPath();
        if(Files.isSameFile(actual,live)||!Files.isSameFile(actual,copy))throw new IllegalArgumentException("COPY_SCOPE_REJECTS_DATABASE");
    }
    void selected(Set<Long> selected){if(!ids.equals(selected))throw new IllegalArgumentException("COPY_SCOPE_REQUIRES_EXACT_SELECTED_IDS");}
    void decisions(List<IdentityApplication.Decision> decisions){Set<Long>actual=new TreeSet<>();for(var d:decisions){if(!actual.add(d.movieId()))throw new IllegalArgumentException("DUPLICATE_MOVIE_DECISION");if(IdentityApplication.verified(d)&&!d.rule().endsWith("_V4"))throw new IllegalArgumentException("COPY_SCOPE_REJECTS_LEGACY_RULE");}selected(actual);}
    void run(String runId){if(!data.path("allowedRunId").asText().equals(runId))throw new IllegalArgumentException("COPY_SCOPE_REJECTS_RUN_ID");}
    void approval(JsonNode approval)throws Exception {
        if(!"COPY_ONLY".equals(approval.path("scope").asText())||approval.path("approvedForLiveDatabase").asBoolean()||!sha().equals(approval.path("approvedScopeSha256").asText()))throw new IllegalArgumentException("APPROVAL_NOT_COPY_SCOPE_PINNED");
    }
}
