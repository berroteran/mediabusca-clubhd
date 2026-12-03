package com.clubhd.catalog.enrichment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import static com.clubhd.catalog.enrichment.SourceData.*;
import static org.junit.jupiter.api.Assertions.*;

class EnrichmentTest {
    @TempDir Path directory;
    private Path database() throws Exception {
        return database(true);
    }
    private Path database(boolean audit) throws Exception {
        Path path=directory.resolve("catalog.db");
        try(var db=DriverManager.getConnection("jdbc:sqlite:"+path)) {try(var s=db.createStatement()) {
            s.execute("CREATE TABLE movie(id INTEGER PRIMARY KEY,canonical_title TEXT,release_year INTEGER)");
            s.execute("INSERT INTO movie VALUES(1,'Example',2000)");
            s.execute("CREATE TABLE external_match(movie_id INTEGER,tmdb_id INTEGER,imdb_id TEXT,status TEXT)");
            s.execute("INSERT INTO external_match VALUES(1,550,'tt0137523','MATCHED')");
            s.execute("CREATE TABLE movie_award(id INTEGER PRIMARY KEY,movie_id INTEGER,awarding_body TEXT,award_name TEXT,result TEXT,source_kind TEXT,source_reference TEXT,note TEXT)");
            s.execute("INSERT INTO movie_award VALUES(1,1,'Academy Awards','Best Picture','WIN','EDITORIAL','curated.md','verified legacy')");
        }}
        if(audit) installAudit(path,"/evidence-storage.sql");
        return path;
    }
    private void installAudit(Path path,String schemaResource) throws Exception {
        try(var db=DriverManager.getConnection("jdbc:sqlite:"+path);var sql=db.createStatement();
            var resource=EnrichmentTest.class.getResourceAsStream(schemaResource)) {
            sql.execute("CREATE TABLE enrichment_snapshot(id INTEGER PRIMARY KEY,provider TEXT NOT NULL,entity_id TEXT NOT NULL,url TEXT,revision TEXT,fetched_at TEXT,sha256 TEXT NOT NULL,payload_gzip BLOB NOT NULL,UNIQUE(provider,entity_id,sha256))");
            assertNotNull(resource);
            String schema=new String(resource.readAllBytes(),StandardCharsets.UTF_8);
            for(String statement:schema.split("-- statement")) if(!statement.isBlank()) sql.execute(statement);
        }
    }
    private Movie movie() {return new Movie(1,550,"tt0137523","Example",2000);}
    @Test void existingLiteralStorageRemainsReadableUntilExplicitlyRetired() throws Exception {
        Path path=database(false);
        installAudit(path,"/evidence-storage-v1.sql");
        try(var repository=new EnrichmentRepository(path)) {
            repository.save(movie(),"TMDB",TmdbCreditsSource.parse(movie(),tmdb(2)));
            repository.verify();
            assertTrue(repository.report().path("literalAuditAvailable").asBoolean());
            assertTrue(repository.scalar("SELECT count(*) FROM enrichment_literal")>0);
        }
    }
    private Snapshot tmdb(int castCount) {
        var data=JSON.createObjectNode().put("id",550);var cast=data.putArray("cast");
        for(int i=0;i<castCount;i++) cast.addObject().put("id",7).put("name","Same person").put("character","Role "+i).put("order",i).put("credit_id","cast-"+i);
        var crew=data.putArray("crew");crew.addObject().put("id",7).put("name","Same person").put("department","Costume & Make-Up").put("job","Makeup Artist").put("credit_id","crew-1");
        crew.addObject().put("id",7).put("name","Same person").put("department","Directing").put("job","Director").put("credit_id","crew-2");
        return Snapshot.of("TMDB","550","https://api.themoviedb.org/3/movie/550/credits",data);
    }
    @Test void importsAndExportsStructuredCatalogWithoutRecreatingSourceAudit() throws Exception {
        Path path=database(false);
        try(var repository=new EnrichmentRepository(path)) {
            Batch batch=TmdbCreditsSource.parse(movie(),tmdb(12));
            repository.save(movie(),"TMDB",batch);
            repository.save(movie(),"TMDB",batch);
            repository.failed(movie(),"TMDB","ERROR","HTTP_500",List.of(tmdb(12)));
            repository.verify();
            assertEquals(14,repository.scalar("SELECT count(*) FROM enrichment_credit WHERE active=1"));
            assertEquals(1,repository.scalar("SELECT count(*) FROM enrichment_state WHERE last_success IS NOT NULL"));
            assertEquals(0,repository.scalar("SELECT count(*) FROM sqlite_master WHERE name IN ('enrichment_snapshot','enrichment_evidence_record','enrichment_evidence','enrichment_literal')"));
            assertFalse(repository.report().path("sourceAuditAvailable").asBoolean());
            assertTrue(repository.report().path("orphanCredits").isNull());
        }
        Path output=directory.resolve("structured.jsonl");
        var export=EnrichmentApplication.class.getDeclaredMethod("export",Path.class,Path.class);
        export.setAccessible(true);export.invoke(null,path,output);
        var lines=Files.readAllLines(output);
        assertTrue(lines.size()>=14);
        assertTrue(lines.stream().allMatch(line->line.contains("\"sourceAuditAvailable\":false")));
    }
    @Test void importsAllCreditsAndMultipleRolesWithoutCollapsingPeople() throws Exception {
        Batch batch=TmdbCreditsSource.parse(movie(),tmdb(25));assertEquals(27,batch.receivedCredits());assertEquals(27,batch.credits().size());
        try(var repository=new EnrichmentRepository(database())) {
            repository.save(movie(),"TMDB",batch);repository.verify();
            assertEquals(27,repository.scalar("SELECT COUNT(*) FROM enrichment_credit WHERE active=1"));
            assertEquals(1,repository.scalar("SELECT COUNT(*) FROM enrichment_person"));
            assertEquals(25,repository.scalar("SELECT COUNT(DISTINCT character_name) FROM enrichment_credit WHERE kind='CAST'"));
            assertEquals(2,repository.scalar("SELECT COUNT(DISTINCT job) FROM enrichment_credit WHERE kind='CREW'"));
        }
    }
    @Test void repeatedImportPreservesEvidenceAndFailedRefreshPreservesLastGoodData() throws Exception {
        try(var repository=new EnrichmentRepository(database())) {
            Batch batch=TmdbCreditsSource.parse(movie(),tmdb(12));repository.save(movie(),"TMDB",batch);
            long evidence=repository.scalar("SELECT COUNT(*) FROM enrichment_evidence");
            assertEquals(1,repository.scalar("SELECT count(*) FROM sqlite_master WHERE name='enrichment_evidence' AND type='view'"));
            assertEquals(0,repository.scalar("SELECT count(*) FROM sqlite_master WHERE name='enrichment_literal'"));
            long transformations=repository.scalar("SELECT count(*) FROM enrichment_transformation");
            repository.save(movie(),"TMDB",batch);assertEquals(evidence,repository.scalar("SELECT COUNT(*) FROM enrichment_evidence"));
            assertEquals(0,repository.scalar("SELECT count(*) FROM enrichment_evidence WHERE literal_json IS NOT NULL"));
            assertEquals(transformations,repository.scalar("SELECT count(*) FROM enrichment_transformation"));
            assertTrue(repository.movies(Set.of(),100,"TMDB",false).isEmpty());
            assertEquals(1,repository.movies(Set.of(),100,"TMDB",true).size());
            repository.failed(movie(),"TMDB","ERROR","HTTP_500",List.of(tmdb(12)));
            assertEquals(1,repository.scalar("SELECT COUNT(*) FROM enrichment_issue WHERE issue='ERROR' AND detail='HTTP_500'"));
            assertEquals(14,repository.scalar("SELECT COUNT(*) FROM enrichment_credit WHERE active=1"));
            assertEquals(1,repository.scalar("SELECT COUNT(*) FROM enrichment_state WHERE last_success IS NOT NULL"));
            assertEquals(1,repository.movies(Set.of(),100,"TMDB",false).size());repository.verify();
        }
    }
    @Test void transactionRollbackAndProviderWithdrawalDoNotEraseOtherSources() throws Exception {
        try(var repository=new EnrichmentRepository(database())) {
            repository.save(movie(),"TMDB",TmdbCreditsSource.parse(movie(),tmdb(12)));
            Snapshot source=Snapshot.of("WIKIDATA","Q1","https://www.wikidata.org/wiki/Q1",JSON.createObjectNode());
            Person person=new Person(Map.of("WIKIDATA","Q2","TMDB","7"),"Same person",source,"/");
            Credit credit=new Credit("Q1$1",person,"CREW",null,"Editor",null,null,source,"/",JSON.createObjectNode(),null);
            repository.save(movie(),"WIKIDATA",new Batch(List.of(credit),List.of(),List.of(source),1,0,"SUCCESS",null));
            assertEquals(1,repository.scalar("SELECT COUNT(*) FROM enrichment_person"));
            Credit invalid=new Credit("bad",person,"CREW",null,"Editor",null,null,null,"/",JSON.createObjectNode(),null);
            assertThrows(NullPointerException.class,()->repository.save(movie(),"TMDB",new Batch(List.of(invalid),List.of(),List.of(),1,0,"SUCCESS",null)));
            assertEquals(14,repository.scalar("SELECT COUNT(*) FROM enrichment_credit WHERE active=1 AND provider='TMDB'"));
            repository.save(movie(),"TMDB",new Batch(List.of(),List.of(),List.of(tmdb(0)),0,0,"EMPTY",null));
            assertEquals(1,repository.scalar("SELECT COUNT(*) FROM enrichment_credit WHERE active=1 AND provider='WIKIDATA'"));
            assertEquals(14,repository.scalar("SELECT COUNT(*) FROM enrichment_credit WHERE active=0 AND provider='TMDB'"));
            repository.verify();
        }
    }
    @Test void nominationAndWinShareEventAndEditorialOriginRemainsUntouched() throws Exception {
        Path path=database();
        try(var repository=new EnrichmentRepository(path)) {
            Snapshot s=Snapshot.of("WIKIDATA","Q1","https://www.wikidata.org/wiki/Q1",JSON.createObjectNode());
            Person person=new Person(Map.of("WIKIDATA","Q2"),"Winner",s,"/");
            Award nomination=new Award("n","Q100","Example award",null,null,"+2020-00-00T00:00:00Z","NOMINATION",List.of(person),s,"/",JSON.createObjectNode(),null);
            Award win=new Award("w","Q100","Example award",null,"Q2020","+2020-02-01T00:00:00Z","WIN",List.of(person),s,"/",JSON.createObjectNode(),null);
            Award filmClaim=new Award("film","Q100","Example award",null,"Q2020","+2020-02-01T00:00:00Z","WIN",List.of(),s,"/",JSON.createObjectNode(),null);
            Award unknown=new Award("unknown",null,null,null,"Q2020","+2020-02-01T00:00:00Z","WIN",List.of(person),s,"/",JSON.createObjectNode(),"INCOMPLETE_AWARD");
            repository.save(movie(),"WIKIDATA",new Batch(List.of(),List.of(nomination,win,filmClaim,unknown),List.of(s),0,4,"SUCCESS",null));
            assertEquals(4,repository.scalar("SELECT COUNT(*) FROM enrichment_award WHERE provider='WIKIDATA'"));
            assertEquals(1,repository.scalar("SELECT COUNT(*) FROM enrichment_award_event WHERE won=1 AND nominated=1"));
            assertEquals(1,repository.scalar("SELECT COUNT(*) FROM enrichment_award WHERE source_key='unknown' AND reconciliation_status='PENDING'"));
            assertEquals(1,repository.scalar("SELECT COUNT(*) FROM movie_award WHERE source_kind='EDITORIAL' AND source_reference='curated.md'"));
            assertEquals(1,repository.scalar("SELECT COUNT(*) FROM enrichment_snapshot WHERE provider='EDITORIAL' AND fetched_at IS NULL"));repository.verify();
        }
    }
    @Test void incompleteCreditIsRetainedAndMalformedResponseDoesNotBecomeEmpty() throws Exception {
        Snapshot source=tmdb(0);((ObjectNode)source.data()).withArray("cast").addObject().put("character","Unknown extra");
        Batch batch=TmdbCreditsSource.parse(movie(),source);assertEquals(3,batch.receivedCredits());assertEquals("INCOMPLETE_CREDIT",batch.credits().getFirst().issue());
        assertThrows(IOException.class,()->TmdbCreditsSource.parse(movie(),Snapshot.of("TMDB","550","u",JSON.createObjectNode().put("id",550))));
        assertEquals(123000,SourceHttp.retryDelay("123",0));
    }
    @Test void longRetryAfterDefersWithoutAnotherRequest() throws Exception {
        var calls=new java.util.concurrent.atomic.AtomicInteger();
        var server=com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/",exchange->{calls.incrementAndGet();exchange.getResponseHeaders().set("Retry-After","120");exchange.sendResponseHeaders(429,-1);exchange.close();});server.start();
        try {
            SourceHttp http=new SourceHttp(directory.resolve("retry"),false);
            IOException failure=assertThrows(IOException.class,()->http.get("http://127.0.0.1:"+server.getAddress().getPort()+"/",null));
            assertTrue(failure.getMessage().startsWith("RETRY_AFTER_DEFERRED"));assertEquals(1,calls.get());
            assertThrows(IOException.class,()->http.get("http://127.0.0.1:"+server.getAddress().getPort()+"/other",null));assertEquals(1,calls.get());
            SourceHttp restarted=new SourceHttp(directory.resolve("retry"),false);
            assertThrows(IOException.class,()->restarted.get("http://127.0.0.1:"+server.getAddress().getPort()+"/restart",null));assertEquals(1,calls.get());
        } finally {server.stop(0);}
    }
    @Test void differentCeremoniesInSameYearRemainDistinctAndYearOnlyClaimIsPending() throws Exception {
        try(var repository=new EnrichmentRepository(database())) {
            Snapshot source=Snapshot.of("WIKIDATA","Q1","https://www.wikidata.org/wiki/Q1",JSON.createObjectNode());
            Award first=new Award("a","Q100","Award",null,"Q10","+2020-01-01T00:00:00Z","WIN",List.of(),source,"/",JSON.createObjectNode(),null);
            Award second=new Award("b","Q100","Award",null,"Q11","+2020-12-01T00:00:00Z","WIN",List.of(),source,"/",JSON.createObjectNode(),null);
            Award uncertain=new Award("c","Q100","Award",null,null,"+2020-00-00T00:00:00Z","WIN",List.of(),source,"/",JSON.createObjectNode(),null);
            repository.save(movie(),"WIKIDATA",new Batch(List.of(),List.of(first,second,uncertain),List.of(source),0,3,"SUCCESS",null));
            assertEquals(2,repository.scalar("SELECT COUNT(*) FROM enrichment_award_event WHERE won=1"));
            assertEquals(1,repository.scalar("SELECT COUNT(*) FROM enrichment_award WHERE source_key='c' AND reconciliation_status='PENDING'"));
        }
    }
    @Test void migrationWaitsForConcurrentWriterWithoutReadToWriteUpgradeDeadlock() throws Exception {
        Path path=database();var pool=java.util.concurrent.Executors.newSingleThreadExecutor();
        try(var writer=DriverManager.getConnection("jdbc:sqlite:"+path);var statement=writer.createStatement()) {
            statement.execute("BEGIN IMMEDIATE");statement.execute("UPDATE movie SET canonical_title='Concurrent title' WHERE id=1");
            var future=pool.submit(()->{try(var repository=new EnrichmentRepository(path)){return repository.scalar("SELECT COUNT(*) FROM movie WHERE canonical_title='Concurrent title'");}});
            Thread.sleep(150);statement.execute("COMMIT");assertEquals(1L,future.get(5,java.util.concurrent.TimeUnit.SECONDS));
        } finally {pool.shutdownNow();}
    }
    @Test void wikidataFindsAwardRecipientOutsideImportedCastAndIgnoresCareerAwards() throws Exception {
        SourceHttp fake=new SourceHttp(directory.resolve("http"),false) {
            @Override public JsonNode cached(String url,String token) throws IOException {
                boolean inverse=URLDecoder.decode(url,StandardCharsets.UTF_8).contains("?person ?predicate");
                String binding=inverse?"{\"film\":{\"value\":\"http://www.wikidata.org/entity/Q1\"},\"person\":{\"value\":\"http://www.wikidata.org/entity/Q2\"}}":"{\"kind\":{\"value\":\"TMDB\"},\"external\":{\"value\":\"550\"},\"item\":{\"value\":\"http://www.wikidata.org/entity/Q1\"}}";
                if(inverse) binding+=",{\"film\":{\"value\":\"http://www.wikidata.org/entity/Q1\"},\"person\":{\"value\":\"http://www.wikidata.org/entity/Q1\"}}";
                ObjectNode envelope=JSON.createObjectNode().put("fetchedAt",Instant.now().toString());envelope.set("data",JSON.readTree("{\"results\":{\"bindings\":["+binding+"]}}"));return envelope;
            }
            @Override public JsonNode get(String url,String token) throws IOException {
                var response=JSON.createObjectNode();var entities=response.putObject("entities");
                String requested=URLDecoder.decode(url.substring(url.indexOf("&ids=")+5),StandardCharsets.UTF_8);
                for(String id:requested.split("\\|")) {
                    var entity=entities.putObject(id).put("id",id).put("lastrevid",100);entity.putObject("labels").putObject("en").put("value",id.equals("Q2")?"Unlisted recipient":"Label "+id);
                    var claims=entity.putObject("claims");
                    if(id.equals("Q1")) {
                        claims.putArray("P4947").add(JSON.readTree("{\"mainsnak\":{\"datavalue\":{\"value\":\"550\"}}}"));
                        claims.putArray("P166").add(awardStatement("Q1$self","Q102","Q1"));
                    }
                    if(id.equals("Q2")) {
                        claims.putArray("P4985").add(JSON.readTree("{\"mainsnak\":{\"datavalue\":{\"value\":\"7\"}}}"));
                        var work=(ObjectNode)awardStatement("Q2$work","Q100","Q1");
                        var qualifiers=(ObjectNode)work.get("qualifiers");
                        qualifiers.withArray("P1686").add(JSON.readTree("{\"datavalue\":{\"value\":{\"id\":\"Q3\"}}}"));
                        qualifiers.putArray("P585").add(JSON.readTree("{\"datavalue\":{\"value\":{\"time\":\"+2000-00-00T00:00:00Z\"}}}")).add(JSON.readTree("{\"datavalue\":{\"value\":{\"time\":\"+2002-00-00T00:00:00Z\"}}}"));
                        claims.putArray("P166").add(work).add(awardStatement("Q2$career","Q101",null));
                    }
                }return response;
            }
        };
        WikidataSource source=new WikidataSource(fake,directory.resolve("wiki"));source.prepare(List.of(movie()));Batch batch=source.load(movie());
        assertEquals(0,batch.credits().size());assertEquals(2,batch.awards().size());
        Award work=batch.awards().stream().filter(award->award.sourceKey().equals("Q2$work")).findFirst().orElseThrow();
        assertEquals("Unlisted recipient",work.recipients().getFirst().name());
        assertEquals("7",work.recipients().getFirst().ids().get("TMDB"));
        assertNull(work.date());assertEquals("MULTIPLE_AWARD_DATES",work.issue());
        try(var repository=new EnrichmentRepository(database())) {
            repository.save(movie(),"WIKIDATA",batch);repository.verify();
            assertEquals(2,repository.scalar("SELECT COUNT(*) FROM enrichment_award WHERE provider='WIKIDATA'"));
            assertEquals(0,repository.scalar("SELECT COUNT(*) FROM enrichment_person_id WHERE provider='WIKIDATA' AND external_id='Q1'"));
        }
    }
    @Test void wikidataPersonIdentityUsesOnlyLabelsAndExternalIdentifiersWithRawBindings() throws Exception {
        var fullPersonRequests=new java.util.concurrent.atomic.AtomicInteger();
        SourceHttp fake=new SourceHttp(directory.resolve("minimal-http"),false) {
            @Override public JsonNode cached(String url,String token) throws IOException {
                String query=URLDecoder.decode(url,StandardCharsets.UTF_8);String rows;
                if(query.contains("SELECT ?item ?label")) rows="{\"item\":{\"value\":\"http://www.wikidata.org/entity/Q2\"},\"label\":{\"value\":\"Person\"},\"tmdb\":{\"value\":\"7\"},\"imdb\":{\"value\":\"nm0000007\"}}";
                else if(query.contains("?person ?predicate")) rows="";
                else rows="{\"kind\":{\"value\":\"TMDB\"},\"external\":{\"value\":\"550\"},\"item\":{\"value\":\"http://www.wikidata.org/entity/Q1\"}}";
                var envelope=JSON.createObjectNode().put("fetchedAt",Instant.now().toString());envelope.set("data",JSON.readTree("{\"results\":{\"bindings\":["+rows+"]}}"));return envelope;
            }
            @Override public JsonNode get(String url,String token) throws IOException {
                if(url.contains("Q2")) fullPersonRequests.incrementAndGet();
                return JSON.readTree("{\"entities\":{\"Q1\":{\"id\":\"Q1\",\"lastrevid\":2,\"claims\":{\"P4947\":[{\"mainsnak\":{\"datavalue\":{\"value\":\"550\"}}}],\"P57\":[{\"id\":\"Q1$director\",\"mainsnak\":{\"datavalue\":{\"value\":{\"id\":\"Q2\"}}}}]}}}}");
            }
        };
        var source=new WikidataSource(fake,directory.resolve("minimal-wiki"));source.prepare(List.of(movie()));Batch batch=source.load(movie());
        Person person=batch.credits().getFirst().person();assertEquals("Person",person.name());assertEquals("7",person.ids().get("TMDB"));
        assertEquals("nm0000007",person.ids().get("IMDB"));assertNull(person.source().revision());
        assertEquals(1,person.source().data().path("_sourceBindings").size());assertEquals(0,fullPersonRequests.get());
    }
    @Test void characterLabelsHavePersistentSupportEvidence() throws Exception {
        SourceHttp fake=new SourceHttp(directory.resolve("characters-http"),false) {
            @Override public JsonNode cached(String url,String token) throws IOException {
                String query=URLDecoder.decode(url,StandardCharsets.UTF_8);String rows;
                if(query.contains("SELECT ?item ?label")) rows="{\"item\":{\"value\":\"http://www.wikidata.org/entity/Q2\"},\"label\":{\"value\":\"Actor\"}},{\"item\":{\"value\":\"http://www.wikidata.org/entity/Q3\"},\"label\":{\"value\":\"Character\"}}";
                else if(query.contains("?person ?predicate")) rows="";
                else rows="{\"kind\":{\"value\":\"TMDB\"},\"external\":{\"value\":\"550\"},\"item\":{\"value\":\"http://www.wikidata.org/entity/Q1\"}}";
                var envelope=JSON.createObjectNode().put("fetchedAt",Instant.now().toString());envelope.set("data",JSON.readTree("{\"results\":{\"bindings\":["+rows+"]}}"));return envelope;
            }
            @Override public JsonNode get(String url,String token) throws IOException {
                var data=JSON.readTree("{\"entities\":{\"Q1\":{\"id\":\"Q1\",\"lastrevid\":2,\"claims\":{\"P4947\":[{\"mainsnak\":{\"datavalue\":{\"value\":\"550\"}}}],\"P161\":[{\"id\":\"Q1$actor\",\"mainsnak\":{\"datavalue\":{\"value\":{\"id\":\"Q2\"}}},\"qualifiers\":{\"P453\":[{\"datavalue\":{\"value\":{\"id\":\"Q3\"}}}]}}]}}}}");
                var qualifiers=(ObjectNode)data.path("entities").path("Q1").path("claims").path("P161").get(0).path("qualifiers");
                qualifiers.putArray("P4633").add(JSON.readTree("{\"datavalue\":{\"value\":\"Literal role 1\"}}")).add(JSON.readTree("{\"datavalue\":{\"value\":\"Literal role 2\"}}"));
                qualifiers.putArray("P1545").add(JSON.readTree("{\"datavalue\":{\"value\":\"1\"}}")).add(JSON.readTree("{\"datavalue\":{\"value\":\"2\"}}"));
                return data;
            }
        };
        var source=new WikidataSource(fake,directory.resolve("characters-wiki"));source.prepare(List.of(movie()));Batch batch=source.load(movie());
        assertEquals("Character / Literal role 1 / Literal role 2",batch.credits().getFirst().character());
        assertNull(batch.credits().getFirst().order());assertEquals("MULTIPLE_BILLING_ORDINALS",batch.credits().getFirst().issue());
        try(var repository=new EnrichmentRepository(database())) {
            repository.save(movie(),"WIKIDATA",batch);repository.verify();
            assertEquals(1,repository.scalar("SELECT COUNT(*) FROM enrichment_evidence e JOIN enrichment_snapshot s ON s.id=e.snapshot_id WHERE e.fact_kind='CREDIT' AND s.entity_id='Q3'"));
        }
    }
    @Test void conflictingMovieIdentifiersRetainEntityEvidenceForReview() throws Exception {
        SourceHttp fake=new SourceHttp(directory.resolve("conflict-http"),false) {
            @Override public JsonNode cached(String url,String token) throws IOException {
                boolean inverse=URLDecoder.decode(url,StandardCharsets.UTF_8).contains("?person ?predicate");
                String rows=inverse?"":"{\"kind\":{\"value\":\"TMDB\"},\"external\":{\"value\":\"550\"},\"item\":{\"value\":\"http://www.wikidata.org/entity/Q1\"}}";
                var envelope=JSON.createObjectNode().put("fetchedAt",Instant.now().toString());envelope.set("data",JSON.readTree("{\"results\":{\"bindings\":["+rows+"]}}"));return envelope;
            }
            @Override public JsonNode get(String url,String token) throws IOException {
                return JSON.readTree("{\"entities\":{\"Q1\":{\"id\":\"Q1\",\"lastrevid\":9,\"claims\":{\"P4947\":[{\"mainsnak\":{\"datavalue\":{\"value\":\"999\"}}}]}}}}");
            }
        };
        var source=new WikidataSource(fake,directory.resolve("conflict-wiki"));source.prepare(List.of(movie()));
        IOException error=assertThrows(IOException.class,()->source.load(movie()));assertEquals("CONFLICTING_WIKIDATA_EXTERNAL_IDS_Q1",error.getMessage());
        assertTrue(source.failureEvidence().stream().anyMatch(snapshot->snapshot.entityId().equals("Q1")&&"9".equals(snapshot.revision())));
        try(var repository=new EnrichmentRepository(database())) {
            repository.failed(movie(),"WIKIDATA","AMBIGUOUS",error.getMessage(),source.failureEvidence());
            assertEquals(1,repository.scalar("SELECT COUNT(*) FROM enrichment_snapshot WHERE entity_id='Q1' AND revision='9'"));
            assertEquals(0,repository.scalar("SELECT COUNT(*) FROM enrichment_credit"));repository.verify();
        }
    }
    private static JsonNode awardStatement(String key,String category,String work) throws IOException {
        ObjectNode statement=(ObjectNode)JSON.readTree("{\"id\":\""+key+"\",\"mainsnak\":{\"datavalue\":{\"value\":{\"id\":\""+category+"\"}}},\"qualifiers\":{}}");
        if(work!=null) ((ObjectNode)statement.get("qualifiers")).putArray("P1686").add(JSON.readTree("{\"datavalue\":{\"value\":{\"id\":\""+work+"\"}}}"));return statement;
    }
}
