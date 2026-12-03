package com.clubhd.catalog.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.text.Normalizer;
import java.time.Duration;
import java.util.*;

/** Candidate discovery and validation. All writes go to the separate work database. */
public final class IdentityResolutionService implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> INDIVIDUAL = Set.of("movie", "tvMovie", "short", "tvShort", "video");
    private final IdentityWorkStore work;
    private final String token;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
    private final Connection imdb;
    private java.util.function.BiFunction<IdentityWorkStore.WorkItem,String,JsonNode> fixtureProvider;
    private final Map<String,List<JsonNode>> hints = new LinkedHashMap<>();
    private Set<String> selectedKeys=Set.of();
    public void selectWorkKeys(Set<String> keys) {selectedKeys=Set.copyOf(keys);}

    public Map<String,Integer> scanPosts() throws Exception {
        var tasks=new ArrayList<java.util.concurrent.Callable<JsonNode>>();
        for(var item:work.all())if(selectedKeys.isEmpty()||selectedKeys.contains(item.key()))for(String url:item.urls())
            tasks.add(()->SourcePostIdentityReader.fetch(work,item,url));
        var pool=java.util.concurrent.Executors.newFixedThreadPool(4);Map<String,Integer> counts=new TreeMap<>();
        try {for(var future:pool.invokeAll(tasks)) {JsonNode result=future.get();counts.merge(result.path("status").asText(),1,Integer::sum);}}
        finally {pool.shutdownNow();}
        return counts;
    }

    public IdentityResolutionService(IdentityWorkStore work, String token, Path imdbIndex, Path hintsFile) throws Exception {
        this.work = work;
        if (token == null || token.isBlank()) throw new IllegalArgumentException("TMDB token required");
        this.token = token.trim().replace("\uFEFF", "");
        imdb = imdbIndex == null ? null : DriverManager.getConnection("jdbc:sqlite:" + imdbIndex.toAbsolutePath().toUri() + "?mode=ro");
        if (imdb != null) try (var s=imdb.createStatement()) { s.execute("PRAGMA query_only=ON"); }
        if (hintsFile != null) {
            JsonNode root=JSON.readTree(Files.readString(hintsFile));
            root.fields().forEachRemaining(e -> {
                List<JsonNode> values=new ArrayList<>(); e.getValue().forEach(values::add); hints.put(e.getKey(),values);
            });
        }
    }

    IdentityResolutionService(IdentityWorkStore work, java.util.function.BiFunction<IdentityWorkStore.WorkItem,String,JsonNode> fixtureProvider) throws Exception {
        this(work,"fixture-only",null,null);this.fixtureProvider=fixtureProvider;
    }
    IdentityResolutionService(IdentityWorkStore work,Path index, java.util.function.BiFunction<IdentityWorkStore.WorkItem,String,JsonNode> fixtureProvider) throws Exception {
        this(work,"fixture-only",index,null);this.fixtureProvider=fixtureProvider;
    }
    IdentityResolutionService(IdentityWorkStore work,Path index,Path hints,java.util.function.BiFunction<IdentityWorkStore.WorkItem,String,JsonNode> fixtureProvider) throws Exception {
        this(work,"fixture-only",index,hints);this.fixtureProvider=fixtureProvider;
    }

    public Map<String,Integer> resolve(int limit, boolean retryReview) throws Exception {
        return resolve(limit,retryReview,false);
    }
    public Map<String,Integer> resolve(int limit, boolean retryReview,boolean recheckAll) throws Exception {
        if(limit < 1) throw new IllegalArgumentException("limit must be positive");
        List<IdentityWorkStore.WorkItem> items=retryReview||recheckAll ? work.all().stream()
                .filter(w -> !w.status().equals("APPLIED")&&(recheckAll||!Set.of("CONFIRMED","IMDB_ONLY").contains(w.status()))).toList() : work.pending();
        if(!selectedKeys.isEmpty())items=items.stream().filter(w->selectedKeys.contains(w.key())).toList();
        Map<String,Integer> counts=new TreeMap<>(); int processed=0;
        for(var item:items) {
            if(processed++>=limit) break;
            try { resolveOne(item); }
            catch(InterruptedException e) {Thread.currentThread().interrupt(); throw e;}
            catch(Exception e) {
                work.logAttempt(item.key(),"RESOLVER",item.title(),"ERROR",e.getClass().getSimpleName()+": "+e.getMessage());
                work.saveOutcome(item,"ERROR",work.loadCandidates(item.key()),"Recoverable failure: "+e.getClass().getSimpleName());
            }
            String status=work.find(item.key()).orElseThrow().status(); counts.merge(status,1,Integer::sum);
            System.out.printf("Identity %d key=%s status=%s%n",processed,item.key(),status);
        }
        return counts;
    }

    private void resolveOne(IdentityWorkStore.WorkItem item) throws Exception {
        Set<String> sourceNames=new LinkedHashSet<>(item.sourceTitles()); sourceNames.add(item.title());
        List<JsonNode> postFacts=work.postEvidence(item);
        for(var p:postFacts)for(var alias:p.path("aliases"))if(!alias.asText().isBlank())sourceNames.add(alias.asText());
        Set<String> names=new LinkedHashSet<>(); for(String n:sourceNames) names.addAll(searchNames(n));
        Set<Integer> years=new LinkedHashSet<>(item.sourceYears()); if(item.year()!=null)years.add(item.year());
        for(var p:postFacts)for(var y:p.path("years"))if(y.canConvertToInt()&&y.asInt()>1800&&y.asInt()<2200)years.add(y.asInt());
        Map<Integer,JsonNode> details=new LinkedHashMap<>();
        Map<String,JsonNode> rows=new LinkedHashMap<>();
        boolean complete=true;
        Map<String,JsonNode> retainedHints=new LinkedHashMap<>();
        for(var h:work.retainedNominations(item.key()))retainedHints.put(h.toString(),h);
        for(var h:hints.getOrDefault(item.key(),List.of()))retainedHints.put(h.toString(),h);
        List<JsonNode> nominated=retainedHints.values().stream().filter(h->{
            if(!h.has("sourceUrls"))return true;
            Set<String> supplied=new HashSet<>();h.path("sourceUrls").forEach(u->supplied.add(u.asText()));
            return !supplied.isEmpty()&&item.urls().containsAll(supplied);
        }).toList();
        Set<Integer> tmdbIds=new LinkedHashSet<>(); Set<String> imdbIds=new LinkedHashSet<>();
        Set<String> publishedImdb=new LinkedHashSet<>();Set<Integer> publishedTmdb=new LinkedHashSet<>();
        Map<String,Set<Integer>> publishedMappings=new LinkedHashMap<>();
        for(var p:postFacts) {
            for(var id:p.path("imdbIds"))if(id.asText().matches("tt[0-9]+")){imdbIds.add(id.asText());publishedImdb.add(id.asText());}
            for(var id:p.path("tmdbIds"))if(id.asInt()>0){tmdbIds.add(id.asInt());publishedTmdb.add(id.asInt());}
        }
        Set<Integer> rejectedTmdb=new HashSet<>();Set<String> rejectedImdb=new HashSet<>();
        if(item.oldTmdbId()!=null)tmdbIds.add(item.oldTmdbId());
        if(item.oldImdbId()!=null&&!item.oldImdbId().isBlank())imdbIds.add(item.oldImdbId());
        for(var h:nominated) {
            work.logAttempt(item.key(),"DISCOVERY",h.path("origin").asText("Retained nomination"),"NOMINATED",h.toString());
            if(h.path("rejectedTmdbId").asInt()>0)rejectedTmdb.add(h.path("rejectedTmdbId").asInt());
            if(h.path("rejectedImdbId").asText().matches("tt[0-9]+"))rejectedImdb.add(h.path("rejectedImdbId").asText());
            if(h.path("tmdbId").asInt()>0)tmdbIds.add(h.path("tmdbId").asInt());
            if(h.path("imdbId").asText().matches("tt[0-9]+"))imdbIds.add(h.path("imdbId").asText());
            if(h.hasNonNull("title"))names.add(h.path("title").asText());
        }
        if(imdb!=null) {
            // The selective index is only a source of positive records. Absence never proves nonexistence.
            for(String n:names) try(var q=imdb.prepareStatement("SELECT DISTINCT t.id,t.primary_title,t.original_title,t.type,t.start_year FROM title t JOIN alias a ON a.title_id=t.id WHERE a.normalized_title=? LIMIT 41")) {
                q.setString(1,normalize(n)); int indexedCount=0; try(var r=q.executeQuery()) {while(r.next()) {
                    if(++indexedCount>40){complete=false;break;}
                    JsonNode row=imdbRow(r); ((ObjectNode)row).put("matchedAlias",n); if(years.isEmpty()||years.stream().anyMatch(y->Math.abs(y-row.path("year").asInt())<=1)) {
                        rows.put(row.path("imdbId").asText(),row);
                        if(INDIVIDUAL.contains(row.path("type").asText()))imdbIds.add(row.path("imdbId").asText());
                    }
                }}
            }
        }
        if(imdbIds.size()>16)complete=false;
        int read=0;
        for(String id:imdbIds) {
            if(read++>=16)break;
            JsonNode row=byImdb(id); if(row!=null) rows.putIfAbsent(id,row);
            JsonNode found=get(item,"/find/"+id+"?external_source=imdb_id");
            if(publishedImdb.contains(id)) {
                Set<Integer> mapped=new LinkedHashSet<>();for(JsonNode m:found.path("movie_results"))if(m.path("id").asInt()>0)mapped.add(m.path("id").asInt());
                publishedMappings.put(id,mapped);
            }
            for(JsonNode m:found.path("movie_results"))if(m.path("id").asInt()>0)tmdbIds.add(m.path("id").asInt());
        }
        // Always retain title lookup as a fallback, even when a stored/published ID is wrong.
        int queries=0;
        outer:for(String name:names) {
            List<Integer> queryYears=new ArrayList<>(years); queryYears.add(null);
            for(Integer year:queryYears) {
                if(queries++>=16) {complete=false;break outer;}
                String url="/search/movie?query="+enc(name)+"&include_adult=false&language=en-US"+(year==null?"":"&year="+year);
                JsonNode result=get(item,url);
                if(year!=null&&result.path("total_pages").asInt()>1)complete=false;
                int added=0;
                for(JsonNode m:result.path("results")) {
                    int y=year(m.path("release_date").asText());
                    if(years.isEmpty()||y==0||years.stream().anyMatch(s->Math.abs(s-y)<=1)
                            ||names.stream().map(IdentityResolutionService::normalize).anyMatch(n->n.equals(normalize(m.path("title").asText()))||n.equals(normalize(m.path("original_title").asText())))) {
                        if(added++>=12){complete=false;break;}
                        if(m.path("id").asInt()>0)tmdbIds.add(m.path("id").asInt());
                    }
                }
            }
        }
        if(tmdbIds.size()>24)complete=false;
        read=0;
        for(int id:tmdbIds) {
            if(read++>=24)break;
            JsonNode raw=get(item,"/movie/"+id+"?append_to_response=external_ids,alternative_titles,credits,videos,release_dates&language=en-US");
            if(raw.path("id").asInt()==id)details.put(id,raw);
        }
        List<JsonNode> candidates=new ArrayList<>();
        for(var raw:details.values()) {
            String id=raw.path("imdb_id").asText(raw.path("external_ids").path("imdb_id").asText());
            JsonNode row=byImdb(id); if(row!=null)rows.putIfAbsent(id,row);
            Set<String> aliases=new LinkedHashSet<>();
            aliases.add(raw.path("title").asText()); aliases.add(raw.path("original_title").asText());
            for(var a:raw.path("alternative_titles").path("titles"))aliases.add(a.path("title").asText());
            if(row!=null) {aliases.add(row.path("title").asText());aliases.add(row.path("originalTitle").asText());
                try(var q=imdb.prepareStatement("SELECT title FROM alias WHERE title_id=?")) {q.setString(1,id);try(var r=q.executeQuery()){while(r.next())aliases.add(r.getString(1));}}
            }
            int y=year(raw.path("release_date").asText());
            boolean title=sourceNames.stream().flatMap(n->searchNames(n).stream()).map(IdentityResolutionService::normalize)
                    .anyMatch(n->!n.isBlank()&&aliases.stream().map(IdentityResolutionService::normalize).anyMatch(n::equals));
            Set<Integer> providerYears=new HashSet<>();providerYears.add(y);
            for(var country:raw.path("release_dates").path("results"))for(var release:country.path("release_dates"))providerYears.add(year(release.path("release_date").asText()));
            boolean yr=years.stream().anyMatch(providerYears::contains);
            boolean primaryYear=years.contains(y)||row!=null&&years.contains(row.path("year").asInt())&&Math.abs(row.path("year").asInt()-y)<=1;
            boolean rejected=rejectedTmdb.contains(raw.path("id").asInt())||rejectedImdb.contains(id);
            boolean compatible=row==null||INDIVIDUAL.contains(row.path("type").asText());
            boolean rowYear=row==null||row.path("year").isNull()||Math.abs(row.path("year").asInt()-y)<=1;
            ObjectNode c=JSON.createObjectNode(); c.put("tmdbId",raw.path("id").asInt());
            if(id.matches("tt[0-9]+"))c.put("imdbId",id); else c.putNull("imdbId");
            c.put("title",raw.path("title").asText());c.put("originalTitle",raw.path("original_title").asText());
            c.put("year",y);c.put("type",row==null?"movie":row.path("type").asText());
            c.put("runtime",raw.path("runtime").asInt());c.set("aliases",JSON.valueToTree(aliases));
            c.set("releaseYears",JSON.valueToTree(providerYears));
            List<String> directors=new ArrayList<>();for(var cr:raw.path("credits").path("crew"))if("Director".equals(cr.path("job").asText()))directors.add(cr.path("name").asText());
            c.set("directors",JSON.valueToTree(directors));c.put("overview",raw.path("overview").asText());
            if(raw.hasNonNull("poster_path"))c.put("posterUrl","https://image.tmdb.org/t/p/w500"+raw.path("poster_path").asText());
            c.set("raw",raw);
            boolean contextConflict=false,directorSupported=false,durationSupported=false;
            for(var p:postFacts) {
                int runtime=p.path("runtimeMinutes").asInt();int providerRuntime=raw.path("runtime").asInt();
                if(runtime>0&&providerRuntime>0&&Math.abs(runtime-providerRuntime)>Math.max(15,Math.max(runtime,providerRuntime)*.2))contextConflict=true;
                if(runtime>0&&providerRuntime>0&&Math.abs(runtime-providerRuntime)<=Math.max(5,providerRuntime*.15))durationSupported=true;
                List<String> pd=new ArrayList<>();p.path("directors").forEach(n->pd.add(n.asText()));
                if(!pd.isEmpty()&&!directors.isEmpty()&&pd.stream().noneMatch(n->directors.stream().anyMatch(m->samePerson(n,m))))contextConflict=true;
                if(pd.stream().anyMatch(n->directors.stream().anyMatch(m->samePerson(n,m))))directorSupported=true;
            }
            boolean published=publishedImdb.contains(id)||publishedTmdb.contains(raw.path("id").asInt());
            boolean bridge=publishedImdb.contains(id)&&publishedMappings.getOrDefault(id,Set.of()).equals(Set.of(raw.path("id").asInt()))
                    ||publishedTmdb.contains(raw.path("id").asInt())&&(publishedImdb.isEmpty()||publishedImdb.contains(id));
            bridge&=(publishedImdb.isEmpty()||publishedImdb.contains(id))&&(publishedTmdb.isEmpty()||publishedTmdb.contains(raw.path("id").asInt()));
            boolean anchorYear=yr||years.stream().anyMatch(s->Math.abs(s-y)<=1);
            boolean anchorSupported=published&&bridge&&anchorYear&&compatible&&rowYear&&!rejected&&!contextConflict&&(title||directorSupported&&durationSupported);
            c.put("publishedIdMatch",published);c.put("postContextConflict",contextConflict);
            c.put("publishedBridgeVerified",bridge);c.put("sourceAnchorSupported",anchorSupported);
            c.put("sourceDirectorSupported",directorSupported);c.put("sourceDurationSupported",durationSupported);
            c.set("postEvidenceUrls",JSON.valueToTree(postFacts.stream().map(p->p.path("sourceUrl").asText()).toList()));
            c.put("plausible",title&&yr&&compatible&&rowYear&&!rejected&&!contextConflict);
            c.put("validation",anchorSupported||title&&yr&&primaryYear&&compatible&&rowYear&&!rejected&&!contextConflict?"SUPPORTED":"REVIEW");
            c.put("reason",rejected?"PROVEN_ID_CONFLICT":contextConflict?"SOURCE_POST_DIRECTOR_OR_DURATION_CONFLICT":anchorSupported?"PUBLISHED_ID_AND_SOURCE_CONTEXT_VERIFIED":!title?"ALIAS_NOT_DOCUMENTED":!yr?"YEAR_REQUIRES_REVIEW":!primaryYear?"REGIONAL_YEAR_REQUIRES_REVIEW":!compatible?"NON_INDIVIDUAL_TYPE":!rowYear?"PROVIDER_YEAR_CONFLICT":"DOCUMENTED_ALIAS_YEAR_TYPE");
            candidates.add(c);
        }
        List<JsonNode> supported=candidates.stream().filter(c->"SUPPORTED".equals(c.path("validation").asText())).toList();
        long plausible=candidates.stream().filter(c->c.path("plausible").asBoolean()).count();
        boolean knownConflict=!rejectedTmdb.isEmpty()||!rejectedImdb.isEmpty()||item.oldImdbId()!=null&&!item.oldImdbId().isBlank();
        // Check IMDb homonyms that have no TMDB mapping as well.
        Set<String> peers=new HashSet<>();for(var row:rows.values())if(!rejectedImdb.contains(row.path("imdbId").asText())&&INDIVIDUAL.contains(row.path("type").asText())&&years.contains(row.path("year").asInt())
                &&sourceNames.stream().flatMap(n->searchNames(n).stream()).map(IdentityResolutionService::normalize).anyMatch(n->n.equals(normalize(row.path("title").asText()))||n.equals(normalize(row.path("originalTitle").asText()))||n.equals(normalize(row.path("matchedAlias").asText()))))peers.add(row.path("imdbId").asText());
        boolean coherentPeer=supported.size()==1&&(peers.isEmpty()||peers.size()==1&&peers.contains(supported.getFirst().path("imdbId").asText()));
        List<JsonNode> anchored=supported.stream().filter(c->c.path("sourceAnchorSupported").asBoolean()).toList();
        boolean onePublished=publishedImdb.size()<=1&&publishedTmdb.size()<=1&&anchored.size()==1;
        boolean tmdbOnlyNeedsSelection=supported.size()==1&&!supported.getFirst().path("imdbId").asText().matches("tt[0-9]+");
        boolean publishedMappingUnclear=publishedImdb.size()>1||publishedTmdb.size()>1||publishedMappings.values().stream().anyMatch(s->s.size()!=1);
        boolean hasPublishedIds=!publishedImdb.isEmpty()||!publishedTmdb.isEmpty();
        if((supported.size()==1&&plausible==1&&coherentPeer&&complete&&!publishedMappingUnclear&&!hasPublishedIds||onePublished)&&!knownConflict&&(!tmdbOnlyNeedsSelection||onePublished)) {
            JsonNode chosen=onePublished?anchored.getFirst():supported.getFirst();
            ((ObjectNode)chosen).put("validation","CONFIRMED");
            work.saveOutcome(item,"CONFIRMED",candidates,onePublished?"Published post ID crosschecked with title/year/type and no director/duration contradictions":"Unique documented title/year/type among completed provider queries");return;
        }
        if(candidates.isEmpty()&&peers.size()==1&&complete&&!knownConflict) {
            JsonNode row=rows.get(peers.iterator().next());ObjectNode c=(ObjectNode)row.deepCopy();c.put("validation","IMDB_ONLY");
            work.saveOutcome(item,"IMDB_ONLY",List.of(c),"Positive official IMDb row; TMDB correspondence absent");return;
        }
        String reason=knownConflict?"KNOWN_ID_CONFLICT_REQUIRES_REVIEW":!complete?"SEARCH_COVERAGE_INCOMPLETE":tmdbOnlyNeedsSelection?"TMDB_ONLY_REQUIRES_SELECTION":plausible>1||supported.size()>1||peers.size()>1||supported.size()==1&&!coherentPeer?"MULTIPLE_TITLE_YEAR_IDENTITIES":"NO_UNIQUE_DOCUMENTED_IDENTITY";
        work.saveOutcome(item,candidates.isEmpty()?"NO_MATCH":"REVIEW",candidates,reason+(imdb==null?";NO_IMDB_INDEX":";SELECTIVE_IMDB_INDEX_NOT_EXHAUSTIVE"));
    }

    private JsonNode byImdb(String id) throws SQLException {
        if(imdb==null||id==null||!id.matches("tt[0-9]+"))return null;
        try(var q=imdb.prepareStatement("SELECT id,primary_title,original_title,type,start_year FROM title WHERE id=?")) {
            q.setString(1,id);try(var r=q.executeQuery()){return r.next()?imdbRow(r):null;}
        }
    }
    private static JsonNode imdbRow(ResultSet r)throws SQLException {
        ObjectNode n=JSON.createObjectNode();n.put("imdbId",r.getString(1));n.put("title",r.getString(2));n.put("originalTitle",r.getString(3));n.put("type",r.getString(4));
        if(r.getObject(5)==null)n.putNull("year");else n.put("year",r.getInt(5));return n;
    }
    private JsonNode get(IdentityWorkStore.WorkItem item,String path) throws Exception {
        if(fixtureProvider!=null)return fixtureProvider.apply(item,path);
        var cached=work.cachedResponse("TMDB",path);if(cached.isPresent())return cached.get();
        for(int attempt=0;attempt<3;attempt++) {
            HttpRequest req=HttpRequest.newBuilder(URI.create("https://api.themoviedb.org/3"+path)).timeout(Duration.ofSeconds(25))
                    .header("Authorization","Bearer "+token).header("Accept","application/json").GET().build();
            HttpResponse<String> response=http.send(req,HttpResponse.BodyHandlers.ofString());
            work.logAttempt(item.key(),"TMDB",path,"HTTP_"+response.statusCode(),response.body());
            if(response.statusCode()==200)return JSON.readTree(response.body());
            if(response.statusCode()==404)return JSON.createObjectNode();
            if(response.statusCode()!=429&&response.statusCode()<500)throw new IOException("TMDB HTTP "+response.statusCode());
            Thread.sleep(500L*(attempt+1));
        }
        throw new IOException("TMDB retry limit reached");
    }
    public static List<String> searchNames(String input) {
        if(input==null||input.isBlank())return List.of();
        Set<String> names=new LinkedHashSet<>();names.add(input.trim());
        String cleaned=input.replaceAll("(?iu)\\s*[\\[(](?:\\d{3,4}p|4k|unrated|extended|director['’]?s cut|final cut|theatrical|remastered)[\\])]", "").trim();
        names.add(cleaned);
        // Publication ordinals are query hypotheses only. Acceptance still needs a documented complete resulting title.
        names.add(cleaned.replaceAll("(?iu)\\bMovie\\s+0*\\d+\\s*:\\s*", "").replaceAll("\\s+", " ").trim());
        java.util.regex.Matcher m=java.util.regex.Pattern.compile("\\[([^]]+)]").matcher(input);while(m.find())if(m.group(1).length()>2)names.add(m.group(1).trim());
        names.removeIf(String::isBlank);return List.copyOf(names);
    }
    public static String normalize(String input) {
        return Normalizer.normalize(input==null?"":input,Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)
                .replaceAll("[^\\p{L}\\p{N}\\p{M}]+"," ").replaceAll("\\s+"," ").trim();
    }
    private static boolean samePerson(String a,String b) {
        String x=Normalizer.normalize(a,Normalizer.Form.NFKD).replaceAll("\\p{M}","");
        String y=Normalizer.normalize(b,Normalizer.Form.NFKD).replaceAll("\\p{M}","");
        Set<String> one=new HashSet<>(List.of(normalize(x).split(" "))),two=new HashSet<>(List.of(normalize(y).split(" ")));
        return one.size()>=2&&two.size()>=2&&(one.containsAll(two)||two.containsAll(one));
    }
    private static String enc(String s){return URLEncoder.encode(s,StandardCharsets.UTF_8);}
    private static int year(String date){try{return Integer.parseInt(date.substring(0,4));}catch(Exception e){return 0;}}

    /** A local review page. Its web-search links never write to the catalog. */
    public static void report(IdentityWorkStore work,Path output)throws Exception {
        if(!output.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".html"))throw new IllegalArgumentException("Report must be a separate .html file");
        Files.createDirectories(output.toAbsolutePath().getParent());
        StringBuilder b=new StringBuilder("<!doctype html><html lang='es'><meta charset='utf-8'><title>Identificación pendiente</title><style>body{font:16px system-ui;max-width:1150px;margin:35px auto;color:#17304b}article{border:1px solid #ccd5df;border-radius:10px;padding:20px;margin:20px 0}a{color:#1858b4}li{margin:10px 0}small{color:#536276}img{width:70px;float:right}code{overflow-wrap:anywhere}</style><h1>Identificación del catálogo</h1><p>Trabajo auxiliar. Los candidatos no modifican el catálogo. Revise la obra, seleccione su ID y vuelva a verificar antes de aplicar.</p>");
        for(var item:work.all()) {
            b.append("<article><h2>").append(esc(item.title())).append(" (").append(item.year()).append(")</h2><p><code>").append(esc(item.key())).append("</code> · ").append(esc(item.status())).append("</p><p>").append(esc(item.reason())).append("</p>");
            for(String url:item.urls())b.append("<a target='_blank' rel='noreferrer' href='").append(esc(url)).append("'>Publicación</a> ");
            String query=item.title()+" "+item.year()+" IMDb TMDB";
            b.append(" · <a target='_blank' rel='noreferrer' href='https://duckduckgo.com/?q=").append(enc(query)).append("'>Buscar en la web</a><ul>");
            for(var c:work.loadCandidates(item.key())) {
                b.append("<li>");if(c.hasNonNull("posterUrl"))b.append("<img alt='' loading='lazy' src='").append(esc(c.path("posterUrl").asText())).append("'>");
                b.append(esc(c.path("title").asText())).append(" (").append(c.path("year").asText()).append(") · ").append(esc(c.path("validation").asText())).append("<br>");
                if(c.path("tmdbId").asInt()>0)b.append("<a target='_blank' href='https://www.themoviedb.org/movie/").append(c.path("tmdbId").asInt()).append("'>TMDB ").append(c.path("tmdbId").asInt()).append("</a> ");
                if(c.path("imdbId").asText().matches("tt[0-9]+"))b.append("<a target='_blank' href='https://www.imdb.com/title/").append(c.path("imdbId").asText()).append("/'>IMDb</a>");
                b.append("<p>").append(esc(c.path("overview").asText())).append("</p><small>").append(esc(c.path("reason").asText())).append("</small></li>");
            }b.append("</ul></article>");
        }
        Files.writeString(output,b.append("</html>").toString());
    }
    private static String esc(String s){return s==null?"":s.replace("&","&amp;").replace("<","&lt;").replace(">","&gt;").replace("\"","&quot;").replace("'","&#39;");}
    @Override public void close()throws SQLException {if(imdb!=null)imdb.close();}
}
