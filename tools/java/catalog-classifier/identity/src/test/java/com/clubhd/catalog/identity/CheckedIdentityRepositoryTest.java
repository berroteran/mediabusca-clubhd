package com.clubhd.catalog.identity;

import com.clubhd.catalog.identity.IdentityApplication.Decision;
import com.clubhd.catalog.identity.IdentityRepository.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class CheckedIdentityRepositoryTest {
    @TempDir Path dir;
    Path file,cache;
    private static final String POST="https://club-hd.com/threads/daddio.1/";
    private static final String API="https://api.themoviedb.org/3";
    private static final String DETAIL="?language=en-US&append_to_response=credits,external_ids,alternative_titles,translations,release_dates";
    private static final List<String> INPUT=List.of("canonical_title","normalized_title","release_year","release_label","normalized_key","english_title","international_title","original_title","imdb_id","tmdb_id","matched_title","match_status");

    @BeforeEach void database()throws Exception {
        file=dir.resolve("catalog.db");cache=dir.resolve("cache");Files.createDirectories(cache);
        try(var db=connect();var s=db.createStatement()) {
            s.execute("CREATE TABLE movie(id INTEGER PRIMARY KEY,canonical_title TEXT,release_year INTEGER,release_label TEXT,normalized_key TEXT,normalized_title TEXT,english_title TEXT,international_title TEXT,original_title TEXT,imdb_id TEXT,tmdb_id INTEGER,matched_title TEXT,match_status TEXT,match_confidence REAL,match_updated_at TEXT,checked INTEGER NOT NULL DEFAULT 0 CHECK(checked IN(0,1)))");
            s.execute("INSERT INTO movie(id,canonical_title,release_year,release_label,normalized_key,normalized_title,match_status,match_confidence,match_updated_at) VALUES(1,'Daddio',2023,'2023','daddio|2023','daddio','NOT_FOUND',0.0,'old')");
            s.execute("CREATE TABLE source_link(id INTEGER PRIMARY KEY,movie_id INTEGER REFERENCES movie(id),source_url TEXT,source_title TEXT)");
            s.execute("INSERT INTO source_link VALUES(1,1,'"+POST+"','Daddio (2023)')");
            s.execute("CREATE VIEW external_match AS SELECT id movie_id,tmdb_id,imdb_id,matched_title,match_confidence confidence,match_status status,match_updated_at updated_at FROM movie WHERE match_status IS NOT NULL");
            String json=String.join(",",INPUT.stream().map(name->"'"+name+"',"+name).toList());
            s.execute("CREATE VIEW movie_identity_input AS SELECT id movie_id,json_object("+json+") identity_json FROM movie");
            s.execute("CREATE TABLE movie_identity_check(id INTEGER PRIMARY KEY,movie_id INTEGER REFERENCES movie(id),run_id TEXT,checked_at TEXT,result TEXT CHECK(result IN('PASS','REJECT','ERROR')),rule TEXT,identity_json TEXT,verified_imdb_id TEXT,verified_tmdb_id INTEGER,evidence_json TEXT,UNIQUE(run_id,movie_id))");
            s.execute("CREATE TRIGGER fixture_checked_guard BEFORE UPDATE OF checked ON movie WHEN NEW.checked=1 BEGIN SELECT CASE WHEN NOT EXISTS(SELECT 1 FROM movie_identity_check proof JOIN movie_identity_input input ON input.movie_id=proof.movie_id WHERE proof.movie_id=NEW.id AND proof.result='PASS' AND proof.identity_json=input.identity_json AND proof.verified_imdb_id IS NULLIF(trim(NEW.imdb_id),'') AND proof.verified_tmdb_id IS NEW.tmdb_id AND (NEW.imdb_id IS NOT NULL OR NEW.tmdb_id IS NOT NULL) AND NOT EXISTS(SELECT 1 FROM movie_identity_check rejected WHERE rejected.movie_id=proof.movie_id AND rejected.id>proof.id AND rejected.result='REJECT')) THEN RAISE(ABORT,'NO_CURRENT_PASS') END; END");
            s.execute("CREATE TRIGGER fixture_identity_reset AFTER UPDATE OF "+String.join(",",INPUT)+" ON movie WHEN "+String.join(" OR ",INPUT.stream().map(n->"NEW."+n+" IS NOT OLD."+n).toList())+" BEGIN UPDATE movie SET checked=0 WHERE id=NEW.id; END");
        }
    }
    private Connection connect()throws Exception{return DriverManager.getConnection("jdbc:sqlite:"+file);}
    private void sql(String value)throws Exception{try(var db=connect();var s=db.createStatement()){s.execute(value);}}
    private Seed seed()throws Exception{try(var repo=new IdentityRepository(file,true)){return repo.sourceSeed(1).orElseThrow();}}
    private int checked()throws Exception{try(var db=connect();var s=db.createStatement();var r=s.executeQuery("SELECT checked FROM movie WHERE id=1")){return r.getInt(1);}}
    private String scalar(String query)throws Exception{try(var db=connect();var s=db.createStatement();var r=s.executeQuery(query)){return r.getString(1);}}
    private Path snapshot(Path folder,String url,String body)throws Exception {
        Files.createDirectories(folder);String key=EvidenceStore.sha(url.getBytes(StandardCharsets.UTF_8));Path binary=folder.resolve(key+".body.gz"),meta=folder.resolve(key+".json");
        try(var zip=new GZIPOutputStream(Files.newOutputStream(binary))){zip.write(body.getBytes(StandardCharsets.UTF_8));}
        var json=EvidenceStore.JSON.createObjectNode().put("url",url).put("status",200).put("fetchedAt","2026-11-29T12:00:00Z").put("sha256",EvidenceStore.sha(body.getBytes(StandardCharsets.UTF_8))).put("bodyFile",binary.getFileName().toString()).put("bodyEncoding","gzip");
        Files.writeString(meta,json.toString());return meta;
    }
    private String postHtml(String name,int year,String imdb) {
        return "<h1 class='p-title-value'>"+name+" ("+year+")</h1><article class='message message-threadStarter'><div class='message-body'><div class='bbWrapper'>Título original: "+name+"<br>Año: "+year+"<br>Director: Christy Hall<br>Reparto: Sean Penn, Dakota Johnson<br>"+(imdb==null?"":"<a href='https://www.imdb.com/title/"+imdb+"/'>IMDb</a>")+"</div></div></article>";
    }
    private void provider(int id,String imdb,String title,int year)throws Exception {
        snapshot(cache,API+"/movie/"+id+DETAIL,"{\"id\":"+id+",\"title\":\""+title+"\",\"original_title\":\""+title+"\",\"release_date\":\""+year+"-09-01\",\"imdb_id\":\""+imdb+"\",\"external_ids\":{\"imdb_id\":\""+imdb+"\"},\"credits\":{\"cast\":[{\"id\":1,\"name\":\"Sean Penn\"},{\"id\":2,\"name\":\"Dakota Johnson\"}],\"crew\":[{\"id\":3,\"job\":\"Director\",\"name\":\"Christy Hall\"}]}}");
        snapshot(cache,API+"/find/"+imdb+"?external_source=imdb_id&language=en-US","{\"movie_results\":[{\"id\":"+id+"}],\"tv_results\":[],\"tv_episode_results\":[]}");
    }
    private Decision valid()throws Exception {
        Path source=snapshot(cache,POST,postHtml("Daddio",2023,"tt7461686"));provider(843416,"tt7461686","Daddio",2023);
        var store=new EvidenceStore(cache,true);var post=new PostReader(store).read(POST);var movie=new TmdbLookup(store,"fixture").byImdb("tt7461686").movies().getFirst();
        Seed input=seed();Set<String>evidence=new LinkedHashSet<>(movie.evidence());evidence.add(source.toString());
        return new Decision(1,input.fingerprint(),"VERIFIED_BY_ID","SOURCE_ID_CROSSCHECKED_CONTEXT_V4",movie.id(),movie.imdbId(),"Daddio",2023,input,List.of(post),List.of(movie),List.of("Daddio"),List.of(2023),List.copyOf(evidence),List.of(),List.of(),true,List.of());
    }
    private Decision attempt(String status)throws Exception {
        Seed input=seed();return new Decision(1,input.fingerprint(),status,"PROVIDER_UNAVAILABLE_V4",null,null,null,null,input,List.of(),List.of(),List.of(input.title()),List.of(input.year()),List.of(),List.of("HTTP_429"),List.of(),false,List.of());
    }
    private Map<String,Integer>apply(String run,Decision d)throws Exception{try(var repo=new IdentityRepository(file,false)){return repo.apply(run,"manifest",List.of(d));}}
    private void existing()throws Exception{sql("UPDATE movie SET tmdb_id=843416,imdb_id='tt7461686',matched_title='Daddio',match_status='MATCHED' WHERE id=1");}

    @Test void legacySeedSerializationPreservesTheExactV4Fingerprint()throws Exception {
        Seed old=new Seed(1,"Daddio",2026,"2026","daddio|2026","AMBIGUOUS",null,null,"Daddio",0.8,"old",List.of(new Link(1,"https://club-hd.com/threads/test.1/","Daddio (2026) 1080p")),null);
        assertEquals("67e5dffa3282fe4122b11e7462ab079eab129f33a5509b6696b192830f011455",EvidenceStore.sha(EvidenceStore.JSON.writeValueAsBytes(old)));
        assertFalse(EvidenceStore.JSON.valueToTree(old).has("checked"));assertFalse(EvidenceStore.JSON.valueToTree(old).has("identityJson"));
    }
    @Test void partialCheckedSchemaFailsClosed()throws Exception {
        sql("DROP VIEW movie_identity_input");assertThrows(SQLException.class,()->new IdentityRepository(file,true));
    }
    @Test void auditMarkerWithoutCheckedAlsoFailsClosed()throws Exception {
        Path partial=dir.resolve("partial.db");try(var db=DriverManager.getConnection("jdbc:sqlite:"+partial);var s=db.createStatement()) {
            s.execute("CREATE TABLE movie(id INTEGER PRIMARY KEY)");s.execute("CREATE TABLE movie_identity_check(id INTEGER PRIMARY KEY)");
        }
        assertThrows(SQLException.class,()->new IdentityRepository(partial,true));
    }
    @Test void workQueuesSeparateExistingValidationFromMissingIds()throws Exception {
        existing();try(var repo=new IdentityRepository(file,true)){assertEquals(1,repo.validationCandidates(Set.of()).size());assertTrue(repo.missingIdentityCandidates(Set.of()).isEmpty());}
        sql("UPDATE movie SET imdb_id='invalid' WHERE id=1");try(var repo=new IdentityRepository(file,true)){assertEquals(1,repo.missingIdentityCandidates(Set.of()).size());assertTrue(repo.validationCandidates(Set.of()).isEmpty());}
    }
    @Test void passWritesTheCurrentViewProofAndCheckedAtomically()throws Exception {
        existing();Decision d=valid();assertEquals(1,apply("pass",d).get("CHECK_PASS"));assertEquals(1,checked());
        assertEquals(scalar("SELECT identity_json FROM movie_identity_input"),scalar("SELECT identity_json FROM movie_identity_check WHERE result='PASS'"));
        assertEquals("tt7461686",scalar("SELECT verified_imdb_id FROM movie_identity_check"));
        try(var repo=new IdentityRepository(file,true)){assertTrue(repo.pending(Set.of()).isEmpty());assertEquals(1,repo.sourceSeed(1).orElseThrow().checked());}
    }
    @Test void editedEnglishTitleInvalidatesAnOldProposalFingerprint()throws Exception {
        Decision d=valid();sql("UPDATE movie SET english_title='Changed title' WHERE id=1");assertEquals(1,apply("stale",d).get("SKIPPED_CONCURRENT_CHANGE"));assertEquals(0,checked());assertEquals("0",scalar("SELECT count(*) FROM movie_identity_check"));
    }
    @Test void modernStoredIdsAreVisibleEvenWhenTheCompatibilityViewHidesNullStatus()throws Exception {
        existing();sql("UPDATE movie SET match_status=NULL WHERE id=1");assertEquals("0",scalar("SELECT count(*) FROM external_match"));
        assertEquals(843416,seed().oldTmdbId());assertEquals("tt7461686",seed().oldImdbId());
        assertEquals(1,apply("hidden-status",valid()).get("CHECK_PASS"));
        try(var repo=new IdentityRepository(file,false)){assertEquals(1,repo.rollback("hidden-status").get("ROLLED_BACK"));}
        assertNull(scalar("SELECT match_status FROM movie"));assertEquals("843416",scalar("SELECT tmdb_id FROM movie"));assertEquals(0,checked());
    }
    @Test void occupiedIdentifiersRejectWithoutReplacingIdentityOrDerivedData()throws Exception {
        sql("UPDATE movie SET tmdb_id=999,imdb_id='tt0000009',match_status='MATCHED' WHERE id=1");sql("CREATE TABLE enrichment_credit(movie_id INTEGER,active INTEGER)");sql("INSERT INTO enrichment_credit VALUES(1,1)");
        assertEquals(1,apply("conflict",valid()).get("CHECK_REJECT"));assertEquals("999",scalar("SELECT tmdb_id FROM movie"));assertEquals("tt0000009",scalar("SELECT imdb_id FROM movie"));assertEquals("1",scalar("SELECT count(*) FROM enrichment_credit"));assertEquals(0,checked());assertEquals("REJECT",scalar("SELECT result FROM movie_identity_check"));
    }
    @Test void nonPositiveStoredIdIsQueuedButNotSilentlyOverwritten()throws Exception {
        sql("UPDATE movie SET tmdb_id=-1 WHERE id=1");assertEquals(1,apply("bad-id",valid()).get("CHECK_REJECT"));assertEquals("-1",scalar("SELECT tmdb_id FROM movie"));assertEquals(0,checked());
    }
    @Test void transientErrorPreservesOnlyAnAlreadyValidCurrentPass()throws Exception {
        apply("pass",valid());assertEquals(1,apply("retry",attempt("INCOMPLETE")).get("CHECK_ERROR_PRESERVED"));assertEquals(1,checked());assertEquals("ERROR",scalar("SELECT result FROM movie_identity_check ORDER BY id DESC LIMIT 1"));
    }
    @Test void aLateRejectForAnOldInputDoesNotInvalidateTheCurrentIdentityPass()throws Exception {
        apply("first",valid());String old=scalar("SELECT identity_json FROM movie_identity_input");sql("UPDATE movie SET english_title='Daddio' WHERE id=1");apply("fresh",valid());
        try(var db=connect();var p=db.prepareStatement("INSERT INTO movie_identity_check(movie_id,run_id,checked_at,result,rule,identity_json,evidence_json) VALUES(1,'old-reject','now','REJECT','OLD_INPUT',?,'{}')")){p.setString(1,old);p.executeUpdate();}
        assertEquals(1,apply("transient",attempt("INCOMPLETE")).get("CHECK_ERROR_PRESERVED"));assertEquals(1,checked());
    }
    @Test void errorCannotCreateAFirstCheckedPass()throws Exception {
        assertEquals(1,apply("retry",attempt("INCOMPLETE")).get("CHECK_ERROR"));assertEquals(0,checked());assertEquals("0",scalar("SELECT count(*) FROM movie_identity_check WHERE result='PASS'"));
    }
    @Test void checkedStateAloneIsNeverAProof()throws Exception {
        assertThrows(SQLException.class,()->sql("UPDATE movie SET checked=1 WHERE id=1"));
    }
    @Test void oldUncheckedDecisionCannotBeReusedAfterSuccessfulValidation()throws Exception {
        Decision d=valid();apply("first",d);assertEquals(1,apply("other",d).get("SKIPPED_CONCURRENT_CHANGE"));assertEquals("1",scalar("SELECT count(*) FROM movie_identity_check"));
    }
    @Test void rollbackInvalidatesTheFlagWithoutRetiringUnchangedDerivedIdentity()throws Exception {
        existing();apply("pass",valid());sql("CREATE TABLE enrichment_credit(movie_id INTEGER,active INTEGER)");sql("INSERT INTO enrichment_credit VALUES(1,1)");
        try(var repo=new IdentityRepository(file,false)){assertEquals(1,repo.rollback("pass").get("ROLLED_BACK"));}
        assertEquals(0,checked());assertEquals("843416",scalar("SELECT tmdb_id FROM movie"));assertEquals("REJECT",scalar("SELECT result FROM movie_identity_check ORDER BY id DESC LIMIT 1"));assertThrows(SQLException.class,()->sql("UPDATE movie SET checked=1 WHERE id=1"));
    }

    private Decision imdbOnly()throws Exception {
        sql("UPDATE movie SET canonical_title='Die Hart 2: Die Harter',normalized_title='die hart 2 die harter',release_year=2024,release_label='2024',normalized_key='die hart 2 die harter|2024' WHERE id=1");
        Path source=snapshot(cache,POST,postHtml("Die Hart 2: Die Harter",2024,null));
        String id="tt32094375",ref="imdb-dataset:sha256:"+"a".repeat(64)+"#title.basics.tsv:line=2";
        var row=new ImdbIndex.ImdbTitle(id,"Die Hart 2: Die Harter","Die Hart 2: Die Harter","movie",2024,List.of("Die Hart 2: Die Harter"),List.of(id+"\tmovie\tDie Hart 2: Die Harter\tDie Hart 2: Die Harter\t0\t2024\t\\N\t92\tAction,Comedy"),List.of(ref));
        Path find=snapshot(cache,API+"/find/"+id+"?external_source=imdb_id&language=en-US","{\"movie_results\":[],\"tv_results\":[],\"tv_episode_results\":[]}");
        var post=new PostReader(new EvidenceStore(cache,true)).read(POST);Seed input=seed();
        return new Decision(1,input.fingerprint(),"IDENTIFIED_IMDB_ONLY","DOCUMENTED_IMDB_WITHOUT_TMDB_V4",null,id,row.primaryTitle(),2024,input,List.of(post),List.of(),List.of(row.primaryTitle()),List.of(2024),List.of(source.toString(),find.toString(),ref),List.of(),List.of(),true,List.of(row));
    }
    @Test void imdbOnlyCanPassWithoutInventingTmdbAndRemainsInMissingQueue()throws Exception {
        assertEquals(1,apply("imdb",imdbOnly()).get("CHECK_PASS"));assertEquals(1,checked());assertNull(scalar("SELECT tmdb_id FROM movie"));assertNull(scalar("SELECT match_confidence FROM movie"));
        try(var repo=new IdentityRepository(file,true)){assertEquals(1,repo.missingIdentityCandidates(Set.of()).size());}
        assertEquals(1,apply("unavailable-tmdb",attempt("NO_CANDIDATE")).get("CHECK_ERROR_PRESERVED"));assertEquals(1,checked());
    }
    @Test void imdbOnlyCannotCoverAnAlreadyPresentTmdbId()throws Exception {
        Decision d=imdbOnly();sql("UPDATE movie SET tmdb_id=843416 WHERE id=1");Seed fresh=seed();d=new Decision(d.movieId(),fresh.fingerprint(),d.status(),d.rule(),d.tmdbId(),d.imdbId(),d.title(),d.resolvedReleaseYear(),fresh,d.posts(),d.candidates(),d.aliases(),d.years(),d.evidence(),d.reasons(),d.queries(),d.complete(),d.imdbRows());
        assertEquals(1,apply("imdb",d).get("CHECK_REJECT"));assertEquals(0,checked());assertEquals("843416",scalar("SELECT tmdb_id FROM movie"));
    }
    @Test void forgedImdbRowCannotSetChecked()throws Exception {
        Decision d=imdbOnly();var bad=d.imdbRows().getFirst();var forged=new ImdbIndex.ImdbTitle(bad.id(),bad.primaryTitle(),bad.originalTitle(),bad.type(),1999,bad.matchedAliases(),bad.rawRows(),bad.evidence());
        var proposal=new Decision(d.movieId(),d.fingerprint(),d.status(),d.rule(),d.tmdbId(),d.imdbId(),d.title(),d.resolvedReleaseYear(),d.input(),d.posts(),d.candidates(),d.aliases(),d.years(),d.evidence(),d.reasons(),d.queries(),d.complete(),List.of(forged));
        assertEquals(1,apply("forged",proposal).get("CHECK_ERROR"));assertEquals(0,checked());
    }
    @Test void omittingOneRequiredPrimaryPostCannotProducePass()throws Exception {
        sql("INSERT INTO source_link VALUES(2,1,'https://club-hd.com/threads/second.2/','Daddio (2023)')");
        assertEquals(1,apply("missing-source",valid()).get("CHECK_ERROR"));assertEquals(0,checked());
    }
    @Test void dtoBibliographyCannotAddYearsDirectorsCastOrTitlesBeyondRaw()throws Exception {
        Decision d=valid();var movie=d.candidates().getFirst();
        var altered=List.of(
            new TmdbLookup.ProviderMovie(movie.id(),movie.imdbId(),movie.titles(),List.of(2023,2099),movie.directors(),movie.actors(),movie.type(),movie.evidence(),null,movie.tmdbTitles(),List.of(2023,2099)),
            new TmdbLookup.ProviderMovie(movie.id(),movie.imdbId(),movie.titles(),movie.years(),List.of("Christy Hall","Invented Director"),movie.actors(),movie.type(),movie.evidence(),null,movie.tmdbTitles(),movie.tmdbYears()),
            new TmdbLookup.ProviderMovie(movie.id(),movie.imdbId(),movie.titles(),movie.years(),movie.directors(),List.of("Sean Penn","Dakota Johnson","Invented Actor"),movie.type(),movie.evidence(),null,movie.tmdbTitles(),movie.tmdbYears()),
            new TmdbLookup.ProviderMovie(movie.id(),movie.imdbId(),List.of("Daddio","Invented Alias"),movie.years(),movie.directors(),movie.actors(),movie.type(),movie.evidence(),null,List.of("Daddio","Invented Alias"),movie.tmdbYears()));
        int index=0;for(var forged:altered) {
            var proposal=new Decision(d.movieId(),d.fingerprint(),d.status(),d.rule(),d.tmdbId(),d.imdbId(),d.title(),d.resolvedReleaseYear(),d.input(),d.posts(),List.of(forged),d.aliases(),d.years(),d.evidence(),d.reasons(),d.queries(),true,d.imdbRows());
            assertEquals(1,apply("raw-projection-"+(index++),proposal).get("CHECK_ERROR"));assertEquals(0,checked());
        }
    }
    @Test void semanticDtoErrorWithHttp200CrossIdConflictRevokesPass()throws Exception {
        Decision first=valid();apply("first",first);var movie=first.candidates().getFirst();
        String body="{\"id\":843416,\"title\":\"Daddio\",\"original_title\":\"Daddio\",\"release_date\":\"2023-09-01\",\"imdb_id\":\"tt7461686\",\"external_ids\":{\"imdb_id\":\"tt9999999\"},\"credits\":{\"cast\":[],\"crew\":[]}}";
        Path raw=snapshot(dir.resolve("conflicting"),API+"/movie/843416"+DETAIL,body);Seed current=seed();
        var contradictory=new TmdbLookup.ProviderMovie(movie.id(),"tt9999999",movie.titles(),movie.years(),movie.directors(),movie.actors(),"MOVIE",List.of(raw.toString()),"CONFLICTING_TMDB_IMDB_FIELDS");
        Set<String>refs=new LinkedHashSet<>();refs.add(first.posts().getFirst().snapshotPath());refs.add(raw.toString());
        var attempt=new Decision(1,current.fingerprint(),"INCOMPLETE","PROVIDER_CONFLICT",null,null,null,null,current,first.posts(),List.of(contradictory),first.aliases(),first.years(),List.copyOf(refs),List.of(),List.of(),false,List.of());
        assertEquals(1,apply("http200-conflict",attempt).get("CHECK_REJECT"));assertEquals(0,checked());assertEquals("tt7461686",scalar("SELECT imdb_id FROM movie"));
    }
    @Test void bundleBindsClaimedAkaRowsToTheActualUnchangedDatasetLines()throws Exception {
        Decision d=imdbOnly();var row=d.imdbRows().getFirst();Path datasets=dir.resolve("official");Files.createDirectories(datasets);
        Path basics=datasets.resolve("title.basics.tsv.gz"),akas=datasets.resolve("title.akas.tsv.gz");
        gzip(basics,"tconst\ttitleType\tprimaryTitle\toriginalTitle\tisAdult\tstartYear\tendYear\truntimeMinutes\tgenres\n"+row.rawRows().getFirst()+"\n");
        String actual=row.id()+"\t1\t"+row.primaryTitle()+"\tUS\ten\t\\N\t\\N\t1";
        gzip(akas,"titleId\tordering\ttitle\tregion\tlanguage\ttypes\tattributes\tisOriginalTitle\n"+actual+"\n");
        String basicsRef="imdb-dataset:sha256:"+EvidenceStore.sha(Files.readAllBytes(basics))+"#title.basics.tsv:line=2",akaRef="imdb-dataset:sha256:"+EvidenceStore.sha(Files.readAllBytes(akas))+"#title.akas.tsv:line=2";
        var forged=new ImdbIndex.ImdbTitle(row.id(),row.primaryTitle(),row.originalTitle(),row.type(),row.year(),List.of(row.primaryTitle(),"Invented Alias"),List.of(row.rawRows().getFirst(),actual.replace(row.primaryTitle(),"Invented Alias")),List.of(basicsRef,akaRef));
        List<String>refs=new ArrayList<>(d.evidence().stream().filter(ref->!ref.startsWith("imdb-dataset:")).toList());refs.add(basicsRef);refs.add(akaRef);
        var proposal=new Decision(d.movieId(),d.fingerprint(),d.status(),d.rule(),d.tmdbId(),d.imdbId(),d.title(),d.resolvedReleaseYear(),d.input(),d.posts(),d.candidates(),d.aliases(),d.years(),refs,d.reasons(),d.queries(),true,List.of(forged));
        assertThrows(Exception.class,()->IdentityApplication.verifyBundle(List.of(proposal),datasets));
    }
    @Test void actualPublishedIdConflictRevokesOldPassWithoutChangingMapping()throws Exception {
        apply("pass",valid());Path changed=dir.resolve("changed");Path path=snapshot(changed,POST,postHtml("Daddio",2023,"tt9999999"));var post=new PostReader(null).parse(POST,postHtml("Daddio",2023,"tt9999999"),path.toString());Seed current=seed();
        var attempt=new Decision(1,current.fingerprint(),"REVIEW","SOURCE_CONFLICT",null,null,null,null,current,List.of(post),List.of(),List.of("Daddio"),List.of(2023),List.of(path.toString()),List.of(),List.of(),true,List.of());
        assertEquals(1,apply("source-conflict",attempt).get("CHECK_REJECT"));assertEquals(0,checked());assertEquals("tt7461686",scalar("SELECT imdb_id FROM movie"));
    }

    private ImdbIndex tinyIndex()throws Exception {
        Path basics=dir.resolve("title.basics.tsv.gz"),akas=dir.resolve("title.akas.tsv.gz");
        gzip(basics,"tconst\ttitleType\tprimaryTitle\toriginalTitle\tisAdult\tstartYear\tendYear\truntimeMinutes\tgenres\ntt7461686\tmovie\tDaddio\tDaddio\t0\t2023\t\\N\t101\tDrama\n");
        gzip(akas,"titleId\tordering\ttitle\tregion\tlanguage\ttypes\tattributes\tisOriginalTitle\ntt7461686\t1\tDaddio\tUS\ten\t\\N\t\\N\t1\n");
        Path index=dir.resolve("imdb.db");ImdbIndex.build(basics,akas,index,Set.of("Daddio"),Set.of("tt7461686"));return new ImdbIndex(index);
    }
    private void gzip(Path file,String value)throws Exception{try(var zip=new GZIPOutputStream(Files.newOutputStream(file))){zip.write(value.getBytes(StandardCharsets.UTF_8));}}
    @Test void storedIdsAreFetchedAsNominationsWithoutBecomingPublishedIds()throws Exception {
        existing();snapshot(cache,POST,postHtml("Daddio",2023,null));provider(843416,"tt7461686","Daddio",2023);
        var store=new EvidenceStore(cache,true);try(var index=tinyIndex()) {
            var result=new IdentityApplication(new PostReader(store),new TmdbLookup(store,"fixture"),index).resolve(seed());
            assertTrue(result.queries().contains("TMDB_STORED_ID_NOMINATION:843416"));assertTrue(result.queries().contains("TMDB_STORED_IMDB_NOMINATION:tt7461686"));assertTrue(result.posts().getFirst().imdbIds().isEmpty());assertTrue(result.posts().getFirst().tmdbIds().isEmpty());assertEquals("VERIFIED_BY_METADATA",result.status());
        }
    }
    @Test void aWrongStoredIdIsNotAcceptedSimplyBecauseItWasAlreadyPresent()throws Exception {
        sql("UPDATE movie SET tmdb_id=999,imdb_id='tt0000009',match_status='MATCHED' WHERE id=1");snapshot(cache,POST,postHtml("Daddio",2023,null));provider(999,"tt0000009","Another Film",2000);provider(843416,"tt7461686","Daddio",2023);
        var store=new EvidenceStore(cache,true);try(var index=tinyIndex()) {
            var result=new IdentityApplication(new PostReader(store),new TmdbLookup(store,"fixture"),index).resolve(seed());
            assertTrue(result.queries().contains("TMDB_STORED_ID_NOMINATION:999"));assertNotEquals(Integer.valueOf(999),result.tmdbId());assertTrue(result.posts().getFirst().imdbIds().isEmpty());
            var counts=apply("wrong-current",result);assertFalse(counts.containsKey("CHECK_PASS"));assertEquals(0,checked());assertEquals("999",scalar("SELECT tmdb_id FROM movie"));
        }
    }
    @Test void unprocessedImdbPeersRemainBoundWhenTheCandidateBudgetIsExceeded()throws Exception {
        snapshot(cache,POST,postHtml("Daddio",2023,null));StringBuilder basicsRows=new StringBuilder("tconst\ttitleType\tprimaryTitle\toriginalTitle\tisAdult\tstartYear\tendYear\truntimeMinutes\tgenres\n"),akaRows=new StringBuilder("titleId\tordering\ttitle\tregion\tlanguage\ttypes\tattributes\tisOriginalTitle\n");
        for(int index=1;index<=13;index++) {
            String imdb="tt"+(1000000+index);basicsRows.append(imdb).append("\tmovie\tDaddio\tDaddio\t0\t2023\t\\N\t101\tDrama\n");akaRows.append(imdb).append("\t1\tDaddio\tUS\ten\t\\N\t\\N\t1\n");
            if(index<=12)provider(800000+index,imdb,"Daddio",2023);
        }
        Path datasets=dir.resolve("many-peers");Files.createDirectories(datasets);Path basics=datasets.resolve("title.basics.tsv.gz"),akas=datasets.resolve("title.akas.tsv.gz");gzip(basics,basicsRows.toString());gzip(akas,akaRows.toString());
        Path indexFile=dir.resolve("many-peers.db");ImdbIndex.build(basics,akas,indexFile,Set.of("Daddio"),Set.of());
        var store=new EvidenceStore(cache,true);try(var index=new ImdbIndex(indexFile)) {
            Decision result=new IdentityApplication(new PostReader(store),new TmdbLookup(store,"fixture"),index).resolve(seed());
            assertEquals("INCOMPLETE",result.status());assertFalse(result.complete());assertEquals(13,result.imdbRows().size());
            for(var peer:result.imdbRows())assertTrue(result.evidence().containsAll(peer.evidence()));
            assertFalse(result.queries().contains("IMDB_CANDIDATE_THEN_TMDB_FIND:tt1000013"));
            assertDoesNotThrow(()->IdentityApplication.verifyBundle(List.of(result),datasets));
            assertEquals(1,apply("budget-exceeded",result).get("CHECK_ERROR"));assertEquals(0,checked());
        }
    }
}
