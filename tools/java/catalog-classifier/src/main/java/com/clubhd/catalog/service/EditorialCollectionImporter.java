package com.clubhd.catalog.service;

import com.clubhd.catalog.infrastructure.SqliteCatalogRepository;
import com.clubhd.catalog.infrastructure.SqliteCatalogRepository.EditorialCollectionInput;
import com.clubhd.catalog.infrastructure.SqliteCatalogRepository.EditorialMemberInput;
import com.clubhd.catalog.infrastructure.SqliteCatalogRepository.EditorialPendingMemberInput;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Imports reviewed snapshots; no network access and no changes to catalog identities. */
public final class EditorialCollectionImporter {
    public int importFile(Path input, SqliteCatalogRepository repository) throws IOException, SQLException {
        JsonNode snapshot = new ObjectMapper().readTree(input.toFile());
        int cutoff = positive(snapshot, "cutoffYear");
        String capturedAt = text(snapshot, "capturedAt");
        java.time.Instant.parse(capturedAt);
        List<EditorialCollectionInput> collections = new ArrayList<>();
        Set<String> keys = new HashSet<>();
        if (!snapshot.path("collections").isArray() || snapshot.path("collections").isEmpty())
            throw new IllegalArgumentException("La instantánea no contiene colecciones");
        for (JsonNode collection : snapshot.path("collections")) {
            String key = text(collection, "key");
            if (!keys.add(key)) throw new IllegalArgumentException("Colección duplicada: " + key);
            String kind = collection.path("kind").asText(key.startsWith("afi-") ? "RANKED" : "AWARD");
            if (!Set.of("RANKED", "AWARD", "CATALOG").contains(kind)) throw new IllegalArgumentException("Tipo de selección inválido: " + kind);
            List<EditorialMemberInput> members = new ArrayList<>();
            List<EditorialPendingMemberInput> pending = new ArrayList<>();
            Set<Integer> positions = new HashSet<>(), movieIds = new HashSet<>();
            if (!collection.path("members").isArray()) throw new IllegalArgumentException("Faltan integrantes: " + key);
            for (JsonNode member : collection.path("members")) {
                int position = positive(member, "position"), releaseYear = positive(member, "releaseYear");
                int selectionYear = positive(member, "selectionYear"), tmdbId = positive(member, "tmdbId");
                if (selectionYear > cutoff || releaseYear > selectionYear || !positions.add(position) || !movieIds.add(tmdbId))
                    throw new IllegalArgumentException("Posición o año inválido en " + key);
                if (!Set.of("LOCAL_EXACT_ALIAS_YEAR", "TMDB_EXACT_TITLE_YEAR", "REVIEWED_OFFICIAL_DIRECTOR")
                        .contains(text(member, "identityMethod")))
                    throw new IllegalArgumentException("Identidad pendiente en " + key + ": " + position);
                members.add(new EditorialMemberInput(position, member.path("displayTitle").asText(text(member, "title")),
                        releaseYear, selectionYear, tmdbId, member.path("imdbId").asText(null), url(member, "sourceUrl")));
            }
            JsonNode pendingNodes = collection.path("pendingMembers");
            if (!pendingNodes.isMissingNode() && !pendingNodes.isArray()) throw new IllegalArgumentException("Pendientes inválidos: " + key);
            for (JsonNode member : pendingNodes) {
                int position = positive(member, "position");
                if (!"CATALOG".equals(kind) || !positions.add(position)
                        || !"OFFICIAL_SOURCE_UNRESOLVED".equals(text(member, "identityMethod")) || member.hasNonNull("tmdbId"))
                    throw new IllegalArgumentException("Identidad pendiente inválida: " + key);
                Integer year = member.hasNonNull("releaseYear") ? positive(member, "releaseYear") : null;
                if (year != null && year > cutoff) throw new IllegalArgumentException("Año futuro en " + key);
                String reviewKind = member.path("reviewKind").asText("IDENTITY");
                if (!Set.of("IDENTITY", "FORMAT").contains(reviewKind)) throw new IllegalArgumentException("Revisión pendiente inválida: " + key);
                pending.add(new EditorialPendingMemberInput(position, member.path("displayTitle").asText(text(member, "title")),
                        year, url(member, "sourceUrl"), text(member, "reason"), reviewKind));
            }
            if (positions.isEmpty()) throw new IllegalArgumentException("Colección vacía: " + key);
            for (int position = 1; position <= positions.size(); position++) {
                if (!positions.contains(position)) throw new IllegalArgumentException("Posiciones incompletas en " + key);
            }
            collections.add(new EditorialCollectionInput(key, text(collection, "name"), text(collection, "sourceLabel"),
                    url(collection, "sourceUrl"), text(collection, "edition"), capturedAt, members, pending, kind));
        }
        // Validate the entire file before the first mutation; caller owns commit/rollback.
        for (EditorialCollectionInput collection : collections) repository.replaceEditorialCollection(collection);
        return collections.size();
    }

    private static String text(JsonNode node, String key) {
        String value = node.path(key).asText("").trim();
        if (value.isEmpty()) throw new IllegalArgumentException("Falta " + key);
        return value;
    }

    private static int positive(JsonNode node, String key) {
        if (!node.path(key).isIntegralNumber() || node.path(key).asInt() <= 0)
            throw new IllegalArgumentException("Número inválido: " + key);
        return node.path(key).asInt();
    }

    private static String url(JsonNode node, String key) {
        String value = text(node, key);
        URI uri = URI.create(value);
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null)
            throw new IllegalArgumentException("URL inválida: " + key);
        return value;
    }
}
