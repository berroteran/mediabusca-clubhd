package com.clubhd.catalog.infrastructure;

import com.clubhd.catalog.domain.MovieTitle;
import com.clubhd.catalog.service.MovieSourceLinks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;

import static org.junit.jupiter.api.Assertions.*;

class LinksSchemaTest {
    @TempDir Path directory;

    @Test void originalInventoryIsIndependentAndSlugChangesKeepTheirCanonicalMovie() throws Exception {
        Path file=directory.resolve("inventory.db"), source=directory.resolve("movies.html");
        long canonical;
        try (var repository=new SqliteCatalogRepository(file)) {
            canonical=repository.upsertMovie(new MovieTitle("Example","2000",2000));
            repository.upsertSourceLink(canonical,"https://club-hd.com/threads/old.100/","Example (2000) 720p Dual");
            repository.retainOriginalLink("https://club-hd.com/threads/new.100/","Example (2000) 1080p",source,1);
            repository.retainOriginalLink("https://club-hd.com/threads/new-film.200/","New film (2026) 2160p",source,2);
            repository.retainOriginalLink("https://club-hd.com/threads/unknown.300/","Unknown release",source,3);
            repository.commit();
        }
        try (var repository=new SqliteCatalogRepository(file)) {
            repository.retainOriginalLink("https://club-hd.com/threads/new-film.200/","New film (2026) 2160p",source,2);
            repository.commit();
        }
        try (Connection c=DriverManager.getConnection("jdbc:sqlite:"+file); Statement s=c.createStatement()) {
            assertEquals(4,number(s,"select count(*) from links"));
            assertEquals(1,number(s,"select count(*) from movie"));
            assertEquals(2,number(s,"select count(*) from links where movie_id is null"));
            assertEquals(canonical,number(s,"select movie_id from links where link like '%new.100/%'"));
            assertEquals(3,number(s,"select count(*) from link_source_occurrence where source_file<>'repository:source_title'"));
            assertEquals(1,number(s,"select count(*) from links where extracted_title is null and release_year is null and dual_audio is null"));
            s.execute("update movie set imdb_id='tt0000001',tmdb_id=42 where id="+canonical);
            assertEquals(0,number(s,"select count(*) from sqlite_master where type='table' and name in('link_details','link_movie_match')"));
            assertEquals(9,number(s,"select count(*) from pragma_table_info('links')"));
            s.execute("update links set variant='IMAX / Extended' where id=1");
            try(ResultSet r=s.executeQuery("select quality,variant from links where id=1")){assertTrue(r.next());assertEquals("720p",r.getString(1));assertEquals("IMAX / Extended",r.getString(2));}
            try(ResultSet r=s.executeQuery("pragma foreign_key_check")){assertFalse(r.next());}
        }
    }

    @Test void migratesLegacyValuesExactlyAndRefusesUnknownReferencingTables() throws Exception {
        Path file=directory.resolve("legacy.db");
        try(Connection c=DriverManager.getConnection("jdbc:sqlite:"+file);Statement s=c.createStatement()) {
            s.execute("pragma foreign_keys=on");
            s.execute("create table movie(id integer primary key,imdb_id text,tmdb_id integer)");
            s.execute("insert into movie values(9,'tt0000009',90)");
            s.execute("create table source_link(id integer primary key,movie_id integer references movie(id),source_url text,source_title text)");
            s.execute("insert into source_link values(77,9,'https://club-hd.com/threads/film.77/','Original (2000) 1080p')");
            s.execute("create table source_link_metadata(source_link_id integer primary key references source_link(id),parsed_title text,release_year integer,quality text,dual_audio integer,audio_languages text,parser_version text,updated_at text,subtitle_languages text,version text,edition text)");
            s.execute("insert into source_link_metadata values(77,'Original',2000,'1080p',0,'[]','literal-v1','old-date','[]',null,null)");
            s.execute("create table unknown_reference(link_id integer references source_link(id))");
            assertThrows(SQLException.class,()->LinksSchema.migrate(c));
            assertEquals(0,number(s,"select count(*) from sqlite_master where name='links'"));
            s.execute("drop table unknown_reference");
            LinksSchema.migrate(c); LinksSchema.migrate(c);
            assertEquals(77,number(s,"select id from links"));
            assertEquals(9,number(s,"select movie_id from source_link"));
            try(ResultSet r=s.executeQuery("select parser_version,updated_at from source_link_metadata")) {
                assertTrue(r.next());assertNull(r.getString(1));assertNull(r.getString(2));
            }
        }
    }

    @Test void keepsOnlyMovieBodyThreadEntriesAndExcludesImagesRepliesAndDemo() throws Exception {
        Path file=directory.resolve("movies.html");
        Files.writeString(file,"""
                <div class="p-body"><a href="https://club-hd.com/threads/navigation.8/">Navigation (2000)</a>
                <article class="message-body"><div class="bbWrapper"><table class="bbTable-alphabeticalThreadList"><tr><td>
                <a href="https://club-hd.com/threads/real-film.1/">Real film (2001) 1080p</a>
                <a href="https://club-hd.com/threads/real-film.1/post-2">Reply (2001)</a>
                <a href="https://club-hd.com/threads/real-film.1/#post-2">Reply (2001)</a>
                <a href="https://club-hd.com/threads/real-film.1/?x=1">Tracking</a>
                <a href="https://club-hd.com/attachments/poster.2/">Image (2001)</a>
                <a href="https://example.org/threads/film.3/">Other site (2001)</a>
                <a href="https://club-hd.com/threads/image.4/"><img src="x"></a>
                <a href="https://club-hd.com/threads/4k-clips-collection.7003/">4K Clips Collection (Ultra HD) Demo 2160p</a>
                </td></tr></table></div></article>
                <article class="message-body"><div class="bbWrapper"><a href="https://club-hd.com/threads/quoted.9/">Quoted (2000)</a></div></article></div>
                """);
        var rows=MovieSourceLinks.read(file);
        assertEquals(8,rows.size());assertEquals(1,rows.stream().filter(MovieSourceLinks.Entry::accepted).count());
        Files.writeString(directory.resolve("series.html"),"<a href='https://club-hd.com/threads/series.1/'>Series (2000)</a>");
        assertThrows(java.io.IOException.class,()->MovieSourceLinks.read(directory.resolve("series.html")));
    }

    private static long number(Statement s,String sql)throws SQLException{try(ResultSet r=s.executeQuery(sql)){r.next();return r.getLong(1);}}
}
