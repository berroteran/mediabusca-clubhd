package com.clubhd.catalog.identity;

import com.clubhd.catalog.identity.IdentityRepository.Seed;
import com.clubhd.catalog.identity.PostReader.Post;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.GZIPInputStream;

/** Pinned discovery nominations only: never source-post identifiers or accepted aliases. */
public final class DiscoveryHints {
    public record HintResult(List<String> ids,List<String> evidence,List<String> notes) {}
    private record Entry(String fingerprint,List<String> ids,List<String> evidence,Map<String,Set<String>> posts) {}
    private final Map<Long,Entry> entries=new LinkedHashMap<>();
    private final Set<String> ids=new TreeSet<>(),names=new TreeSet<>();
    private DiscoveryHints() {}
    public static DiscoveryHints load(Path sampleFile,Path webDiscoveryFile,Path outEvidenceDir)throws Exception {
        var result=new DiscoveryHints();byte[] sampleBytes=Files.readAllBytes(sampleFile),webBytes=Files.readAllBytes(webDiscoveryFile);
        JsonNode sample=EvidenceStore.JSON.readTree(sampleBytes),web=EvidenceStore.JSON.readTree(webBytes);
        Path original=Path.of(sample.path("sourceDecisionFile").asText());checkHash(original,sample.path("sourceDecisionSha256").asText());
        var decisions=new HashMap<Long,JsonNode>();for(String line:Files.readAllLines(original,StandardCharsets.UTF_8))if(!line.isBlank()){JsonNode d=EvidenceStore.JSON.readTree(line);require(decisions.put(d.path("movieId").asLong(),d)==null,"DUPLICATE_SOURCE_ID");}
        checkHash(Path.of(web.path("inputDecisions").asText()),web.path("inputDecisionsSha256").asText());verifyReferences(web.path("sourceArtifacts"));
        var webRecords=new HashMap<Long,JsonNode>();for(JsonNode r:web.path("records"))require(webRecords.put(r.path("movieId").asLong(),r)==null,"DUPLICATE_WEB_ID");
        for(JsonNode r:sample.path("records")) {
            long id=r.path("movieId").asLong();JsonNode d=decisions.get(id);require(d!=null&&!result.entries.containsKey(id),"UNKNOWN_OR_DUPLICATE_SAMPLE_ID");JsonNode input=d.path("input");
            require(d.path("fingerprint").equals(input.path("fingerprint")),"SOURCE_FINGERPRINT_MISMATCH");
            require(r.path("title").equals(input.path("title"))&&r.path("publishedYear").equals(input.path("year"))&&r.path("sourceLinks").equals(input.path("links")),"SAMPLE_SOURCE_MISMATCH");
            require(r.path("actualQueries").equals(d.path("queries"))&&r.path("allCandidates").equals(d.path("candidates"))&&r.path("storedAnalysisStatus").equals(d.path("status")),"SAMPLE_CANDIDATE_OR_QUERY_MISMATCH");
            require(r.path("allIndexedAliasInputs").equals(d.path("aliases")),"SAMPLE_ALIAS_MISMATCH");
            var nominated=new TreeSet<String>();JsonNode shown=r.path("shownCandidate");if(!shown.isNull()&&!shown.isMissingNode()){boolean found=false;for(JsonNode c:d.path("candidates"))if(c.equals(shown))found=true;require(found,"UNRECORDED_SHOWN_CANDIDATE");nominate(nominated,shown.path("imdbId"));collectNames(result.names,shown.path("titles"));}
            JsonNode embedded=r.path("separateWebDiscovery");if(!embedded.isNull()&&!embedded.isMissingNode()) {
                require(embedded.equals(webRecords.get(id)),"WEB_RECORD_NOT_PINNED");require(embedded.path("fingerprint").equals(d.path("fingerprint"))&&embedded.path("sourceLinks").equals(input.path("links")),"WEB_SOURCE_MISMATCH");
                require(embedded.path("exactSourceCanonicalTitle").equals(input.path("title"))&&embedded.path("sourceYear").equals(input.path("year")),"WEB_TITLE_YEAR_MISMATCH");verifyReferences(embedded);
                nominate(nominated,embedded.path("proposedIMDb"));collectNames(result.names,embedded.path("proposedAliases"));
            }
            var projections=new TreeMap<String,Set<String>>();for(JsonNode p:d.path("posts")){Path snapshot=Path.of(p.path("snapshotPath").asText());EvidenceStore.verify(snapshot.toString());JsonNode m=EvidenceStore.JSON.readTree(snapshot.toFile());byte[] body=body(snapshot,m);Post parsed=new PostReader(null).parse(p.path("url").asText(),new String(body,StandardCharsets.UTF_8),snapshot.toString());require(parsed.error()==null,"OLD_POST_UNREADABLE");projections.put(parsed.url(),project(parsed));}
            ObjectNode envelope=EvidenceStore.JSON.createObjectNode();envelope.put("sourceKind","local_nominational_snapshot");envelope.put("accepted",false);envelope.put("sampleSha256",EvidenceStore.sha(sampleBytes));envelope.put("sourceDecisionSha256",sample.path("sourceDecisionSha256").asText());envelope.put("webDiscoverySha256",EvidenceStore.sha(webBytes));envelope.set("sampleRecord",r);envelope.set("sourceDecision",d);envelope.set("nominatedImdbIds",EvidenceStore.JSON.valueToTree(nominated));
            byte[] bytes=EvidenceStore.JSON.writeValueAsBytes(envelope);String hash=EvidenceStore.sha(bytes);Files.createDirectories(outEvidenceDir);Path bodyFile=outEvidenceDir.resolve(id+"-"+hash+".body.json"),meta=outEvidenceDir.resolve(id+"-"+hash+".json");immutable(bodyFile,bytes);
            ObjectNode metadata=EvidenceStore.JSON.createObjectNode();metadata.put("url","urn:clubhd:discovery-hint:"+id+":"+hash);metadata.put("sourceKind","local_nominational_snapshot");metadata.put("bodyEncoding","identity");metadata.put("bodyFile",bodyFile.getFileName().toString());metadata.put("sha256",hash);immutable(meta,EvidenceStore.JSON.writeValueAsBytes(metadata));
            result.entries.put(id,new Entry(d.path("fingerprint").asText(),List.copyOf(nominated),List.of(meta.toAbsolutePath().toString()),Map.copyOf(projections)));result.ids.addAll(nominated);result.names.add(input.path("title").asText());
        }
        require(!result.entries.isEmpty(),"EMPTY_HINT_SCOPE");return result;
    }
    public HintResult forSeed(Seed seed,List<Post> currentPosts) {
        Entry e=entries.get(seed.id());if(e==null)return new HintResult(List.of(),List.of(),List.of("NO_HINT_IN_SCOPE"));
        if(!e.fingerprint.equals(seed.fingerprint()))return new HintResult(List.of(),e.evidence,List.of("STALE_HINT_SEED_FINGERPRINT"));
        for(var old:e.posts.entrySet())if(currentPosts.stream().noneMatch(p->p.error()==null&&p.url().equals(old.getKey())&&project(p).equals(old.getValue())))return new HintResult(List.of(),e.evidence,List.of("STALE_HINT_IDENTITY_FACTS:"+old.getKey()));
        return new HintResult(e.ids,e.evidence,List.of("DISCOVERY_NOMINATIONS_NOT_SOURCE_IDENTIFIERS"));
    }
    public List<String> idsFor(Seed seed,List<Post> currentPosts){return forSeed(seed,currentPosts).ids();}
    public List<String> evidenceFor(long movieId){Entry e=entries.get(movieId);return e==null?List.of():e.evidence;}
    public Set<String> imdbIds(){return Collections.unmodifiableSet(ids);}
    public Set<String> aliases(){return Collections.unmodifiableSet(names);}
    private static Set<String> project(Post p) {
        Set<String> values=new TreeSet<>();values.add("type:"+p.contentType());for(String id:p.imdbIds())values.add("imdb:"+id);for(Integer id:p.tmdbIds())values.add("tmdb:"+id);
        for(String n:p.directors())values.add("director:"+Titles.normalize(n));for(String n:p.actors())values.add("actor:"+Titles.normalize(n));
        for(var f:p.facts())if(Set.of("original_title","alternate_title","body_year","header_year").contains(f.field()))values.add(f.field()+":"+Titles.normalize(f.value()));else if(f.field().equals("header_title")){String title=f.value().split("[\\[(](?:18|19|20)\\d{2}",2)[0].trim();for(var v:Titles.variants(title))if(v.rule().equals("REMOVE_TRAILING_TECHNICAL_TAGS"))title=v.value();values.add("header_title:"+Titles.normalize(title));var edition=java.util.regex.Pattern.compile("(?iu)\\b(?:director['’]?s?\\s+cut|DC|unrated|uncut|extended(?:\\s+(?:cut|edition))?|theatrical(?:\\s+cut)?|final\\s+cut)\\b").matcher(f.value());while(edition.find())values.add("edition:"+Titles.normalize(edition.group()));}
        return Collections.unmodifiableSet(values);
    }
    private static void verifyReferences(JsonNode n)throws Exception {if(n.isObject()){if(n.has("file")&&n.has("sha256"))checkHash(Path.of(n.path("file").asText()),n.path("sha256").asText());if(n.has("sourcePostFile")){Path p=Path.of(n.path("sourcePostFile").asText());EvidenceStore.verify(p.toString());require(EvidenceStore.JSON.readTree(p.toFile()).path("sha256").asText().equals(n.path("sourceBodySha256").asText()),"WEB_POST_HASH_MISMATCH");}for(JsonNode child:n)verifyReferences(child);}else if(n.isArray())for(JsonNode child:n)verifyReferences(child);}
    private static byte[] body(Path p,JsonNode m)throws Exception {Path f=p.getParent().resolve(m.path("bodyFile").asText());if(m.path("bodyEncoding").asText().equals("identity"))return Files.readAllBytes(f);try(var in=new GZIPInputStream(Files.newInputStream(f))){return in.readAllBytes();}}
    private static void checkHash(Path p,String hash)throws Exception {require(hash.matches("[a-f0-9]{64}")&&EvidenceStore.sha(Files.readAllBytes(p)).equals(hash),"HINT_INPUT_HASH_MISMATCH:"+p);}
    private static void nominate(Set<String> out,JsonNode n){if(!n.isNull()&&!n.isMissingNode()){String id=n.asText();require(id.matches("tt\\d{7,}"),"INVALID_HINT_IMDB_ID");out.add(id);}}
    private static void collectNames(Set<String> out,JsonNode n){for(JsonNode v:n)if(v.isTextual()&&!v.asText().isBlank())out.add(v.asText());}
    private static void immutable(Path p,byte[] bytes)throws Exception {try{Files.write(p,bytes,StandardOpenOption.CREATE_NEW);}catch(FileAlreadyExistsException exists){require(Arrays.equals(bytes,Files.readAllBytes(p)),"IMMUTABLE_HINT_EVIDENCE_CONFLICT");}}
    private static void require(boolean condition,String error){if(!condition)throw new IllegalArgumentException(error);}
}
