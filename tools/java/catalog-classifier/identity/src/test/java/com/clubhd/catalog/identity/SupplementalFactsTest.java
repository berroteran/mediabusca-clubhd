package com.clubhd.catalog.identity;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class SupplementalFactsTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String POST = "https://club-hd.com/threads/test.1/";
    private static final String IMAGE = "https://1.bp.blogspot.com/test/poster.png";

    @Test void rejectsPendingReviewBeforeCreatingMetadata(@TempDir Path dir) throws Exception {
        Path reviewed = fixture(dir, IMAGE, "pending_independent_review");
        IOException error = assertThrows(IOException.class, () -> SupplementalFacts.load(reviewed));
        assertEquals("TRANSCRIPTION_NOT_INDEPENDENTLY_APPROVED", error.getMessage());
        assertFalse(Files.exists(dir.resolve("poster.image-evidence.json")));
    }

    @Test void loadsOnlyExplicitFactsAndRetainsBinaryAndTranscriptionHashes(@TempDir Path dir) throws Exception {
        Path reviewed = fixture(dir, IMAGE, "approved_independent_review");
        var post = SupplementalFacts.load(reviewed).get(1L).getFirst();
        assertEquals(POST, post.url());
        assertEquals(java.util.List.of("OXYGEN"), post.aliases());
        assertEquals(java.util.List.of("ALEXANDRE AJA"), post.directors());
        assertEquals(java.util.List.of("MÉLANIE LAURENT"), post.actors());
        assertTrue(post.years().isEmpty(), "MAY 12 does not provide a year");
        assertTrue(post.imdbIds().isEmpty());
        assertTrue(post.tmdbIds().isEmpty());
        assertEquals("UNKNOWN", post.contentType());
        var evidence = JSON.readTree(Path.of(post.snapshotPath()).toFile());
        assertEquals("identity", evidence.path("bodyEncoding").asText());
        assertEquals(hash(Files.readAllBytes(dir.resolve("poster.png"))), evidence.path("sha256").asText());
        assertEquals(hash(Files.readAllBytes(reviewed)), evidence.path("transcriptionSha256").asText());
        assertEquals("2026-11-23T00:00:00Z", evidence.path("fetchedAt").asText());
        byte[] before = Files.readAllBytes(Path.of(post.snapshotPath()));
        assertEquals(post.snapshotPath(), SupplementalFacts.load(reviewed).get(1L).getFirst().snapshotPath());
        assertArrayEquals(before, Files.readAllBytes(Path.of(post.snapshotPath())));
        assertTrue(post.facts().stream().anyMatch(f -> f.field().equals("source_method") && f.value().equals("agent_visual_transcription")));
    }

    @Test void failsOnCorruptedPng(@TempDir Path dir) throws Exception {
        Path reviewed = fixture(dir, IMAGE, "approved_independent_review");
        byte[] image = Files.readAllBytes(dir.resolve("poster.png"));
        image[image.length - 1] ^= 1;
        Files.write(dir.resolve("poster.png"), image);
        assertEquals("IMAGE_HASH_MISMATCH", assertThrows(IOException.class, () -> SupplementalFacts.load(reviewed)).getMessage());
    }

    @Test void rejectsImageThatAppearsOnlyInAReply(@TempDir Path dir) throws Exception {
        Path reviewed = fixture(dir, "https://1.bp.blogspot.com/test/other.png", "approved_independent_review");
        assertEquals("IMAGE_NOT_IN_SOURCE_MAIN_POST", assertThrows(IOException.class, () -> SupplementalFacts.load(reviewed)).getMessage());
    }

    @Test void createsNewHashedMetadataWithoutOverwritingPreviousReview(@TempDir Path dir) throws Exception {
        Path reviewed = fixture(dir, IMAGE, "approved_independent_review");
        var first = SupplementalFacts.load(reviewed).get(1L).getFirst();
        byte[] old = Files.readAllBytes(Path.of(first.snapshotPath()));
        ObjectNode updated = (ObjectNode) JSON.readTree(reviewed.toFile());
        updated.put("reviewNote", "Additional independent review observation");
        JSON.writeValue(reviewed.toFile(), updated);
        var second = SupplementalFacts.load(reviewed).get(1L).getFirst();
        assertNotEquals(first.snapshotPath(), second.snapshotPath());
        assertArrayEquals(old, Files.readAllBytes(Path.of(first.snapshotPath())));
        assertEquals(second.snapshotPath(), SupplementalFacts.load(reviewed).get(1L).getFirst().snapshotPath());
    }

    @Test void importsAlreadyCapturedLegacyGifWithoutFetchingOrChangingItsUrl(@TempDir Path dir)throws Exception {
        String legacy="http://i.picasion.com/pic89/012345abcdef.gif";
        Path reviewed=fixture(dir,legacy,"approved_independent_review");
        byte[]gif=Base64.getDecoder().decode("R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7");Path image=dir.resolve("poster.gif");Files.write(image,gif);
        ObjectNode document=(ObjectNode)JSON.readTree(reviewed.toFile());ObjectNode record=(ObjectNode)document.path("records").get(0);record.put("imageUrl",legacy).put("imageFile",image.toString()).put("sha256",hash(gif));record.remove("pngFile");JSON.writeValue(reviewed.toFile(),document);
        var post=SupplementalFacts.load(reviewed).get(1L).getFirst();assertEquals("OXYGEN",post.aliases().getFirst());assertEquals(legacy,JSON.readTree(Path.of(post.snapshotPath()).toFile()).path("url").asText());EvidenceStore.verify(post.snapshotPath());
    }
    @Test void legacyExceptionDoesNotAllowArbitraryHttpImageHosts(@TempDir Path dir)throws Exception {
        Path reviewed=fixture(dir,IMAGE,"approved_independent_review");ObjectNode document=(ObjectNode)JSON.readTree(reviewed.toFile());((ObjectNode)document.path("records").get(0)).put("imageUrl","http://1.bp.blogspot.com/test/poster.png");JSON.writeValue(reviewed.toFile(),document);
        assertThrows(IOException.class,()->SupplementalFacts.load(reviewed));
    }

    private static Path fixture(Path dir, String mainImage, String status) throws Exception {
        byte[] png = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+/b1sAAAAASUVORK5CYII=");
        Files.write(dir.resolve("poster.png"), png);
        String html = "<article class='message message-threadStarter'><div class='message-body'><img src='" + mainImage
                + "'></div></article><article class='message'><div class='message-body'><img src='" + IMAGE + "'></div></article>";
        byte[] body = html.getBytes(StandardCharsets.UTF_8);
        try (var gzip = new GZIPOutputStream(Files.newOutputStream(dir.resolve("post.body.gz")))) { gzip.write(body); }
        ObjectNode source = JSON.createObjectNode();
        source.put("url", POST).put("status", 200).put("sha256", hash(body)).put("bodyFile", "post.body.gz");
        Path snapshot = dir.resolve("post.json");
        JSON.writeValue(snapshot.toFile(), source);
        ObjectNode reviewed = JSON.createObjectNode();
        reviewed.put("reviewStatus", status).put("method", "agent_visual_transcription").put("automaticOcrUsed", false);
        ObjectNode record = reviewed.putArray("records").addObject();
        record.put("movieId", 1).put("reviewStatus", status).put("method", "agent_visual_transcription")
                .put("postUrl", POST).put("imageUrl", IMAGE).put("pngFile", dir.resolve("poster.png").toString())
                .put("sha256", hash(png)).put("sourcePostSnapshot", snapshot.toString()).put("fetchedAt", "2026-11-23T00:00:00Z");
        var facts = record.putArray("facts");
        for (String[] pair : new String[][]{{"poster_title", "OXYGEN"}, {"director", "ALEXANDRE AJA"}, {"actor", "MÉLANIE LAURENT"}, {"release_date_text", "MAY 12"}}) {
            facts.addObject().put("field", pair[0]).put("value", pair[1]).put("imageLocation", "printed billing");
        }
        Path reviewedFile = dir.resolve("reviewed-post-facts.json");
        JSON.writeValue(reviewedFile.toFile(), reviewed);
        return reviewedFile;
    }

    private static String hash(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
