package com.clubhd.catalog.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class IdentityWorkStoreTest {
    @TempDir Path temp;
    private final ObjectMapper json = new ObjectMapper();

    @Test void includesUnlinkedAndKnownConflictsWithoutChangingTheCatalog() throws Exception {
        Path catalog = catalog("catalog.sqlite");
        execute(catalog, "INSERT INTO movie VALUES(1,'Canonical name',2020,NULL,41,'NOT_FOUND')",
                "INSERT INTO movie VALUES(2,'Wrong match',2004,'tt0000002',42,'MATCHED')",
                "INSERT INTO movie VALUES(3,'Already identified',2022,'tt0000003',43,'MATCHED')",
                link(1,1,"Published name",2020,0), link(2,1,"Other published name",2021,0),
                link(3,2,"Wrong match",2004,0), link(4,3,"Already identified",2022,0),
                link(5,null,"Unlinked",1986,0), link(6,null,"Unlinked",1986,0),
                link(7,null,"Pack",2020,1), link(744,null,"Deferred Batman",2020,0), link(6403,null,"Deferred Superman",2020,0));
        byte[] before = Files.readAllBytes(catalog);
        try (var store = new IdentityWorkStore(catalog,temp.resolve("work.sqlite"))) {
            assertEquals(4,store.refresh(Set.of(2L)));
            assertEquals(4,store.pending().size());
            var movie = store.find("movie:1").orElseThrow();
            assertEquals("Published name",movie.title());
            assertEquals(List.of("Published name","Other published name"),movie.titles());
            assertEquals(List.of(2020,2021),movie.sourceYears());
            assertEquals(List.of(1L,2L),movie.linkIds());
            assertTrue(store.isCurrent(movie));
            assertTrue(store.find("movie:2").isPresent());
            assertTrue(store.find("movie:3").isEmpty());
            assertEquals(List.of(5L),store.find("link:5").orElseThrow().linkIds());
            assertEquals(List.of(6L),store.find("link:6").orElseThrow().linkIds());
            assertEquals(2,store.all().stream().filter(i->i.movieId()==null).count());
            assertEquals(4,store.refresh(Set.of()));
            assertTrue(store.all().stream().anyMatch(i->i.key().equals("movie:2")),"Known conflicts survive ordinary resume without repeating CLI scope");
        }
        assertArrayEquals(before,Files.readAllBytes(catalog));
        try (var c=DriverManager.getConnection("jdbc:sqlite:"+temp.resolve("work.sqlite"));var s=c.createStatement();var rows=s.executeQuery("SELECT count(*) FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'")) {
            assertTrue(rows.next()); assertEquals(3,rows.getInt(1));
        }
    }

    @Test void retainsOutcomesAndAttemptsButInvalidatesChangedSource() throws Exception {
        Path catalog=catalog("catalog.sqlite");
        execute(catalog,"INSERT INTO movie VALUES(1,'Movie',2020,NULL,NULL,NULL)",link(1,1,"Movie",2020,0));
        Path work=temp.resolve("work.sqlite");
        try(var store=new IdentityWorkStore(catalog,work)) {
            store.refresh(Set.of());
            var item=store.find("movie:1").orElseThrow();
            var candidate=json.readTree("{\"tmdbId\":100,\"imdbId\":\"tt0000100\",\"validation\":\"CONFIRMED\"}");
            store.logAttempt(item.key(),"TMDB","Movie (2020)","200","{\"results\":[100]}");
            store.logAttempt(item.key(),"TMDB","Movie (2020)","503","{\"error\":\"temporary\"}");
            assertEquals(100,store.cachedResponse("TMDB","Movie (2020)").orElseThrow().path("results").get(0).asInt());
            store.saveOutcome(item,"REVIEW",List.of(candidate),"Two plausible identities");
            store.refresh(Set.of());
            assertEquals("REVIEW",store.find(item.key()).orElseThrow().status());
            assertTrue(store.pending().isEmpty());
            assertEquals(1,store.loadCandidates(item.key()).size());
            execute(catalog,"UPDATE links SET extracted_title='Changed source' WHERE id=1");
            assertFalse(store.isCurrent(item));
            store.refresh(Set.of());
            assertEquals("PENDING",store.find(item.key()).orElseThrow().status());
            assertTrue(store.loadCandidates(item.key()).isEmpty());
            assertThrows(java.sql.SQLException.class,()->store.saveOutcome(item,"CONFIRMED",List.of(candidate),"stale input"));
            assertTrue(store.cachedResponse("TMDB","Movie (2020)").isPresent());
        }
        try(var store=new IdentityWorkStore(catalog,work)) { assertEquals(1,store.pending().size()); }
    }

    @Test void doesNotRequeueItsOwnAppliedIdentityButRequeuesAChangedSource() throws Exception {
        Path catalog=catalog("catalog.sqlite");
        execute(catalog,"INSERT INTO movie VALUES(1,'Movie',2020,'tt0000001',1,'MATCHED')",link(1,1,"Movie",2020,0));
        try(var store=new IdentityWorkStore(catalog,temp.resolve("work.sqlite"))) {
            store.refresh(Set.of(1L));
            var item=store.find("movie:1").orElseThrow();
            var candidate=json.readTree("{\"tmdbId\":100,\"imdbId\":\"tt0000100\",\"validation\":\"CONFIRMED\"}");
            store.saveOutcome(item,"CONFIRMED",List.of(candidate),"Confirmed");
            execute(catalog,"UPDATE movie SET imdb_id='tt0000100',tmdb_id=100 WHERE id=1");
            store.markApplied(item.key());
            store.refresh(Set.of(1L));
            assertEquals("APPLIED",store.find(item.key()).orElseThrow().status());
            assertTrue(store.pending().isEmpty());
            assertTrue(store.loadCandidates(item.key()).getFirst().path("applied").asBoolean());
            execute(catalog,"UPDATE links SET release_year=2021 WHERE id=1");
            store.refresh(Set.of(1L));
            assertEquals("PENDING",store.find(item.key()).orElseThrow().status());
        }
    }

    @Test void rejectsTheCatalogAsWorkDatabaseAndWorkFromAnotherCatalog() throws Exception {
        Path catalog=catalog("catalog.sqlite");
        execute(catalog,"INSERT INTO movie VALUES(1,'Movie',2020,NULL,NULL,NULL)",link(1,1,"Movie",2020,0));
        byte[] before=Files.readAllBytes(catalog);
        assertThrows(java.io.IOException.class,()->new IdentityWorkStore(catalog,catalog));
        assertArrayEquals(before,Files.readAllBytes(catalog));
        Path work=temp.resolve("work.sqlite");
        try(var store=new IdentityWorkStore(catalog,work)) { store.refresh(Set.of()); }
        Path other=temp.resolve("copy.sqlite"); Files.copy(catalog,other);
        assertThrows(java.io.IOException.class,()->new IdentityWorkStore(other,work));
    }

    @Test void hidesInactiveHistoricalJobsWithoutDeletingThem() throws Exception {
        Path catalog=catalog("catalog.sqlite");
        execute(catalog,link(5,null,"Same title",1986,0),link(6,null,"Same title",1986,0));
        Path work=temp.resolve("work.sqlite");
        try(var store=new IdentityWorkStore(catalog,work)) {
            assertEquals(2,store.refresh(Set.of()));
            assertEquals(List.of("link:5","link:6"),store.all().stream().map(IdentityWorkStore.WorkItem::key).toList());
            try(var c=DriverManager.getConnection("jdbc:sqlite:"+work);var s=c.createStatement()) {
                s.executeUpdate("INSERT INTO work_item(work_key,source_json,fingerprint,status,reason,active,updated_at) SELECT 'links:old-title-year-group',json_set(source_json,'$.item.key','links:old-title-year-group'),fingerprint,'REVIEW','Historical hypothesis',1,updated_at FROM work_item WHERE work_key='link:5'");
            }
            store.refresh(Set.of());
            assertEquals(2,store.all().size());
            assertEquals(2,store.pending().size());
            assertTrue(store.find("links:old-title-year-group").isPresent());
            execute(catalog,"DELETE FROM links WHERE id=6");
            store.refresh(Set.of());
            assertEquals(List.of("link:5"),store.all().stream().map(IdentityWorkStore.WorkItem::key).toList());
            assertTrue(store.find("link:6").isPresent());
        }
    }

    private Path catalog(String name) throws Exception {
        Path path=temp.resolve(name);
        execute(path,"CREATE TABLE movie(id INTEGER PRIMARY KEY,canonical_title TEXT,release_year INTEGER,imdb_id TEXT,tmdb_id INTEGER,match_status TEXT)",
                "CREATE TABLE links(id INTEGER PRIMARY KEY,link TEXT,extracted_title TEXT,release_year INTEGER,variant TEXT,quality TEXT,method TEXT,dual_audio INTEGER,movie_id INTEGER,is_pack INTEGER,is_corto INTEGER)");
        return path;
    }
    private static String link(long id,Integer movie,String title,int year,int pack) {
        return "INSERT INTO links VALUES("+id+",'https://club-hd.com/threads/"+id+"/','"+title+"',"+year+",NULL,'1080p','BDRip',0,"+movie+","+pack+",0)";
    }
    private static void execute(Path path,String...commands) throws Exception {
        try(var c=DriverManager.getConnection("jdbc:sqlite:"+path);var s=c.createStatement()) { for(String command:commands)s.execute(command); }
    }
}
