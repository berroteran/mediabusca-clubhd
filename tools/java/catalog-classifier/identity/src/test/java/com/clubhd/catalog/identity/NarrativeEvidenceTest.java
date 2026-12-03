package com.clubhd.catalog.identity;

import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import com.clubhd.catalog.identity.TmdbLookup.ProviderMovie;
import static org.junit.jupiter.api.Assertions.*;

class NarrativeEvidenceTest {
    @TempDir Path dir;
    private com.clubhd.catalog.identity.PostReader.Post lastPost;
    private ProviderMovie lastMovie;
    private List<TitleEvidence.CreditMention> check(String text)throws Exception {
        Path post=snapshot("post","https://club-hd.com/threads/casino.1/","<h1 class='p-title-value'>Casino Royal (2006)</h1><article class='message message-threadStarter'><div class='message-body'><div class='bbWrapper'>"+text+"</div></div></article>");
        Path movie=snapshot("movie","https://api.themoviedb.org/3/movie/36557?language=en-US&append_to_response=credits","{\"id\":36557,\"imdb_id\":\"tt0381061\",\"credits\":{\"cast\":[{\"id\":8784,\"name\":\"Daniel Craig\",\"character\":\"James Bond\",\"credit_id\":\"credit1\"}]}}");
        var p=new PostReader(null).parse("https://club-hd.com/threads/casino.1/",new String(Files.readAllBytes(dir.resolve("post.body")),StandardCharsets.UTF_8),post.toString());
        var m=new ProviderMovie(36557,"tt0381061",List.of("Casino Royale"),List.of(2006),List.of(),List.of("Daniel Craig"),"MOVIE",List.of(movie.toString()),null);
        lastPost=p;lastMovie=m;var result=NarrativeEvidence.mentions(List.of(p),m);assertTrue(p.actors().isEmpty());return result;
    }
    private Path snapshot(String stem,String url,String text)throws Exception {
        byte[]bytes=text.getBytes(StandardCharsets.UTF_8);Path body=dir.resolve(stem+".body"),meta=dir.resolve(stem+".json");Files.write(body,bytes);
        var j=EvidenceStore.JSON.createObjectNode().put("url",url).put("status",200).put("bodyEncoding","identity").put("bodyFile",body.getFileName().toString()).put("sha256",EvidenceStore.sha(bytes));Files.writeString(meta,j.toString());return meta;
    }
    @Test void exactCharacterPerformerPairIsNarrativeEvidenceNotStructuredCast()throws Exception {
        var result=check("<p>James Bond (Daniel Craig) juega una partida de póker.</p>");assertEquals(1,result.size());assertEquals(8784,result.getFirst().personId());assertEquals("James Bond",result.getFirst().characterLiteral());
    }
    @Test void aNameAloneOrWrongCharacterDoesNotCorroborate()throws Exception {assertTrue(check("<p>Daniel Craig participa.</p>").isEmpty());assertTrue(check("<p>Le Chiffre (Daniel Craig) juega.</p>").isEmpty());}
    @Test void quotesRecommendationsAndCodeAreNotNarrativeSupport()throws Exception {
        assertTrue(check("<blockquote>James Bond (Daniel Craig)</blockquote>").isEmpty());
        assertTrue(check("<p>Recomendamos otra película similar a James Bond (Daniel Craig).</p>").isEmpty());
        assertTrue(check("<pre>James Bond (Daniel Craig)</pre>").isEmpty());
        assertTrue(check("<div class='comment'>James Bond (Daniel Craig)</div>").isEmpty());
        assertTrue(check("<p>Código:</p><p>James Bond (Daniel Craig)</p>").isEmpty());
        assertTrue(check("<p>Format : Matroska</p><p>James Bond (Daniel Craig)</p>").isEmpty());
    }
    @Test void corroboratedSpellingStillRejectsASecondImdbTitleYearCandidateWithoutTmdbMapping()throws Exception {
        check("<p>James Bond (Daniel Craig) juega una partida de póker.</p>");
        var seed=new com.clubhd.catalog.identity.IdentityRepository.Seed(1,"Casino Royal",2006,"2006","casino royal","NOT_FOUND",null,null,null,0.0,"old",List.of(),"fp");
        var first=new ImdbIndex.ImdbTitle("tt0381061","Casino Royale","Casino Royale","movie",2006,List.of("Casino Royale"),List.of("raw1"),List.of("dataset1"));
        var second=new ImdbIndex.ImdbTitle("tt9999999","Casino Royale","Casino Royale","movie",2006,List.of("Casino Royale"),List.of("raw2"),List.of("dataset2"));
        assertTrue(ResolutionPolicy.assess(seed,List.of(lastPost),lastMovie,List.of(first)).supported());
        var ambiguous=ResolutionPolicy.assess(seed,List.of(lastPost),lastMovie,List.of(first,second));
        assertFalse(ambiguous.supported());assertTrue(ambiguous.conflicts().contains("MULTIPLE_IMDB_TITLE_YEAR_CANDIDATES"));
    }
}
