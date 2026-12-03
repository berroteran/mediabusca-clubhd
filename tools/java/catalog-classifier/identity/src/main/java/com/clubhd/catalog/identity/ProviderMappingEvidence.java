package com.clubhd.catalog.identity;

import com.clubhd.catalog.identity.TmdbLookup.ProviderMovie;
import java.nio.file.*;
import java.util.zip.GZIPInputStream;

/** Raw /find proof is mandatory; a /movie.imdb_id field alone is not enough. */
final class ProviderMappingEvidence {
    private ProviderMappingEvidence() {}
    static boolean uniqueFind(ProviderMovie movie)throws Exception {
        if(movie.imdbId()==null)return false;
        String prefix="https://api.themoviedb.org/3/find/"+movie.imdbId()+"?";
        for(String reference:movie.evidence()) {
            if(reference.startsWith("imdb-dataset:"))continue;
            Path file=Path.of(reference);if(!Files.isRegularFile(file))continue;
            var meta=EvidenceStore.JSON.readTree(file.toFile());String url=meta.path("url").asText();
            if(!url.startsWith(prefix)||!url.contains("external_source=imdb_id")||meta.path("status").asInt()!=200||meta.hasNonNull("error"))continue;
            EvidenceStore.verify(reference);Path body=file.getParent().resolve(meta.path("bodyFile").asText());byte[]bytes;
            if(meta.path("bodyEncoding").asText().equals("identity"))bytes=Files.readAllBytes(body);
            else try(var in=new GZIPInputStream(Files.newInputStream(body))){bytes=in.readAllBytes();}
            var json=EvidenceStore.JSON.readTree(bytes);var movies=json.path("movie_results");
            if(movies.isArray()&&movies.size()==1&&movies.get(0).path("id").asInt()==movie.id()&&json.path("tv_results").isArray()&&json.path("tv_results").isEmpty()&&json.path("tv_episode_results").isEmpty())return true;
        }
        return false;
    }
}
