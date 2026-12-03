package com.clubhd.catalog.identity;

import com.clubhd.catalog.identity.IdentityRepository.Seed;
import com.clubhd.catalog.identity.PostReader.Post;
import com.clubhd.catalog.identity.TmdbLookup.ProviderMovie;
import java.util.*;

/** Shared by proposal generation and application; discovery IDs never become post IDs. */
final class ResolutionPolicy {
    record Assessment(boolean supported,boolean publishedAnchor,Integer year,String rule,List<String> conflicts,List<String> notes) {}
    private ResolutionPolicy() {}
    static boolean compatible(ImdbIndex.ImdbTitle row){return Set.of("movie","tvMovie","short","video").contains(row.type());}
    static ImdbIndex.ImdbTitle row(ProviderMovie m,List<ImdbIndex.ImdbTitle>rows){return rows.stream().filter(r->Objects.equals(r.id(),m.imdbId())).findFirst().orElse(null);}
    static Assessment assess(Seed seed,List<Post>posts,ProviderMovie m,List<ImdbIndex.ImdbTitle>rows)throws Exception {
        Set<String>sourceIds=new TreeSet<>();Set<Integer>tmdbIds=new TreeSet<>();
        for(Post p:posts)if(p.error()==null){sourceIds.addAll(p.imdbIds());tmdbIds.addAll(p.tmdbIds());}
        boolean published=sourceIds.size()==1&&m.imdbId()!=null&&sourceIds.contains(m.imdbId())||tmdbIds.size()==1&&tmdbIds.contains(m.id());
        List<String>conflicts=IdentityApplication.contextContradictions(m,posts),notes=new ArrayList<>();
        if(sourceIds.size()>1||tmdbIds.size()>1)conflicts.add("CONFLICTING_EXPLICIT_IDENTIFIERS");
        if(!sourceIds.isEmpty()&&(m.imdbId()==null||!sourceIds.contains(m.imdbId())))conflicts.add("EXPLICIT_IMDB_DISAGREEMENT");
        if(!tmdbIds.isEmpty()&&!tmdbIds.contains(m.id()))conflicts.add("EXPLICIT_TMDB_DISAGREEMENT");
        var imdb=row(m,rows);
        if(imdb!=null&&!compatible(imdb))conflicts.add("CROSS_PROVIDER_CONTENT_TYPE_CONFLICT");
        var year=YearEvidence.assess(seed,posts,m,imdb,published);notes.addAll(year.notes());notes.add("YEAR_RULE:"+year.method());
        if(!year.matched())conflicts.add("NO_UNAMBIGUOUS_DOCUMENTED_YEAR");
        var mentions=published?List.<TitleEvidence.CreditMention>of():NarrativeEvidence.mentions(posts,m);
        var title=published?TitleEvidence.assess(List.of(seed.title()),posts,m.titles(),true,IdentityApplication.secondarySupport(m,posts))
                :TitleEvidence.assessCorroboratedBibliographic(List.of(seed.title()),posts,m.titles(),mentions);
        if(!title.matched())conflicts.add("TITLE_IDENTITY_NOT_SUPPORTED");
        if(title.method().contains("CORROBORATED_TERMINAL_E")&&(imdb==null||imdb.year()==null||!Objects.equals(imdb.year(),year.year())||!YearEvidence.sourceYears(seed,posts).contains(imdb.year())||!m.tmdbYears().contains(imdb.year())))conflicts.add("CORROBORATED_SPELLING_REQUIRES_THREE_WAY_YEAR_AGREEMENT");
        notes.add("TITLE_RULE:"+title.method());notes.add("TITLE_SOURCE_LITERAL:"+title.sourceLiteral());notes.add("TITLE_DOCUMENTED_NAME:"+title.documentedTitle());
        for(String difference:title.differences())notes.add("TITLE_TRANSFORMATION:"+difference);
        if(!published) {
            if(imdb==null||m.imdbId()==null)conflicts.add("EXACT_BIBLIOGRAPHIC_IMDB_ROW_REQUIRED");
            Set<String> peers=new HashSet<>();var sourceYears=YearEvidence.sourceYears(seed,posts);
            for(var candidateRow:rows)if(compatible(candidateRow)&&candidateRow.year()!=null&&sourceYears.contains(candidateRow.year())) {
                Set<String> rowNames=new LinkedHashSet<>(candidateRow.matchedAliases());rowNames.add(candidateRow.primaryTitle());rowNames.add(candidateRow.originalTitle());
                if(TitleEvidence.assessCorroboratedBibliographic(List.of(seed.title()),posts,rowNames,mentions).matched())peers.add(candidateRow.id());
            }
            if(peers.size()>1)conflicts.add("MULTIPLE_IMDB_TITLE_YEAR_CANDIDATES");
            // Provider titles may include explicitly attributed IMDb names, but
            // the source literal must also be supported by the actual IMDb row.
            if(imdb!=null) {
                Set<String>names=new LinkedHashSet<>(imdb.matchedAliases());names.add(imdb.primaryTitle());names.add(imdb.originalTitle());
                if(!TitleEvidence.assessCorroboratedBibliographic(List.of(seed.title()),posts,names,mentions).matched())conflicts.add("SOURCE_TITLE_NOT_DOCUMENTED_BY_IMDB");
            }
        }
        for(var mention:mentions)notes.add("NARRATIVE_CHARACTER_PERFORMER_PAIR:"+mention.characterLiteral()+"("+mention.personName()+");person="+mention.personId()+";source="+mention.sourceSnapshot()+";raw="+mention.rawTmdbSnapshot()+";credit="+mention.creditId());
        String rule=published?"SOURCE_ID_CROSSCHECKED_CONTEXT_V4":title.method().contains("CORROBORATED_TERMINAL_E")?"UNIQUE_CORROBORATED_SPELLING_V4":"UNIQUE_DOCUMENTED_BIBLIOGRAPHY_V4";
        return new Assessment(conflicts.isEmpty(),published,year.year(),rule,List.copyOf(conflicts),List.copyOf(notes));
    }
    static void validate(IdentityApplication.Decision d)throws Exception {
        if(!d.complete()||d.posts().stream().anyMatch(p->p.error()!=null))throw new IllegalArgumentException("V4_INCOMPLETE_DECISION");
        var valid=new ArrayList<Map.Entry<ProviderMovie,Assessment>>();for(var candidate:d.candidates()){var assessed=assess(d.input(),d.posts(),candidate,d.imdbRows());if(assessed.supported())valid.add(Map.entry(candidate,assessed));}
        if(valid.size()!=1)throw new IllegalArgumentException("V4_SUPPORTED_CANDIDATE_NOT_UNIQUE");
        var entry=valid.getFirst();var m=entry.getKey();var a=entry.getValue();
        if(!ProviderMappingEvidence.uniqueFind(m))throw new IllegalArgumentException("V4_UNIQUE_FIND_PROOF_REQUIRED");
        if(!Objects.equals(d.tmdbId(),m.id())||!Objects.equals(d.imdbId(),m.imdbId())||!Objects.equals(d.resolvedReleaseYear(),a.year())||!d.rule().equals(a.rule())||!d.status().equals(a.publishedAnchor()?"VERIFIED_BY_ID":"VERIFIED_BY_METADATA"))throw new IllegalArgumentException("V4_DECISION_DOES_NOT_REPLAY");
    }
}
