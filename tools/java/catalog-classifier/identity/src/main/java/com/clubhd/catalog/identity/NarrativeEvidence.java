package com.clubhd.catalog.identity;

import com.clubhd.catalog.identity.PostReader.Post;
import com.clubhd.catalog.identity.TmdbLookup.ProviderMovie;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;

/** Literal narrative corroboration, kept separate from structured cast extraction. */
final class NarrativeEvidence {
    private static final Pattern TECHNICAL=Pattern.compile("(?imu)^[ \\t]*(?:C[oó]digo|Media[ \\t]*Info|Datos[ \\t]+t[eé]cnicos|Capturas|Enlaces|Format)[ \\t]*(?::|\\R|$)");
    private static final Pattern COMPARISON=Pattern.compile("(?iu)\\b(?:comparad[ao]|comparaci[oó]n|recomendaci[oó]n|recomendamos|recomienda|comentario|comentarios|opini[oó]n|similar|visita|otra[ \\t]+pel[ií]cula|a[ \\t]+diferencia|parecid[ao])\\b");
    private NarrativeEvidence() {}
    static List<TitleEvidence.CreditMention> mentions(List<Post>posts,ProviderMovie movie)throws Exception {
        if(movie.imdbId()==null||movie.error()!=null||!"MOVIE".equals(movie.type()))return List.of();
        var result=new ArrayList<TitleEvidence.CreditMention>();
        for(String reference:movie.evidence()) {
            if(reference.startsWith("imdb-dataset:"))continue;
            Path file=Path.of(reference);if(!Files.isRegularFile(file))continue;
            var meta=EvidenceStore.JSON.readTree(file.toFile());if(!meta.path("url").asText().startsWith("https://api.themoviedb.org/3/movie/"+movie.id()+"?"))continue;
            if(meta.path("status").asInt()!=200||meta.hasNonNull("error"))continue;
            var raw=EvidenceStore.JSON.readTree(body(file));
            if(raw.path("id").asInt()!=movie.id()||!movie.imdbId().equals(raw.path("external_ids").path("imdb_id").asText(raw.path("imdb_id").asText())))continue;
            for(Post post:posts) {
                if(post.error()!=null||post.snapshotPath()==null)continue;
                Path source=Path.of(post.snapshotPath());var sourceMeta=EvidenceStore.JSON.readTree(source.toFile());
                if(!post.url().equals(sourceMeta.path("url").asText())||sourceMeta.path("status").asInt()!=200||sourceMeta.hasNonNull("error"))continue;
                String html=new String(body(source),StandardCharsets.UTF_8);var document=Jsoup.parse(html,post.url());Element main=PostReader.mainPost(document,post.url());if(main==null)continue;
                Element clean=main.clone();clean.select("blockquote,.bbCodeBlock--quote,.quote,.message-signature,.signature,.related,.relatedThreads,.related-threads,.comment,.comments,.recommendation,.recommendations,pre,code,.bbCodeBlock--code,.bbCodeCode,q,script,style").remove();
                String text=PostReader.structuredText(clean);var end=TECHNICAL.matcher(text);if(end.find())text=text.substring(0,end.start());
                for(String paragraph:text.split("\\R+")) {
                    if(paragraph.length()>1600||COMPARISON.matcher(paragraph).find())continue;
                    for(var credit:raw.path("credits").path("cast")) {
                        String actor=credit.path("name").asText(),character=credit.path("character").asText(),creditId=credit.path("credit_id").asText();int person=credit.path("id").asInt();
                        if(actor.isBlank()||character.isBlank()||creditId.isBlank()||person<=0)continue;
                        var pair=Pattern.compile("(?iu)(?<![\\p{L}\\p{N}])"+Pattern.quote(character)+"[ \\t]*\\([ \\t]*"+Pattern.quote(actor)+"[ \\t]*\\)");
                        if(pair.matcher(paragraph).find())result.add(new TitleEvidence.CreditMention(actor,person,character,post.snapshotPath(),main.cssSelector()+" / narrative paragraph: "+paragraph.strip(),reference,creditId));
                    }
                }
            }
        }
        return result.stream().distinct().toList();
    }
    private static byte[]body(Path metaFile)throws Exception {
        EvidenceStore.verify(metaFile.toString());var m=EvidenceStore.JSON.readTree(metaFile.toFile());Path f=metaFile.getParent().resolve(m.path("bodyFile").asText());
        if(m.path("bodyEncoding").asText().equals("identity"))return Files.readAllBytes(f);
        try(var in=new GZIPInputStream(Files.newInputStream(f))){return in.readAllBytes();}
    }
}
