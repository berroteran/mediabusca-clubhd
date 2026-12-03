package com.clubhd.catalog.identity;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/** Binds every retained IMDb literal to its typed line in an already-hashed dataset. */
final class ImdbRowBinding {
    private static final Pattern REFERENCE = Pattern.compile("imdb-dataset:sha256:([a-fA-F0-9]{64})#title\\.(basics|akas)\\.tsv:line=([1-9][0-9]*)");
    private static final String BASICS_HEADER = "tconst\ttitleType\tprimaryTitle\toriginalTitle\tisAdult\tstartYear\tendYear\truntimeMinutes\tgenres";
    private static final String AKAS_HEADER = "titleId\tordering\ttitle\tregion\tlanguage\ttypes\tattributes\tisOriginalTitle";
    private record Reference(String sha256,String type,long line) { }
    private static final class Dataset {
        final String type; final Path file; final NavigableMap<Long,String> rows = new TreeMap<>();
        Dataset(String type,Path file) { this.type=type;this.file=file; }
    }
    private ImdbRowBinding() { }

    static void verify(List<IdentityApplication.Decision> decisions,Map<String,Path> datasetsBySha256) throws Exception {
        Map<String,Dataset> datasets = new LinkedHashMap<>();
        for (var decision : decisions) {
            require(decision.imdbRows()!=null && decision.evidence()!=null,"IMDB_ROW_BINDING_MISSING_ROWS_OR_EVIDENCE");
            Set<String> decisionEvidence = new HashSet<>(decision.evidence());
            for (var title : decision.imdbRows()) {
                require(title!=null && title.id()!=null && title.id().matches("tt[0-9]+"),"IMDB_ROW_BINDING_INVALID_ID");
                require(title.rawRows()!=null && title.evidence()!=null && !title.rawRows().isEmpty()
                        && title.rawRows().size()==title.evidence().size(),"IMDB_ROW_BINDING_ROW_REFERENCE_COUNT");
                Set<String> documentedNames = new HashSet<>();boolean basics = false;
                for (int i=0;i<title.rawRows().size();i++) {
                    String literal=title.rawRows().get(i),evidence=title.evidence().get(i);
                    require(literal!=null && evidence!=null && decisionEvidence.contains(evidence),"IMDB_ROW_BINDING_REFERENCE_NOT_IN_DECISION");
                    Reference reference=parse(evidence);Path file=datasetsBySha256.get(reference.sha256());
                    require(file!=null,"IMDB_ROW_BINDING_DATASET_MISSING:"+reference.sha256());
                    Dataset dataset=datasets.computeIfAbsent(reference.sha256(),ignored->new Dataset(reference.type(),file));
                    require(dataset.type.equals(reference.type()),"IMDB_ROW_BINDING_DATASET_TYPE_CONFLICT");
                    String previous=dataset.rows.putIfAbsent(reference.line(),literal);
                    require(previous==null || previous.equals(literal),"IMDB_ROW_BINDING_REFERENCE_LITERAL_CONFLICT:"+evidence);
                    String[] fields=literal.split("\t",-1);
                    require(fields.length==(reference.type().equals("basics")?9:8),"IMDB_ROW_BINDING_WRONG_ROW_TYPE");
                    require(fields[0].equals(title.id()),"IMDB_ROW_BINDING_WRONG_ROW_ID");
                    if (reference.type().equals("basics")) {
                        basics=true;
                        require(Objects.equals(fields[1],title.type()) && Objects.equals(fields[2],title.primaryTitle())
                                && Objects.equals(fields[3],title.originalTitle()),"IMDB_ROW_BINDING_UNSUPPORTED_TITLE_FIELDS");
                        Integer year=fields[5].equals("\\N")?null:Integer.valueOf(fields[5]);
                        require(Objects.equals(year,title.year()),"IMDB_ROW_BINDING_UNSUPPORTED_START_YEAR");
                        addName(documentedNames,fields[2]);addName(documentedNames,fields[3]);
                    } else {
                        require(fields[1].matches("[1-9][0-9]*"),"IMDB_ROW_BINDING_INVALID_AKA_ORDERING");
                        addName(documentedNames,fields[2]);
                    }
                }
                require(basics,"IMDB_ROW_BINDING_BASICS_REQUIRED");
                require(title.matchedAliases()!=null && title.matchedAliases().stream().allMatch(documentedNames::contains),"IMDB_ROW_BINDING_UNSUPPORTED_ALIAS");
            }
        }
        for (Dataset dataset : datasets.values()) verifyDataset(dataset);
    }

    private static Reference parse(String evidence) {
        var matcher=REFERENCE.matcher(evidence);
        require(matcher.matches(),"IMDB_ROW_BINDING_INVALID_REFERENCE:"+evidence);
        long line;
        try { line=Long.parseLong(matcher.group(3)); }
        catch (NumberFormatException invalid) { throw new IllegalArgumentException("IMDB_ROW_BINDING_INVALID_LINE",invalid); }
        require(line>1,"IMDB_ROW_BINDING_REFERENCE_IS_HEADER");
        return new Reference(matcher.group(1).toLowerCase(Locale.ROOT),matcher.group(2),line);
    }

    private static void verifyDataset(Dataset dataset) throws Exception {
        try (var gzip=new GZIPInputStream(Files.newInputStream(dataset.file),65536);
             var reader=new BufferedReader(new InputStreamReader(gzip,StandardCharsets.UTF_8),65536)) {
            require(Objects.equals(reader.readLine(),dataset.type.equals("basics")?BASICS_HEADER:AKAS_HEADER),"IMDB_ROW_BINDING_DATASET_HEADER_TYPE_MISMATCH:"+dataset.file);
            Iterator<Map.Entry<Long,String>> requested=dataset.rows.entrySet().iterator();
            Map.Entry<Long,String> next=requested.hasNext()?requested.next():null;
            long line=1;String literal;
            while (next!=null && (literal=reader.readLine())!=null) {
                line++;
                if (line==next.getKey()) {
                    require(literal.equals(next.getValue()),"IMDB_ROW_BINDING_LITERAL_MISMATCH:"+dataset.type+":"+line);
                    next=requested.hasNext()?requested.next():null;
                }
            }
            require(next==null,"IMDB_ROW_BINDING_LINE_NOT_FOUND:"+dataset.type+":"+(next==null?"":next.getKey()));
        }
    }
    private static void addName(Set<String> names,String value) { if (!value.isBlank() && !value.equals("\\N")) names.add(value); }
    private static void require(boolean condition,String message) { if (!condition) throw new IllegalArgumentException(message); }
}
