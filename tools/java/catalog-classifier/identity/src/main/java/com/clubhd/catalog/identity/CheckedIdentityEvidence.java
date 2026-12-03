package com.clubhd.catalog.identity;

import com.clubhd.catalog.identity.IdentityApplication.Decision;
import com.clubhd.catalog.identity.IdentityRepository.Seed;
import com.clubhd.catalog.identity.PostReader.Post;
import com.clubhd.catalog.identity.TmdbLookup.ProviderMovie;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;
import java.util.zip.GZIPInputStream;

/** Offline evidence replay required before a modern checked PASS can be written. */
final class CheckedIdentityEvidence {
    private static final Pattern ROW_REF=Pattern.compile("imdb-dataset:sha256:([a-f0-9]{64})#title\\.(basics|akas)\\.tsv:line=([1-9][0-9]*)");
    private static final Set<String> SOURCE_FIELDS=Set.of("header_title","original_title","alternate_title","poster_title","header_year","body_year","body_year_text","director_text","director","actor","content_type_declared","source_edition_text");
    private CheckedIdentityEvidence(){}
    private record Source(JsonNode meta,byte[] body){}
    private record ImdbNames(ImdbIndex.ImdbTitle row,Set<String>names){}

    static void validate(Decision d)throws Exception {
        require(d.complete()&&!d.evidence().isEmpty(),"CHECK_INCOMPLETE_DECISION");
        List<Post>posts=replayPosts(d);
        for(String reference:d.evidence())if(reference.startsWith("imdb-dataset:"))require(ROW_REF.matcher(reference).matches(),"INVALID_TYPED_IMDB_REFERENCE");else source(reference);
        if("IDENTIFIED_IMDB_ONLY".equals(d.status())){validateImdbOnly(d,posts);return;}
        IdentityApplication.validateForApply(d);
        ProviderMovie selected=d.candidates().stream().filter(m->"MOVIE".equals(m.type())&&Objects.equals(d.tmdbId(),m.id())&&Objects.equals(d.imdbId(),m.imdbId())).findFirst().orElseThrow(()->new IllegalArgumentException("CHECK_SELECTED_MOVIE_MISSING"));
        require(selected.error()==null&&d.tmdbId()!=null&&d.tmdbId()>0&&d.resolvedReleaseYear()!=null,"CHECK_INVALID_VERIFIED_IDENTITY");
        JsonNode raw=movieDetails(selected);
        require(raw!=null,"CHECK_RAW_MOVIE_DETAIL_REQUIRED");
        validateProjection(d,selected,raw);
        for(String id:List.of(raw.path("imdb_id").asText(""),raw.path("external_ids").path("imdb_id").asText("")))
            if(!id.isBlank()&&!id.equals("null"))require(Objects.equals(id,d.imdbId()),"CHECK_RAW_IMDB_ID_CONFLICT");
        if(d.imdbId()!=null)require(raw.path("imdb_id").asText().equals(d.imdbId())||raw.path("external_ids").path("imdb_id").asText().equals(d.imdbId())||ProviderMappingEvidence.uniqueFind(selected),"CHECK_IMDB_MAPPING_NOT_PROVED");
        require(d.title()!=null&&!d.title().isBlank(),"CHECK_SELECTED_TITLE_REQUIRED");
    }

    /** Only positively observed conflicts revoke a previous proof; transport gaps do not. */
    static String contradiction(Seed current,Decision d)throws Exception {
        List<Post>successful=new ArrayList<>();
        for(Post post:d.posts())if(post.error()==null&&post.httpStatus()==200)successful.add(replayPost(d,post));
        for(Post post:successful) {
            if(Set.of("TV","COLLECTION","CONFLICT").contains(post.contentType()))return "SOURCE_TYPE_OR_SCOPE_CONFLICT";
            if(current.oldImdbId()!=null&&!current.oldImdbId().isBlank()&&post.imdbIds().stream().anyMatch(id->!id.equals(current.oldImdbId())))return "PUBLISHED_SOURCE_IMDB_CONFLICT";
            if(current.oldTmdbId()!=null&&post.tmdbIds().stream().anyMatch(id->!id.equals(current.oldTmdbId())))return "PUBLISHED_SOURCE_TMDB_CONFLICT";
        }
        if(d.imdbRows()!=null)for(var row:d.imdbRows())if(Objects.equals(row.id(),current.oldImdbId())) {
            literalImdb(d,row);if(!ResolutionPolicy.compatible(row))return "CURRENT_IMDB_CONTENT_TYPE_CONFLICT";
        }
        for(ProviderMovie candidate:d.candidates()) {
            if(current.oldTmdbId()!=null&&candidate.id()!=current.oldTmdbId()&&!Objects.equals(candidate.imdbId(),current.oldImdbId()))continue;
            JsonNode raw=movieDetails(candidate);if(raw==null)continue;
            Set<String>rawIds=new HashSet<>();for(String field:List.of(raw.path("imdb_id").asText(""),raw.path("external_ids").path("imdb_id").asText("")))if(!field.isBlank()&&!field.equals("null"))rawIds.add(field);
            boolean relevant=current.oldTmdbId()!=null&&candidate.id()==current.oldTmdbId()||current.oldImdbId()!=null&&rawIds.contains(current.oldImdbId());
            if(!relevant)continue;if(rawIds.size()>1)return "CURRENT_PROVIDER_INTERNAL_ID_CONFLICT";
            for(String id:List.of(raw.path("imdb_id").asText(""),raw.path("external_ids").path("imdb_id").asText("")))
                if(!id.isBlank()&&!id.equals("null")&&current.oldImdbId()!=null&&!current.oldImdbId().isBlank()&&!current.oldImdbId().equals(id))return "CURRENT_PROVIDER_CROSS_ID_CONFLICT";
            Set<String>names=movieNames(raw);
            if(d.imdbRows()!=null)for(var row:d.imdbRows())if(Objects.equals(row.id(),current.oldImdbId())) {
                ImdbNames literal=literalImdb(d,row);if(!ResolutionPolicy.compatible(row))return "CURRENT_IMDB_CONTENT_TYPE_CONFLICT";names.addAll(literal.names());
            }
            for(Post post:successful)for(var fact:post.facts())if(Set.of("original_title","poster_title").contains(fact.field())) {
                boolean anchor=current.oldImdbId()!=null&&post.imdbIds().contains(current.oldImdbId())||current.oldTmdbId()!=null&&post.tmdbIds().contains(current.oldTmdbId());
                if(!TitleEvidence.assess(List.of(fact.value()),List.of(),names,anchor,IdentityApplication.secondarySupport(candidate,List.of(post))).matched())return "CURRENT_SOURCE_COMPLETE_TITLE_CONFLICT";
            }
        }
        return null;
    }

    private static void validateProjection(Decision d,ProviderMovie claimed,JsonNode raw)throws Exception {
        ProviderMovie actual=TmdbLookup.fromDetails(raw,List.of());
        require(actual.error()==null&&Objects.equals(claimed.imdbId(),actual.imdbId()),"CHECK_RAW_PROVIDER_ID_PROJECTION_CONFLICT");
        require(new HashSet<>(claimed.tmdbTitles()).equals(new HashSet<>(actual.titles()))&&!claimed.tmdbTitles().isEmpty(),"CHECK_RAW_TMDB_TITLES_NOT_LITERAL");
        require(new HashSet<>(claimed.tmdbYears()).equals(new HashSet<>(actual.years())),"CHECK_RAW_TMDB_YEARS_NOT_LITERAL");
        Set<String>names=new LinkedHashSet<>(actual.titles());Set<Integer>years=new HashSet<>(actual.years());
        if(d.imdbRows()!=null)for(var row:d.imdbRows())if(Objects.equals(row.id(),claimed.imdbId())) {
            ImdbNames literal=literalImdb(d,row);require(ResolutionPolicy.compatible(row),"CHECK_IMDB_TYPE_PROJECTION_CONFLICT");names.addAll(literal.names());if(row.year()!=null)years.add(row.year());
        }
        require(names.containsAll(claimed.titles())&&new HashSet<>(claimed.titles()).containsAll(actual.titles()),"CHECK_MERGED_TITLE_NOT_RAW_OR_IMDB_LITERAL");
        require(years.containsAll(claimed.years())&&new HashSet<>(claimed.years()).containsAll(actual.years()),"CHECK_MERGED_YEAR_NOT_RAW_OR_IMDB_LITERAL");
        require(roleProjection(raw,claimed.directors(),actual.directors(),true,claimed.evidence()),"CHECK_DIRECTOR_PROJECTION_NOT_DOCUMENTED");
        require(roleProjection(raw,claimed.actors(),actual.actors(),false,claimed.evidence()),"CHECK_CAST_PROJECTION_NOT_DOCUMENTED");
    }
    private static boolean roleProjection(JsonNode raw,List<String>claimed,List<String>primary,boolean directors,List<String>references)throws Exception {
        if(claimed.size()==primary.size()&&new HashSet<>(claimed).equals(new HashSet<>(primary)))return true;
        Map<Integer,Set<String>>people=new LinkedHashMap<>();
        for(JsonNode credit:raw.path("credits").path(directors?"crew":"cast")) {
            if(directors&&!credit.path("job").asText().equals("Director"))continue;
            int id=credit.path("id").asInt();if(id<=0)return false;
            Set<String>names=people.computeIfAbsent(id,k->new LinkedHashSet<>());for(String field:List.of("name","original_name"))if(credit.hasNonNull(field))names.add(credit.path(field).asText());
        }
        if(claimed.size()!=people.size())return false;
        Map<Integer,String>imdbIds=new HashMap<>();List<JsonNode>entities=new ArrayList<>();
        for(String reference:references)if(!reference.startsWith("imdb-dataset:")) {
            Source proof=source(reference);if(proof.meta.path("status").asInt()!=200||proof.meta.hasNonNull("error"))continue;
            String url=proof.meta.path("url").asText();Matcher person=Pattern.compile("https://api\\.themoviedb\\.org/3/person/([1-9][0-9]*)\\?.*").matcher(url);
            if(person.matches()&&people.containsKey(Integer.valueOf(person.group(1)))) {
                JsonNode data=EvidenceStore.JSON.readTree(proof.body);int id=Integer.parseInt(person.group(1));require(data.path("id").asInt()==id,"CHECK_PERSON_PROFILE_ID_CONFLICT");
                if(data.hasNonNull("name"))people.get(id).add(data.path("name").asText());for(JsonNode name:data.path("also_known_as"))if(name.isTextual())people.get(id).add(name.asText());
                if(data.path("imdb_id").asText().matches("nm[0-9]+"))imdbIds.put(id,data.path("imdb_id").asText());
            }else if(url.matches("https://www\\.wikidata\\.org/wiki/Special:EntityData/Q[1-9][0-9]*\\.json"))for(JsonNode entity:EvidenceStore.JSON.readTree(proof.body).path("entities"))if(!entity.has("missing"))entities.add(entity);
        }
        for(JsonNode entity:entities)for(var person:people.entrySet())if(TmdbLookup.claimStrings(entity,"P4985").equals(Set.of(person.getKey().toString()))) {
            Set<String>ids=TmdbLookup.claimStrings(entity,"P345");if(ids.size()>1||imdbIds.containsKey(person.getKey())&&!ids.isEmpty()&&!ids.equals(Set.of(imdbIds.get(person.getKey()))))continue;
            person.getValue().addAll(TmdbLookup.entityNames(entity));
        }
        Map<Integer,Integer>assigned=new HashMap<>();for(int index=0;index<claimed.size();index++)if(!assignPerson(index,claimed,people,assigned,new HashSet<>()))return false;
        return true;
    }
    private static boolean assignPerson(int index,List<String>names,Map<Integer,Set<String>>people,Map<Integer,Integer>assigned,Set<Integer>visited) {
        for(var person:people.entrySet())if(Titles.exactAny(List.of(names.get(index)),person.getValue())&&visited.add(person.getKey())) {
            Integer previous=assigned.get(person.getKey());if(previous==null||assignPerson(previous,names,people,assigned,visited)){assigned.put(person.getKey(),index);return true;}
        }
        return false;
    }

    private static void validateImdbOnly(Decision d,List<Post>posts)throws Exception {
        require(d.rule().equals("DOCUMENTED_IMDB_WITHOUT_TMDB_V4")&&d.tmdbId()==null&&d.imdbId()!=null&&d.imdbId().matches("tt[0-9]{7,}")&&d.candidates().isEmpty(),"CHECK_IMDB_ONLY_RULE_REQUIRED");
        Set<String>sourceIds=new TreeSet<>();
        for(Post post:posts) {
            require(!Set.of("TV","COLLECTION","CONFLICT").contains(post.contentType())&&post.tmdbIds().isEmpty(),"CHECK_IMDB_ONLY_SOURCE_TYPE_OR_TMDB_CONFLICT");
            sourceIds.addAll(post.imdbIds());
        }
        require(sourceIds.isEmpty()||sourceIds.equals(Set.of(d.imdbId())),"CHECK_IMDB_ONLY_SOURCE_ID_CONFLICT");
        Set<String>supported=new HashSet<>();ImdbNames selected=null;
        Set<Integer>years=YearEvidence.sourceYears(d.input(),posts);
        require(d.imdbRows()!=null,"CHECK_IMDB_ONLY_ROWS_REQUIRED");
        for(var row:d.imdbRows()) {
            ImdbNames literal=literalImdb(d,row);
            if(!ResolutionPolicy.compatible(row)||row.year()==null||!years.contains(row.year()))continue;
            if(!sourceIds.isEmpty()&&!sourceIds.contains(row.id()))continue;
            if(TitleEvidence.assessBibliographic(List.of(d.input().title()),posts,literal.names()).matched()) {
                supported.add(row.id());if(row.id().equals(d.imdbId()))selected=literal;
            }
        }
        require(supported.equals(Set.of(d.imdbId()))&&selected!=null,"CHECK_IMDB_ONLY_BIBLIOGRAPHY_NOT_UNIQUE");
        require(Objects.equals(d.resolvedReleaseYear(),selected.row().year())&&d.years().contains(d.resolvedReleaseYear())&&Objects.equals(d.title(),selected.row().primaryTitle()),"CHECK_IMDB_ONLY_LITERAL_YEAR_OR_TITLE_CONFLICT");
        boolean emptyFind=false;
        for(String reference:d.evidence())if(!reference.startsWith("imdb-dataset:")) {
            Source snapshot=source(reference);String url=snapshot.meta.path("url").asText();
            if(!url.startsWith("https://api.themoviedb.org/3/find/"+d.imdbId()+"?")||!url.contains("external_source=imdb_id"))continue;
            require(snapshot.meta.path("status").asInt()==200&&!snapshot.meta.hasNonNull("error"),"CHECK_IMDB_ONLY_FIND_FAILED");
            JsonNode body=EvidenceStore.JSON.readTree(snapshot.body);
            for(String key:List.of("movie_results","tv_results","tv_episode_results"))require(body.path(key).isArray()&&body.path(key).isEmpty(),"CHECK_IMDB_ONLY_HAS_PROVIDER_CORRESPONDENCE");
            emptyFind=true;
        }
        require(emptyFind,"CHECK_IMDB_ONLY_EMPTY_FIND_PROOF_REQUIRED");
    }

    private static ImdbNames literalImdb(Decision d,ImdbIndex.ImdbTitle row) {
        require(row.id()!=null&&row.id().matches("tt[0-9]{7,}")&&!row.rawRows().isEmpty()&&row.rawRows().size()==row.evidence().size()&&d.evidence().containsAll(row.evidence()),"CHECK_IMDB_LITERAL_ROWS_REQUIRED");
        Set<String>names=new LinkedHashSet<>();boolean basics=false;
        for(int index=0;index<row.rawRows().size();index++) {
            Matcher ref=ROW_REF.matcher(row.evidence().get(index));require(ref.matches(),"CHECK_IMDB_ROW_REFERENCE_INVALID");
            String[]fields=row.rawRows().get(index).split("\t",-1);require(fields[0].equals(row.id()),"CHECK_IMDB_RAW_ROW_ID_CONFLICT");
            if(ref.group(2).equals("basics")) {
                require(fields.length==9&&fields[1].equals(row.type())&&fields[2].equals(row.primaryTitle())&&fields[3].equals(row.originalTitle()),"CHECK_IMDB_BASICS_NOT_LITERAL");
                Integer year=fields[5].matches("[12][0-9]{3}")?Integer.valueOf(fields[5]):null;require(Objects.equals(year,row.year()),"CHECK_IMDB_BASICS_YEAR_NOT_LITERAL");
                names.add(fields[2]);names.add(fields[3]);basics=true;
            }else {require(fields.length==8&&fields[1].matches("[1-9][0-9]*"),"CHECK_IMDB_AKA_NOT_LITERAL");names.add(fields[2]);}
        }
        names.remove("\\N");names.remove("");require(basics&&names.containsAll(row.matchedAliases()),"CHECK_IMDB_ALIAS_NOT_LITERAL");
        return new ImdbNames(row,names);
    }

    private static List<Post>replayPosts(Decision d)throws Exception {
        require(!d.posts().isEmpty()&&!d.input().links().isEmpty(),"CHECK_SOURCE_POST_REQUIRED");List<Post>result=new ArrayList<>();
        Set<String>required=new HashSet<>(),primary=new HashSet<>();for(var link:d.input().links())required.add(link.url());
        for(Post post:d.posts()) {
            require(required.contains(post.url()),"CHECK_POST_OUTSIDE_INVENTORY");require(post.error()==null&&post.httpStatus()==200,"CHECK_SOURCE_POST_INCOMPLETE");
            result.add(replayPost(d,post));if(!source(post.snapshotPath()).meta.path("method").asText().equals("agent_visual_transcription"))primary.add(post.url());
        }
        require(primary.containsAll(required),"CHECK_PRIMARY_SOURCE_COVERAGE_INCOMPLETE");
        return result;
    }
    private static Post replayPost(Decision d,Post claimed)throws Exception {
        require(d.evidence().contains(claimed.snapshotPath()),"CHECK_SOURCE_NOT_BOUND_TO_BUNDLE");
        Source snapshot=source(claimed.snapshotPath());JsonNode meta=snapshot.meta;
        require(meta.path("status").asInt()==200&&!meta.hasNonNull("error"),"CHECK_SOURCE_SNAPSHOT_INCOMPLETE");
        Post actual;
        if(meta.path("method").asText().equals("agent_visual_transcription")) {
            require(meta.path("postUrl").asText().equals(claimed.url())&&meta.hasNonNull("transcriptionFile"),"CHECK_IMAGE_POST_BINDING_REQUIRED");
            JsonNode transcript=EvidenceStore.JSON.readTree(Path.of(meta.path("transcriptionFile").asText()).toFile());
            require(transcript.path("reviewStatus").asText().equals("approved_independent_review"),"CHECK_IMAGE_TRANSCRIPTION_NOT_APPROVED");
            boolean bound=false;for(JsonNode row:transcript.path("records"))if(row.path("movieId").asLong()==d.movieId()&&row.path("imageUrl").asText().equals(meta.path("url").asText())
                    &&row.path("sha256").asText().equals(meta.path("sha256").asText())&&row.path("sourcePostSnapshot").asText().equals(meta.path("sourcePostSnapshot").asText())
                    &&(!row.has("reviewStatus")||row.path("reviewStatus").asText().equals("approved_independent_review"))&&row.path("facts").equals(meta.path("literal").path("facts")))bound=true;
            require(bound,"CHECK_IMAGE_LITERAL_FACTS_NOT_APPROVED");
            Source original=source(meta.path("sourcePostSnapshot").asText());require(original.meta.path("url").asText().equals(claimed.url())&&original.meta.path("status").asInt()==200,"CHECK_IMAGE_ORIGINAL_POST_INVALID");
            var document=org.jsoup.Jsoup.parse(new String(original.body,java.nio.charset.StandardCharsets.UTF_8),claimed.url());
            var article=document.selectFirst("article.message-threadStarter,article.message--threadStarter,article[data-thread-starter=true]");if(article==null)article=document.selectFirst("article.message,article[data-content^=post-]");
            require(article!=null,"CHECK_IMAGE_MAIN_POST_REQUIRED");var main=article.selectFirst(".message-body");require(main!=null,"CHECK_IMAGE_MAIN_BODY_REQUIRED");main=main.clone();main.select("blockquote,.quote,.bbCodeBlock--quote,.related,.relatedThreads,.signature,.message-signature").remove();
            require(main.select("img[src]").stream().anyMatch(image->image.absUrl("src").equals(meta.path("url").asText())),"CHECK_IMAGE_NOT_IN_MAIN_POST");
            List<PostReader.Fact>facts=new ArrayList<>();List<String>names=new ArrayList<>(),directors=new ArrayList<>(),actors=new ArrayList<>();
            for(JsonNode fact:meta.path("literal").path("facts")) {
                String field=fact.path("field").asText(),value=fact.path("value").asText();facts.add(new PostReader.Fact(field,value,"approved-image"));
                if(field.equals("poster_title"))names.add(value);if(field.equals("director"))directors.add(value);if(field.equals("actor"))actors.add(value);
            }
            actual=new Post(claimed.url(),claimed.snapshotPath(),200,null,facts,Set.of(),Set.of(),names,List.of(),directors,actors,"UNKNOWN");
        }else {
            require(meta.path("url").asText().equals(claimed.url()),"CHECK_POST_URL_MISMATCH");
            actual=new PostReader(null).parse(claimed.url(),new String(snapshot.body,java.nio.charset.StandardCharsets.UTF_8),claimed.snapshotPath());
            require(actual.error()==null,"CHECK_SOURCE_POST_PARSE_FAILED");
        }
        require(facts(actual).equals(facts(claimed))&&actual.imdbIds().equals(claimed.imdbIds())&&actual.tmdbIds().equals(claimed.tmdbIds())
                &&new HashSet<>(actual.directors()).equals(new HashSet<>(claimed.directors()))&&new HashSet<>(actual.actors()).equals(new HashSet<>(claimed.actors()))
                &&new HashSet<>(actual.years()).equals(new HashSet<>(claimed.years()))&&actual.contentType().equals(claimed.contentType()),"CHECK_SOURCE_FACTS_DO_NOT_REPLAY");
        return actual;
    }
    private static Set<String>facts(Post post){Set<String>result=new TreeSet<>();for(var fact:post.facts())if(SOURCE_FIELDS.contains(fact.field()))result.add(fact.field()+"\0"+fact.value());return result;}
    private static JsonNode movieDetails(ProviderMovie selected)throws Exception {
        for(String reference:selected.evidence())if(!reference.startsWith("imdb-dataset:")) {
            Source source=source(reference);String url=source.meta.path("url").asText();
            if(!url.startsWith("https://api.themoviedb.org/3/movie/"+selected.id()+"?"))continue;
            require(source.meta.path("status").asInt()==200&&!source.meta.hasNonNull("error"),"CHECK_RAW_MOVIE_DETAIL_FAILED");
            JsonNode data=EvidenceStore.JSON.readTree(source.body);require(data.path("id").asInt()==selected.id(),"CHECK_RAW_MOVIE_ID_CONFLICT");return data;
        }
        return null;
    }
    private static Set<String>movieNames(JsonNode raw) {
        Set<String>names=new LinkedHashSet<>();for(String field:List.of("title","original_title"))if(raw.hasNonNull(field))names.add(raw.path(field).asText());
        for(JsonNode title:raw.path("alternative_titles").path("titles"))if(title.hasNonNull("title"))names.add(title.path("title").asText());
        for(JsonNode translation:raw.path("translations").path("translations"))if(translation.path("data").hasNonNull("title"))names.add(translation.path("data").path("title").asText());
        names.remove("");return names;
    }
    private static Source source(String reference)throws Exception {
        EvidenceStore.verify(reference);Path path=Path.of(reference);JsonNode metadata=EvidenceStore.JSON.readTree(path.toFile());
        Path body=metadata.has("bodyFile")?path.getParent().resolve(metadata.path("bodyFile").asText()):Path.of(reference.replace(".json",".body.gz"));
        byte[]bytes;if(metadata.path("bodyEncoding").asText().equals("identity"))bytes=Files.readAllBytes(body);else try(var in=new GZIPInputStream(Files.newInputStream(body))){bytes=in.readAllBytes();}
        return new Source(metadata,bytes);
    }
    private static void require(boolean condition,String message){if(!condition)throw new IllegalArgumentException(message);}
}
