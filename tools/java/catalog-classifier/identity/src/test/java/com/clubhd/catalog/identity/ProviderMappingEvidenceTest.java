package com.clubhd.catalog.identity;

import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.List;
import com.clubhd.catalog.identity.TmdbLookup.ProviderMovie;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class ProviderMappingEvidenceTest {
    @TempDir Path dir;
    private ProviderMovie movie(String response)throws Exception {
        Path body=dir.resolve("find.body.json"),meta=dir.resolve("find.json");byte[]bytes=response.getBytes(StandardCharsets.UTF_8);Files.write(body,bytes);
        var n=EvidenceStore.JSON.createObjectNode().put("url","https://api.themoviedb.org/3/find/tt1234567?external_source=imdb_id&language=en-US").put("status",200).put("bodyEncoding","identity").put("bodyFile",body.getFileName().toString()).put("sha256",EvidenceStore.sha(bytes));Files.writeString(meta,n.toString());
        return new ProviderMovie(99,"tt1234567",List.of("Movie"),List.of(2000),List.of(),List.of(),"MOVIE",List.of(meta.toString()),null);
    }
    @Test void exactUniqueFindSuppliesTheCrossProviderProof()throws Exception {assertTrue(ProviderMappingEvidence.uniqueFind(movie("{\"movie_results\":[{\"id\":99}],\"tv_results\":[]}")));}
    @Test void aMovieImdbFieldCannotOverrideAnEmptyOrDifferentFind()throws Exception {
        assertFalse(ProviderMappingEvidence.uniqueFind(movie("{\"movie_results\":[],\"tv_results\":[]}")));
        assertFalse(ProviderMappingEvidence.uniqueFind(movie("{\"movie_results\":[{\"id\":100}],\"tv_results\":[]}")));
    }
    @Test void multipleKindsOrMovieResultsDoNotProveUniqueness()throws Exception {
        assertFalse(ProviderMappingEvidence.uniqueFind(movie("{\"movie_results\":[{\"id\":99},{\"id\":100}],\"tv_results\":[]}")));
        assertFalse(ProviderMappingEvidence.uniqueFind(movie("{\"movie_results\":[{\"id\":99}],\"tv_results\":[{\"id\":99}]}")));
    }
}
