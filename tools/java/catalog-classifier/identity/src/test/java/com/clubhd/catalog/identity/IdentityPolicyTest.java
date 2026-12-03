package com.clubhd.catalog.identity;

import com.clubhd.catalog.identity.PostReader.*;
import com.clubhd.catalog.identity.TmdbLookup.*;
import com.clubhd.catalog.identity.IdentityRepository.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class IdentityPolicyTest {
    @TempDir Path temporary;
    static Post post(String name,int year,String director,List<String>cast,Set<String>ids){return new Post("https://club-hd.com/threads/test.1/","snapshot.json",200,null,List.of(new Fact("body_year",Integer.toString(year),"main/Año")),ids,Set.of(),List.of(name),List.of(year),director==null?List.of():List.of(director),cast,"MOVIE");}
    static ProviderMovie movie(String title,List<Integer>years,String director,List<String>cast){return new ProviderMovie(843416,"tt7461686",List.of(title),years,director==null?List.of():List.of(director),cast,"MOVIE",List.of("api.json"),null);}
    @Test void separatedSingleWordHypothesisAloneIsNotProof(){assertTrue(IdentityApplication.contradictions(movie("Veteran",List.of(2015),null,List.of()),List.of(),List.of("Beterang (Veteran)"),Set.of(2015)).contains("TITLE_ALIAS_NOT_EXACT"));}
    @Test void bodyYearCanAgreeWithDocumentedFestivalWhileHeadingDiffers(){var p=post("Daddio",2023,"Christy Hall",List.of("Sean Penn"),Set.of("tt7461686"));assertTrue(IdentityApplication.contradictions(movie("Daddio",List.of(2024,2023),"Christy Hall",List.of("Sean Penn")),List.of(p),List.of("Daddio"),Set.of(2023)).isEmpty());}
    @Test void unexplainedYearMismatchIsRejected(){assertTrue(IdentityApplication.contradictions(movie("Daddio",List.of(2024),null,List.of()),List.of(),List.of("Daddio"),Set.of(2026)).contains("NO_DOCUMENTED_RELEASE_YEAR_AGREEMENT"));}
    @Test void knownDifferentDirectorBlocksAnOtherwiseMatchingTitle(){var p=post("Daddio",2023,"Different Director",List.of(),Set.of());assertTrue(IdentityApplication.contradictions(movie("Daddio",List.of(2023),"Christy Hall",List.of()),List.of(p),List.of("Daddio"),Set.of(2023)).contains("DIRECTOR_DISAGREEMENT"));}
    @Test void metadataNeedsCreativeSupportBeyondTitleAndYear(){assertFalse(IdentityApplication.secondarySupport(movie("Daddio",List.of(2023),null,List.of()),List.of(post("Daddio",2023,null,List.of(),Set.of()))));}
    @Test void twoDistinctActorsCanSupportMetadataButOneCannot(){var m=movie("Daddio",List.of(2023),null,List.of("Sean Penn","Dakota Johnson"));assertTrue(IdentityApplication.secondarySupport(m,List.of(post("Daddio",2023,null,List.of("Sean Penn","Dakota Johnson"),Set.of()))));assertFalse(IdentityApplication.secondarySupport(m,List.of(post("Daddio",2023,null,List.of("Sean Penn","Sean Penn"),Set.of()))));}
    @Test void tvIdentifierIsNotAcceptedAsAMovie(){var m=new ProviderMovie(99,"tt7461686",List.of("Daddio"),List.of(2023),List.of(),List.of(),"TV",List.of(),null);assertTrue(IdentityApplication.contradictions(m,List.of(),List.of("Daddio"),Set.of(2023)).contains("NOT_MOVIE"));}
    @Test void correctFirstPostCannotHideConflictingSecondPost(){var correct=post("Daddio",2023,"Christy Hall",List.of(),Set.of());var wrong=post("Daddio",2023,"Other Director",List.of(),Set.of());assertTrue(IdentityApplication.contradictions(movie("Daddio",List.of(2023),"Christy Hall",List.of()),List.of(correct,wrong),List.of("Daddio"),Set.of(2023)).contains("DIRECTOR_DISAGREEMENT"));}
    @Test void twoAliasesOfOneSourceActorDoNotCountAsTwoPeople(){var m=movie("Daddio",List.of(2023),null,List.of("A","B"));assertFalse(IdentityApplication.secondarySupport(m,List.of(post("Daddio",2023,null,List.of("A (B)"),Set.of()))));assertFalse(IdentityApplication.secondarySupport(m,List.of(post("Daddio",2023,null,List.of("A (B)","A"),Set.of()))));}
    @Test void missingCoDirectorIsUnconfirmedRatherThanAnIdentityContradiction(){var p=post("Daddio",2023,"Christy Hall",List.of(),Set.of());var source=new Post(p.url(),p.snapshotPath(),200,null,p.facts(),p.imdbIds(),p.tmdbIds(),p.aliases(),p.years(),List.of("Christy Hall","Unconfirmed Co-director"),List.of(),"MOVIE");assertTrue(IdentityApplication.contradictions(movie("Daddio",List.of(2023),"Christy Hall",List.of()),List.of(source),List.of("Daddio"),Set.of(2023)).isEmpty());}
    @Test void literalDirectorFieldCanMatchOneCreditedNameWithoutInventingAJoin(){var p=post("Daddio",2023,null,List.of(),Set.of());var source=new Post(p.url(),p.snapshotPath(),200,null,List.of(new Fact("director_text","Christy, Hall","label[Dirección]")),Set.of(),Set.of(),List.of("Daddio"),List.of(2023),List.of("Christy","Hall"),List.of(),"MOVIE");assertTrue(IdentityApplication.secondarySupport(movie("Daddio",List.of(2023),"Christy Hall",List.of()),List.of(source)));assertEquals(List.of("Christy","Hall"),source.directors());}
    @Test void imdbAliasBridgeRequiresTheSameIdentifierAndKeepsProvenance(){var m=movie("Daddio",List.of(2024),null,List.of());var row=new ImdbIndex.ImdbTitle("tt7461686","Daddio","Daddio","movie",2023,List.of("Documented localized title"),List.of("original dataset row"),List.of("imdb-dataset:sha256:abc#title.akas.tsv:line=2"));var bridged=IdentityApplication.bridgeFromRow(m,row);assertTrue(bridged.titles().contains("Documented localized title"));assertTrue(bridged.years().contains(2023));assertTrue(bridged.evidence().contains(row.evidence().getFirst()));assertEquals(List.of(2024),m.years());var wrong=new ImdbIndex.ImdbTitle("tt9999999",row.primaryTitle(),row.originalTitle(),row.type(),row.year(),row.matchedAliases(),row.rawRows(),row.evidence());assertThrows(IllegalArgumentException.class,()->IdentityApplication.bridgeFromRow(m,wrong));}
    @Test void sourceEditionConflictCannotBeAcceptedAsAnOrdinaryMovie(){var p=post("Daddio",2023,null,List.of(),Set.of());var source=new Post(p.url(),p.snapshotPath(),200,null,p.facts(),p.imdbIds(),p.tmdbIds(),p.aliases(),p.years(),p.directors(),p.actors(),"CONFLICT");assertTrue(IdentityApplication.contradictions(movie("Daddio",List.of(2023),null,List.of()),List.of(source),List.of("Daddio"),Set.of(2023)).contains("SOURCE_TYPE_OR_EDITION_CONFLICT"));}

    @Test void oneGoodExplicitIdCandidateCannotHideAnIncompleteProviderLookup() throws Exception {
        var decision = resolveExplicitFixture(true, false);
        assertEquals("INCOMPLETE", decision.status());
        assertEquals("INSUFFICIENT_OR_CONTRADICTORY_EVIDENCE_V4", decision.rule());
        assertFalse(decision.complete());
        assertNull(decision.tmdbId());
        assertTrue(decision.candidates().stream().anyMatch(candidate -> candidate.id() == 843416 && candidate.error() == null));
        assertTrue(decision.candidates().stream().anyMatch(candidate -> candidate.id() == 999 && candidate.error() != null));
    }

    @Test void aValidatedIdCannotHideAnUnexaminedSecondSourcePost() throws Exception {
        var decision = resolveExplicitFixture(false, true);
        assertEquals("INCOMPLETE", decision.status());
        assertEquals("INSUFFICIENT_OR_CONTRADICTORY_EVIDENCE_V4", decision.rule());
        assertFalse(decision.complete());
        assertNull(decision.tmdbId());
    }

    @Test void applyRejectsAnOtherwiseValidByIdDecisionMarkedIncomplete() throws Exception {
        var decision = resolveExplicitFixture(false, false);
        assertEquals("VERIFIED_BY_ID", decision.status());
        assertTrue(decision.complete());
        var changed = EvidenceStore.JSON.<com.fasterxml.jackson.databind.node.ObjectNode>valueToTree(decision);
        changed.put("complete", false);
        var incomplete = EvidenceStore.JSON.treeToValue(changed, IdentityApplication.Decision.class);
        var error = assertThrows(IllegalArgumentException.class, () -> IdentityApplication.validateForApply(incomplete));
        assertEquals("V4_INCOMPLETE_DECISION", error.getMessage());
    }

    private IdentityApplication.Decision resolveExplicitFixture(boolean incompleteProvider, boolean missingSecondPost) throws Exception {
        String postUrl = "https://club-hd.com/threads/daddio.1/";
        cached(postUrl, 200, "<h1 class='p-title-value'>Daddio (2023)</h1><article class='message message-threadStarter'><div class='message-body'><div class='bbWrapper'>Título original: Daddio<br>Año: 2023<br><a href='https://www.imdb.com/title/tt7461686/'>IMDb</a></div></div></article>", null);
        String base = "https://api.themoviedb.org/3";
        cached(base + "/find/tt7461686?external_source=imdb_id&language=en-US", 200,
                "{\"movie_results\":[{\"id\":843416}" + (incompleteProvider ? ",{\"id\":999}" : "") + "],\"tv_results\":[]}", null);
        String suffix = "?language=en-US&append_to_response=credits,external_ids,alternative_titles,translations,release_dates";
        cached(base + "/movie/843416" + suffix, 200,
                "{\"id\":843416,\"title\":\"Daddio\",\"original_title\":\"Daddio\",\"release_date\":\"2023-09-01\",\"imdb_id\":\"tt7461686\",\"external_ids\":{\"imdb_id\":\"tt7461686\"},\"credits\":{\"cast\":[],\"crew\":[]}}", null);
        if (incompleteProvider) cached(base + "/movie/999" + suffix, 503, "{}", "HTTP_503");
        List<Link> links = new ArrayList<>(); links.add(new Link(1, postUrl, "Daddio (2023)"));
        if (missingSecondPost) links.add(new Link(2, "https://club-hd.com/threads/unavailable.2/", "Daddio (2023)"));
        Seed baseSeed = new Seed(1, "Daddio", 2023, "2023", "daddio|2023", "AMBIGUOUS", null, null, "Daddio", 0.8, "old", links, null);
        var seedNode = EvidenceStore.JSON.<com.fasterxml.jackson.databind.node.ObjectNode>valueToTree(baseSeed);
        seedNode.put("fingerprint", EvidenceStore.sha(EvidenceStore.JSON.writeValueAsBytes(baseSeed)));
        Seed seed = EvidenceStore.JSON.treeToValue(seedNode, Seed.class);
        EvidenceStore store = new EvidenceStore(temporary, true);
        return new IdentityApplication(new PostReader(store), new TmdbLookup(store, "fixture-token"), null).resolve(seed);
    }

    private void cached(String url, int status, String body, String error) throws Exception {
        String key = EvidenceStore.sha(url.getBytes(StandardCharsets.UTF_8));
        Path file = temporary.resolve(key + ".body.gz");
        try (var output = new GZIPOutputStream(Files.newOutputStream(file))) { output.write(body.getBytes(StandardCharsets.UTF_8)); }
        var metadata = EvidenceStore.JSON.createObjectNode(); metadata.put("url", url); metadata.put("status", status);
        metadata.put("fetchedAt", "2026-11-23T00:00:00Z"); metadata.put("sha256", EvidenceStore.sha(body.getBytes(StandardCharsets.UTF_8)));
        metadata.put("bodyFile", file.getFileName().toString()); metadata.put("bodyEncoding", "gzip"); metadata.put("error", error);
        Files.writeString(temporary.resolve(key + ".json"), metadata.toString());
    }
}
