package com.clubhd.catalog.identity;

import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class EvidenceStoreTest {
    @TempDir Path temp;
    @Test void snapshotCorruptionCannotPassVerification()throws Exception {
        Path body=temp.resolve("body.gz"),meta=temp.resolve("snapshot.json");byte[]bytes="source evidence".getBytes(StandardCharsets.UTF_8);
        try(var out=new GZIPOutputStream(Files.newOutputStream(body))){out.write(bytes);}
        Files.writeString(meta,EvidenceStore.JSON.writeValueAsString(Map.of("bodyFile","body.gz","sha256",EvidenceStore.sha(bytes))));EvidenceStore.verify(meta.toString());
        try(var out=new GZIPOutputStream(Files.newOutputStream(body))){out.write("different".getBytes(StandardCharsets.UTF_8));}
        assertThrows(Exception.class,()->EvidenceStore.verify(meta.toString()));
    }
    @Test void budgetExhaustionIsNotAnEmptySourceResponse()throws Exception {
        var store=new EvidenceStore(temp,true);EvidenceStore.beginBudget(0);try{assertEquals("REQUEST_BUDGET_EXHAUSTED",store.fetch("https://club-hd.com/threads/test.1/",Map.of()).error());}finally{EvidenceStore.endBudget();}
    }
    @Test void retryAfterSupportsSecondsAndHttpDate(){assertEquals(120,EvidenceStore.retrySeconds("120",1));assertEquals(3,EvidenceStore.retrySeconds("malformed",3));assertEquals(0,EvidenceStore.retrySeconds("Wed, 21 Oct 2015 07:28:00 GMT",1));}
}
