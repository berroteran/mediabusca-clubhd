package com.clubhd.catalog.identity;

import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class TitleEvidenceTest {
    @Test void searchPrefixIsNotProofOfACompoundTitle() {
        assertFalse(TitleEvidence.matches(List.of("Alpha - Beta"),List.of(),List.of("Alpha")));
        assertFalse(TitleEvidence.matches(List.of("Beterang (Veteran)"),List.of(),List.of("Veteran")));
    }
    @Test void everyPublishedComponentMustReferToTheSameWork() {
        assertTrue(TitleEvidence.matches(List.of("Beterang (Veteran)"),List.of(),List.of("Beterang","Veteran")));
        assertTrue(TitleEvidence.matches(List.of("The Wave | Die Welle"),List.of(),List.of("The Wave","Die Welle")));
        assertFalse(TitleEvidence.matches(List.of("Alpha | Beta | Gamma"),List.of(),List.of("Alpha","Beta")));
    }
    @Test void internalParenthesesCannotCreateAnAlias() {
        assertFalse(TitleEvidence.matches(List.of("You Are (Not) Alone"),List.of(),List.of("Not","You Are Alone")));
        assertTrue(TitleEvidence.matches(List.of("You Are (Not) Alone"),List.of(),List.of("You Are Not Alone")));
    }
    @Test void literalSourceFactsCanProveANameIndependentlyOfHeading() {
        var post=new PostReader.Post("source","snapshot",200,null,List.of(new PostReader.Fact("original_title","Veteran","main/title")),java.util.Set.of(),java.util.Set.of(),List.of("invented search hypothesis"),List.of(),List.of(),List.of(),"MOVIE");
        assertTrue(TitleEvidence.matches(List.of("Untranslated source heading"),List.of(post),List.of("Veteran")));
        assertFalse(TitleEvidence.matches(List.of("Untranslated source heading"),List.of(post),List.of("invented search hypothesis")));
    }
    @Test void explicitPartOrdinalNormalizationKeepsTheCompleteTitle() {
        assertTrue(TitleEvidence.matches(List.of("Deathly Hallows Part I"),List.of(),List.of("Deathly Hallows Part 1")));
        assertFalse(TitleEvidence.matches(List.of("Deathly Hallows Part I"),List.of(),List.of("Deathly Hallows Part 2")));
        assertFalse(TitleEvidence.matches(List.of("Deathly Hallows Part I"),List.of(),List.of("Hallows Part 1")));
        assertFalse(TitleEvidence.matches(List.of("Malcolm X"),List.of(),List.of("Malcolm 10")));
        assertFalse(TitleEvidence.matches(List.of("Part XI"),List.of(),List.of("Part 11")));
    }

    @Test void numericSubtitleArticleNeedsAnAnchorAndKeepsTheNumericPrefix() {
        assertFalse(TitleEvidence.matches(List.of("1492: The Conquest of Paradise"),List.of(),List.of("1492: Conquest of Paradise")));
        var result=assess("1492: The Conquest of Paradise","1492: Conquest of Paradise",true,false);
        assertTrue(result.matched());
        assertEquals("PUBLISHED_ID_BOUNDED_SPELLING",result.method());
        assertTrue(result.differences().stream().anyMatch(d->d.contains("INITIAL_OR_NUMERIC_SUBTITLE_THE")));
        assertEquals("1492: The Conquest of Paradise",result.sourceLiteral());
        assertFalse(assess("1492: The Conquest of Paradise","1493: Conquest of Paradise",true,true).matched());
        assertFalse(assess("Conquest The Paradise","Conquest Paradise",true,true).matched());
    }

    @Test void oneLiteralInternalHyphenIsBoundedAndRequiresAnAnchor() {
        String source="Alvin and the Chipmunks: Chip-Wrecked",target="Alvin and the Chipmunks: Chipwrecked";
        assertFalse(assess(source,target,false,true).matched());
        assertTrue(assess(source,target,true,false).matched());
        assertFalse(assess("Alpha - Beta","Alpha",true,true).matched());
        assertFalse(assess("Alvin and the Chipmunks: Chip Wrecked",target,true,true).matched());
    }

    @Test void romanSequelNumbersDoNotRewriteLegitimateIOrX() {
        assertFalse(assess("Alien II","Alien 2",false,true).matched());
        assertTrue(assess("Alien II","Alien 2",true,false).matched());
        assertFalse(assess("Alien II","Alien 3",true,true).matched());
        assertFalse(assess("I Am Legend","1 Am Legend",true,true).matched());
        assertFalse(assess("Malcolm X","Malcolm 10",true,true).matched());
        assertFalse(assess("Part XI","Part 11",true,true).matched());
    }

    @Test void oneAdjacentTranspositionCanSupportAnAnchoredCompleteTitle() {
        assertFalse(assess("Elieen","Eileen",false,true).matched());
        var result=assess("Elieen","Eileen",true,false);
        assertTrue(result.matched());
        assertTrue(result.differences().contains("ADJACENT_TRANSPOSITION[elieen→eileen]"));
        assertFalse(assess("Eileeen","Eileen",true,true).matched());
        assertFalse(assess("Flatlines","Flatliners",true,true).matched());
        assertFalse(assess("Dolphin Reef","Bad Boys",true,true).matched());
        assertFalse(assess("Daddio","Daddie",true,true).matched());
    }

    @Test void conjunctionAndActualTranspositionCanCombineButNoPhoneticCorrection() {
        var result=assess("Audrei and Daisy","Audrie & Daisy",true,false);
        assertTrue(result.matched());
        assertEquals(2,result.differences().size());
        assertFalse(assess("Audrei and Daisy","Audrie & Daisy",false,true).matched());
        assertFalse(assess("Audrey and Deysi","Audrie & Daisy",true,true).matched());
    }

    @Test void twoTransposedWordsNeedIndependentCreativeSupport() {
        assertFalse(assess("Elieen Audrei","Eileen Audrie",true,false).matched());
        assertTrue(assess("Elieen Audrei","Eileen Audrie",true,true).matched());
        assertFalse(assess("Elieen Audrei Daisyy","Eileen Audrie Daisy",true,true).matched());
    }

    @Test void compoundComponentsAllNeedFullDocumentedEvidenceEvenWithAnchor() {
        assertFalse(TitleEvidence.assess(List.of("Elieen (Unrelated Film)"),List.of(),List.of("Eileen"),true,true).matched());
        assertTrue(TitleEvidence.assess(List.of("Elieen (Other Complete Alias)"),List.of(),List.of("Eileen","Other Complete Alias"),true,false).matched());
        assertFalse(assess("Alpha aka Beta","Alpha",true,true).matched());
        assertTrue(assess("Akashic Records","Akashic Records",false,false).matched());
    }

    @Test void fullLiteralSourceIsPreferredOverSpellingEvidenceAndKeepsItsPath() {
        var post=new PostReader.Post("source","saved.json",200,null,List.of(new PostReader.Fact("original_title","Eileen","main/title")),java.util.Set.of(),java.util.Set.of(),List.of(),List.of(),List.of(),List.of(),"MOVIE");
        var result=TitleEvidence.assess(List.of("Elieen"),List.of(post),List.of("Eileen"),true,true);
        assertTrue(result.matched());
        assertEquals("DOCUMENTED_COMPLETE_TITLE",result.method());
        assertEquals("Eileen",result.sourceLiteral());
        assertEquals(List.of("saved.json#main/title"),result.evidence());
    }

    @Test void queryHypothesesAndFailedPostsNeverBecomeTitleEvidence() {
        var facts=List.of(new PostReader.Fact("title_candidate_hypothesis","Eileen","query"));
        var post=new PostReader.Post("source","saved.json",200,null,facts,java.util.Set.of(),java.util.Set.of(),List.of("Eileen"),List.of(),List.of(),List.of(),"MOVIE");
        assertFalse(TitleEvidence.assess(List.of("Unknown"),List.of(post),List.of("Eileen"),true,true).matched());
        var failed=new PostReader.Post("source","saved.json",503,"HTTP_503",List.of(new PostReader.Fact("original_title","Eileen","main/title")),java.util.Set.of(),java.util.Set.of(),List.of(),List.of(),List.of(),List.of(),"MOVIE");
        assertFalse(TitleEvidence.assess(List.of("Unknown"),List.of(failed),List.of("Eileen"),true,true).matched());
    }

    @Test void editionsAndPartNumbersAreNeverDiscardedByBoundedSpelling() {
        assertFalse(assess("Eileen Uncut","Eileen",true,true).matched());
        assertFalse(assess("Eileen (Director's Cut)","Eileen",true,true).matched());
        assertFalse(assess("Alien II Extended Edition","Alien 2",true,true).matched());
        assertFalse(assess("1492: The Conquest of Paradise Part 2","1492: Conquest of Paradise Part 1",true,true).matched());
    }

    private static TitleEvidence.Assessment assess(String source,String target,boolean anchor,boolean creative) {
        return TitleEvidence.assess(List.of(source),List.of(),List.of(target),anchor,creative);
    }

    @Test void bibliographicFullTitlesCanNormalizeTechnicalSuffixNumeralAndInternalHyphen() {
        assertTrue(bibliographic("Gantz II","Gantz 2").matched());
        assertTrue(bibliographic("Gantz II 4K","Gantz 2").matched());
        assertTrue(bibliographic("Gantz II: Perfect Answer","Gantz 2: Perfect Answer").matched());
        assertTrue(bibliographic("Alvin and the Chipmunks: Chip-Wrecked","Alvin and the Chipmunks: Chipwrecked").matched());
        var technical=bibliographic("How to Train Your Dragon 4K","How to Train Your Dragon");
        assertTrue(technical.matched());
        assertEquals("BIBLIOGRAPHIC_COMPLETE_TITLE",technical.method());
        assertTrue(technical.differences().stream().anyMatch(d->d.contains("REMOVE_TRAILING_TECHNICAL_TAGS")));
        assertTrue(bibliographic("Movie [1080p]","Movie").matched());
    }

    @Test void bibliographicNormalizationNeverDropsMeaningfulWordsEditionsOrComponents() {
        assertFalse(bibliographic("Alpha - Beta 4K","Alpha").matched());
        assertFalse(bibliographic("Gantz II: Perfect Answer","Gantz 2").matched());
        assertFalse(bibliographic("Gantz II","Gantz 3").matched());
        assertFalse(bibliographic("Eileen Uncut 4K","Eileen").matched());
        assertFalse(bibliographic("Eileen (Uncut) 4K","Eileen").matched());
        assertFalse(bibliographic("Eileen [DC] 1080p","Eileen").matched());
        assertFalse(bibliographic("The Wave","Wave").matched());
        assertFalse(bibliographic("1492: The Conquest of Paradise","1492: Conquest of Paradise").matched());
        assertFalse(bibliographic("Elieen","Eileen").matched());
        assertFalse(bibliographic("Audrei and Daisy","Audrie & Daisy").matched());
        assertFalse(bibliographic("Malcolm X","Malcolm 10").matched());
        assertFalse(bibliographic("I Am Legend","1 Am Legend").matched());
    }

    @Test void bibliographicCompoundRequiresEveryCompleteAlias() {
        assertTrue(TitleEvidence.assessBibliographic(List.of("Alvin: Chip-Wrecked (Alvin 3)"),List.of(),List.of("Alvin: Chipwrecked","Alvin 3")).matched());
        assertFalse(TitleEvidence.assessBibliographic(List.of("Alvin: Chip-Wrecked (Alvin 3)"),List.of(),List.of("Alvin: Chipwrecked")).matched());
    }

    private static TitleEvidence.Assessment bibliographic(String source,String target) {
        return TitleEvidence.assessBibliographic(List.of(source),List.of(),List.of(target));
    }

    @Test void corroboratedTerminalERequiresACompleteCharacterPerformerWitness() {
        var post=narrativePost("source.json",200,null);
        assertFalse(TitleEvidence.assessCorroboratedBibliographic(List.of("Casino Royal"),List.of(post),List.of("Casino Royale"),List.of()).matched());
        var result=TitleEvidence.assessCorroboratedBibliographic(List.of("Casino Royal"),List.of(post),List.of("Casino Royale"),List.of(creditMention("source.json")));
        assertTrue(result.matched());
        assertEquals("BIBLIOGRAPHIC_CORROBORATED_TERMINAL_E",result.method());
        assertEquals(List.of("ONE_TERMINAL_ASCII_E[royal→royale]"),result.differences());
        assertEquals("Casino Royal",result.sourceLiteral());
        assertEquals("Casino Royale",result.documentedTitle());
        assertTrue(result.evidence().contains("source.json#main/narrative"));
        assertTrue(result.evidence().stream().anyMatch(e->e.startsWith("raw-movie.json#credits.cast[")&&e.contains("person_id=8784")));
        assertTrue(post.actors().isEmpty());
    }

    @Test void corroborationWitnessRejectsMissingCharacterAndEitherMissingReference() {
        assertThrows(IllegalArgumentException.class,()->new TitleEvidence.CreditMention("Daniel Craig",8784,"","source.json","main/narrative","raw-movie.json","credit-1"));
        assertThrows(IllegalArgumentException.class,()->new TitleEvidence.CreditMention("Daniel Craig",8784,"James Bond","","main/narrative","raw-movie.json","credit-1"));
        assertThrows(IllegalArgumentException.class,()->new TitleEvidence.CreditMention("Daniel Craig",8784,"James Bond","source.json","main/narrative","","credit-1"));
        assertThrows(IllegalArgumentException.class,()->new TitleEvidence.CreditMention("Daniel Craig",0,"James Bond","source.json","main/narrative","raw-movie.json","credit-1"));
    }

    @Test void corroboratedWitnessMustBelongToASuccessfulCurrentSourcePost() {
        assertFalse(TitleEvidence.assessCorroboratedBibliographic(List.of("Casino Royal"),List.of(narrativePost("other.json",200,null)),List.of("Casino Royale"),List.of(creditMention("source.json"))).matched());
        assertFalse(TitleEvidence.assessCorroboratedBibliographic(List.of("Casino Royal"),List.of(narrativePost("source.json",503,"HTTP_503")),List.of("Casino Royale"),List.of(creditMention("source.json"))).matched());
        assertFalse(TitleEvidence.assessCorroboratedBibliographic(List.of("Casino Royal"),List.of(narrativePost("source.json",503,null)),List.of("Casino Royale"),List.of(creditMention("source.json"))).matched());
    }

    @Test void corroborationDoesNotChainTerminalEWithOtherTitleChanges() {
        var posts=List.of(narrativePost("source.json",200,null));var witnesses=List.of(creditMention("source.json"));
        for(String source:List.of("The Casino Royal","Casino Royal 4K","Casino Royal Uncut","Casino Royal (Director's Cut)","Casnio Royal"))
            assertFalse(TitleEvidence.assessCorroboratedBibliographic(List.of(source),posts,List.of("Casino Royale"),witnesses).matched(),source);
        assertFalse(TitleEvidence.assessCorroboratedBibliographic(List.of("Royal"),posts,List.of("Royale"),witnesses).matched());
        assertFalse(TitleEvidence.assessCorroboratedBibliographic(List.of("Casino Royala"),posts,List.of("Casino Royale"),witnesses).matched());
        assertFalse(TitleEvidence.assessCorroboratedBibliographic(List.of("Dolphin Reef"),posts,List.of("Bad Boys"),witnesses).matched());
    }

    @Test void sameYearSamePersonBonusDiscStillDoesNotMatchTheCompleteTitle() {
        var posts=List.of(narrativePost("source.json",200,null));var witnesses=List.of(creditMention("source.json"));
        assertFalse(TitleEvidence.assessCorroboratedBibliographic(List.of("Casino Royal"),posts,List.of("Casino Royale 2006 (Bonus Disc)"),witnesses).matched());
        assertFalse(TitleEvidence.assessCorroboratedBibliographic(List.of("Casino Royal"),posts,List.of("Casino Royale: Uncut Edition"),witnesses).matched());
    }

    @Test void ordinaryBibliographicEvidenceRemainsTheFirstRouteWithoutWitnesses() {
        var exact=TitleEvidence.assessCorroboratedBibliographic(List.of("Casino Royale"),List.of(),List.of("Casino Royale"),List.of());
        assertTrue(exact.matched());assertEquals("DOCUMENTED_COMPLETE_TITLE",exact.method());
        var technical=TitleEvidence.assessCorroboratedBibliographic(List.of("Gantz II 4K"),List.of(),List.of("Gantz 2"),List.of());
        assertTrue(technical.matched());assertEquals("BIBLIOGRAPHIC_COMPLETE_TITLE",technical.method());
    }

    private static TitleEvidence.CreditMention creditMention(String source) {
        return new TitleEvidence.CreditMention("Daniel Craig",8784,"James Bond",source,"main/narrative","raw-movie.json","credit-1");
    }
    private static PostReader.Post narrativePost(String source,int status,String error) {
        return new PostReader.Post("https://club-hd.com/threads/source.1/",source,status,error,List.of(),java.util.Set.of(),java.util.Set.of(),List.of(),List.of(),List.of(),List.of(),"UNKNOWN");
    }
}
