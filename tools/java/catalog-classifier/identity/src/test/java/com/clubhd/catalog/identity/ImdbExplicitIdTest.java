package com.clubhd.catalog.identity;

import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class ImdbExplicitIdTest {
    @TempDir Path temp;
    private Path gzip(String name,String text)throws Exception{Path file=temp.resolve(name);try(var out=new GZIPOutputStream(Files.newOutputStream(file))){out.write(text.getBytes(StandardCharsets.UTF_8));}return file;}
    @Test void explicitIdKeepsOfficialAliasesEvenWhenInventoryTitleDoesNotMatch()throws Exception {
        Path basics=gzip("basics.gz","tconst\ttitleType\tprimaryTitle\toriginalTitle\tisAdult\tstartYear\tendYear\truntimeMinutes\tgenres\n"+"tt1234567\tmovie\tKnown film\t原題\t0\t2015\t\\N\t100\tDrama\n");
        Path akas=gzip("akas.gz","titleId\tordering\ttitle\tregion\tlanguage\ttypes\tattributes\tisOriginalTitle\n"+"tt1234567\t1\tDocumented Romanized Name\tUS\ten\talternative\t\\N\t0\n");Path index=temp.resolve("index.db");
        ImdbIndex.build(basics,akas,index,Set.of("Unrelated inventory typo"),Set.of("tt1234567","tt9999999"));
        try(var db=new ImdbIndex(index)){var found=db.byId("tt1234567").orElseThrow();assertEquals("原題",found.originalTitle());assertTrue(found.matchedAliases().contains("Documented Romanized Name"));assertEquals(2,found.rawRows().size());assertTrue(db.byId("tt9999999").isEmpty());assertThrows(IllegalArgumentException.class,()->db.byId("tt1111111"));}
    }
}
