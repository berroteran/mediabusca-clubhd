package com.clubhd.catalog.enrichment;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.util.*;
import static com.clubhd.catalog.enrichment.SourceData.*;

public final class TmdbCreditsSource {
    private final SourceHttp http;
    private final String token;
    public TmdbCreditsSource(SourceHttp http,String token) { this.http=http; this.token=token; }
    public Batch load(Movie movie) throws IOException,InterruptedException {
        if(token==null||token.isBlank()) throw new IOException("TMDB_TOKEN_REQUIRED");
        String url="https://api.themoviedb.org/3/movie/"+movie.tmdbId()+"/credits?language=en-US";
        JsonNode envelope=http.cached(url,token);
        Snapshot snapshot=new Snapshot("TMDB",Integer.toString(movie.tmdbId()),url,null,envelope.path("fetchedAt").asText(),envelope.path("data"));
        return parse(movie,snapshot);
    }
    static Batch parse(Movie movie,Snapshot source) throws IOException {
        JsonNode data=source.data();
        if(data.path("id").asInt()!=movie.tmdbId()||!data.path("cast").isArray()||!data.path("crew").isArray()) throw new IOException("INVALID_TMDB_CREDITS_RESPONSE");
        List<Credit> credits=new ArrayList<>(); Set<String> keys=new HashSet<>();
        for(String section:List.of("cast","crew")) {
            int index=0;
            for(JsonNode row:data.path(section)) {
                String path="/"+section+"/"+index++;
                if(!retainCredit(section.equals("cast")?"CAST":"CREW",text(row,"job"))) continue;
                String personId=row.path("id").asLong()>0?row.path("id").asText():null;
                String name=text(row,"name");
                String external=text(row,"credit_id");
                String key=external==null||external.isBlank()?section+":"+hash(row.toString())+":"+(index-1):section+":"+external;
                // An exact duplicated provider key is retained, with its position, for audit.
                if(!keys.add(key)) key+=":"+(index-1);
                String issue=personId==null||name==null||name.isBlank()?"INCOMPLETE_CREDIT":null;
                Person person=personId==null?null:new Person(Map.of("TMDB",personId),name,source,path);
                Integer order=row.path("order").isIntegralNumber()?row.path("order").asInt():null;
                credits.add(new Credit(key,person,section.equals("cast")?"CAST":"CREW",text(row,"department"),text(row,"job"),text(row,"character"),order,source,path,row,issue));
            }
        }
        return new Batch(credits,List.of(),List.of(source),credits.size(),0,credits.isEmpty()?"EMPTY":"SUCCESS",creditScopeNote(null));
    }
}
