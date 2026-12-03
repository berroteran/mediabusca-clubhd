package com.clubhd.catalog.identity;

import com.clubhd.catalog.identity.PostReader.Post;
import java.util.*;
import java.util.regex.*;

/** Compares source literals to documented full names, never search hypotheses. */
final class TitleEvidence {
    private static final Pattern HEADER_YEAR = Pattern.compile("\\((?:18|19|20)\\d{2}\\)");
    private static final Pattern TERMINAL_GROUP = Pattern.compile("^(.+?)\\s*[\\(\\[]([^()\\[\\]]+)[\\)\\]]\\s*$");
    private static final Pattern SEPARATOR = Pattern.compile("(?iu)\\s+(?:\\||-|—|–|aka)\\s+");
    private static final Pattern PART = Pattern.compile("(?iu)(?<![\\p{L}\\p{N}])(part|parte)\\s+(I|II|III|IV|V|VI|VII|VIII|IX|X|[1-9]|10)(?![\\p{L}\\p{N}]|[.,]\\d)");
    private static final Pattern SEQUEL = Pattern.compile("(?iu)(?<![\\p{L}\\p{N}])(II|III|IV|V|VI|VII|VIII|IX)(?=\\s*:|\\s*$)");
    private static final Pattern THE = Pattern.compile("(?iu)^(\\s*(?:\\d{1,4}\\s*:\\s*)?)the\\s+(.+)$");
    private static final Pattern HYPHEN = Pattern.compile("(?<=\\p{L})[-‐‑‒–—](?=\\p{L})");
    private static final String TECHNICAL_TAG = "(?:\\d{3,4}[pi]|[48]K|UHD|HDR(?:10\\+?)?|HEVC|[Hx]\\.?26[45]|Blu[- ]?ray|BDRip|WEB[- ]?DL|WEBRip)";
    private static final Pattern TECHNICAL_SUFFIX = Pattern.compile("(?iu)^(.+?)(?:\\s+[-–—]\\s+|\\s+)(?:"+TECHNICAL_TAG+"\\s+)*"+TECHNICAL_TAG+"$");
    private static final Pattern TECHNICAL_GROUP = Pattern.compile("(?iu)^(.+?)\\s*[\\[(]("+TECHNICAL_TAG+")[\\])]\\s*$");
    private static final List<String> ROMAN = List.of("I","II","III","IV","V","VI","VII","VIII","IX","X");
    private static final Set<String> TITLE_FIELDS = Set.of("original_title","alternate_title","poster_title","title");
    private TitleEvidence() { }

    public record Assessment(boolean matched, String method, List<String> differences,
                             String sourceLiteral, String documentedTitle, List<String> evidence) {
        public Assessment { differences=List.copyOf(differences); evidence=List.copyOf(evidence); }
    }

    /** A character/performer pair already verified by the snapshot-reading caller. */
    public record CreditMention(String personName, int personId, String characterLiteral,
                                String sourceSnapshot, String sourcePath, String rawTmdbSnapshot, String creditId) {
        public CreditMention {
            if(personId<=0)throw new IllegalArgumentException("CREDIT_PERSON_ID_REQUIRED");
            for(String value:List.of(Objects.requireNonNullElse(personName,""),Objects.requireNonNullElse(characterLiteral,""),
                    Objects.requireNonNullElse(sourceSnapshot,""),Objects.requireNonNullElse(sourcePath,""),
                    Objects.requireNonNullElse(rawTmdbSnapshot,""),Objects.requireNonNullElse(creditId,"")))
                if(value.isBlank())throw new IllegalArgumentException("COMPLETE_CHARACTER_CREDIT_WITNESS_REQUIRED");
        }
    }
    private record Literal(String value,String evidence) { }
    private record Variant(String value,List<String> differences) { }
    private record Pair(String target,List<String> differences) { }
    private enum Mode { STRICT, BIBLIOGRAPHIC, PUBLISHED_ID }

    /** Compatibility entry point: ID-anchored spelling rules remain disabled. */
    static boolean matches(Collection<String> inventory,List<Post> posts,Collection<String> documented) {
        return assess(inventory,posts,documented,false,false).matched();
    }

    /** Caller establishes matching published ID, compatible year/type and source context. */
    static Assessment assess(Collection<String> inventory,List<Post> posts,Collection<String> documented,
                             boolean publishedIdAnchor,boolean creativeSupport) {
        List<Literal> literals=sourceLiterals(inventory,posts);
        Collection<String> names=documented==null?List.of():documented;
        // Prefer strict full-title evidence, regardless of the order of weaker literals.
        for(Literal literal:literals) {
            Assessment strict=assessLiteral(literal,names,Mode.STRICT,false);
            if(strict.matched())return strict;
        }
        if(publishedIdAnchor)for(Literal literal:literals) {
            Assessment anchored=assessLiteral(literal,names,Mode.PUBLISHED_ID,creativeSupport);
            if(anchored.matched())return anchored;
        }
        return rejected();
    }

    /**
     * Full bibliographic aliases only. The caller must additionally validate
     * uniqueness, year, type and complete provider coverage; this is not an ID.
     */
    static Assessment assessBibliographic(Collection<String> inventory,List<Post> posts,Collection<String> documented) {
        Assessment strict=assess(inventory,posts,documented,false,false);
        if(strict.matched())return strict;
        Collection<String> names=documented==null?List.of():documented;
        for(Literal literal:sourceLiterals(inventory,posts)) {
            Assessment result=assessLiteral(literal,names,Mode.BIBLIOGRAPHIC,false);
            if(result.matched())return result;
        }
        return rejected();
    }

    /**
     * Adds only one missing/additional terminal ASCII e to the last word of a
     * complete title. The caller verifies each witness against this candidate's
     * raw cast, the literal source narrative, compatible year/type and uniqueness.
     * No spelling, article, edition, numeral or technical-tag changes are chained.
     */
    static Assessment assessCorroboratedBibliographic(Collection<String> inventory,List<Post> posts,
                                                      Collection<String> documented,Collection<CreditMention> verifiedMentions) {
        Assessment normal=assessBibliographic(inventory,posts,documented);
        if(normal.matched())return normal;
        if(posts==null||documented==null||verifiedMentions==null)return rejected();
        Set<String> successfulSnapshots=new HashSet<>();
        for(Post post:posts)if(post.error()==null&&post.httpStatus()==200)successfulSnapshots.add(post.snapshotPath());
        CreditMention witness=verifiedMentions.stream().filter(Objects::nonNull)
                .filter(mention->successfulSnapshots.contains(mention.sourceSnapshot())).findFirst().orElse(null);
        if(witness==null)return rejected();
        for(Literal literal:sourceLiterals(inventory,posts))for(String name:documented) {
            String difference=terminalEDifference(literal.value(),name);
            if(difference==null)continue;
            Set<String> evidence=new LinkedHashSet<>();evidence.add(literal.evidence());
            evidence.add(witness.sourceSnapshot()+"#"+witness.sourcePath());
            evidence.add(witness.rawTmdbSnapshot()+"#credits.cast[credit_id="+witness.creditId()+",person_id="+witness.personId()+"]");
            return new Assessment(true,"BIBLIOGRAPHIC_CORROBORATED_TERMINAL_E",List.of(difference),
                    literal.value(),name,List.copyOf(evidence));
        }
        return rejected();
    }

    private static String terminalEDifference(String source,String documented) {
        String[] left=Titles.normalize(source).split(" "),right=Titles.normalize(documented).split(" ");
        if(left.length<2||left.length!=right.length)return null;
        for(int index=0;index<left.length-1;index++)if(!left[index].equals(right[index]))return null;
        String a=left[left.length-1],b=right[right.length-1];
        if(!a.matches("[\\p{L}\\p{M}]+")||!b.matches("[\\p{L}\\p{M}]+"))return null;
        String shorter=a.length()<b.length()?a:b,longer=a.length()<b.length()?b:a;
        if(shorter.codePointCount(0,shorter.length())<5||!longer.equals(shorter+"e"))return null;
        return "ONE_TERMINAL_ASCII_E["+a+"→"+b+"]";
    }

    private static Assessment assessLiteral(Literal literal,Collection<String> names,Mode mode,boolean creative) {
        Pair whole=pair(literal.value(),names,mode,creative);
        if(whole!=null)return accepted(literal,whole,mode,false);
        List<String> components=parts(literal.value());
        if(components.size()<2)return rejected();
        List<String> targets=new ArrayList<>(),differences=new ArrayList<>();
        for(String component:components) {
            Pair match=pair(component,names,mode,creative);
            if(match==null)return rejected();
            targets.add(match.target());
            for(String difference:match.differences())differences.add("component["+component+"]:"+difference);
        }
        if(mode!=Mode.STRICT&&differences.size()>2)return rejected();
        return accepted(literal,new Pair(String.join(" | ",targets),differences),mode,true);
    }

    private static Assessment accepted(Literal literal,Pair pair,Mode mode,boolean compound) {
        String method=mode!=Mode.STRICT&&!pair.differences().isEmpty()?
                mode==Mode.PUBLISHED_ID?"PUBLISHED_ID_BOUNDED_SPELLING":"BIBLIOGRAPHIC_COMPLETE_TITLE"
                :compound?"DOCUMENTED_COMPLETE_COMPOUND":"DOCUMENTED_COMPLETE_TITLE";
        return new Assessment(true,method,pair.differences(),literal.value(),pair.target(),List.of(literal.evidence()));
    }
    private static Assessment rejected() {
        return new Assessment(false,"NO_DOCUMENTED_FULL_TITLE_MATCH",List.of(),null,null,List.of());
    }

    private static Pair pair(String literal,Collection<String> names,Mode mode,boolean creative) {
        String key=ordinalKey(literal);
        if(key.isEmpty())return null;
        for(String name:names)if(key.equals(ordinalKey(name))) {
            List<String> differences=Titles.normalize(literal).equals(Titles.normalize(name))?List.of()
                    :List.of("LABELLED_PART_ROMAN_ARABIC");
            return new Pair(name,differences);
        }
        if(mode==Mode.STRICT)return null;
        Pair best=null;
        List<Variant> sourceVariants=variants(literal,mode);
        for(String name:names)for(Variant source:sourceVariants)for(Variant target:variants(name,mode)) {
            List<String> differences=new ArrayList<>();
            source.differences().forEach(d->differences.add("source:"+d));
            target.differences().forEach(d->differences.add("documented:"+d));
            if(differences.size()>2)continue;
            List<String> transpositions=transpositions(ordinalKey(source.value()),ordinalKey(target.value()),creative);
            if(transpositions==null||differences.size()+transpositions.size()>2)continue;
            if(mode==Mode.BIBLIOGRAPHIC&&!transpositions.isEmpty())continue;
            differences.addAll(transpositions);
            if(differences.isEmpty())continue;
            if(best==null||differences.size()<best.differences().size())best=new Pair(name,List.copyOf(differences));
        }
        return best;
    }

    /** Finite, named operations only: no edit distance, translation or token deletion. */
    private static List<Variant> variants(String literal,Mode mode) {
        if(literal==null)return List.of();
        List<Variant> values=new ArrayList<>();values.add(new Variant(literal,List.of()));
        for(int operation:List.of(4,0,1,2,3))for(Variant previous:List.copyOf(values)) {
            if(previous.differences().size()>=2)continue;
            String changed=previous.value(),reason=null;
            if(operation==0&&mode==Mode.PUBLISHED_ID&&changed.contains("&")) {
                changed=changed.replace("&"," and ");reason="CONJUNCTION_AMPERSAND_AND";
            } else if(operation==1&&mode==Mode.PUBLISHED_ID) {
                Matcher the=THE.matcher(changed);
                if(the.matches()&&Titles.normalize(the.group(2)).split(" ").length>=2) {
                    changed=the.group(1)+the.group(2);reason="INITIAL_OR_NUMERIC_SUBTITLE_THE";
                }
            } else if(operation==2) {
                Matcher hyphen=HYPHEN.matcher(changed);
                if(hyphen.find()) {
                    int start=hyphen.start();
                    if(!hyphen.find()) {changed=changed.substring(0,start)+changed.substring(start+1);reason="ONE_INTERNAL_HYPHEN_JOIN";}
                }
            } else if(operation==3) {
                Matcher sequel=SEQUEL.matcher(changed);
                if(sequel.find()) {
                    int start=sequel.start(),end=sequel.end();
                    String numeral=Integer.toString(ROMAN.indexOf(sequel.group(1).toUpperCase(Locale.ROOT))+1);
                    if(!sequel.find()) {changed=changed.substring(0,start)+numeral+changed.substring(end);reason="SEQUEL_ROMAN_ARABIC_2_TO_9";}
                }
            } else if(operation==4) {
                Matcher technical=TECHNICAL_SUFFIX.matcher(changed),group=TECHNICAL_GROUP.matcher(changed);
                if(technical.matches()) {changed=technical.group(1);reason="REMOVE_TRAILING_TECHNICAL_TAGS";}
                else if(group.matches()) {changed=group.group(1);reason="REMOVE_TRAILING_TECHNICAL_GROUP";}
            }
            if(reason!=null) {
                List<String> reasons=new ArrayList<>(previous.differences());reasons.add(reason);
                values.add(new Variant(changed,List.copyOf(reasons)));
            }
        }
        return values;
    }

    private static List<String> transpositions(String source,String target,boolean creative) {
        String[] left=source.split(" "),right=target.split(" ");
        if(left.length!=right.length)return null;
        List<String> differences=new ArrayList<>();
        for(int index=0;index<left.length;index++)if(!left[index].equals(right[index])) {
            if(!oneAdjacentTransposition(left[index],right[index]))return null;
            differences.add("ADJACENT_TRANSPOSITION["+left[index]+"→"+right[index]+"]");
        }
        return differences.size()<=(creative?2:1)?differences:null;
    }
    private static boolean oneAdjacentTransposition(String left,String right) {
        int[] a=left.codePoints().toArray(),b=right.codePoints().toArray();
        if(a.length<5||a.length!=b.length||!left.matches("[\\p{L}\\p{M}]+")||!right.matches("[\\p{L}\\p{M}]+"))return false;
        int first=-1,second=-1;
        for(int index=0;index<a.length;index++)if(a[index]!=b[index]) {
            if(first<0)first=index;else if(second<0)second=index;else return false;
        }
        return first>=0&&second==first+1&&a[first]==b[second]&&a[second]==b[first];
    }

    private static List<Literal> sourceLiterals(Collection<String> inventory,List<Post> posts) {
        List<Literal> values=new ArrayList<>();int index=0;
        if(inventory!=null)for(String value:inventory) {
            if(value!=null&&!value.isBlank())values.add(new Literal(value,"inventory["+index+"]"));index++;
        }
        if(posts!=null)for(Post post:posts)if(post.error()==null)for(var fact:post.facts()) {
            if(TITLE_FIELDS.contains(fact.field()))values.add(new Literal(fact.value(),post.snapshotPath()+"#"+fact.path()));
            else if(fact.field().equals("header_title")) {
                Matcher year=HEADER_YEAR.matcher(fact.value());
                values.add(new Literal(year.find()?fact.value().substring(0,year.start()).trim():fact.value(),post.snapshotPath()+"#"+fact.path()));
            }
        }
        return values;
    }

    /** Only labelled part numerals change; all remaining title terms survive. */
    private static String ordinalKey(String literal) {
        if(literal==null)return "";
        Matcher matcher=PART.matcher(literal);StringBuilder value=new StringBuilder();
        while(matcher.find()) {
            int roman=ROMAN.indexOf(matcher.group(2).toUpperCase(Locale.ROOT));
            String numeral=roman<0?matcher.group(2):Integer.toString(roman+1);
            matcher.appendReplacement(value,Matcher.quoteReplacement(matcher.group(1)+" "+numeral));
        }
        matcher.appendTail(value);return Titles.normalize(value.toString());
    }
    private static List<String> parts(String literal) {
        Matcher terminal=TERMINAL_GROUP.matcher(literal);
        if(terminal.matches())return List.of(terminal.group(1).trim(),terminal.group(2).trim());
        String[] separated=SEPARATOR.split(literal);
        return separated.length>1?Arrays.asList(separated):List.of(literal);
    }
}
