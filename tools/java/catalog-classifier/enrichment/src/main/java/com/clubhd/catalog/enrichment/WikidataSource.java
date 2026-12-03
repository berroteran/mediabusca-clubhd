package com.clubhd.catalog.enrichment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import static com.clubhd.catalog.enrichment.SourceData.*;

/** Exact external-ID resolution, followed by bounded entity/statement retrieval. */
public final class WikidataSource {
    private static final int ENTITY_CACHE_VERSION=2;
    static final Map<String,String> ROLE_PROPERTIES = Map.ofEntries(
            Map.entry("P161","Actor"),Map.entry("P725","Voice Actor"),Map.entry("P57","Director"),
            Map.entry("P58","Screenplay"),Map.entry("P2438","Narrator"));
    private static final Set<String> RETAINED=new HashSet<>(ROLE_PROPERTIES.keySet());
    static { RETAINED.addAll(List.of("P166","P1411","P345","P4947","P4985","P1027","P361","P31","P585")); }
    private final SourceHttp http;
    private final Path entities;
    private final Map<String,Snapshot> memory=new LinkedHashMap<>(256,0.75f,true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String,Snapshot> e) { return size()>1500; }
    };
    private final Map<Long,Set<String>> candidates=new HashMap<>();
    private final Map<String,Set<String>> inverse=new HashMap<>();
    private final List<Snapshot> discovery=new ArrayList<>();
    private Snapshot currentFilm;
    public WikidataSource(SourceHttp http,Path cache) throws IOException { this.http=http; entities=cache.resolve("entities");Files.createDirectories(entities); }

    public void prepare(List<Movie> movies) throws IOException,InterruptedException {
        candidates.clear();inverse.clear();discovery.clear();currentFilm=null;
        var tmdb=new HashMap<String,List<Movie>>();var imdb=new HashMap<String,List<Movie>>();
        for(Movie movie:movies) {
            candidates.put(movie.id(),new TreeSet<>());
            tmdb.computeIfAbsent(Integer.toString(movie.tmdbId()),k->new ArrayList<>()).add(movie);
            if(movie.imdbId()!=null&&movie.imdbId().matches("tt[0-9]+")) imdb.computeIfAbsent(movie.imdbId(),k->new ArrayList<>()).add(movie);
        }
        String query="SELECT DISTINCT ?kind ?external ?item WHERE { { VALUES ?external { "+literals(tmdb.keySet())+" } ?item wdt:P4947 ?external . BIND(\"TMDB\" AS ?kind) }";
        if(!imdb.isEmpty()) query+=" UNION { VALUES ?external { "+literals(imdb.keySet())+" } ?item wdt:P345 ?external . BIND(\"IMDB\" AS ?kind) }";
        query+=" }";
        Snapshot mapping=query(query,"mapping"); discovery.add(mapping);
        for(JsonNode row:mapping.data().path("results").path("bindings")) {
            String kind=row.path("kind").path("value").asText();String external=row.path("external").path("value").asText();
            String qid=qid(row.path("item").path("value").asText());
            for(Movie m:(kind.equals("TMDB")?tmdb:imdb).getOrDefault(external,List.of())) candidates.get(m.id()).add(qid);
        }
        Set<String> films=new TreeSet<>();for(Set<String> set:candidates.values()) if(set.size()==1) films.addAll(set);
        if(films.isEmpty()) return;
        String inverseQuery="SELECT DISTINCT ?film ?person WHERE { VALUES ?film { "+items(films)+" } VALUES ?predicate { p:P166 p:P1411 } ?person ?predicate ?statement . ?statement pq:P1686 ?film . FILTER(?person != ?film) }";
        Snapshot awards=query(inverseQuery,"inverse-awards"); discovery.add(awards);
        for(JsonNode row:awards.data().path("results").path("bindings")) {
            String film=qid(row.path("film").path("value").asText()),person=qid(row.path("person").path("value").asText());
            if(!film.equals(person)) inverse.computeIfAbsent(film,k->new TreeSet<>()).add(person);
        }
        Set<String> initial=new TreeSet<>(films);inverse.values().forEach(initial::addAll);ensure(initial);
        Set<String> referenced=new TreeSet<>(),identities=new TreeSet<>();
        for(String film:films) {
            JsonNode filmData=entity(film).data();
            for(String property:ROLE_PROPERTIES.keySet()) for(JsonNode statement:filmData.path("claims").path(property)) {
                String id=snakId(statement.path("mainsnak"));if(id!=null) identities.add(id);
                identities.addAll(qualifierIds(statement,"P453"));
            }
            for(String property:List.of("P166","P1411")) for(JsonNode statement:filmData.path("claims").path(property)) awardReferences(statement,referenced,identities);
            for(String person:inverse.getOrDefault(film,Set.of())) {
                JsonNode claims=entity(person).data().path("claims");
                for(String property:List.of("P166","P1411")) for(JsonNode statement:claims.path(property))
                    if(qualifierIds(statement,"P1686").contains(film)) awardReferences(statement,referenced,identities);
            }
        }
        ensureIdentities(identities);
        ensure(referenced);
        Set<String> bodies=new TreeSet<>();
        for(String reference:referenced) for(JsonNode statement:entity(reference).data().path("claims").path("P1027")) {
            String id=snakId(statement.path("mainsnak"));if(id!=null) bodies.add(id);
        }
        ensure(bodies);
    }
    public Batch load(Movie movie) throws IOException {
        currentFilm=null;
        Set<String> ids=candidates.getOrDefault(movie.id(),Set.of());
        if(ids.isEmpty()) return new Batch(List.of(),List.of(),List.copyOf(discovery),0,0,"NOT_FOUND","No entity with the catalog external identifiers");
        if(ids.size()!=1) throw new IOException("AMBIGUOUS_WIKIDATA_IDENTITY_"+String.join("_",ids));
        String qid=ids.iterator().next();Snapshot film=entity(qid);currentFilm=film;
        if(film.data().has("missing")) throw new IOException("MISSING_WIKIDATA_ENTITY");
        Set<String> tmdb=claimStrings(film.data(),"P4947");Set<String> imdb=claimStrings(film.data(),"P345");
        if((!tmdb.isEmpty()&&!tmdb.contains(Integer.toString(movie.tmdbId())))||(!imdb.isEmpty()&&movie.imdbId()!=null&&!imdb.contains(movie.imdbId()))) throw new IOException("CONFLICTING_WIKIDATA_EXTERNAL_IDS_"+qid);
        List<Credit> credits=new ArrayList<>();List<Award> awards=new ArrayList<>();List<Snapshot> sources=new ArrayList<>(discovery);sources.add(film);
        Set<String> characterSources=new TreeSet<>();
        for(var role:ROLE_PROPERTIES.entrySet()) {
            int position=0;
            for(JsonNode statement:film.data().path("claims").path(role.getKey())) {
                int index=position++;
                if("deprecated".equals(statement.path("rank").asText())) continue;
                String personId=snakId(statement.path("mainsnak"));
                Person person=personId==null?null:person(personId);
                Set<String> roleNames=new LinkedHashSet<>(qualifierIds(statement,"P453").stream().map(this::label).toList());
                roleNames.addAll(qualifierTexts(statement,"P4633"));
                String character=roleNames.isEmpty()?null:String.join(" / ",roleNames);
                characterSources.addAll(qualifierIds(statement,"P453"));
                Set<String> ordinals=qualifierTexts(statement,"P1545");
                String ordinal=ordinals.size()==1?ordinals.iterator().next():null;Integer order=null;
                if(ordinal!=null&&ordinal.matches("[0-9]{1,8}")) order=Integer.valueOf(ordinal);
                String key=statement.path("id").asText(role.getKey()+":"+hash(statement.toString()));
                boolean cast=role.getKey().equals("P161")||role.getKey().equals("P725")||role.getKey().equals("P2438");
                credits.add(new Credit(key,person,cast?"CAST":"CREW",null,role.getValue(),character,order,film,"/claims/"+role.getKey()+"/"+index,statement,personId==null?"INCOMPLETE_CREDIT":ordinals.size()>1?"MULTIPLE_BILLING_ORDINALS":null));
            }
        }
        for(String id:characterSources) sources.add(entity(id));
        extractAwards(film,qid,false,awards);
        for(String person:inverse.getOrDefault(qid,Set.of())) { Snapshot source=entity(person);sources.add(source);extractAwards(source,qid,true,awards); }
        Map<String,Award> uniqueAwards=new LinkedHashMap<>();
        for(Award award:awards) {
            Award previous=uniqueAwards.putIfAbsent(award.sourceKey(),award);
            if(previous!=null&&(!previous.source().entityId().equals(award.source().entityId())||!previous.literal().equals(award.literal()))) throw new IOException("CONFLICTING_DUPLICATE_AWARD_GUID");
        }
        awards=new ArrayList<>(uniqueAwards.values());
        Set<String> metadata=new TreeSet<>();
        for(Award award:awards) {
            if(award.categoryId()!=null) metadata.add(award.categoryId());
            if(award.ceremony()!=null) metadata.add(award.ceremony());
            metadata.addAll(qualifierIds(award.literal(),"P805"));
            if(award.categoryId()!=null) for(JsonNode row:entity(award.categoryId()).data().path("claims").path("P1027")) {String id=snakId(row.path("mainsnak"));if(id!=null) metadata.add(id);}
        }
        for(String id:metadata) sources.add(entity(id));
        return new Batch(credits,awards,sources,credits.size(),awards.size(),credits.isEmpty()&&awards.isEmpty()?"EMPTY":"SUCCESS",null);
    }
    public List<Snapshot> failureEvidence() {var sources=new ArrayList<>(discovery);if(currentFilm!=null) sources.add(currentFilm);return sources;}
    private void extractAwards(Snapshot source,String film,boolean individual,List<Award> output) throws IOException {
        for(String property:List.of("P166","P1411")) {
            int index=0;
            for(JsonNode statement:source.data().path("claims").path(property)) {
                int position=index++;
                if("deprecated".equals(statement.path("rank").asText())) continue;
                if(individual&&!qualifierIds(statement,"P1686").contains(film)) continue;
                String category=snakId(statement.path("mainsnak"));
                Set<String> recipients=new TreeSet<>(qualifierIds(statement,property.equals("P166")?"P1346":"P2453"));
                if(individual) recipients.add(source.entityId());
                recipients.addAll(qualifierIds(statement,"P1706"));
                List<Person> people=new ArrayList<>();for(String id:recipients) people.add(person(id));
                Set<String> ceremonies=qualifierIds(statement,"P805"),dates=qualifierTexts(statement,"P585");
                String ceremony=ceremonies.size()==1?ceremonies.iterator().next():null;
                String date=dates.size()==1&&ceremonies.size()<=1?dates.iterator().next():null;
                boolean ambiguousCeremonyDate=false;
                if(dates.isEmpty()&&ceremony!=null) for(JsonNode row:entity(ceremony).data().path("claims").path("P585")) {
                    if("deprecated".equals(row.path("rank").asText())) continue;
                    JsonNode value=row.path("mainsnak").path("datavalue").path("value");
                    if(value.has("time")) {String candidate=value.path("time").asText();if(date!=null&&!date.equals(candidate)) ambiguousCeremonyDate=true;else date=candidate;}
                }
                if(ambiguousCeremonyDate) date=null;
                String body=null;
                if(category!=null) {
                    Set<String> bodies=new TreeSet<>();
                    for(JsonNode row:entity(category).data().path("claims").path("P1027")) if(!"deprecated".equals(row.path("rank").asText())) {String id=snakId(row.path("mainsnak"));if(id!=null) bodies.add(id);}
                    if(!bodies.isEmpty()) body=String.join(" / ",bodies.stream().map(this::label).toList());
                }
                String issue=category==null?"INCOMPLETE_AWARD":ceremonies.size()>1?"MULTIPLE_AWARD_EDITIONS":dates.size()>1?"MULTIPLE_AWARD_DATES":ambiguousCeremonyDate?"CEREMONY_DATE_AMBIGUOUS":ceremony==null&&date==null?"AWARD_EDITION_UNKNOWN":null;
                output.add(new Award(statement.path("id").asText(source.entityId()+":"+property+":"+hash(statement.toString())),category,category==null?null:label(category),body,ceremony,date,property.equals("P166")?"WIN":"NOMINATION",people,source,"/claims/"+property+"/"+position,statement,issue));
            }
        }
    }
    private Person person(String qid) throws IOException {
        Snapshot snapshot=entity(qid);Map<String,String> ids=new TreeMap<>();ids.put("WIKIDATA",qid);
        Set<String> tmdb=claimStrings(snapshot.data(),"P4985");Set<String> imdb=claimStrings(snapshot.data(),"P345");
        if(tmdb.size()==1) ids.put("TMDB",tmdb.iterator().next());
        if(imdb.size()==1&&imdb.iterator().next().matches("nm[0-9]+")) ids.put("IMDB",imdb.iterator().next());
        return new Person(ids,label(qid),snapshot,"/");
    }
    private Snapshot query(String query,String kind) throws IOException,InterruptedException {
        String url="https://query.wikidata.org/sparql?query="+encode(query)+"&format=json";
        JsonNode envelope=http.cached(url,null);
        if(!envelope.path("data").path("results").path("bindings").isArray()) throw new IOException("INVALID_WIKIDATA_QUERY_RESPONSE");
        return new Snapshot("WIKIDATA",kind+":"+hash(query),url,null,envelope.path("fetchedAt").asText(),envelope.path("data"));
    }
    private void ensure(Set<String> ids) throws IOException,InterruptedException {
        List<String> missing=new ArrayList<>();for(String id:ids) if(id!=null&&id.matches("Q[0-9]+")&&!hasFullEntity(id)) missing.add(id);
        if(missing.isEmpty()) return;
        ExecutorService pool=Executors.newFixedThreadPool(2);
        List<Future<EntityResponse>> requests=new ArrayList<>();
        try {
            for(int start=0;start<missing.size();start+=40) {
                List<String> group=List.copyOf(missing.subList(start,Math.min(missing.size(),start+40)));
                String url="https://www.wikidata.org/w/api.php?action=wbgetentities&format=json&props=labels%7Cclaims%7Cinfo&languages=en%7Ces&ids="+String.join("%7C",group);
                requests.add(pool.submit(()->new EntityResponse(group,url,http.get(url,null),Instant.now().toString())));
            }
            // Cache and memory mutation stays on this caller thread; only HTTP reads overlap.
            for(Future<EntityResponse> request:requests) {
                EntityResponse loaded;
                try { loaded=request.get(); }
                catch(ExecutionException e) {
                    if(e.getCause() instanceof InterruptedException) throw new InterruptedException();
                    if(e.getCause() instanceof IOException failure) throw failure;
                    throw new IOException("ENTITY_BATCH_FAILED",e.getCause());
                }
                List<String> group=loaded.ids();String url=loaded.url();JsonNode response=loaded.data();
            if(!response.path("entities").isObject()) throw new IOException("INVALID_WIKIDATA_ENTITIES_RESPONSE");
            for(String id:group) {
                JsonNode raw=response.path("entities").path(id);if(raw.isMissingNode()) throw new IOException("INCOMPLETE_WIKIDATA_ENTITY_BATCH");
                ObjectNode data=JSON.createObjectNode();
                for(String field:List.of("id","lastrevid","modified","labels","missing")) if(raw.has(field)) data.set(field,raw.get(field));
                ObjectNode claims=data.putObject("claims");
                // Retain only film credits, identifiers and award facts, never biographical dates/addresses.
                for(String property:RETAINED) if(raw.path("claims").has(property)) claims.set(property,raw.path("claims").get(property));
                String fetched=loaded.fetchedAt();
                ObjectNode envelope=JSON.createObjectNode().put("cacheVersion",ENTITY_CACHE_VERSION).put("fetchedAt",fetched).put("url",url);envelope.set("data",data);
                SourceHttp.atomicWrite(entityFile(id),zip(envelope.toString()));
                memory.put(id,new Snapshot("WIKIDATA",id,url,data.path("lastrevid").asText(null),fetched,data));
            }
            }
        } finally {pool.shutdownNow();}
    }
    private record EntityResponse(List<String> ids,String url,JsonNode data,String fetchedAt) { }
    private void ensureIdentities(Set<String> ids) throws IOException,InterruptedException {
        List<String> missing=new ArrayList<>();for(String id:ids) if(!hasEntity(id)) missing.add(id);
        for(int start=0;start<missing.size();start+=120) {
            List<String> group=missing.subList(start,Math.min(missing.size(),start+120));
            String sparql="SELECT ?item ?label ?labelEs ?tmdb ?imdb WHERE { VALUES ?item { "+items(group)+" } OPTIONAL { ?item rdfs:label ?label . FILTER(LANG(?label)=\"en\") } OPTIONAL { ?item rdfs:label ?labelEs . FILTER(LANG(?labelEs)=\"es\") } OPTIONAL { ?item wdt:P4985 ?tmdb } OPTIONAL { ?item wdt:P345 ?imdb } }";
            Snapshot source=query(sparql,"identities");
            Map<String,List<JsonNode>> rows=new HashMap<>();
            for(JsonNode row:source.data().path("results").path("bindings")) rows.computeIfAbsent(qid(row.path("item").path("value").asText()),k->new ArrayList<>()).add(row);
            for(String id:group) {
                List<JsonNode> bindings=rows.get(id);if(bindings==null||bindings.isEmpty()) throw new IOException("INCOMPLETE_WIKIDATA_IDENTITIES");
                ObjectNode data=JSON.createObjectNode().put("id",id).put("_projection","wikidata-identifiers-v1");
                ObjectNode labels=data.putObject("labels"),claims=data.putObject("claims");var raw=data.putArray("_sourceBindings");
                Set<String> tmdb=new TreeSet<>(),imdb=new TreeSet<>();
                for(JsonNode row:bindings) {
                    raw.add(row);
                    if(row.has("label")) labels.putObject("en").put("value",row.path("label").path("value").asText());
                    if(row.has("labelEs")) labels.putObject("es").put("value",row.path("labelEs").path("value").asText());
                    if(row.has("tmdb")) tmdb.add(row.path("tmdb").path("value").asText());
                    if(row.has("imdb")) imdb.add(row.path("imdb").path("value").asText());
                }
                projectionClaims(claims,"P4985",tmdb);projectionClaims(claims,"P345",imdb);
                ObjectNode envelope=JSON.createObjectNode().put("cacheVersion",ENTITY_CACHE_VERSION).put("fetchedAt",source.fetchedAt()).put("url",source.url());envelope.set("data",data);
                SourceHttp.atomicWrite(identityFile(id),zip(envelope.toString()));
                memory.put(id,new Snapshot("WIKIDATA",id,source.url(),null,source.fetchedAt(),data));
            }
        }
    }
    private static void projectionClaims(ObjectNode claims,String property,Set<String> values) {
        var array=claims.putArray(property);for(String value:values) array.addObject().putObject("mainsnak").putObject("datavalue").put("value",value);
    }
    private boolean hasFullEntity(String id) throws IOException {
        if(memory.containsKey(id)&&!memory.get(id).data().has("_projection")&&http.usable(memory.get(id).fetchedAt())) return true;
        return readEntity(id,entityFile(id));
    }
    private boolean hasEntity(String id) throws IOException {
        if(memory.containsKey(id)) {if(http.usable(memory.get(id).fetchedAt())) return true;memory.remove(id);}
        return readEntity(id,entityFile(id))||readEntity(id,identityFile(id));
    }
    private boolean readEntity(String id,Path path) throws IOException {
        if(!Files.exists(path)) return false;
        JsonNode envelope=JSON.readTree(unzip(Files.readAllBytes(path)));
        if(envelope.path("cacheVersion").asInt()!=ENTITY_CACHE_VERSION) return false;
        if(!http.usable(envelope.path("fetchedAt").asText())) return false;
        memory.put(id,new Snapshot("WIKIDATA",id,envelope.path("url").asText(),envelope.path("data").path("lastrevid").asText(null),envelope.path("fetchedAt").asText(),envelope.path("data")));
        return true;
    }
    private Snapshot entity(String id) throws IOException { if(!hasEntity(id)) throw new IOException("MISSING_WIKIDATA_DEPENDENCY_"+id);return memory.get(id); }
    private Path entityFile(String id) { if(!id.matches("Q[0-9]+")) throw new IllegalArgumentException("Invalid entity ID");return entities.resolve(id+".json.gz"); }
    private Path identityFile(String id) { if(!id.matches("Q[0-9]+")) throw new IllegalArgumentException("Invalid entity ID");return entities.resolve(id+".identity.json.gz"); }
    private String label(String id) {
        try {JsonNode labels=entity(id).data().path("labels");return labels.path("en").path("value").asText(labels.path("es").path("value").asText(id));}
        catch(IOException e) {return id;}
    }
    private static void awardReferences(JsonNode statement,Set<String> metadata,Set<String> people) {
        String id=snakId(statement.path("mainsnak"));if(id!=null) metadata.add(id);
        metadata.addAll(qualifierIds(statement,"P805"));
        for(String p:List.of("P1346","P2453","P1706")) people.addAll(qualifierIds(statement,p));
    }
    static String snakId(JsonNode snak) { String id=snak.path("datavalue").path("value").path("id").asText(null);return id!=null&&id.matches("Q[0-9]+")?id:null; }
    static Set<String> qualifierIds(JsonNode statement,String property) {
        Set<String> ids=new TreeSet<>();for(JsonNode snak:statement.path("qualifiers").path(property)) {String id=snakId(snak);if(id!=null) ids.add(id);}return ids;
    }
    private static Set<String> qualifierTexts(JsonNode statement,String property) {
        Set<String> values=new TreeSet<>();for(JsonNode snak:statement.path("qualifiers").path(property)) {
            JsonNode value=snak.path("datavalue").path("value");
            if(value.isTextual()) values.add(value.asText());else if(value.has("time")) values.add(value.path("time").asText());
        }return values;
    }
    private static Set<String> claimStrings(JsonNode entity,String property) {
        Set<String> values=new TreeSet<>();for(JsonNode statement:entity.path("claims").path(property)) {
            if("deprecated".equals(statement.path("rank").asText())) continue;
            JsonNode value=statement.path("mainsnak").path("datavalue").path("value");if(value.isTextual()) values.add(value.asText());
        }return values;
    }
    private static String encode(String text) {return URLEncoder.encode(text,StandardCharsets.UTF_8);}
    private static String literals(Collection<String> ids) {return String.join(" ",ids.stream().map(id->"\""+id+"\"").toList());}
    private static String items(Collection<String> ids) {return String.join(" ",ids.stream().map(id->"wd:"+id).toList());}
    private static String qid(String uri) throws IOException {String id=uri.substring(uri.lastIndexOf('/')+1);if(!id.matches("Q[0-9]+")) throw new IOException("INVALID_WIKIDATA_ID");return id;}
}
