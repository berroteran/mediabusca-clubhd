package com.clubhd.catalog.identity;

import com.clubhd.catalog.identity.IdentityRepository.*;
import com.clubhd.catalog.identity.PostReader.Post;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class DiscoveryHintsTest {
    @TempDir Path directory;
    private static final String URL="https://club-hd.com/threads/example.1/";
    private static final String HTML="<h1>Example (2020)</h1><article class='message-threadStarter'><div class='message-body'>Título original: Example<br>Año: 2020<br>Dirección: A Director<br>Sinopsis: Story</div></article>";
    private record Fixture(Path sample,Path web,Path original,Path rawRows,Path out,Seed seed,Post post) {}

    @Test void nominationsHaveAnImmutableLocalEnvelopeAndNeverBecomePostIdentifiers()throws Exception {
        Fixture f=fixture();DiscoveryHints hints=load(f);
        assertEquals(Set.of("tt0000001","tt0000002"),hints.imdbIds());
        assertEquals(List.of("tt0000001","tt0000002"),hints.idsFor(f.seed,List.of(f.post)));
        assertTrue(f.post.imdbIds().isEmpty());assertTrue(hints.aliases().contains("Example"));
        var result=hints.forSeed(f.seed,List.of(f.post));assertTrue(result.notes().contains("DISCOVERY_NOMINATIONS_NOT_SOURCE_IDENTIFIERS"));
        Path envelope=Path.of(hints.evidenceFor(1).getFirst());EvidenceStore.verify(envelope.toString());
        var meta=read(envelope);assertEquals("identity",meta.path("bodyEncoding").asText());assertTrue(meta.path("url").asText().startsWith("urn:"));assertFalse(meta.has("status"));
        byte[] before=Files.readAllBytes(envelope);assertEquals(hints.evidenceFor(1),load(f).evidenceFor(1));assertArrayEquals(before,Files.readAllBytes(envelope));
        assertTrue(hints.evidenceFor(999).isEmpty());assertThrows(UnsupportedOperationException.class,()->hints.imdbIds().add("tt0000003"));
    }
    @Test void changedSeedOrIdentityFactsSuppressOnlyTheNomination()throws Exception {
        Fixture f=fixture();DiscoveryHints hints=load(f);
        Seed different=new Seed(1,"Example",2020,"2020","example|2020","NOT_FOUND",null,null,null,0.0,"old",f.seed.links(),"different");
        assertTrue(hints.forSeed(different,List.of(f.post)).ids().isEmpty());assertTrue(hints.forSeed(different,List.of(f.post)).notes().contains("STALE_HINT_SEED_FINGERPRINT"));
        Post changed=new PostReader(null).parse(URL,HTML.replace("A Director","Another Director"),f.post.snapshotPath());
        assertTrue(hints.forSeed(f.seed,List.of(changed)).ids().isEmpty());assertTrue(hints.forSeed(f.seed,List.of(changed)).notes().getFirst().startsWith("STALE_HINT_IDENTITY_FACTS"));
        assertFalse(hints.forSeed(f.seed,List.of(changed)).evidence().isEmpty());assertTrue(hints.idsFor(f.seed,List.of()).isEmpty());
        Post anotherEdition=new PostReader(null).parse(URL,HTML.replace("Example (2020)","Example (2020) Director's Cut"),f.post.snapshotPath());
        assertTrue(hints.idsFor(f.seed,List.of(anotherEdition)).isEmpty());
    }
    @Test void advertisementsAndFetchDatesDoNotInvalidateUnchangedIdentityFacts()throws Exception {
        Fixture f=fixture();DiscoveryHints hints=load(f);
        Post recaptured=new PostReader(null).parse(URL,"<aside>New promotion 2026</aside>"+HTML,f.post.snapshotPath());
        assertEquals(hints.idsFor(f.seed,List.of(f.post)),hints.idsFor(f.seed,List.of(recaptured)));
    }
    @Test void originalDecisionHashAndRawSourceHashesAreMandatory()throws Exception {
        Fixture f=fixture();Files.writeString(f.original,"\n",StandardOpenOption.APPEND);
        assertTrue(assertThrows(Exception.class,()->load(f)).getMessage().contains("HASH_MISMATCH"));
        Fixture raw=fixture();Files.writeString(raw.rawRows,"tampered");
        assertTrue(assertThrows(Exception.class,()->load(raw)).getMessage().contains("HASH_MISMATCH"));
    }
    @Test void inventedShownCandidateOrChangedQueriesAreRejected()throws Exception {
        Fixture f=fixture();ObjectNode sample=read(f.sample);ObjectNode row=(ObjectNode)sample.path("records").get(0);
        ((ObjectNode)row.path("shownCandidate")).put("imdbId","tt9999999");write(f.sample,sample);
        assertTrue(assertThrows(Exception.class,()->load(f)).getMessage().contains("UNRECORDED_SHOWN_CANDIDATE"));
        row.set("shownCandidate",row.path("allCandidates").get(0));row.set("actualQueries",EvidenceStore.JSON.createArrayNode().add("fabricated"));write(f.sample,sample);
        assertTrue(assertThrows(Exception.class,()->load(f)).getMessage().contains("QUERY_MISMATCH"));
    }
    @Test void changedEmbeddedWebRecordOrPostSnapshotIsRejected()throws Exception {
        Fixture f=fixture();ObjectNode sample=read(f.sample);((ObjectNode)sample.path("records").get(0).path("separateWebDiscovery")).put("proposedIMDb","tt9999999");write(f.sample,sample);
        assertTrue(assertThrows(Exception.class,()->load(f)).getMessage().contains("WEB_RECORD_NOT_PINNED"));
        Fixture altered=fixture();Path meta=Path.of(altered.post.snapshotPath());Files.writeString(meta.getParent().resolve(read(meta).path("bodyFile").asText()),"changed");
        assertTrue(assertThrows(Exception.class,()->load(altered)).getMessage().contains("SNAPSHOT_HASH_MISMATCH"));
    }
    private DiscoveryHints load(Fixture f)throws Exception{return DiscoveryHints.load(f.sample,f.web,f.out);}
    private Fixture fixture()throws Exception {
        Path root=Files.createTempDirectory(directory,"case-");Path body=root.resolve("post.html"),meta=root.resolve("post.json"),source=root.resolve("decisions.jsonl"),raw=root.resolve("rows.json"),sample=root.resolve("sample.json"),web=root.resolve("web.json");Files.writeString(body,HTML);Files.writeString(raw,"{\"rawRows\":[]}");
        ObjectNode m=EvidenceStore.JSON.createObjectNode();m.put("url",URL);m.put("bodyFile",body.getFileName().toString());m.put("bodyEncoding","identity");m.put("sha256",EvidenceStore.sha(Files.readAllBytes(body)));write(meta,m);
        Post post=new PostReader(null).parse(URL,HTML,meta.toString());Seed seed=new Seed(1,"Example",2020,"2020","example|2020","NOT_FOUND",null,null,null,0.0,"old",List.of(new Link(1,URL,"Example (2020)")),"fp");
        ObjectNode candidate=EvidenceStore.JSON.createObjectNode();candidate.put("id",100);candidate.put("imdbId","tt0000001");candidate.set("titles",EvidenceStore.JSON.createArrayNode().add("Example"));
        ObjectNode d=EvidenceStore.JSON.createObjectNode();d.put("movieId",1);d.put("fingerprint","fp");d.put("status","REVIEW");d.set("input",EvidenceStore.JSON.valueToTree(seed));d.set("posts",EvidenceStore.JSON.valueToTree(List.of(post)));d.set("candidates",EvidenceStore.JSON.createArrayNode().add(candidate));d.set("aliases",EvidenceStore.JSON.createArrayNode().add("Example"));d.set("queries",EvidenceStore.JSON.createArrayNode().add("TMDB_ALIAS:Example;year=2020"));Files.writeString(source,EvidenceStore.JSON.writeValueAsString(d)+"\n");
        ObjectNode w=EvidenceStore.JSON.createObjectNode();w.put("movieId",1);w.put("fingerprint","fp");w.put("exactSourceCanonicalTitle","Example");w.put("sourceYear",2020);w.set("sourceLinks",EvidenceStore.JSON.valueToTree(seed.links()));w.put("proposedIMDb","tt0000002");w.set("proposedAliases",EvidenceStore.JSON.createArrayNode().add("Example Alternative"));
        ObjectNode wd=EvidenceStore.JSON.createObjectNode();wd.put("inputDecisions",source.toString());wd.put("inputDecisionsSha256",EvidenceStore.sha(Files.readAllBytes(source)));ObjectNode reference=EvidenceStore.JSON.createObjectNode();reference.put("file",raw.toString());reference.put("sha256",EvidenceStore.sha(Files.readAllBytes(raw)));wd.set("sourceArtifacts",EvidenceStore.JSON.createArrayNode().add(reference));wd.set("records",EvidenceStore.JSON.createArrayNode().add(w));write(web,wd);
        ObjectNode r=EvidenceStore.JSON.createObjectNode();r.put("movieId",1);r.put("title","Example");r.put("publishedYear",2020);r.put("storedAnalysisStatus","REVIEW");r.set("sourceLinks",EvidenceStore.JSON.valueToTree(seed.links()));r.set("actualQueries",d.path("queries"));r.set("allCandidates",d.path("candidates"));r.set("allIndexedAliasInputs",d.path("aliases"));r.set("shownCandidate",candidate.deepCopy());r.set("separateWebDiscovery",w.deepCopy());
        ObjectNode s=EvidenceStore.JSON.createObjectNode();s.put("sourceDecisionFile",source.toString());s.put("sourceDecisionSha256",EvidenceStore.sha(Files.readAllBytes(source)));s.set("records",EvidenceStore.JSON.createArrayNode().add(r));write(sample,s);return new Fixture(sample,web,source,raw,root.resolve("hints"),seed,post);
    }
    private static ObjectNode read(Path p)throws Exception{return (ObjectNode)EvidenceStore.JSON.readTree(p.toFile());}
    private static void write(Path p,ObjectNode n)throws Exception{EvidenceStore.JSON.writeValue(p.toFile(),n);}
}
