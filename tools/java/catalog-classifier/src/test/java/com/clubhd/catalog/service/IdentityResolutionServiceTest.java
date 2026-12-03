package com.clubhd.catalog.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class IdentityResolutionServiceTest {
    @TempDir Path tmp;
    static final ObjectMapper JSON=new ObjectMapper();
    Path catalog()throws Exception {
        Path p=tmp.resolve("Club HD 2026.sqlite");
        try(var c=DriverManager.getConnection("jdbc:sqlite:"+p);var s=c.createStatement()) {
            s.execute("CREATE TABLE movie(id INTEGER PRIMARY KEY,canonical_title TEXT,release_year INTEGER,imdb_id TEXT,tmdb_id INTEGER,match_status TEXT)");
            s.execute("CREATE TABLE links(id INTEGER PRIMARY KEY,link TEXT,extracted_title TEXT,release_year INTEGER,variant TEXT,quality TEXT,method TEXT,dual_audio INTEGER,movie_id INTEGER,is_pack INTEGER,is_corto INTEGER)");
            s.execute("INSERT INTO movie VALUES(1,'Example',2021,NULL,NULL,'NOT_FOUND')");
            s.execute("INSERT INTO links VALUES(1,'https://example.test/film','Example',2021,NULL,NULL,NULL,0,1,0,0)");
        }return p;
    }
    JsonNode node(String json){try{return JSON.readTree(json);}catch(Exception e){throw new RuntimeException(e);}}
    JsonNode detail(int id){return node("{\"id\":"+id+",\"title\":\"Example\",\"original_title\":\"Example\",\"release_date\":\"2021-01-01\",\"imdb_id\":\"tt123456"+id+"\",\"runtime\":90,\"credits\":{\"cast\":[],\"crew\":[]},\"genres\":[],\"external_ids\":{},\"videos\":{\"results\":[]}}");}
    @Test void uniqueCandidateIsStagedWithoutWritingCatalog()throws Exception {
        Path db=catalog();byte[] before=Files.readAllBytes(db);
        try(var store=new IdentityWorkStore(db,tmp.resolve("work.sqlite"))) {
            store.refresh(Set.of());
            try(var service=new IdentityResolutionService(store,(item,path)->path.startsWith("/search")?node("{\"total_pages\":1,\"results\":[{\"id\":7,\"release_date\":\"2021-01-01\"}]}"):detail(7))) {service.resolve(5,false);}
            assertEquals("CONFIRMED",store.find("movie:1").orElseThrow().status());
        }
        assertArrayEquals(before,Files.readAllBytes(db));
    }
    @Test void homonymsAreNotResolvedByFirstResult()throws Exception {
        Path db=catalog();
        try(var store=new IdentityWorkStore(db,tmp.resolve("work.sqlite"))) {
            store.refresh(Set.of());
            try(var service=new IdentityResolutionService(store,(item,path)->path.startsWith("/search")?node("{\"total_pages\":1,\"results\":[{\"id\":7,\"release_date\":\"2021-01-01\"},{\"id\":8,\"release_date\":\"2021-01-01\"}]}"):detail(path.startsWith("/movie/7")?7:8))) {service.resolve(5,false);}
            assertEquals("REVIEW",store.find("movie:1").orElseThrow().status());
            assertTrue(store.find("movie:1").orElseThrow().reason().contains("MULTIPLE"));
        }
    }
    @Test void wrongStoredIdentifierDoesNotPreventTitleFallback()throws Exception {
        Path db=catalog();try(var c=DriverManager.getConnection("jdbc:sqlite:"+db);var s=c.createStatement()){s.execute("UPDATE movie SET imdb_id='tt9999999',match_status='MATCHED'");}
        List<String> calls=new ArrayList<>();
        try(var store=new IdentityWorkStore(db,tmp.resolve("work.sqlite"))) {
            store.refresh(Set.of(1L));
            try(var service=new IdentityResolutionService(store,(item,path)->{calls.add(path);return path.startsWith("/find")?node("{\"movie_results\":[]}"):path.startsWith("/search")?node("{\"total_pages\":1,\"results\":[{\"id\":7,\"release_date\":\"2021-01-01\"}]}"):detail(7);})) {service.resolve(5,false);}
            assertTrue(calls.stream().anyMatch(p->p.startsWith("/search")));
            assertEquals("REVIEW",store.find("movie:1").orElseThrow().status());
            assertEquals(7,store.loadCandidates("movie:1").getFirst().path("tmdbId").asInt());
        }
    }
    @Test void incompleteSearchCannotAutoConfirm()throws Exception {
        Path db=catalog();try(var store=new IdentityWorkStore(db,tmp.resolve("work.sqlite"))) {
            store.refresh(Set.of());
            try(var service=new IdentityResolutionService(store,(item,path)->path.startsWith("/search")?node("{\"total_pages\":2,\"results\":[{\"id\":7,\"release_date\":\"2021-01-01\"}]}"):detail(7))) {service.resolve(5,false);}
            assertEquals("REVIEW",store.find("movie:1").orElseThrow().status());
        }
    }
    @Test void imdbHomonymFoundOnlyByAliasBlocksDifferentTmdbIdentity()throws Exception {
        Path db=catalog(),index=tmp.resolve("index.sqlite");
        try(var c=DriverManager.getConnection("jdbc:sqlite:"+index);var s=c.createStatement()) {
            s.execute("CREATE TABLE title(id TEXT,primary_title TEXT,original_title TEXT,type TEXT,start_year INTEGER)");
            s.execute("CREATE TABLE alias(title_id TEXT,title TEXT,normalized_title TEXT)");
            s.execute("INSERT INTO title VALUES('tt9999999','Different','Different','movie',2021)");
            s.execute("INSERT INTO alias VALUES('tt9999999','Example','example')");
        }
        try(var store=new IdentityWorkStore(db,tmp.resolve("work.sqlite"))) {
            store.refresh(Set.of());
            try(var service=new IdentityResolutionService(store,index,(item,path)->path.startsWith("/find")?node("{\"movie_results\":[]}"):path.startsWith("/search")?node("{\"total_pages\":1,\"results\":[{\"id\":7,\"release_date\":\"2021-01-01\"}]}"):detail(7))) {service.resolve(5,false);}
            assertEquals("REVIEW",store.find("movie:1").orElseThrow().status());
        }
    }
    @Test void truncatedImdbLookupCannotProveUniqueness()throws Exception {
        Path db=catalog(),index=tmp.resolve("index.sqlite");
        try(var c=DriverManager.getConnection("jdbc:sqlite:"+index);var s=c.createStatement()) {
            s.execute("CREATE TABLE title(id TEXT,primary_title TEXT,original_title TEXT,type TEXT,start_year INTEGER)");
            s.execute("CREATE TABLE alias(title_id TEXT,title TEXT,normalized_title TEXT)");
            for(int i=0;i<41;i++) {
                s.execute("INSERT INTO title VALUES('tt99999"+i+"','Different','Different','movie',"+(i==40?2021:1950)+")");
                s.execute("INSERT INTO alias VALUES('tt99999"+i+"','Example','example')");
            }
        }
        try(var store=new IdentityWorkStore(db,tmp.resolve("work.sqlite"))) {
            store.refresh(Set.of());
            try(var service=new IdentityResolutionService(store,index,(item,path)->path.startsWith("/find")?node("{\"movie_results\":[]}"):path.startsWith("/search")?node("{\"total_pages\":1,\"results\":[{\"id\":7,\"release_date\":\"2021-01-01\"}]}"):detail(7))) {service.resolve(5,false);}
            assertEquals("REVIEW",store.find("movie:1").orElseThrow().status());
            assertTrue(store.find("movie:1").orElseThrow().reason().contains("COVERAGE"));
        }
    }
    @Test void regionalReissueYearDoesNotAutoIdentifyDifferentYearHomonym()throws Exception {
        Path db=catalog();try(var store=new IdentityWorkStore(db,tmp.resolve("work.sqlite"))) {
            store.refresh(Set.of());
            try(var service=new IdentityResolutionService(store,(item,path)->{
                if(path.startsWith("/search"))return node("{\"total_pages\":1,\"results\":[{\"id\":7,\"title\":\"Example\",\"release_date\":\"2009-01-01\"}]}");
                var raw=(com.fasterxml.jackson.databind.node.ObjectNode)detail(7);raw.put("release_date","2009-01-01");
                raw.set("release_dates",node("{\"results\":[{\"release_dates\":[{\"release_date\":\"2021-01-01\"}]}]}"));return raw;
            })) {service.resolve(5,false);}
            assertEquals("REVIEW",store.find("movie:1").orElseThrow().status());
            assertEquals("REGIONAL_YEAR_REQUIRES_REVIEW",store.loadCandidates("movie:1").getFirst().path("reason").asText());
        }
    }
    @Test void provenNegativeAssociationCannotBeAutomaticallyAcceptedAgain()throws Exception {
        Path db=catalog(),hints=tmp.resolve("hints.json");Files.writeString(hints,"{\"movie:1\":[{\"rejectedTmdbId\":7,\"origin\":\"Source/provider conflict review\"}]}");
        try(var store=new IdentityWorkStore(db,tmp.resolve("work.sqlite"))) {
            store.refresh(Set.of());
            try(var service=new IdentityResolutionService(store,null,hints,(item,path)->path.startsWith("/search")?node("{\"total_pages\":1,\"results\":[{\"id\":7,\"release_date\":\"2021-01-01\"}]}"):detail(7))) {service.resolve(5,false);}
            assertEquals("REVIEW",store.find("movie:1").orElseThrow().status());
            assertEquals("PROVEN_ID_CONFLICT",store.loadCandidates("movie:1").getFirst().path("reason").asText());
            try(var resumed=new IdentityResolutionService(store,(item,path)->path.startsWith("/search")?node("{\"total_pages\":1,\"results\":[{\"id\":7,\"release_date\":\"2021-01-01\"}]}"):detail(7))) {resumed.resolve(5,true);}
            assertEquals("PROVEN_ID_CONFLICT",store.loadCandidates("movie:1").getFirst().path("reason").asText(),"Rejected identities survive a later run without --hints");
        }
    }
    @Test void plausibleRegionalHomonymBlocksPickingOnlyExactYearCandidate()throws Exception {
        Path db=catalog();try(var store=new IdentityWorkStore(db,tmp.resolve("work.sqlite"))) {
            store.refresh(Set.of());
            try(var service=new IdentityResolutionService(store,(item,path)->{
                if(path.startsWith("/search"))return node("{\"total_pages\":1,\"results\":[{\"id\":7,\"title\":\"Example\",\"release_date\":\"2021-01-01\"},{\"id\":8,\"title\":\"Example\",\"release_date\":\"2009-01-01\"}]}");
                if(path.startsWith("/movie/7"))return detail(7);
                var raw=(com.fasterxml.jackson.databind.node.ObjectNode)detail(8);raw.put("release_date","2009-01-01");
                raw.set("release_dates",node("{\"results\":[{\"release_dates\":[{\"release_date\":\"2021-01-01\"}]}]}"));return raw;
            })) {service.resolve(5,false);}
            assertEquals("REVIEW",store.find("movie:1").orElseThrow().status());
        }
    }
    @Test void publishedPostIdDisambiguatesHomonymsAfterContextCrosscheck()throws Exception {
        Path db=catalog();try(var store=new IdentityWorkStore(db,tmp.resolve("work.sqlite"))) {
            store.refresh(Set.of());
            store.logAttempt("movie:1","POST_PARSED","https://example.test/film","PARSED","{\"sourceUrl\":\"https://example.test/film\",\"status\":\"PARSED\",\"imdbIds\":[\"tt1234567\"],\"aliases\":[\"Example\"],\"years\":[2021],\"runtimeMinutes\":90}");
            try(var service=new IdentityResolutionService(store,(item,path)->path.startsWith("/find")?node("{\"movie_results\":[{\"id\":7}]}"):path.startsWith("/search")?node("{\"total_pages\":1,\"results\":[{\"id\":7,\"release_date\":\"2021-01-01\"},{\"id\":8,\"release_date\":\"2021-01-01\"}]}"):detail(path.startsWith("/movie/7")?7:8))) {service.resolve(5,false);}
            assertEquals("CONFIRMED",store.find("movie:1").orElseThrow().status());
            assertEquals(7,store.loadCandidates("movie:1").stream().filter(n->n.path("validation").asText().equals("CONFIRMED")).findFirst().orElseThrow().path("tmdbId").asInt());
        }
    }
    @Test void imdbPublishedInPostDoesNotOverrideContradictoryDuration()throws Exception {
        Path db=catalog();try(var store=new IdentityWorkStore(db,tmp.resolve("work.sqlite"))) {
            store.refresh(Set.of());
            store.logAttempt("movie:1","POST_PARSED","https://example.test/film","PARSED","{\"sourceUrl\":\"https://example.test/film\",\"status\":\"PARSED\",\"imdbIds\":[\"tt1234567\"],\"aliases\":[\"Example\"],\"years\":[2021],\"runtimeMinutes\":5}");
            try(var service=new IdentityResolutionService(store,(item,path)->path.startsWith("/find")?node("{\"movie_results\":[{\"id\":7}]}"):path.startsWith("/search")?node("{\"total_pages\":1,\"results\":[{\"id\":7,\"release_date\":\"2021-01-01\"}]}"):detail(7))) {service.resolve(5,false);}
            assertEquals("REVIEW",store.find("movie:1").orElseThrow().status());
            assertTrue(store.loadCandidates("movie:1").getFirst().path("postContextConflict").asBoolean());
        }
    }
    @Test void publishedIdWithDirectorAndDurationSupportsTranslatedTitle()throws Exception {
        Path db=catalog();try(var store=new IdentityWorkStore(db,tmp.resolve("work.sqlite"))) {
            store.refresh(Set.of());
            store.logAttempt("movie:1","POST_PARSED","https://example.test/film","PARSED","{\"sourceUrl\":\"https://example.test/film\",\"status\":\"PARSED\",\"imdbIds\":[\"tt1234567\"],\"aliases\":[\"Source language title\"],\"years\":[2021],\"directors\":[\"John Smith\"],\"runtimeMinutes\":90}");
            try(var service=new IdentityResolutionService(store,(item,path)->{
                if(path.startsWith("/find"))return node("{\"movie_results\":[{\"id\":7}]}");
                if(path.startsWith("/search"))return node("{\"total_pages\":2,\"results\":[]}");
                var raw=(com.fasterxml.jackson.databind.node.ObjectNode)detail(7);raw.put("title","Translated title");raw.put("original_title","Other script");raw.set("credits",node("{\"cast\":[],\"crew\":[{\"job\":\"Director\",\"name\":\"John Smith\"}]}"));return raw;
            })) {service.resolve(5,false);}
            assertEquals("CONFIRMED",store.find("movie:1").orElseThrow().status());
        }
    }
    @Test void publishedIdWithAmbiguousProviderMappingStillRequiresReview()throws Exception {
        Path db=catalog();try(var store=new IdentityWorkStore(db,tmp.resolve("work.sqlite"))) {
            store.refresh(Set.of());
            store.logAttempt("movie:1","POST_PARSED","https://example.test/film","PARSED","{\"sourceUrl\":\"https://example.test/film\",\"status\":\"PARSED\",\"imdbIds\":[\"tt1234567\"],\"aliases\":[\"Example\"],\"years\":[2021],\"runtimeMinutes\":90}");
            try(var service=new IdentityResolutionService(store,(item,path)->path.startsWith("/find")?node("{\"movie_results\":[{\"id\":7},{\"id\":8}]}"):path.startsWith("/search")?node("{\"total_pages\":1,\"results\":[{\"id\":7,\"release_date\":\"2021-01-01\"}]}"):detail(path.startsWith("/movie/7")?7:8))) {service.resolve(5,false);}
            assertEquals("REVIEW",store.find("movie:1").orElseThrow().status());
        }
    }
}
