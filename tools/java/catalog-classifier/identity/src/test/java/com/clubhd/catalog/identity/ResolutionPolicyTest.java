package com.clubhd.catalog.identity;

import com.clubhd.catalog.identity.IdentityRepository.*;
import com.clubhd.catalog.identity.PostReader.*;
import com.clubhd.catalog.identity.TmdbLookup.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class ResolutionPolicyTest {
    private Seed seed(String name,int year){return new Seed(1,name,year,""+year,name,"NOT_FOUND",null,null,null,0.0,"old",List.of(new Link(1,"https://club-hd.com/threads/test.1/",name)),"fp");}
    private ImdbIndex.ImdbTitle row(String id,String name,int year){return new ImdbIndex.ImdbTitle(id,name,name,"movie",year,List.of(name),List.of("raw"),List.of("imdb-dataset:sha256:abc#title.basics.tsv:line=2"));}
    private ProviderMovie movie(String id,String name,int year){return new ProviderMovie(99,id,List.of(name),List.of(year),List.of(),List.of(),"MOVIE",List.of("api.json"),null);}
    private Post post(String name,int year,String id){return new Post("https://club-hd.com/threads/test.1/","post.json",200,null,List.of(new Fact("original_title",name,"title"),new Fact("body_year",""+year,"year")),id==null?Set.of():Set.of(id),Set.of(),List.of(name),List.of(year),List.of(),List.of(),"MOVIE");}
    @Test void providerConsensusMayCorrectTheResolvedYearWithoutEditingPublishedInput()throws Exception {
        var seed=seed("Annapolis",2005);var m=movie("tt0417433","Annapolis",2006);var row=row(m.imdbId(),"Annapolis",2006);
        var a=ResolutionPolicy.assess(seed,List.of(post(seed.title(),2005,m.imdbId())),IdentityApplication.bridgeFromRow(m,row),List.of(row));
        assertTrue(a.supported());assertEquals(2006,a.year());assertEquals(2005,seed.year());assertTrue(a.notes().stream().anyMatch(n->n.startsWith("PUBLISHED_YEAR_DISAGREEMENT_PRESERVED")));
    }
    @Test void imdbBridgeCannotFabricateIndependentTmdbYearAgreement()throws Exception {
        var seed=seed("Annapolis",2006);var m=movie("tt0417433","Annapolis",2007);var row=row(m.imdbId(),"Annapolis",2006);var bridged=IdentityApplication.bridgeFromRow(m,row);
        assertTrue(bridged.years().contains(2006));assertEquals(List.of(2007),bridged.tmdbYears());
        assertFalse(ResolutionPolicy.assess(seed,List.of(post(seed.title(),2006,m.imdbId())),bridged,List.of(row)).supported());
    }
    @Test void headerAndBodyYearsAreRetainedAndProviderAgreementCanResolveTheHeader()throws Exception {
        var seed=seed("Arctic Dogs",2019);var p=post(seed.title(),2018,"tt4426464");var row=row("tt4426464",seed.title(),2019);
        var a=ResolutionPolicy.assess(seed,List.of(p),movie(row.id(),seed.title(),2019),List.of(row));assertTrue(a.supported());assertEquals(2019,a.year());assertEquals(Set.of(2018,2019),YearEvidence.sourceYears(seed,List.of(p)));
    }
    @Test void exactBibliographyDoesNotRequireInventingSourceCast()throws Exception {
        var seed=seed("Lost Bullet",2020);var row=row("tt10456740",seed.title(),2020);var p=post(seed.title(),2020,null);
        var a=ResolutionPolicy.assess(seed,List.of(p),movie(row.id(),seed.title(),2020),List.of(row));assertTrue(a.supported());assertFalse(a.publishedAnchor());assertTrue(p.actors().isEmpty());
        assertFalse(ResolutionPolicy.assess(seed,List.of(p),movie(row.id(),seed.title(),2020),List.of()).supported());
    }
    @Test void aDiscoveredIdentifierDoesNotLicenseATitleTypoOrOverrideAPublishedId()throws Exception {
        var seed=seed("Elieen",2023);var row=row("tt5198890","Eileen",2023);var m=movie(row.id(),row.primaryTitle(),2023);
        assertFalse(ResolutionPolicy.assess(seed,List.of(post(seed.title(),2023,null)),m,List.of(row)).supported());
        assertFalse(ResolutionPolicy.assess(seed,List.of(post("Eileen",2023,"tt9999999")),m,List.of(row)).supported());
    }
    @Test void aWrongPublishedIdStillCannotMapDolphinReefToBadBoys()throws Exception {
        var seed=seed("Dolphin Reef",2020);var row=row("tt1502397","Bad Boys for Life",2020);
        assertFalse(ResolutionPolicy.assess(seed,List.of(post(seed.title(),2020,row.id())),movie(row.id(),row.primaryTitle(),2020),List.of(row)).supported());
    }
    @Test void sameTitleAndYearWithTwoIdsCannotBeDeclaredUnique()throws Exception {
        var seed=seed("Camille",2008);var p=post(seed.title(),2008,null);var a=movie("tt0462219",seed.title(),2008);var b=new ProviderMovie(100,"tt9999999",a.titles(),a.years(),List.of("A Director"),List.of(),"MOVIE",a.evidence(),null);var rows=List.of(row(a.imdbId(),seed.title(),2008),row(b.imdbId(),seed.title(),2008));
        var d=new IdentityApplication.Decision(1,"fp","VERIFIED_BY_METADATA","UNIQUE_DOCUMENTED_BIBLIOGRAPHY_V4",a.id(),a.imdbId(),seed.title(),2008,seed,List.of(p),List.of(a,b),List.of(seed.title()),List.of(2008),List.of("api.json"),List.of(),List.of(),true,rows);
        assertThrows(IllegalArgumentException.class,()->IdentityApplication.validateForApply(d));
    }
    @Test void incompleteExactBibliographicDecisionIsRejectedAtApplication()throws Exception {
        var seed=seed("Camille",2008);var row=row("tt0462219",seed.title(),2008);var m=movie(row.id(),seed.title(),2008);
        var d=new IdentityApplication.Decision(1,"fp","VERIFIED_BY_METADATA","UNIQUE_DOCUMENTED_BIBLIOGRAPHY_V4",m.id(),m.imdbId(),seed.title(),2008,seed,List.of(post(seed.title(),2008,null)),List.of(m),List.of(seed.title()),List.of(2008),List.of("api.json"),List.of(),List.of(),false,List.of(row));
        assertThrows(IllegalArgumentException.class,()->IdentityApplication.validateForApply(d));
    }
}
