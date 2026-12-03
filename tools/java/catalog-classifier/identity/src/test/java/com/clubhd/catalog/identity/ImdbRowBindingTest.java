package com.clubhd.catalog.identity;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.GZIPOutputStream;
import static org.junit.jupiter.api.Assertions.*;

class ImdbRowBindingTest {
    @TempDir Path directory;
    private static final String BASICS_HEADER="tconst\ttitleType\tprimaryTitle\toriginalTitle\tisAdult\tstartYear\tendYear\truntimeMinutes\tgenres";
    private static final String AKAS_HEADER="titleId\tordering\ttitle\tregion\tlanguage\ttypes\tattributes\tisOriginalTitle";
    private static final String BASIC="tt1234567\tmovie\tÉté\t原題\t0\t2020\t\\N\t100\tDrama";
    private static final String OTHER="tt7654321\tmovie\tOther film\tOther film\t0\t1999\t\\N\t90\tComedy";
    private static final String AKA="tt1234567\t1\tAlias 日本語\tJP\tja\talternative\t\\N\t0";
    private static final String AKA_TWO="tt1234567\t2\tEnglish Alias\tUS\ten\talternative\t\\N\t0";
    private record Fixture(Path basics,Path akas,String basicsSha,String akasSha,Map<String,Path> datasets) {
        String basicsRef(long line){return reference(basicsSha,"basics",line);}
        String akasRef(long line){return reference(akasSha,"akas",line);}
    }

    @Test void bindsBasicAndMultipleAliasesIncludingRepeatedIdenticalReferences()throws Exception {
        Fixture f=fixture();
        var title=title(List.of(BASIC,AKA,AKA_TWO,BASIC),List.of(f.basicsRef(2),f.akasRef(2),f.akasRef(3),f.basicsRef(2)),List.of("Été","原題","Alias 日本語","English Alias"));
        assertDoesNotThrow(()->ImdbRowBinding.verify(List.of(decision(title,title.evidence())),f.datasets));
        assertDoesNotThrow(()->ImdbRowBinding.verify(List.of(),Map.of()));
    }

    @Test void manipulatedRawBasicAndAkaLiteralsCannotHideBehindValidReferenceStrings()throws Exception {
        Fixture f=fixture();
        var basic=new ImdbIndex.ImdbTitle("tt1234567","Fabricated","原題","movie",2020,List.of("Fabricated"),List.of(BASIC.replace("Été","Fabricated")),List.of(f.basicsRef(2)));
        assertTrue(rejected(basic,basic.evidence(),f.datasets).contains("LITERAL_MISMATCH"));
        var alias=title(List.of(BASIC,AKA.replace("Alias 日本語","Fabricated alias")),List.of(f.basicsRef(2),f.akasRef(2)),List.of("Fabricated alias"));
        assertTrue(rejected(alias,alias.evidence(),f.datasets).contains("LITERAL_MISMATCH"));
        var claimed=title(List.of(BASIC,AKA),List.of(f.basicsRef(2),f.akasRef(2)),List.of("Unrecorded alias"));
        assertTrue(rejected(claimed,claimed.evidence(),f.datasets).contains("UNSUPPORTED_ALIAS"));
    }

    @Test void missingReferencesBadFormatsAndMismatchedListSizesAreRejected()throws Exception {
        Fixture f=fixture();var title=title(List.of(BASIC),List.of(f.basicsRef(2)),List.of("Été"));
        assertTrue(rejected(title,List.of(),f.datasets).contains("REFERENCE_NOT_IN_DECISION"));
        assertTrue(rejected(title,title.evidence(),Map.of()).contains("DATASET_MISSING"));
        var unpaired=title(List.of(BASIC),List.of(),List.of("Été"));
        assertTrue(rejected(unpaired,List.of(),f.datasets).contains("ROW_REFERENCE_COUNT"));
        for(String reference:List.of("not-a-reference",f.basicsRef(0),f.basicsRef(1),reference("abc","basics",2),reference(f.basicsSha,"ratings",2))) {
            var malformed=title(List.of(BASIC),List.of(reference),List.of("Été"));
            assertTrue(rejected(malformed,malformed.evidence(),f.datasets).contains("IMDB_ROW_BINDING_"));
        }
    }

    @Test void nonexistentOrDifferentPhysicalLinesCannotSatisfyTheBinding()throws Exception {
        Fixture f=fixture();var missing=title(List.of(BASIC),List.of(f.basicsRef(1000)),List.of("Été"));
        assertTrue(rejected(missing,missing.evidence(),f.datasets).contains("LINE_NOT_FOUND"));
        var different=title(List.of(BASIC),List.of(f.basicsRef(3)),List.of("Été"));
        assertTrue(rejected(different,different.evidence(),f.datasets).contains("LITERAL_MISMATCH"));
    }

    @Test void theSameReferenceCannotNominateTwoDifferentLiterals()throws Exception {
        Fixture f=fixture();var conflict=title(List.of(BASIC,BASIC.replace("Été","Different")),List.of(f.basicsRef(2),f.basicsRef(2)),List.of("Été"));
        assertTrue(rejected(conflict,conflict.evidence(),f.datasets).contains("REFERENCE_LITERAL_CONFLICT"));
    }

    @Test void theFileHeaderRowShapeAndIdAreBoundToTheDeclaredDatasetType()throws Exception {
        Fixture f=fixture();var title=title(List.of(BASIC),List.of(f.basicsRef(2)),List.of("Été"));
        assertTrue(rejected(title,title.evidence(),Map.of(f.basicsSha,f.akas)).contains("HEADER_TYPE_MISMATCH"));
        var wrongId=new ImdbIndex.ImdbTitle("tt9999999","Été","原題","movie",2020,List.of("Été"),title.rawRows(),title.evidence());
        assertTrue(rejected(wrongId,wrongId.evidence(),f.datasets).contains("WRONG_ROW_ID"));
        var wrongShape=title(List.of(AKA),List.of(f.basicsRef(2)),List.of("Alias 日本語"));
        assertTrue(rejected(wrongShape,wrongShape.evidence(),f.datasets).contains("WRONG_ROW_TYPE"));
        var twoTypes=title(List.of(BASIC,AKA),List.of(f.basicsRef(2),reference(f.basicsSha,"akas",2)),List.of("Été"));
        assertTrue(rejected(twoTypes,twoTypes.evidence(),f.datasets).contains("DATASET_TYPE_CONFLICT"));
    }

    @Test void structuredTitleTypeYearAndOriginalNameMustBeSupportedByABasicsRow()throws Exception {
        Fixture f=fixture();List<String> raw=List.of(BASIC),refs=List.of(f.basicsRef(2));
        for(var forged:List.of(new ImdbIndex.ImdbTitle("tt1234567","Fake","原題","movie",2020,List.of("Été"),raw,refs),
                new ImdbIndex.ImdbTitle("tt1234567","Été","Fake original","movie",2020,List.of("Été"),raw,refs),
                new ImdbIndex.ImdbTitle("tt1234567","Été","原題","tvSeries",2020,List.of("Été"),raw,refs),
                new ImdbIndex.ImdbTitle("tt1234567","Été","原題","movie",2021,List.of("Été"),raw,refs))) {
            assertTrue(rejected(forged,refs,f.datasets).contains("UNSUPPORTED_"));
        }
        var noBasics=title(List.of(AKA),List.of(f.akasRef(2)),List.of("Alias 日本語"));
        assertTrue(rejected(noBasics,noBasics.evidence(),f.datasets).contains("BASICS_REQUIRED"));
    }

    private static ImdbIndex.ImdbTitle title(List<String> rows,List<String> refs,List<String> aliases){return new ImdbIndex.ImdbTitle("tt1234567","Été","原題","movie",2020,aliases,rows,refs);}
    private static IdentityApplication.Decision decision(ImdbIndex.ImdbTitle title,List<String> evidence){return new IdentityApplication.Decision(1,"fixture","REVIEW","TEST",null,null,null,null,null,List.of(),List.of(),List.of(),List.of(),evidence,List.of(),List.of(),true,List.of(title));}
    private static String rejected(ImdbIndex.ImdbTitle title,List<String> evidence,Map<String,Path> datasets){return assertThrows(Exception.class,()->ImdbRowBinding.verify(List.of(decision(title,evidence)),datasets)).getMessage();}
    private static String reference(String hash,String type,long line){return "imdb-dataset:sha256:"+hash+"#title."+type+".tsv:line="+line;}
    private Fixture fixture()throws Exception {
        Path root=Files.createTempDirectory(directory,"datasets-");Path basics=gzip(root.resolve("first.bin"),BASICS_HEADER+"\n"+BASIC+"\n"+OTHER+"\n");
        Path akas=gzip(root.resolve("second.bin"),AKAS_HEADER+"\n"+AKA+"\n"+AKA_TWO+"\n");
        String basicSha=EvidenceStore.sha(Files.readAllBytes(basics)),akaSha=EvidenceStore.sha(Files.readAllBytes(akas));
        return new Fixture(basics,akas,basicSha,akaSha,Map.of(basicSha,basics,akaSha,akas));
    }
    private static Path gzip(Path file,String text)throws Exception{try(var out=new GZIPOutputStream(Files.newOutputStream(file))){out.write(text.getBytes(StandardCharsets.UTF_8));}return file;}
}
