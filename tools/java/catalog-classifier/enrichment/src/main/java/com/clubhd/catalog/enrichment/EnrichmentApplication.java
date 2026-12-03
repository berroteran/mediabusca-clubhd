package com.clubhd.catalog.enrichment;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.*;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import static com.clubhd.catalog.enrichment.SourceData.*;

/** Separate executable/build output deliberately avoids the concurrent presentation task. */
public final class EnrichmentApplication {
    private static final int WIKIDATA_BATCH_SIZE=96;
    private EnrichmentApplication() { }
    public static void main(String[] args) throws Exception {
        if(args.length==0) throw new IllegalArgumentException("Commands: tmdb, wikidata, verify, report, export; --db <existing SQLite> --cache <directory> --limit <n> --ids <movie IDs> --force true --offline true --report <json>");
        Map<String,String> options=options(args);String command=args[0];Path database=Path.of(required(options,"db"));
        if(!Set.of("tmdb","wikidata","verify","report","export").contains(command)) throw new IllegalArgumentException("Unknown command");
        Set<Long> ids=new TreeSet<>();
        if(options.containsKey("ids")) for(String id:options.get("ids").split(",")) ids.add(Long.valueOf(id.trim()));
        if(options.containsKey("ids-file")) for(String id:Files.readString(Path.of(options.get("ids-file"))).trim().split("[,\\s]+")) if(!id.isBlank()) ids.add(Long.valueOf(id));
        int limit=Integer.parseInt(options.getOrDefault("limit","2147483647"));if(limit<1) throw new IllegalArgumentException("limit must be positive");
        boolean force=Boolean.parseBoolean(options.getOrDefault("force","false"));
        int failures=0;
        try(var repository=new EnrichmentRepository(database)) {
            if(command.equals("verify")) { repository.verify();System.out.println("SQLite and structured source counts: OK; captured-source checks run only when retained"); }
            else if(command.equals("export")) export(database,Path.of(required(options,"output")));
            else if(!command.equals("report")) {
                String provider=command.equals("tmdb")?"TMDB":"WIKIDATA";
                List<Movie> movies=repository.movies(ids,limit,provider,force);
                Path cache=Path.of(options.getOrDefault("cache",database.toAbsolutePath().getParent().resolve("enrichment-cache").toString()));
                SourceHttp http=new SourceHttp(cache,Boolean.parseBoolean(options.getOrDefault("offline","false")),command.equals("wikidata")?1000:150);
                if(command.equals("tmdb")) {
                    String token=options.containsKey("token-file")?Files.readString(Path.of(options.get("token-file"))).trim():System.getenv("TMDB_API_TOKEN");
                    if(token==null||token.isBlank()) throw new IllegalArgumentException("TMDB token required through environment or --token-file");
                    failures=tmdb(repository,movies,new TmdbCreditsSource(http,token),Integer.parseInt(options.getOrDefault("workers","4")));
                } else failures=wikidata(repository,movies,new WikidataSource(http,cache));
            }
            ObjectNode report=repository.report();report.put("database",database.toAbsolutePath().toString()).put("command",command).put("failuresThisRun",failures);
            if(options.containsKey("report")) {Path out=Path.of(options.get("report"));if(out.toAbsolutePath().getParent()!=null) Files.createDirectories(out.toAbsolutePath().getParent());JSON.writerWithDefaultPrettyPrinter().writeValue(out.toFile(),report);}
            ObjectNode compact=report.deepCopy();compact.remove("coverage");System.out.println(compact);
        }
        if(failures>0) System.exit(2);
    }
    private static int tmdb(EnrichmentRepository repository,List<Movie> movies,TmdbCreditsSource source,int workers) throws Exception {
        if(workers<1||workers>6) throw new IllegalArgumentException("workers must be between 1 and 6");
        ExecutorService pool=Executors.newFixedThreadPool(workers);int failures=0,processed=0;
        try {
            for(int start=0;start<movies.size();start+=24) {
                List<Movie> chunk=movies.subList(start,Math.min(movies.size(),start+24));List<Future<Batch>> pending=new ArrayList<>();
                for(Movie movie:chunk) pending.add(pool.submit(()->source.load(movie)));
                for(int i=0;i<chunk.size();i++) {
                    Movie movie=chunk.get(i);
                    try { repository.save(movie,"TMDB",pending.get(i).get()); }
                    catch(ExecutionException e) { if(e.getCause() instanceof InterruptedException) throw new InterruptedException();failures++;repository.failed(movie,"TMDB","ERROR",safe(e.getCause()));System.err.println("TMDB movie="+movie.id()+" "+safe(e.getCause())); }
                    processed++;
                }
                System.out.printf("%s TMDB %d/%d failures=%d%n",Instant.now(),processed,movies.size(),failures);
                if(failures>=24&&failures==processed) throw new java.io.IOException("TMDB circuit breaker: no successful response");
            }
        } finally {pool.shutdownNow();}
        return failures;
    }
    private static int wikidata(EnrichmentRepository repository,List<Movie> movies,WikidataSource source) throws Exception {
        int failures=0,processed=0,failedChunks=0;
        for(int start=0;start<movies.size();start+=WIKIDATA_BATCH_SIZE) {
            List<Movie> chunk=movies.subList(start,Math.min(movies.size(),start+WIKIDATA_BATCH_SIZE));
            try {source.prepare(chunk);failedChunks=0;}
            catch(java.io.IOException e) {
                boolean deferred=safe(e).startsWith("RETRY_AFTER_DEFERRED");
                for(Movie movie:chunk) repository.failed(movie,"WIKIDATA",deferred?"DEFERRED":"ERROR",safe(e),source.failureEvidence());failures+=chunk.size();processed+=chunk.size();failedChunks++;
                System.err.println("WIKIDATA discovery batch: "+safe(e));
                if(deferred) return failures;
                if(failedChunks>=3) throw new java.io.IOException("Wikidata circuit breaker after 3 failed batches",e);
                continue;
            }
            for(Movie movie:chunk) {
                try { repository.save(movie,"WIKIDATA",source.load(movie)); }
                catch(java.io.IOException e) {failures++;repository.failed(movie,"WIKIDATA",e.getMessage().contains("IDENTITY")||e.getMessage().contains("EXTERNAL_IDS")?"AMBIGUOUS":"ERROR",safe(e),source.failureEvidence());System.err.println("WIKIDATA movie="+movie.id()+" "+safe(e));}
                processed++;
            }
            System.out.printf("%s WIKIDATA %d/%d failures=%d%n",Instant.now(),processed,movies.size(),failures);
        } return failures;
    }
    private static String safe(Throwable error) {
        // Never expose request objects, headers, query credentials or arbitrary provider bodies.
        String message=error.getMessage();return message!=null&&message.matches("[A-Z0-9_]+")?message:error.getClass().getSimpleName();
    }
    private static void export(Path database,Path output) throws Exception {
        if(output.toAbsolutePath().getParent()!=null) Files.createDirectories(output.toAbsolutePath().getParent());
        try(var db=DriverManager.getConnection("jdbc:sqlite:"+database.toAbsolutePath());var out=Files.newBufferedWriter(output)) {
            boolean audit;
            try(var check=db.createStatement();var rows=check.executeQuery("SELECT count(*) FROM sqlite_master WHERE name IN ('enrichment_snapshot','enrichment_evidence')")) { audit=rows.next()&&rows.getInt(1)==2; }
            for(String kind:List.of("CREDIT","AWARD")) {
                String table=kind.equals("CREDIT")?"enrichment_credit":"enrichment_award";
                String sql=audit?"SELECT f.*,e.source_path,e.literal_json,e.transformation,s.provider AS source_provider,s.entity_id,s.url,s.revision,s.fetched_at,s.sha256 FROM "+table+" f JOIN enrichment_evidence e ON e.fact_id=f.id AND e.fact_kind='"+kind+"' JOIN enrichment_snapshot s ON s.id=e.snapshot_id WHERE f.active=1 ORDER BY f.movie_id,f.id,e.id"
                    :"SELECT f.* FROM "+table+" f WHERE f.active=1 ORDER BY f.movie_id,f.id";
                try(var statement=db.createStatement();var rows=statement.executeQuery(sql)) {
                    while(rows.next()) {ObjectNode row=JSON.createObjectNode().put("factKind",kind).put("sourceAuditAvailable",audit).put("literalAuditAvailable",audit&&rows.getString("literal_json")!=null);for(int c=1;c<=rows.getMetaData().getColumnCount();c++) {String label=rows.getMetaData().getColumnLabel(c);String value=rows.getString(c);if(!label.equals("literal_json")||value!=null) row.put(label,value);}out.write(row.toString());out.newLine();}
                }
            }
        }
    }
    private static Map<String,String> options(String[] args) {Map<String,String> values=new HashMap<>();for(int i=1;i<args.length;i+=2) {if(!args[i].startsWith("--")||i+1>=args.length) throw new IllegalArgumentException("Options require --name value");values.put(args[i].substring(2),args[i+1]);}return values;}
    private static String required(Map<String,String> options,String name) {String value=options.get(name);if(value==null||value.isBlank()) throw new IllegalArgumentException("Missing --"+name);return value;}
}
