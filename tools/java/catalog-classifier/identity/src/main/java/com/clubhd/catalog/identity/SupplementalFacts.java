package com.clubhd.catalog.identity;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.GZIPInputStream;

/** Imports independently approved visual transcriptions; it never performs OCR or network requests. */
public final class SupplementalFacts {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String APPROVED = "approved_independent_review";
    private static final String METHOD = "agent_visual_transcription";
    private static final Set<String> IMAGE_HOSTS = Set.of("1.bp.blogspot.com", "blogger.googleusercontent.com");

    private SupplementalFacts() { }

    public static Map<Long, List<PostReader.Post>> load(Path reviewedFile) throws Exception {
        Path transcription = reviewedFile.toAbsolutePath().normalize();
        byte[] transcriptionBytes = Files.readAllBytes(transcription);
        String transcriptionHash = sha256(transcriptionBytes);
        JsonNode reviewed = JSON.readTree(transcriptionBytes);
        require(APPROVED.equals(reviewed.path("reviewStatus").asText()), "TRANSCRIPTION_NOT_INDEPENDENTLY_APPROVED");
        require(METHOD.equals(reviewed.path("method").asText()), "UNSUPPORTED_TRANSCRIPTION_METHOD");
        require(!reviewed.path("automaticOcrUsed").asBoolean(false), "AUTOMATIC_OCR_NOT_SUPPORTED");
        require(reviewed.path("records").isArray(), "TRANSCRIPTION_RECORDS_REQUIRED");
        Map<Long, List<PostReader.Post>> results = new LinkedHashMap<>();
        List<Prepared> prepared = new ArrayList<>();
        for (JsonNode record : reviewed.path("records")) {
            require(!record.has("reviewStatus") || APPROVED.equals(record.path("reviewStatus").asText()), "TRANSCRIPTION_RECORD_NOT_APPROVED");
            require(METHOD.equals(record.path("method").asText()), "UNSUPPORTED_RECORD_METHOD");
            long id = record.path("movieId").asLong(-1);
            require(id > 0, "INVALID_MOVIE_ID");
            String postUrl = requiredText(record, "postUrl");
            String imageUrl = requiredText(record, "imageUrl");
            validateUrl(postUrl, Set.of("club-hd.com", "www.club-hd.com"));
            validateImageUrl(imageUrl);
            if (record.hasNonNull("effectiveUrl")) validateImageUrl(record.path("effectiveUrl").asText());
            Path png = Path.of(requiredText(record, record.hasNonNull("imageFile") ? "imageFile" : "pngFile")).toAbsolutePath().normalize();
            byte[] imageBytes = Files.readAllBytes(png);
            byte[] signature = {(byte) 0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a};
            boolean isPng = imageBytes.length >= 24 && Arrays.equals(signature, Arrays.copyOf(imageBytes, 8));
            boolean isJpeg = imageBytes.length >= 4 && (imageBytes[0] & 255) == 255 && (imageBytes[1] & 255) == 216 && (imageBytes[2] & 255) == 255 && (imageBytes[imageBytes.length-2] & 255) == 255 && (imageBytes[imageBytes.length-1] & 255) == 217;
            boolean isGif = imageBytes.length >= 14 && (new String(imageBytes,0,6,StandardCharsets.US_ASCII).equals("GIF87a") || new String(imageBytes,0,6,StandardCharsets.US_ASCII).equals("GIF89a")) && imageBytes[imageBytes.length-1] == 0x3b;
            require(isPng || isJpeg || isGif, "IMAGE_NOT_PNG_JPEG_OR_GIF");
            String imageHash = sha256(imageBytes);
            require(imageHash.equals(requiredText(record, "sha256")), "IMAGE_HASH_MISMATCH");
            Path postSnapshot = Path.of(requiredText(record, "sourcePostSnapshot")).toAbsolutePath().normalize();
            verifySourceImage(postSnapshot, postUrl, imageUrl);
            JsonNode facts = record.path("facts");
            require(facts.isArray(), "VISUAL_FACTS_REQUIRED");
            for (JsonNode fact : facts) {
                requiredText(fact, "field");
                requiredText(fact, "value");
                requiredText(fact, "imageLocation");
                require(!fact.has("method") || METHOD.equals(fact.path("method").asText()), "UNSUPPORTED_FACT_METHOD");
                require(!fact.has("imageSha256") || imageHash.equals(fact.path("imageSha256").asText()), "FACT_IMAGE_HASH_MISMATCH");
            }
            ObjectNode evidence = JSON.createObjectNode();
            evidence.put("url", imageUrl);
            evidence.put("status", 200);
            evidence.put("fetchedAt", requiredText(record, "fetchedAt"));
            evidence.put("sha256", imageHash);
            evidence.put("bodyFile", png.getFileName().toString());
            evidence.put("bodyEncoding", "identity");
            evidence.put("postUrl", postUrl);
            evidence.put("sourcePostSnapshot", postSnapshot.toString());
            evidence.put("transcriptionFile", transcription.toString());
            evidence.put("transcriptionSha256", transcriptionHash);
            evidence.put("method", METHOD);
            evidence.putObject("literal").set("facts", facts.deepCopy());
            byte[] metadataBytes = JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(evidence);
            String stem = png.getFileName().toString().replaceFirst("(?i)\\.(?:png|jpe?g|gif)$", "");
            Path metadata = png.resolveSibling(stem + ".image-evidence.json");
            if (Files.exists(metadata) && !Arrays.equals(Files.readAllBytes(metadata), metadataBytes)) {
                metadata = png.resolveSibling(stem + "." + sha256(metadataBytes) + ".image-evidence.json");
            }
            prepared.add(new Prepared(id, postUrl, metadata, metadataBytes, facts));
        }
        // Validate every record before creating any evidence metadata.
        for (Prepared item : prepared) {
            if (Files.exists(item.metadata())) require(Arrays.equals(Files.readAllBytes(item.metadata()), item.metadataBytes()), "EVIDENCE_METADATA_CONFLICT");
            else Files.write(item.metadata(), item.metadataBytes(), StandardOpenOption.CREATE_NEW);
            List<PostReader.Fact> extracted = new ArrayList<>();
            Set<String> aliases = new LinkedHashSet<>(), directors = new LinkedHashSet<>(), actors = new LinkedHashSet<>();
            for (JsonNode fact : item.facts()) {
                String field = fact.path("field").asText(), value = fact.path("value").asText();
                extracted.add(new PostReader.Fact(field, value, item.metadata() + " / image[" + fact.path("imageLocation").asText() + "]"));
                if (field.equals("poster_title")) aliases.add(value);
                else if (field.equals("director")) directors.add(value);
                else if (field.equals("actor")) actors.add(value);
            }
            extracted.add(new PostReader.Fact("source_method", METHOD, item.metadata() + " / method"));
            PostReader.Post post = new PostReader.Post(item.postUrl(), item.metadata().toString(), 200, null,
                    List.copyOf(extracted), Set.of(), Set.of(), List.copyOf(aliases), List.of(),
                    List.copyOf(directors), List.copyOf(actors), "UNKNOWN");
            results.computeIfAbsent(item.id(), unused -> new ArrayList<>()).add(post);
        }
        Map<Long, List<PostReader.Post>> immutable = new LinkedHashMap<>();
        results.forEach((id, posts) -> immutable.put(id, List.copyOf(posts)));
        return Collections.unmodifiableMap(immutable);
    }

    private static void verifySourceImage(Path snapshot, String postUrl, String imageUrl) throws Exception {
        JsonNode source = JSON.readTree(snapshot.toFile());
        require(postUrl.equals(requiredText(source, "url")), "POST_SNAPSHOT_URL_MISMATCH");
        require(source.path("status").asInt() == 200 && !source.hasNonNull("error"), "POST_SNAPSHOT_NOT_SUCCESSFUL");
        Path directory = snapshot.getParent();
        Path bodyFile = directory.resolve(requiredText(source, "bodyFile")).normalize();
        require(bodyFile.startsWith(directory), "INVALID_POST_BODY_PATH");
        byte[] body;
        if (source.path("bodyEncoding").asText("gzip").equals("identity")) body = Files.readAllBytes(bodyFile);
        else {
            require(source.path("bodyEncoding").asText("gzip").equals("gzip"), "UNSUPPORTED_POST_BODY_ENCODING");
            try (GZIPInputStream input = new GZIPInputStream(Files.newInputStream(bodyFile))) { body = input.readAllBytes(); }
        }
        require(sha256(body).equals(requiredText(source, "sha256")), "POST_SNAPSHOT_HASH_MISMATCH");
        String html = new String(body, StandardCharsets.UTF_8);
        PostReader.Post parsed = new PostReader(null).parse(postUrl, html, snapshot.toString());
        require(parsed.error() == null, "SOURCE_MAIN_POST_NOT_VERIFIED");
        Document document = Jsoup.parse(html, postUrl);
        Element article = document.selectFirst("article.message-threadStarter, article.message--threadStarter, article[data-thread-starter=true]");
        if (article == null) article = document.selectFirst("article.message, article[data-content^=post-]");
        require(article != null, "SOURCE_MAIN_POST_NOT_VERIFIED");
        Element main = article.selectFirst(".message-body .bbWrapper");
        if (main == null) main = article.selectFirst(".message-body");
        require(main != null, "SOURCE_MAIN_POST_NOT_VERIFIED");
        main = main.clone();
        main.select("blockquote, .bbCodeBlock--quote, .quote, .message-signature, .signature, .related, .relatedThreads, .related-threads").remove();
        boolean found = main.select("img[src]").stream().anyMatch(image -> imageUrl.equals(image.absUrl("src")));
        require(found, "IMAGE_NOT_IN_SOURCE_MAIN_POST");
    }

    /** Imports already captured bytes; never performs an HTTP request. */
    private static void validateImageUrl(String value)throws IOException {
        URI uri;
        try{uri=URI.create(value);}catch(IllegalArgumentException e){throw new IOException("INVALID_EVIDENCE_URL",e);}
        // A legacy source-post GIF may have an HTTP URL. Keep that literal
        // provenance instead of silently inventing an HTTPS source URL.
        if("i.picasion.com".equalsIgnoreCase(uri.getHost()) && "http".equalsIgnoreCase(uri.getScheme()) && uri.getUserInfo()==null && uri.getPort()==-1 && uri.getQuery()==null && uri.getFragment()==null && uri.getPath().matches("/pic[0-9]+/[a-f0-9]+\\.gif"))return;
        validateUrl(value,IMAGE_HOSTS);
    }

    private static void validateUrl(String value, Set<String> hosts) throws IOException {
        try {
            URI uri = URI.create(value);
            require("https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null
                    && hosts.contains(uri.getHost().toLowerCase(java.util.Locale.ROOT))
                    && uri.getUserInfo() == null && (uri.getPort() == -1 || uri.getPort() == 443), "UNSUPPORTED_EVIDENCE_URL");
        } catch (IllegalArgumentException error) { throw new IOException("INVALID_EVIDENCE_URL", error); }
    }

    private static String requiredText(JsonNode node, String field) throws IOException {
        require(node.path(field).isTextual() && !node.path(field).asText().isBlank(), "MISSING_FIELD_" + field);
        return node.path(field).asText();
    }

    private static void require(boolean condition, String message) throws IOException {
        if (!condition) throw new IOException(message);
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private record Prepared(long id, String postUrl, Path metadata, byte[] metadataBytes, JsonNode facts) { }
}
