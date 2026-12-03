package com.clubhd.catalog.identity;

import com.clubhd.catalog.identity.IdentityRepository.*;
import com.clubhd.catalog.identity.PostReader.*;
import com.clubhd.catalog.identity.TmdbLookup.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

/** Bounded, evidence-first resolver. Analyze never opens the inventory for writing. */
public final class IdentityApplication {
    public static final String VERSION="identity-v4";
    private static final int QUERY_BUDGET=24;
    public record Decision(long movieId,String fingerprint,String status,String rule,Integer tmdbId,String imdbId,String title,Integer resolvedReleaseYear,Seed input,List<Post>posts,List<ProviderMovie>candidates,List<String>aliases,List<Integer>years,List<String>evidence,List<String>reasons,List<String>queries,boolean complete,List<ImdbIndex.ImdbTitle> imdbRows) {}
    private final PostReader posts;
    private final TmdbLookup tmdb;
    private final ImdbIndex imdb;
    private final Map<Long,List<Post>>supplemental;
    private DiscoveryHints hints;
    private final List<ImdbIndex.ImdbTitle> retainedImdbRows=new ArrayList<>();
    IdentityApplication(PostReader posts,TmdbLookup tmdb,ImdbIndex imdb){this(posts,tmdb,imdb,Map.of());}
    IdentityApplication(PostReader posts,TmdbLookup tmdb,ImdbIndex imdb,Map<Long,List<Post>>supplemental){this.posts=posts;this.tmdb=tmdb;this.imdb=imdb;this.supplemental=supplemental;}
    public static void main(String[]args)throws Exception {
        if(args.length==0){System.out.println("catalog-identity analyze|apply|index --db <sqlite> --out <directory> [--cache <directory>] [--token-file <file>] [--ids <ids>] [--offline] [--imdb-index <sqlite>]; index --basics <gz> --akas <gz> --seeds <manifest.json> --index <sqlite>");return;}
        Map<String,String>o=options(args);String command=args[0];
        if(command.equals("index")) {
            var seeds=EvidenceStore.JSON.readValue(Files.readString(Path.of(required(o,"seeds"))),Seed[].class);
            Set<String>aliases=new TreeSet<>(),idsToIndex=new TreeSet<>();for(Seed s:seeds){aliases.addAll(Titles.aliases(s.title()));if(s.oldImdbId()!=null&&s.oldImdbId().matches("tt[0-9]+"))idsToIndex.add(s.oldImdbId());}
            if(o.containsKey("observations")){var ds=readDecisions(Path.of(o.get("observations")));for(var d:ds){for(String alias:d.aliases())aliases.addAll(Titles.aliases(alias));for(var row:d.imdbRows()){aliases.add(row.primaryTitle());aliases.add(row.originalTitle());}for(Post p:d.posts())idsToIndex.addAll(p.imdbIds());for(var c:d.candidates())if(c.imdbId()!=null&&c.imdbId().matches("tt[0-9]+"))idsToIndex.add(c.imdbId());}}
            if(o.containsKey("supplements"))for(var values:SupplementalFacts.load(Path.of(o.get("supplements"))).values())for(Post p:values)aliases.addAll(p.aliases());
            if(o.containsKey("hints")){var h=DiscoveryHints.load(Path.of(o.get("hints")),Path.of(required(o,"discovery")),Path.of(required(o,"hint-evidence")));aliases.addAll(h.aliases());idsToIndex.addAll(h.imdbIds());}
            System.out.println(EvidenceStore.JSON.writeValueAsString(ImdbIndex.build(Path.of(required(o,"basics")),Path.of(required(o,"akas")),Path.of(required(o,"index")),aliases,idsToIndex)));return;
        }
        Path db=Path.of(required(o,"db")),out=Path.of(required(o,"out")).toAbsolutePath();Files.createDirectories(out);
        CopyScope scope=o.containsKey("scope")?CopyScope.load(Path.of(o.get("scope"))):null;
        if(Set.of("analyze","apply","rollback").contains(command)) {
            if(scope==null)throw new IllegalArgumentException("COPY_SCOPE_REQUIRED");
            scope.database(db);
        }
        if(command.equals("review")) {
            var reviewed=ReviewedDecisions.adjudicate(readDecisions(Path.of(required(o,"decisions"))),Path.of(required(o,"reviews")));
            try(var writer=Files.newBufferedWriter(out.resolve("decisions.jsonl"),StandardCharsets.UTF_8)){for(var d:reviewed){writer.write(EvidenceStore.JSON.writeValueAsString(d));writer.newLine();}}
            write(out.resolve("summary.json"),Map.of("ruleVersion",VERSION,"reviewedDecisions",reviewed.size(),"status","STAGED_ONLY"));report(out.resolve("report.html"),reviewed);System.out.println("Independently reviewed proposals staged: "+reviewed.size());return;
        }
        if(command.equals("rollback")) {
            scope.run(required(o,"run-id"));
            try(var repo=new IdentityRepository(db,false)){var counts=repo.rollback(required(o,"run-id"));write(out.resolve("rollback-summary.json"),counts);System.out.println(EvidenceStore.JSON.writeValueAsString(counts));}return;
        }
        if(command.equals("verify")) {
            var bundle=readDecisions(Path.of(required(o,"decisions")));verifyBundle(bundle,o.containsKey("dataset-dir")?Path.of(o.get("dataset-dir")):null);var result=Map.of("verifiedEvidence",true,"decisions",bundle.size(),"approvedCandidates",bundle.stream().filter(IdentityApplication::verified).count());write(out.resolve("bundle-verification.json"),result);System.out.println(EvidenceStore.JSON.writeValueAsString(result));return;
        }
        if(command.equals("apply")) {
            Path decisions=Path.of(required(o,"decisions"));byte[]bytes=Files.readAllBytes(decisions);
            var approval=EvidenceStore.JSON.readTree(Path.of(required(o,"approval")).toFile());
            if(!approval.path("approved").asBoolean()||!approval.path("approvedDecisionSha256").asText().equals(EvidenceStore.sha(bytes))||!approval.path("ruleVersion").asText().equals(VERSION))throw new IllegalArgumentException("INDEPENDENT_APPROVAL_DOES_NOT_MATCH_DECISIONS");
            Path runtime=Path.of(IdentityApplication.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            if(!Files.isRegularFile(runtime)||!approval.path("runtimeSha256").asText().equals(EvidenceStore.sha(Files.readAllBytes(runtime))))throw new IllegalArgumentException("INDEPENDENT_APPROVAL_DOES_NOT_MATCH_RUNTIME");
            var verifiedBundle=readDecisions(decisions);scope.approval(approval);scope.decisions(verifiedBundle);scope.run(required(o,"run-id"));verifyBundle(verifiedBundle,o.containsKey("dataset-dir")?Path.of(o.get("dataset-dir")):null);
            try(var repo=new IdentityRepository(db,false)){var counts=repo.apply(required(o,"run-id"),EvidenceStore.sha(bytes),verifiedBundle);write(out.resolve("apply-summary.json"),counts);System.out.println(EvidenceStore.JSON.writeValueAsString(counts));}return;
        }
        if(command.equals("manifest")) {
            try(var repo=new IdentityRepository(db,true)){var selected=selectedIds(o);if(scope!=null){scope.database(db);scope.selected(selected);}var seeds=repo.pending(selected);write(out.resolve("manifest.json"),seeds);System.out.println("Pending inventory rows: "+seeds.size());}return;
        }
        if(!command.equals("analyze"))throw new IllegalArgumentException("UNKNOWN_COMMAND");
        boolean offline=o.containsKey("offline");String token=o.containsKey("token-file")?Files.readString(Path.of(o.get("token-file"))).replace("\uFEFF","").trim():System.getenv("TMDB_API_TOKEN");
        if(!offline&&(token==null||token.isBlank()))throw new IllegalArgumentException("TMDB_TOKEN_REQUIRED");
        Set<Long>ids=selectedIds(o);scope.selected(ids);
        List<Seed>seeds;try(var repo=new IdentityRepository(db,true)){seeds=repo.pending(ids);}
        Path cache=Path.of(o.getOrDefault("cache",out.resolve("cache").toString()));
        write(out.resolve("manifest.json"),seeds);
        var store=new EvidenceStore(cache,offline);
        ImdbIndex index=new ImdbIndex(Path.of(required(o,"imdb-index")));
        Map<Long,List<Post>>supplements=o.containsKey("supplements")?SupplementalFacts.load(Path.of(o.get("supplements"))):Map.of();
        DiscoveryHints discovered=o.containsKey("hints")?DiscoveryHints.load(Path.of(o.get("hints")),Path.of(required(o,"discovery")),Path.of(required(o,"hint-evidence"))):null;
        int workers=Integer.parseInt(o.getOrDefault("workers","4"));if(workers<1||workers>8)throw new IllegalArgumentException("WORKERS_RANGE_1_8");
        ExecutorService pool=Executors.newFixedThreadPool(workers);List<Future<Decision>>tasks=new ArrayList<>();
        try {
            for(var seed:seeds)tasks.add(pool.submit(()->{
                EvidenceStore.beginBudget(160);
                try{var application=new IdentityApplication(new PostReader(store),new TmdbLookup(store,token==null?"offline":token),index,supplements);application.hints=discovered;return application.resolve(seed);}
                catch(InterruptedException ex){Thread.currentThread().interrupt();throw ex;}
                catch(Exception ex){return new Decision(seed.id(),seed.fingerprint(),"TECHNICAL_ERROR","RESOLUTION_EXCEPTION_"+ex.getClass().getSimpleName(),null,null,null,null,seed,List.of(),List.of(),Titles.aliases(seed.title()),List.of(seed.year()),List.of(),List.of(ex.getClass().getSimpleName()),List.of(),false,List.of());}
                finally{EvidenceStore.endBudget();}
            }));
            List<Decision>decisions=new ArrayList<>();
            try(var writer=Files.newBufferedWriter(out.resolve("decisions.jsonl"),StandardCharsets.UTF_8)) {
                for(int i=0;i<tasks.size();i++) {
                    Decision d=tasks.get(i).get();decisions.add(d);writer.write(EvidenceStore.JSON.writeValueAsString(d));writer.newLine();writer.flush();
                    System.out.printf("%s identity %d/%d movie=%d status=%s rule=%s%n",Instant.now(),i+1,tasks.size(),d.movieId(),d.status(),d.rule());
                }
            }
            Map<String,Object>summary=new LinkedHashMap<>();summary.put("generatedAt",Instant.now().toString());summary.put("version",VERSION);summary.put("database",db.toAbsolutePath().toString());summary.put("offline",offline);summary.put("movies",decisions.size());summary.put("queryBudgetPerMovie",QUERY_BUDGET);
            Map<String,Integer>counts=new TreeMap<>();for(var d:decisions)counts.merge(d.status(),1,Integer::sum);summary.put("states",counts);summary.put("verified",decisions.stream().filter(IdentityApplication::verified).count());summary.put("manifestSha256",EvidenceStore.sha(Files.readAllBytes(out.resolve("manifest.json"))));summary.put("sourceFetchBudgetPerMovie",160);summary.put("maxTransportAttemptsPerFetch",3);
            write(out.resolve("summary.json"),summary);report(out.resolve("report.html"),decisions);System.out.println(EvidenceStore.JSON.writeValueAsString(summary));
        }finally{pool.shutdownNow();if(index!=null)index.close();}
    }
    Decision resolve(Seed seed)throws Exception {
        List<Post>observations=new ArrayList<>();List<String>reasons=new ArrayList<>(),evidence=new ArrayList<>(),queries=new ArrayList<>();
        Set<String>aliases=new TreeSet<>(Titles.aliases(seed.title())),sourceIds=new TreeSet<>();Set<Integer>sourceTmdbIds=new TreeSet<>();
        boolean allPosts=true,complete=true;
        for(Link link:seed.links()) {
            Post p;
            try{p=posts.read(link.url());}catch(Exception ex){if(ex instanceof InterruptedException)throw ex;allPosts=false;reasons.add("POST_EXCEPTION_"+ex.getClass().getSimpleName());continue;}
            observations.add(p);if(p.snapshotPath()!=null)evidence.add(p.snapshotPath());
            if(p.error()!=null){allPosts=false;reasons.add(p.error());continue;}
            aliases.addAll(p.aliases());sourceIds.addAll(p.imdbIds());sourceTmdbIds.addAll(p.tmdbIds());
        }
        for(Post p:supplemental.getOrDefault(seed.id(),List.of())) {
            if(seed.links().stream().noneMatch(link->link.url().equals(p.url())))throw new IllegalArgumentException("SUPPLEMENT_NOT_IN_SOURCE_INVENTORY");
            observations.add(p);evidence.add(p.snapshotPath());aliases.addAll(p.aliases());
        }
        aliases.removeIf(String::isBlank);Set<Integer>years=YearEvidence.sourceYears(seed,observations);
        LinkedHashMap<String,ProviderMovie>candidates=new LinkedHashMap<>();
        if(observations.stream().anyMatch(p->Set.of("TV","COLLECTION").contains(p.contentType())))return resultV4(seed,"NOT_INDIVIDUAL_MOVIE","SOURCE_CONTENT_TYPE",null,null,observations,candidates,aliases,years,evidence,reasons,queries,allPosts);
        if(sourceIds.size()>1||sourceTmdbIds.size()>1)return resultV4(seed,"REVIEW","CONFLICTING_EXPLICIT_IDENTIFIERS",null,null,observations,candidates,aliases,years,evidence,reasons,queries,allPosts);
        Set<String>storedNominations=new LinkedHashSet<>();
        if(seed.checked()!=null) {
            reasons.add("CURRENT_DATABASE_IDS_ARE_NOMINATIONS_NOT_PUBLISHED_SOURCE_PROOF");
            if(seed.oldTmdbId()!=null&&seed.oldTmdbId()>0) {
                ProviderMovie nominated=tmdb.byId(seed.oldTmdbId());queries.add("TMDB_STORED_ID_NOMINATION:"+seed.oldTmdbId());
                candidates.put(nominated.type()+":"+nominated.id(),nominated);evidence.addAll(nominated.evidence());
                if(nominated.error()!=null){complete=false;reasons.add(nominated.error());}
                if(nominated.imdbId()!=null&&nominated.imdbId().matches("tt[0-9]{7,}"))storedNominations.add(nominated.imdbId());
            }
            if(seed.oldImdbId()!=null&&seed.oldImdbId().matches("tt[0-9]{7,}"))storedNominations.add(seed.oldImdbId());
            for(String nominatedId:storedNominations) {
                var found=tmdb.byImdb(nominatedId);queries.add("TMDB_STORED_IMDB_NOMINATION:"+nominatedId);evidence.addAll(found.evidence());
                complete&=found.complete();if(found.error()!=null)reasons.add(found.error());
                for(var movie:found.movies())candidates.put(movie.type()+":"+movie.id(),movie);
                if(imdb!=null)try{var row=imdb.byId(nominatedId);if(row.isPresent()){retainedImdbRows.add(row.get());evidence.addAll(row.get().evidence());}}
                catch(IllegalArgumentException ex){complete=false;reasons.add("IMDB_DIRECT_ID_COVERAGE_REQUIRED:"+nominatedId);}
            }
        }
        for(String id:sourceIds){var r=tmdb.byImdb(id);queries.add("TMDB_FIND_PUBLISHED_IMDB:"+id);evidence.addAll(r.evidence());for(var m:r.movies())candidates.put(m.type()+":"+m.id(),m);complete&=r.complete();if(r.error()!=null)reasons.add(r.error());}
        for(int id:sourceTmdbIds){var m=tmdb.byId(id);queries.add("TMDB_PUBLISHED_ID:"+id);candidates.put(m.type()+":"+m.id(),m);evidence.addAll(m.evidence());if(m.error()!=null){complete=false;reasons.add(m.error());}}
        if(imdb!=null)for(String id:sourceIds)try{var row=imdb.byId(id);if(row.isPresent()){retainedImdbRows.add(row.get());evidence.addAll(row.get().evidence());}}catch(IllegalArgumentException ex){complete=false;reasons.add("IMDB_DIRECT_ID_COVERAGE_REQUIRED:"+id);}
        if(sourceIds.isEmpty()&&!sourceTmdbIds.isEmpty())for(var entry:new ArrayList<>(candidates.entrySet())){var m=entry.getValue();if(m.imdbId()!=null){var r=tmdb.byImdb(m.imdbId());queries.add("TMDB_CONFIRM_PUBLISHED_TMDB_IMDB:"+m.imdbId());evidence.addAll(r.evidence());complete&=r.complete();for(var mapped:r.movies())if(mapped.id()==m.id()&&"MOVIE".equals(mapped.type()))candidates.put(entry.getKey(),mapped);}}
        try{bridgeExplicitImdb(candidates,reasons);}catch(IllegalArgumentException ex){complete=false;reasons.add("IMDB_DIRECT_ID_COVERAGE_REQUIRED:"+ex.getMessage());}
        boolean published=!sourceIds.isEmpty()||!sourceTmdbIds.isEmpty();
        if(!published) {
            Set<String>lookupIds=new LinkedHashSet<>(storedNominations);
            if(hints!=null){var hinted=hints.forSeed(seed,observations);lookupIds.addAll(hinted.ids());evidence.addAll(hinted.evidence());reasons.addAll(hinted.notes());}
            // Documented primary/original names are additional queries, never
            // observed source literals. Include their homonyms in uniqueness.
            if(imdb!=null)for(String nominated:new ArrayList<>(lookupIds))try{var row=imdb.byId(nominated);if(row.isPresent()){
                retainedImdbRows.add(row.get());aliases.add(row.get().primaryTitle());aliases.add(row.get().originalTitle());
                reasons.add("DOCUMENTED_IMDB_QUERY_NAMES:"+nominated+":"+row.get().primaryTitle()+" | "+row.get().originalTitle());
            }}catch(IllegalArgumentException ex){complete=false;reasons.add("IMDB_DIRECT_ID_COVERAGE_REQUIRED:"+nominated);}
            List<ImdbIndex.ImdbTitle>byName=List.of();
            if(imdb!=null)try{byName=imdb.lookup(aliases);}catch(IllegalArgumentException ex){return resultV4(seed,"INCOMPLETE","IMDB_ALIAS_COVERAGE_REQUIRED",null,null,observations,candidates,aliases,years,evidence,List.of(ex.getMessage()),queries,false);}
            retainedImdbRows.addAll(byName);
            for(var row:byName)if(ResolutionPolicy.compatible(row))lookupIds.add(row.id());
            if(lookupIds.size()>12){complete=false;reasons.add("IMDB_CANDIDATE_LIMIT_12");}
            int count=0;
            for(String id:lookupIds) {
                if(count++>=12)break;
                ImdbIndex.ImdbTitle row=byName.stream().filter(r->r.id().equals(id)).findFirst().orElse(null);
                if(row==null&&imdb!=null)try{var full=imdb.byId(id);if(full.isPresent())row=full.get();}catch(IllegalArgumentException ex){complete=false;reasons.add("IMDB_DIRECT_ID_COVERAGE_REQUIRED:"+id);continue;}
                if(row==null||!ResolutionPolicy.compatible(row))continue;
                retainedImdbRows.add(row);evidence.addAll(row.evidence());
                var r=tmdb.byImdb(id);queries.add("IMDB_CANDIDATE_THEN_TMDB_FIND:"+id);evidence.addAll(r.evidence());complete&=r.complete();if(r.error()!=null)reasons.add(r.error());
                for(var m:r.movies())candidates.put(m.type()+":"+m.id(),bridgeFromRow(m,row));
            }
        }
        // A published identifier is never silently replaced by a title search.
        if(!published&&candidates.isEmpty()) {
            List<Integer>searchYears=new ArrayList<>(years);searchYears.add(null);
            outer:for(String alias:aliases)for(Integer year:searchYears) {
                if(queries.size()>=QUERY_BUDGET){complete=false;reasons.add("QUERY_BUDGET_EXHAUSTED");break outer;}
                var r=tmdb.search(alias,year);queries.add("TMDB_ALIAS:"+alias+";year="+year);evidence.addAll(r.evidence());complete&=r.complete();if(r.error()!=null)reasons.add(r.error());
                for(var m:r.movies())candidates.put(m.type()+":"+m.id(),m);
            }
            for(var entry:new ArrayList<>(candidates.entrySet())) {
                var m=entry.getValue();
                if(m.error()!=null||m.imdbId()==null||!TitleEvidence.assessBibliographic(List.of(seed.title()),observations,m.titles()).matched())continue;
                if(imdb!=null)try{var row=imdb.byId(m.imdbId());if(row.isPresent()){
                    retainedImdbRows.add(row.get());var checked=tmdb.byImdb(m.imdbId());queries.add("TMDB_CONFIRM_SEARCH_IMDB:"+m.imdbId());evidence.addAll(checked.evidence());complete&=checked.complete();
                    var matching=checked.movies().stream().filter(x->x.id()==m.id()&&"MOVIE".equals(x.type())).findFirst();
                    if(matching.isPresent())candidates.put(entry.getKey(),bridgeFromRow(matching.get(),row.get()));else reasons.add("TMDB_FIND_DID_NOT_CONFIRM_SEARCH_CANDIDATE:"+m.id());
                }}catch(IllegalArgumentException ex){complete=false;reasons.add("IMDB_DIRECT_ID_COVERAGE_REQUIRED:"+m.imdbId());}
            }
        }
        improvePeople(candidates,observations,List.of(seed.title()),years,!published);
        List<Map.Entry<ProviderMovie,ResolutionPolicy.Assessment>>valid=new ArrayList<>();
        for(var m:candidates.values()) {
            if(m.error()!=null)complete=false;
            var a=ResolutionPolicy.assess(seed,observations,m,retainedImdbRows);
            if(a.supported())valid.add(Map.entry(m,a));
            else reasons.add(m.id()+":"+String.join(",",a.conflicts()));
            for(String note:a.notes())reasons.add(m.id()+":"+note);
        }
        if(valid.size()==1&&complete&&allPosts) {
            var accepted=valid.getFirst();var a=accepted.getValue();
            if(!ProviderMappingEvidence.uniqueFind(accepted.getKey())){reasons.add("UNIQUE_TMDB_FIND_PROOF_REQUIRED");return resultV4(seed,"REVIEW","UNVERIFIED_CROSS_PROVIDER_MAPPING_V4",null,null,observations,candidates,aliases,years,evidence,reasons,queries,true);}
            return resultV4(seed,a.publishedAnchor()?"VERIFIED_BY_ID":"VERIFIED_BY_METADATA",a.rule(),accepted.getKey(),a.year(),observations,candidates,aliases,years,evidence,reasons,queries,true);
        }
        if(candidates.isEmpty()&&complete&&allPosts) {
            var only=retainedImdbRows.stream().filter(ResolutionPolicy::compatible).filter(r->r.year()!=null&&years.contains(r.year()))
                    .filter(r->sourceIds.isEmpty()||sourceIds.contains(r.id()))
                    .filter(r->TitleEvidence.assessBibliographic(List.of(seed.title()),observations,r.matchedAliases()).matched()).collect(java.util.stream.Collectors.toMap(ImdbIndex.ImdbTitle::id,r->r,(a,b)->a,LinkedHashMap::new));
            if(only.size()==1) {
                var row=only.values().iterator().next();evidence.addAll(row.evidence());reasons.add("IMDB_CANDIDATE_VALIDATED_WITHOUT_TMDB_CORRESPONDENCE;NOT_APPLICABLE_AS_TMDB_MATCH");
                for(var retained:retainedImdbRows)evidence.addAll(retained.evidence());
                return new Decision(seed.id(),seed.fingerprint(),"IDENTIFIED_IMDB_ONLY","DOCUMENTED_IMDB_WITHOUT_TMDB_V4",null,row.id(),row.primaryTitle(),row.year(),seed,observations,List.of(),List.copyOf(aliases),List.copyOf(years),distinct(evidence),distinct(reasons),queries,true,List.copyOf(retainedImdbRows));
            }
        }
        String status=!complete||!allPosts?"INCOMPLETE":candidates.isEmpty()?"NO_CANDIDATE":"REVIEW";
        return resultV4(seed,status,valid.size()>1?"MULTIPLE_SUPPORTED_CANDIDATES_V4":"INSUFFICIENT_OR_CONTRADICTORY_EVIDENCE_V4",null,null,observations,candidates,aliases,years,evidence,reasons,queries,complete&&allPosts);
    }
    private Decision resultV4(Seed seed,String status,String rule,ProviderMovie m,Integer year,List<Post>observations,Map<String,ProviderMovie>candidates,Collection<String>aliases,Set<Integer>years,List<String>evidence,List<String>reasons,List<String>queries,boolean complete) {
        List<String>allEvidence=new ArrayList<>(evidence),allReasons=new ArrayList<>(reasons);for(var c:candidates.values())allEvidence.addAll(c.evidence());allReasons.addAll(tmdb.personAliasNotes());
        var rows=new LinkedHashMap<String,ImdbIndex.ImdbTitle>();for(var row:retainedImdbRows){rows.put(row.id(),row);allEvidence.addAll(row.evidence());}
        return new Decision(seed.id(),seed.fingerprint(),status,rule,m==null?null:m.id(),m==null?null:m.imdbId(),m==null?null:m.titles().stream().findFirst().orElse(seed.title()),year,seed,List.copyOf(observations),List.copyOf(candidates.values()),List.copyOf(aliases),List.copyOf(years),distinct(allEvidence),distinct(allReasons),List.copyOf(queries),complete,List.copyOf(rows.values()));
    }
    private void bridgeExplicitImdb(Map<String,ProviderMovie>candidates,List<String>reasons)throws Exception {
        if(imdb==null)return;
        for(var entry:new ArrayList<>(candidates.entrySet())) {
            ProviderMovie m=entry.getValue();if(m.error()!=null||!"MOVIE".equals(m.type())||m.imdbId()==null)continue;
            var row=imdb.byId(m.imdbId());
            if(row.isPresent()){var c=row.get();retainedImdbRows.add(c);candidates.put(entry.getKey(),bridgeFromRow(m,c));reasons.add("IMDB_DOCUMENTED_ALIASES_AND_START_YEAR:"+c.id());}
        }
    }
    static ProviderMovie bridgeFromRow(ProviderMovie movie,ImdbIndex.ImdbTitle row) {
        if(movie.error()!=null||!"MOVIE".equals(movie.type()))return movie;
        if(!Objects.equals(movie.imdbId(),row.id()))throw new IllegalArgumentException("IMDB_BRIDGE_IDENTIFIER_CONFLICT");
        List<String>evidence=new ArrayList<>(movie.evidence());evidence.addAll(row.evidence());
        if(!Set.of("movie","tvMovie","short","video").contains(row.type()))return new ProviderMovie(movie.id(),movie.imdbId(),movie.titles(),movie.years(),movie.directors(),movie.actors(),movie.type(),distinct(evidence),"CROSS_PROVIDER_CONTENT_TYPE_CONFLICT",movie.tmdbTitles(),movie.tmdbYears());
        var names=new LinkedHashSet<>(movie.titles());names.addAll(row.matchedAliases());if(row.primaryTitle()!=null&&!row.primaryTitle().equals("\\N"))names.add(row.primaryTitle());if(row.originalTitle()!=null&&!row.originalTitle().equals("\\N"))names.add(row.originalTitle());
        var years=new ArrayList<>(movie.years());if(row.year()!=null&&!years.contains(row.year()))years.add(row.year());
        return new ProviderMovie(movie.id(),movie.imdbId(),List.copyOf(names),List.copyOf(years),movie.directors(),movie.actors(),movie.type(),distinct(evidence),null,movie.tmdbTitles(),movie.tmdbYears());
    }
    static List<String>observedDirectors(Post post) {
        List<String>names=new ArrayList<>(post.directors());for(Fact f:post.facts())if(f.field().equals("director_text"))names.add(f.value());return names;
    }
    private void improvePeople(Map<String,ProviderMovie>candidates,List<Post>observations,Collection<String>aliases,Set<Integer>years,boolean metadata)throws Exception {
        List<String>directors=new ArrayList<>(),actors=new ArrayList<>();for(Post p:observations)if(p.error()==null){directors.addAll(observedDirectors(p));actors.addAll(p.actors());}
        if(directors.isEmpty()&&actors.isEmpty())return;
        for(var entry:new ArrayList<>(candidates.entrySet())) {
            ProviderMovie m=entry.getValue();if(m.error()!=null||!"MOVIE".equals(m.type()))continue;
            List<String>conflicts=contradictions(m,observations,aliases,years);
            if(conflicts.contains("DIRECTOR_DISAGREEMENT")||conflicts.contains("CAST_DISAGREEMENT")||metadata&&!secondarySupport(m,observations))candidates.put(entry.getKey(),tmdb.withMatchedPersonNames(m,directors,actors));
        }
    }
    static List<String>contradictions(ProviderMovie m,List<Post>posts,Collection<String>aliases,Set<Integer>years) {
        List<String>result=new ArrayList<>();
        if(m.error()!=null){result.add(m.error());return result;}
        if(!"MOVIE".equals(m.type()))result.add("NOT_MOVIE");
        if(posts.stream().anyMatch(p->Set.of("TV","COLLECTION").contains(p.contentType())))result.add("SOURCE_IS_NOT_INDIVIDUAL_MOVIE");
        if(posts.stream().anyMatch(p->"CONFLICT".equals(p.contentType())))result.add("SOURCE_TYPE_OR_EDITION_CONFLICT");
        if(!TitleEvidence.matches(aliases,posts,m.titles()))result.add("TITLE_ALIAS_NOT_EXACT");
        if(Collections.disjoint(years,m.years()))result.add("NO_DOCUMENTED_RELEASE_YEAR_AGREEMENT");
        for(Post p:posts)if(p.error()==null) {
            List<String>observed=observedDirectors(p);
            if(!p.directors().isEmpty()&&!m.directors().isEmpty()&&!Titles.exactAny(TmdbLookup.personAliases(observed),m.directors()))result.add("DIRECTOR_DISAGREEMENT");
            if(p.actors().size()>=2&&!m.actors().isEmpty()&&!Titles.exactAny(TmdbLookup.personAliases(p.actors()),m.actors()))result.add("CAST_DISAGREEMENT");
        }
        return result;
    }
    static List<String>contextContradictions(ProviderMovie m,List<Post>posts) {
        List<String>result=new ArrayList<>();
        if(m.error()!=null){result.add(m.error());return result;}
        if(!"MOVIE".equals(m.type()))result.add("NOT_MOVIE");
        if(posts.stream().anyMatch(p->Set.of("TV","COLLECTION").contains(p.contentType())))result.add("SOURCE_IS_NOT_INDIVIDUAL_MOVIE");
        if(posts.stream().anyMatch(p->"CONFLICT".equals(p.contentType())))result.add("SOURCE_TYPE_OR_EDITION_CONFLICT");
        for(Post p:posts)if(p.error()==null) {
            if(!p.directors().isEmpty()&&!m.directors().isEmpty()&&!Titles.exactAny(TmdbLookup.personAliases(observedDirectors(p)),m.directors()))result.add("DIRECTOR_DISAGREEMENT");
            if(p.actors().size()>=2&&!m.actors().isEmpty()&&!Titles.exactAny(TmdbLookup.personAliases(p.actors()),m.actors()))result.add("CAST_DISAGREEMENT");
        }
        return result;
    }
    static boolean secondarySupport(ProviderMovie m,List<Post>posts) {
        Set<String>directors=new TreeSet<>(),actors=new TreeSet<>();for(Post p:posts)if(p.error()==null){directors.addAll(observedDirectors(p));actors.addAll(p.actors());}
        if(Titles.exactAny(TmdbLookup.personAliases(directors),m.directors()))return true;
        List<Set<String>>groups=new ArrayList<>();
        for(String actor:actors) {
            Set<String>group=new TreeSet<>();for(String alias:TmdbLookup.personAliases(List.of(actor)))group.add(Titles.normalize(alias));
            boolean merged;do{merged=false;for(int i=groups.size()-1;i>=0;i--)if(!Collections.disjoint(group,groups.get(i))){group.addAll(groups.remove(i));merged=true;}}while(merged);
            if(!group.isEmpty())groups.add(group);
        }
        Set<String>provider=new TreeSet<>();for(String name:m.actors())provider.add(Titles.normalize(name));
        List<Set<String>>matches=new ArrayList<>();for(var group:groups){Set<String>both=new TreeSet<>(group);both.retainAll(provider);if(!both.isEmpty())matches.add(both);}
        for(int i=0;i<matches.size();i++)for(int j=i+1;j<matches.size();j++){Set<String>union=new HashSet<>(matches.get(i));union.addAll(matches.get(j));if(union.size()>=2)return true;}
        return false;
    }
    private Decision decision(Seed seed,String status,String rule,ProviderMovie m,List<Post>posts,Map<String,ProviderMovie>candidates,Collection<String>aliases,Set<Integer>years,List<String>evidence,List<String>reasons,List<String>queries,boolean complete) {
        for(var c:candidates.values())evidence.addAll(c.evidence());
        reasons.addAll(tmdb.personAliasNotes());
        if(m!=null)reasons.add("TITLE_EVIDENCE_PROFILE:literal_or_all_compound_components_documented;labelled_part_ordinal_normalization;no_search_fragment_proof");
        if(m!=null)for(Post post:posts)if(post.error()==null)for(String name:post.directors())if(!Titles.exactAny(TmdbLookup.personAliases(List.of(name)),m.directors()))reasons.add("SOURCE_DIRECTOR_NOT_CONFIRMED:"+post.url()+":"+name);
        if(m!=null)for(Post post:posts)for(Fact fact:post.facts())if(fact.field().equals("director_text")&&!Titles.exactAny(TmdbLookup.personAliases(post.directors()),m.directors())&&Titles.exactAny(List.of(fact.value()),m.directors()))reasons.add("DIRECTOR_LITERAL_FIELD_MATCHED_AFTER_PUNCTUATION:"+fact.value());
        List<Integer>agreed=m==null?List.of():years.stream().filter(m.years()::contains).toList();
        Integer resolved=agreed.size()==1?agreed.getFirst():null;
        if(m!=null&&agreed.size()!=1){status="REVIEW";rule="AMBIGUOUS_RELEASE_YEAR_CONTEXT";reasons.add("MORE_THAN_ONE_DOCUMENTED_YEAR_NO_ARBITRARY_SELECTION");}
        return new Decision(seed.id(),seed.fingerprint(),status,rule,m==null?null:m.id(),m==null?null:m.imdbId(),m==null?null:m.titles().stream().findFirst().orElse(seed.title()),resolved,seed,List.copyOf(posts),new ArrayList<>(candidates.values()),new ArrayList<>(aliases),new ArrayList<>(years),distinct(evidence),distinct(reasons),List.copyOf(queries),complete,List.copyOf(retainedImdbRows));
    }
    private static List<String>distinct(List<String>values){return values.stream().filter(Objects::nonNull).distinct().toList();}
    public static boolean verified(Decision d){return Set.of("VERIFIED_BY_ID","VERIFIED_BY_METADATA","VERIFIED_BY_REVIEW").contains(d.status());}
    static void validateForApply(Decision d)throws Exception {
        if(!verified(d))return;
        if(d.rule().endsWith("_V4")){ResolutionPolicy.validate(d);return;}
        if(d.status().equals("VERIFIED_BY_REVIEW"))ReviewedDecisions.validate(d);
        ProviderMovie candidate=d.candidates().stream().filter(c->"MOVIE".equals(c.type())&&Objects.equals(c.id(),d.tmdbId())&&Objects.equals(c.imdbId(),d.imdbId())).findFirst().orElseThrow(()->new IllegalArgumentException("DECISION_CANDIDATE_MISSING"));
        if(!contradictions(candidate,d.posts(),List.of(d.input().title()),new TreeSet<>(d.years())).isEmpty())throw new IllegalArgumentException("DECISION_HAS_IDENTITY_CONTRADICTIONS");
        if(d.resolvedReleaseYear()==null||!candidate.years().contains(d.resolvedReleaseYear())||!d.years().contains(d.resolvedReleaseYear())||d.years().stream().filter(candidate.years()::contains).distinct().count()!=1)throw new IllegalArgumentException("UNSUPPORTED_OR_AMBIGUOUS_RESOLVED_YEAR");
        if(d.status().equals("VERIFIED_BY_METADATA")) {
            if(d.posts().stream().anyMatch(p->!p.imdbIds().isEmpty()||!p.tmdbIds().isEmpty()))throw new IllegalArgumentException("METADATA_CANNOT_OVERRIDE_EXPLICIT_SOURCE_IDS");
            long supported=d.candidates().stream().filter(c->contradictions(c,d.posts(),List.of(d.input().title()),new TreeSet<>(d.years())).isEmpty()&&secondarySupport(c,d.posts())).map(c->c.type()+":"+c.id()).distinct().count();
            if(!d.complete()||!secondarySupport(candidate,d.posts())||supported!=1||!d.rule().equals("EXACT_ALIAS_YEAR_TYPE_AND_CREATIVE_SUPPORT"))throw new IllegalArgumentException("METADATA_RULE_NOT_SATISFIED");
        }
        if(d.status().equals("VERIFIED_BY_ID")) {
            Set<String>ids=new TreeSet<>();Set<Integer>tmdbIds=new TreeSet<>();for(Post p:d.posts())if(p.error()==null){ids.addAll(p.imdbIds());tmdbIds.addAll(p.tmdbIds());}
            if(!d.complete()||ids.size()>1||tmdbIds.size()>1||ids.isEmpty()&&tmdbIds.isEmpty()||!ids.isEmpty()&&!ids.contains(d.imdbId())||!tmdbIds.isEmpty()&&!tmdbIds.contains(d.tmdbId())||!d.rule().equals("EXPLICIT_SOURCE_ID_VALIDATED"))throw new IllegalArgumentException("EXPLICIT_ID_RULE_NOT_SATISFIED");
        }
    }
    static void verifyBundle(List<Decision>decisions,Path datasetDirectory)throws Exception {
        Set<String>snapshots=new TreeSet<>(),datasetHashes=new TreeSet<>();
        for(Decision d:decisions) {
            validateForApply(d);
            if(d.input()!=null&&d.input().checked()!=null&&(verified(d)||d.status().equals("IDENTIFIED_IMDB_ONLY")))CheckedIdentityEvidence.validate(d);
            for(String source:d.evidence()) {
                if(source.startsWith("imdb-dataset:sha256:")){int end=source.indexOf('#');if(end<0)throw new IllegalArgumentException("INVALID_DATASET_REFERENCE");datasetHashes.add(source.substring("imdb-dataset:sha256:".length(),end));}
                else snapshots.add(source);
            }
        }
        for(String source:snapshots)EvidenceStore.verify(source);
        if(!datasetHashes.isEmpty()) {
            if(datasetDirectory==null)throw new IllegalArgumentException("DATASET_DIRECTORY_REQUIRED_FOR_EVIDENCE_VERIFICATION");
            Set<String>available=new TreeSet<>();Map<String,Path>datasetsByHash=new HashMap<>();
            try(var files=Files.newDirectoryStream(datasetDirectory,"*.tsv.gz")){for(Path file:files){var digest=java.security.MessageDigest.getInstance("SHA-256");try(var in=Files.newInputStream(file)){byte[]buffer=new byte[1024*1024];int n;while((n=in.read(buffer))>=0)digest.update(buffer,0,n);}String hash=HexFormat.of().formatHex(digest.digest());available.add(hash);datasetsByHash.put(hash,file);}}
            if(!available.containsAll(datasetHashes))throw new IllegalArgumentException("DATASET_HASH_MISMATCH_OR_MISSING");
            ImdbRowBinding.verify(decisions,datasetsByHash);
        }
    }
    static List<Decision>readDecisions(Path file)throws Exception {var out=new ArrayList<Decision>();for(String line:Files.readAllLines(file,StandardCharsets.UTF_8))if(!line.isBlank())out.add(EvidenceStore.JSON.readValue(line,Decision.class));return out;}
    static void write(Path file,Object value)throws Exception{Files.writeString(file,EvidenceStore.JSON.writerWithDefaultPrettyPrinter().writeValueAsString(value),StandardCharsets.UTF_8);}
    private static Map<String,String>options(String[]args){var m=new LinkedHashMap<String,String>();for(int i=1;i<args.length;i++){String k=args[i];if(!k.startsWith("--"))throw new IllegalArgumentException("OPTION_EXPECTED");String v=i+1<args.length&&!args[i+1].startsWith("--")?args[++i]:"true";m.put(k.substring(2),v);}return m;}
    private static Set<Long>selectedIds(Map<String,String>o){Set<Long>ids=new TreeSet<>();if(o.containsKey("ids"))for(String id:o.get("ids").split(","))ids.add(Long.parseLong(id));return ids;}
    private static String required(Map<String,String>o,String key){String s=o.get(key);if(s==null||s.isBlank())throw new IllegalArgumentException("MISSING_"+key);return s;}
    private static String esc(Object value){return String.valueOf(value==null?"":value).replace("&","&amp;").replace("<","&lt;").replace(">","&gt;").replace("\"","&quot;").replace("'","&#39;");}
    private static void report(Path file,List<Decision>decisions)throws Exception {
        StringBuilder b=new StringBuilder("<!doctype html><html lang='es'><meta charset='utf-8'><title>Homologación de identidades</title><style>body{font:14px system-ui;margin:24px;color:#203044}table{border-collapse:collapse;width:100%}td,th{border:1px solid #ccd5df;padding:10px;text-align:left;vertical-align:top}th{background:#16354c;color:white}small{color:#536475}details{margin:7px 0}pre{white-space:pre-wrap;overflow-wrap:anywhere}input{padding:10px;width:350px;margin:12px 0}</style><h1>Homologación de identidades</h1><p>Resultados de consultas nuevas con evidencia conservada. No reconstruyen respuestas históricas. Los títulos y años publicados se conservan; la identidad y fecha de la obra se registran por separado.</p><input id='q' placeholder='Filtrar por cualquier texto' aria-label='Filtrar'><table><thead><tr><th>Inventario y publicación</th><th>Evidencias de la ficha</th><th>Nombres y años consultados</th><th>Candidatos</th><th>Decisión y razones</th></tr></thead><tbody>");
        for(var d:decisions) {
            b.append("<tr><td><b>").append(esc(d.input().title())).append("</b><br>ID ").append(d.movieId()).append("; año publicado ").append(d.input().year());for(var link:d.input().links())b.append("<p><a href='").append(esc(link.url())).append("'>").append(esc(link.title())).append("</a></p>");
            b.append("</td><td>");for(var p:d.posts()){b.append("<details><summary>").append(esc(p.url())).append("</summary><pre>");for(var f:p.facts())b.append(esc(f.field()+": "+f.value()+" ["+f.path()+"]")).append('\n');b.append(esc(p.error())).append("</pre></details>");}
            b.append("</td><td>").append(esc(String.join("; ",d.aliases()))).append("<p>Años de contexto/consulta: ").append(esc(d.years())).append("</p><details><summary>Consultas</summary><pre>").append(esc(String.join("\n",d.queries()))).append("</pre></details></td><td>");
            for(var c:d.candidates())b.append("<p><a href='https://www.themoviedb.org/").append("MOVIE".equals(c.type())?"movie/":"tv/").append(c.id()).append("'>TMDB ").append(c.id()).append("</a> ").append(esc(c.titles().stream().findFirst().orElse(""))).append("<br>").append(esc(c.imdbId())).append("; fechas ").append(esc(c.years())).append("<br>").append(esc(c.error())).append("</p>");
            b.append("</td><td><b>").append(esc(d.status())).append("</b><br>").append(esc(d.rule())).append("<p>IMDb: ").append(esc(d.imdbId())).append("; TMDB: ").append(esc(d.tmdbId())).append("; año verificado: ").append(esc(d.resolvedReleaseYear())).append("</p><details><summary>Razones y evidencia</summary><pre>").append(esc(String.join("\n",d.reasons()))).append("\n").append(esc(String.join("\n",d.evidence()))).append("</pre></details></td></tr>");
        }
        b.append("</tbody></table><script>q.addEventListener('input',()=>document.querySelectorAll('tbody tr').forEach(r=>r.hidden=!r.textContent.toLowerCase().includes(q.value.toLowerCase())))</script></html>");Files.writeString(file,b,StandardCharsets.UTF_8);
    }
}
