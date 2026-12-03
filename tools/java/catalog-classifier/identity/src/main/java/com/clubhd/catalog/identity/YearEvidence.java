package com.clubhd.catalog.identity;

import com.clubhd.catalog.identity.IdentityRepository.Seed;
import com.clubhd.catalog.identity.PostReader.Post;
import com.clubhd.catalog.identity.TmdbLookup.ProviderMovie;
import java.util.*;

/** Keeps source years distinct from independently documented provider years. */
final class YearEvidence {
    record Assessment(Integer year,String method,List<String> notes) { boolean matched(){return year!=null;} }
    private YearEvidence() {}
    static Set<Integer> sourceYears(Seed seed,List<Post> posts) {
        Set<Integer> values=new TreeSet<>();values.add(seed.year());
        for(Post post:posts)if(post.error()==null)for(var fact:post.facts())if(Set.of("header_year","body_year").contains(fact.field())) {
            try{values.add(Integer.parseInt(fact.value()));}catch(NumberFormatException ignored){}
        }
        return values;
    }
    static Assessment assess(Seed seed,List<Post> posts,ProviderMovie movie,ImdbIndex.ImdbTitle imdb,boolean publishedIdAnchor) {
        Set<Integer> source=sourceYears(seed,posts),tmdb=new TreeSet<>(movie.tmdbYears());
        List<String> notes=new ArrayList<>();notes.add("SOURCE_YEARS:"+source);notes.add("TMDB_RAW_YEARS:"+tmdb);
        if(imdb!=null&&imdb.year()!=null) {
            notes.add("IMDB_START_YEAR:"+imdb.year());
            if(tmdb.contains(imdb.year())) {
                if(source.contains(imdb.year()))return new Assessment(imdb.year(),"IMDB_TMDB_AND_SOURCE_YEAR",notes);
                if(publishedIdAnchor) {
                    notes.add("PUBLISHED_YEAR_DISAGREEMENT_PRESERVED:"+source+";resolved="+imdb.year());
                    return new Assessment(imdb.year(),"PUBLISHED_ID_AND_PROVIDER_YEAR_CONSENSUS",notes);
                }
            }
        }
        List<Integer> shared=source.stream().filter(tmdb::contains).toList();
        // A documented regional/festival year is usable only when the source
        // context is unambiguous; do not pick arbitrarily among several years.
        if(shared.size()==1)return new Assessment(shared.getFirst(),"DOCUMENTED_TMDB_SOURCE_YEAR_CONTEXT",notes);
        notes.add(shared.isEmpty()?"NO_DOCUMENTED_RELEASE_YEAR_AGREEMENT":"AMBIGUOUS_RELEASE_YEAR_CONTEXT");
        return new Assessment(null,"UNRESOLVED_YEAR",notes);
    }
}
