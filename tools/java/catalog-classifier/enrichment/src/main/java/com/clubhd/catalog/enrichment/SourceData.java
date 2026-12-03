package com.clubhd.catalog.enrichment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import java.util.zip.*;

/** Source facts stay distinct from their presentation and from other providers. */
public final class SourceData {
    public static final ObjectMapper JSON = new ObjectMapper();
    public static final int VERSION = 1;
    public static final String CREDIT_SCOPE = "CAST_DIRECTOR_WRITING";
    public static final Set<String> RETAINED_CREW_JOBS = Set.of(
        "Director", "Co-Director", "Screenplay", "Writer", "Co-Writer",
        "Scenario Writer", "Teleplay", "Screenstory", "Adaptation", "Dialogue",
        "Story", "Original Story", "Additional Writing", "Series Writer", "Staff Writer");
    public static boolean retainCredit(String kind,String job) {
        return "CAST".equals(kind)||("CREW".equals(kind)&&RETAINED_CREW_JOBS.contains(job==null?"":job));
    }
    public static String creditScopeNote(String note) {
        String scope="CREDIT_SCOPE_"+CREDIT_SCOPE+": credit counts include retained roles only";
        return note==null||note.isBlank()?scope:note.contains(scope)?note:note+"; "+scope;
    }
    private SourceData() { }
    public record Movie(long id, int tmdbId, String imdbId, String title, int year) { }
    public record Snapshot(String provider, String entityId, String url, String revision, String fetchedAt, JsonNode data) {
        public static Snapshot of(String provider, String id, String url, JsonNode data) {
            return new Snapshot(provider,id,url,data.path("lastrevid").asText(null),Instant.now().toString(),data);
        }
    }
    public record Person(Map<String,String> ids, String name, Snapshot source, String path) {
        public Person { ids = Map.copyOf(ids); }
    }
    public record Credit(String sourceKey, Person person, String kind, String department, String job,
                         String character, Integer order, Snapshot source, String path, JsonNode literal, String issue) { }
    public record Award(String sourceKey, String categoryId, String category, String body, String ceremony,
                        String date, String result, List<Person> recipients, Snapshot source, String path,
                        JsonNode literal, String issue) { }
    public record Batch(List<Credit> credits, List<Award> awards, List<Snapshot> snapshots,
                        int receivedCredits, int receivedAwards, String status, String note) { }
    public static String hash(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }
    public static byte[] zip(String text) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var out = new GZIPOutputStream(bytes)) { out.write(text.getBytes(StandardCharsets.UTF_8)); }
        return bytes.toByteArray();
    }
    public static String unzip(byte[] bytes) throws IOException {
        try (var in = new GZIPInputStream(new ByteArrayInputStream(bytes))) { return new String(in.readAllBytes(),StandardCharsets.UTF_8); }
    }
    public static String text(JsonNode node, String field) { return node.path(field).isNull() || node.path(field).isMissingNode() ? null : node.path(field).asText(); }
}
