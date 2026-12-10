package com.clubhd.catalog.identity;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import org.sqlite.SQLiteConfig;

/** Applies a verified proposal only to the unchanged, still-pending inventory row. */
public final class IdentityRepository implements AutoCloseable {
    public record Link(long id,String url,String title) {}
    public record Seed(long id,String title,int year,String releaseLabel,String normalizedKey,String oldStatus,Integer oldTmdbId,String oldImdbId,String oldMatchedTitle,Double oldConfidence,String oldUpdatedAt,List<Link>links,String fingerprint,
                       @JsonInclude(JsonInclude.Include.NON_NULL) Integer checked,
                       @JsonInclude(JsonInclude.Include.NON_NULL) String identityJson) {
        public Seed(long id,String title,int year,String releaseLabel,String normalizedKey,String oldStatus,Integer oldTmdbId,String oldImdbId,String oldMatchedTitle,Double oldConfidence,String oldUpdatedAt,List<Link>links,String fingerprint) {
            this(id,title,year,releaseLabel,normalizedKey,oldStatus,oldTmdbId,oldImdbId,oldMatchedTitle,oldConfidence,oldUpdatedAt,links,fingerprint,null,null);
        }
        Seed withFingerprint(String value){return new Seed(id,title,year,releaseLabel,normalizedKey,oldStatus,oldTmdbId,oldImdbId,oldMatchedTitle,oldConfidence,oldUpdatedAt,links,value,checked,identityJson);}
    }
    public enum Work { VALIDATE_EXISTING, SEARCH_MISSING }
    private final Connection db;
    private final boolean checkedMode;
    public IdentityRepository(Path file,boolean readOnly)throws Exception {
        String fileName = file.getFileName().toString();
        if (fileName.equals("Club-HD 2026.sqlite") || fileName.equals("Club HD 2026.sqlite"))
            throw new IllegalArgumentException("Use el actualizador compacto para Catalogo Club-HD.");
        var config=new SQLiteConfig();config.setBusyTimeout(15000);config.enforceForeignKeys(true);config.setTransactionMode(SQLiteConfig.TransactionMode.IMMEDIATE);
        db=DriverManager.getConnection(readOnly?"jdbc:sqlite:file:"+file.toAbsolutePath().toString().replace('\\','/')+"?mode=ro":"jdbc:sqlite:"+file.toAbsolutePath(),config.toProperties());
        try(var s=db.createStatement()){s.execute("PRAGMA busy_timeout=15000");s.execute("PRAGMA foreign_keys=ON");}
        try {checkedMode=checkedSchema();}catch(Exception ex){db.close();throw ex;}
    }
    public List<Seed> pending(Set<Long>selected)throws Exception {
        return readSeeds(selected,true);
    }
    public Optional<Seed> sourceSeed(long id)throws Exception{return readSeeds(Set.of(id),false).stream().findFirst();}
    public List<Seed> validationCandidates(Set<Long>selected)throws Exception{return pending(selected).stream().filter(seed->workFor(seed)==Work.VALIDATE_EXISTING).toList();}
    public List<Seed> missingIdentityCandidates(Set<Long>selected)throws Exception{return pending(selected).stream().filter(seed->workFor(seed)==Work.SEARCH_MISSING).toList();}
    public static Work workFor(Seed seed){return validImdb(seed.oldImdbId())&&seed.oldTmdbId()!=null&&seed.oldTmdbId()>0?Work.VALIDATE_EXISTING:Work.SEARCH_MISSING;}
    private static boolean validImdb(String value){return value!=null&&value.matches("tt[0-9]{7,}");}
    private static boolean needsWork(Seed seed,boolean modern){return modern&&!Objects.equals(seed.checked(),1)||workFor(seed)==Work.SEARCH_MISSING||!"MATCHED".equals(seed.oldStatus());}
    private List<Seed> readSeeds(Set<Long>selected,boolean pendingOnly)throws Exception {
        var result=new ArrayList<Seed>();
        String sql="SELECT m.id,m.canonical_title,m.release_year,m.release_label,m.normalized_key,"
                +(checkedMode?"m.match_status,m.tmdb_id,m.imdb_id,m.matched_title,m.match_confidence,m.match_updated_at":"em.status,em.tmdb_id,em.imdb_id,em.matched_title,em.confidence,em.updated_at")
                +(checkedMode?",m.checked,identity_input.identity_json":"")+" FROM movie m"
                +(checkedMode?"":" LEFT JOIN external_match em ON em.movie_id=m.id")
                +(checkedMode?" LEFT JOIN movie_identity_input identity_input ON identity_input.movie_id=m.id":"")+" ORDER BY m.id";
        try(var s=db.createStatement();var r=s.executeQuery(sql)) {
            while(r.next()) {
                long id=r.getLong(1);if(!selected.isEmpty()&&!selected.contains(id))continue;
                Integer tmdb=r.getObject(7)==null?null:r.getInt(7);
                Integer checked=checkedMode?r.getInt(12):null;String identity=checkedMode?r.getString(13):null;
                if(checkedMode&&(r.getObject(12)==null||checked<0||checked>1||identity==null))throw new SQLException("INCOMPLETE_IDENTITY_CHECK_INPUT");
                Seed base=new Seed(id,r.getString(2),r.getInt(3),r.getString(4),r.getString(5),r.getString(6),tmdb,r.getString(8),r.getString(9),r.getObject(10)==null?null:r.getDouble(10),r.getString(11),List.of(),null,checked,identity);
                if(pendingOnly&&!needsWork(base,checkedMode))continue;
                List<Link>links=new ArrayList<>();
                try(var p=db.prepareStatement("SELECT id,source_url,source_title FROM source_link WHERE movie_id=? ORDER BY id")){p.setLong(1,id);try(var rs=p.executeQuery()){while(rs.next())links.add(new Link(rs.getLong(1),rs.getString(2),rs.getString(3)));}}
                base=new Seed(base.id,base.title,base.year,base.releaseLabel,base.normalizedKey,base.oldStatus,base.oldTmdbId,base.oldImdbId,base.oldMatchedTitle,base.oldConfidence,base.oldUpdatedAt,links,null,checked,identity);
                result.add(base.withFingerprint(fingerprint(base)));
            }
        }
        return result;
    }
    private static String fingerprint(Seed seed)throws Exception{return EvidenceStore.sha(EvidenceStore.JSON.writeValueAsBytes(seed.withFingerprint(null)));}
    private boolean checkedSchema()throws SQLException {
        boolean found=false;try(var s=db.createStatement();var r=s.executeQuery("PRAGMA table_info(movie)")){while(r.next())if("checked".equals(r.getString("name")))found=true;}
        if(!found) {
            try(var s=db.createStatement();var r=s.executeQuery("SELECT count(*) FROM sqlite_master WHERE name IN('movie_identity_check','movie_identity_input')")) {
                if(r.next()&&r.getInt(1)>0)throw new SQLException("INCOMPLETE_IDENTITY_CHECK_SCHEMA:checked");
            }
            return false;
        }
        for(var required:Map.of("movie_identity_check","table","movie_identity_input","view").entrySet())try(var p=db.prepareStatement("SELECT type FROM sqlite_master WHERE name=?")) {
            p.setString(1,required.getKey());try(var r=p.executeQuery()){if(!r.next()||!required.getValue().equals(r.getString(1)))throw new SQLException("INCOMPLETE_IDENTITY_CHECK_SCHEMA:"+required.getKey());}
        }
        if(!matchIsView())throw new SQLException("CHECKED_SCHEMA_REQUIRES_CONSOLIDATED_MOVIE");
        return true;
    }
    private void schema()throws SQLException {
        try(var s=db.createStatement()) {
            s.execute("CREATE TABLE IF NOT EXISTS identity_run(run_id TEXT PRIMARY KEY,created_at TEXT NOT NULL,rule_version TEXT NOT NULL,manifest_sha256 TEXT NOT NULL)");
            s.execute("CREATE TABLE IF NOT EXISTS identity_decision(run_id TEXT NOT NULL,movie_id INTEGER NOT NULL REFERENCES movie(id),status TEXT NOT NULL,rule TEXT NOT NULL,tmdb_id INTEGER,imdb_id TEXT,resolved_release_year INTEGER,input_sha256 TEXT NOT NULL,evidence_json TEXT NOT NULL,created_at TEXT NOT NULL,PRIMARY KEY(run_id,movie_id))");
            s.execute("CREATE TABLE IF NOT EXISTS identity_change(run_id TEXT NOT NULL,movie_id INTEGER NOT NULL REFERENCES movie(id),old_match_json TEXT NOT NULL,new_match_json TEXT NOT NULL,created_at TEXT NOT NULL,PRIMARY KEY(run_id,movie_id))");
            s.execute("CREATE TABLE IF NOT EXISTS identity_rollback(run_id TEXT NOT NULL,movie_id INTEGER NOT NULL REFERENCES movie(id),rolled_back_at TEXT NOT NULL,PRIMARY KEY(run_id,movie_id))");
        }
    }
    public Map<String,Integer> apply(String runId,String manifestHash,List<IdentityApplication.Decision>decisions)throws Exception {
        schema();var counts=new TreeMap<String,Integer>();
        db.setAutoCommit(false);
        try {
            try(var p=db.prepareStatement("INSERT OR IGNORE INTO identity_run VALUES(?,?,?,?)")){p.setString(1,runId);p.setString(2,Instant.now().toString());p.setString(3,IdentityApplication.VERSION);p.setString(4,manifestHash);p.executeUpdate();}
            try(var p=db.prepareStatement("SELECT manifest_sha256,rule_version FROM identity_run WHERE run_id=?")){p.setString(1,runId);try(var r=p.executeQuery()){if(!r.next()||!manifestHash.equals(r.getString(1))||!IdentityApplication.VERSION.equals(r.getString(2)))throw new IllegalArgumentException("RUN_MANIFEST_CONFLICT");}}
            db.commit();
        }catch(Exception ex){db.rollback();throw ex;}
        for(var d:decisions) {
            try {
                try(var p=db.prepareStatement("SELECT 1 FROM identity_decision WHERE run_id=? AND movie_id=?")){p.setString(1,runId);p.setLong(2,d.movieId());try(var r=p.executeQuery()){if(r.next()){counts.merge("ALREADY_RECORDED",1,Integer::sum);db.rollback();continue;}}}
                Seed current=checkedMode?sourceSeed(d.movieId()).orElse(null):pending(Set.of(d.movieId())).stream().findFirst().orElse(null);
                if(current==null||!current.fingerprint.equals(d.fingerprint())){counts.merge("SKIPPED_CONCURRENT_CHANGE",1,Integer::sum);db.rollback();continue;}
                if(checkedMode) {
                    if(d.input()==null||!current.fingerprint().equals(fingerprint(d.input()))){counts.merge("SKIPPED_CONCURRENT_CHANGE",1,Integer::sum);db.rollback();continue;}
                    applyChecked(runId,d,current,counts);db.commit();continue;
                }
                boolean verified=IdentityApplication.verified(d);
                IdentityApplication.validateForApply(d);
                if(verified&&(d.tmdbId()==null||d.tmdbId()<1||(d.imdbId()!=null&&!d.imdbId().matches("tt[0-9]+"))||d.resolvedReleaseYear()==null||d.evidence().isEmpty()))throw new IllegalArgumentException("INCOMPLETE_VERIFIED_DECISION");
                try(var p=db.prepareStatement("INSERT INTO identity_decision VALUES(?,?,?,?,?,?,?,?,?,?)")) {
                    p.setString(1,runId);p.setLong(2,d.movieId());p.setString(3,d.status());p.setString(4,d.rule());p.setObject(5,d.tmdbId());p.setString(6,d.imdbId());p.setObject(7,d.resolvedReleaseYear());p.setString(8,d.fingerprint());p.setString(9,EvidenceStore.JSON.writeValueAsString(d));p.setString(10,Instant.now().toString());p.executeUpdate();
                }
                if(verified) {
                    Map<String,Object>old=new LinkedHashMap<>();
                    try(var p=db.prepareStatement("SELECT * FROM external_match WHERE movie_id=?")){p.setLong(1,d.movieId());try(var r=p.executeQuery()){if(r.next()){var m=r.getMetaData();for(int i=1;i<=m.getColumnCount();i++)old.put(m.getColumnName(i),r.getObject(i));}}}
                    String now=Instant.now().toString();
                    writeMatch(d.movieId(),d.tmdbId(),d.imdbId(),d.title(),1.0,"MATCHED",now);
                    Map<String,Object>next=new LinkedHashMap<>();next.put("movie_id",d.movieId());next.put("tmdb_id",d.tmdbId());next.put("imdb_id",d.imdbId());next.put("matched_title",d.title());next.put("confidence",1.0);next.put("status","MATCHED");next.put("updated_at",now);
                    try(var p=db.prepareStatement("INSERT INTO identity_change VALUES(?,?,?,?,?)")){p.setString(1,runId);p.setLong(2,d.movieId());p.setString(3,EvidenceStore.JSON.writeValueAsString(old));p.setString(4,EvidenceStore.JSON.writeValueAsString(next));p.setString(5,now);p.executeUpdate();}
                    counts.merge("APPLIED_MATCH",1,Integer::sum);
                }else counts.merge("RECORDED_"+d.status(),1,Integer::sum);
                db.commit();
            }catch(Exception ex){db.rollback();throw ex;}
        }
        db.setAutoCommit(true);return counts;
    }

    private void applyChecked(String runId,IdentityApplication.Decision d,Seed current,Map<String,Integer>counts)throws Exception {
        boolean accepted=IdentityApplication.verified(d)||"IDENTIFIED_IMDB_ONLY".equals(d.status());
        String conflict=accepted?occupiedIdConflict(current,d):null;
        String result=null,detail=null;
        if(conflict!=null){result="REJECT";detail=conflict;}
        else {
            try {
                String sourceConflict=CheckedIdentityEvidence.contradiction(current,d);
                if(sourceConflict!=null){result="REJECT";detail=sourceConflict;}
                else if(!accepted){result="ERROR";detail="UNRESOLVED_ATTEMPT:"+d.status();}
                else CheckedIdentityEvidence.validate(d);
            }catch(Exception ex){result="ERROR";detail=ex.getClass().getSimpleName()+":"+ex.getMessage();}
        }
        if(result!=null) {
            boolean preserve="ERROR".equals(result)&&Objects.equals(current.checked(),1)&&hasCurrentPass(current.id());
            if(!preserve)setChecked(current.id(),false);
            recordDecision(runId,d,result,"IDENTITY_CHECK_"+result);
            recordCheck(current.id(),runId,result,"IDENTITY_CHECK_"+result,null,null,
                    Map.of("decision",d,"detail",Objects.toString(detail,""),"previousPassPreserved",preserve));
            counts.merge("CHECK_"+result+(preserve?"_PRESERVED":""),1,Integer::sum);return;
        }
        Map<String,Object>old=currentMatch(current.id());String now=Instant.now().toString();
        setChecked(current.id(),false);
        boolean imdbOnly="IDENTIFIED_IMDB_ONLY".equals(d.status());
        writeMatch(current.id(),d.tmdbId(),d.imdbId(),d.title(),imdbOnly?null:1.0,imdbOnly?"IDENTIFIED_IMDB_ONLY":"MATCHED",now);
        Seed written=sourceSeed(current.id()).orElseThrow();
        if(!covered(written,d.imdbId(),d.tmdbId()))throw new IllegalArgumentException("IDENTITY_CHECK_ALL_CURRENT_IDS_NOT_PROVED");
        recordDecision(runId,d,d.status(),d.rule());
        recordCheck(current.id(),runId,"PASS",d.rule(),d.imdbId(),d.tmdbId(),Map.of("decision",d,"validation","SOURCE_AND_PROVIDER_EVIDENCE_REPLAYED"));
        setChecked(current.id(),true);
        try(var p=db.prepareStatement("INSERT INTO identity_change VALUES(?,?,?,?,?)")) {
            p.setString(1,runId);p.setLong(2,current.id());p.setString(3,EvidenceStore.JSON.writeValueAsString(old));
            p.setString(4,EvidenceStore.JSON.writeValueAsString(currentMatch(current.id())));p.setString(5,now);p.executeUpdate();
        }
        counts.merge(imdbOnly?"APPLIED_IMDB_ONLY":"APPLIED_MATCH",1,Integer::sum);counts.merge("CHECK_PASS",1,Integer::sum);
    }
    private static String occupiedIdConflict(Seed current,IdentityApplication.Decision decision) {
        if(current.oldTmdbId()!=null&&!Objects.equals(current.oldTmdbId(),decision.tmdbId()))return "OCCUPIED_TMDB_ID_CONFLICT";
        if(current.oldImdbId()!=null&&!current.oldImdbId().isBlank()&&!Objects.equals(current.oldImdbId(),decision.imdbId()))return "OCCUPIED_IMDB_ID_CONFLICT";
        return null;
    }
    private static boolean covered(Seed current,String imdbId,Integer tmdbId) {
        boolean imdb=current.oldImdbId()!=null&&!current.oldImdbId().isBlank(),tmdb=current.oldTmdbId()!=null;
        return (imdb||tmdb)&&(!imdb||validImdb(current.oldImdbId())&&Objects.equals(current.oldImdbId(),imdbId))
                &&(!tmdb||current.oldTmdbId()>0&&Objects.equals(current.oldTmdbId(),tmdbId));
    }
    private boolean hasCurrentPass(long id)throws Exception {
        Seed current=sourceSeed(id).orElseThrow();
        try(var p=db.prepareStatement("SELECT result,identity_json,verified_imdb_id,verified_tmdb_id FROM movie_identity_check WHERE movie_id=? AND identity_json=? AND result IN('PASS','REJECT') ORDER BY id DESC LIMIT 1")) {
            p.setLong(1,id);p.setString(2,current.identityJson());try(var r=p.executeQuery()) {
                return r.next()&&"PASS".equals(r.getString(1))&&current.identityJson().equals(r.getString(2))
                        &&covered(current,r.getString(3),r.getObject(4)==null?null:r.getInt(4));
            }
        }
    }
    private String currentIdentity(long id)throws SQLException {
        try(var p=db.prepareStatement("SELECT identity_json FROM movie_identity_input WHERE movie_id=?")) {
            p.setLong(1,id);try(var r=p.executeQuery()){if(!r.next()||r.getString(1)==null)throw new SQLException("IDENTITY_CHECK_CURRENT_INPUT_MISSING");return r.getString(1);}
        }
    }
    private void setChecked(long id,boolean checked)throws SQLException {
        try(var p=db.prepareStatement("UPDATE movie SET checked=? WHERE id=?")){p.setInt(1,checked?1:0);p.setLong(2,id);if(p.executeUpdate()!=1)throw new SQLException("IDENTITY_CHECK_MOVIE_MISSING");}
    }
    private void recordCheck(long id,String runId,String result,String rule,String imdbId,Integer tmdbId,Object evidence)throws Exception {
        try(var p=db.prepareStatement("INSERT INTO movie_identity_check(movie_id,run_id,checked_at,result,rule,identity_json,verified_imdb_id,verified_tmdb_id,evidence_json) VALUES(?,?,?,?,?,?,?,?,?)")) {
            p.setLong(1,id);p.setString(2,runId);p.setString(3,Instant.now().toString());p.setString(4,result);p.setString(5,rule);
            p.setString(6,currentIdentity(id));p.setString(7,imdbId);p.setObject(8,tmdbId);p.setString(9,EvidenceStore.JSON.writeValueAsString(evidence));p.executeUpdate();
        }
    }
    private void recordDecision(String runId,IdentityApplication.Decision d,String status,String rule)throws Exception {
        try(var p=db.prepareStatement("INSERT INTO identity_decision VALUES(?,?,?,?,?,?,?,?,?,?)")) {
            p.setString(1,runId);p.setLong(2,d.movieId());p.setString(3,status);p.setString(4,rule);p.setObject(5,d.tmdbId());p.setString(6,d.imdbId());
            p.setObject(7,d.resolvedReleaseYear());p.setString(8,d.fingerprint());p.setString(9,EvidenceStore.JSON.writeValueAsString(d));p.setString(10,Instant.now().toString());p.executeUpdate();
        }
    }
    private Map<String,Object> currentMatch(long id)throws SQLException {
        Map<String,Object>value=new LinkedHashMap<>();
        String sql=checkedMode?"SELECT id movie_id,tmdb_id,imdb_id,matched_title,match_confidence confidence,match_status status,match_updated_at updated_at FROM movie WHERE id=?":"SELECT * FROM external_match WHERE movie_id=?";
        try(var p=db.prepareStatement(sql)){p.setLong(1,id);try(var r=p.executeQuery()){if(r.next())for(int n=1;n<=r.getMetaData().getColumnCount();n++)value.put(r.getMetaData().getColumnName(n),r.getObject(n));}}
        return value;
    }
    public Map<String,Integer> rollback(String runId)throws Exception {
        schema();Map<String,Integer>counts=new TreeMap<>();
        List<Object[]>changes=new ArrayList<>();
        try(var p=db.prepareStatement("SELECT movie_id,old_match_json,new_match_json FROM identity_change WHERE run_id=? ORDER BY movie_id")){p.setString(1,runId);try(var r=p.executeQuery()){while(r.next())changes.add(new Object[]{r.getLong(1),r.getString(2),r.getString(3)});}}
        db.setAutoCommit(false);
        for(var change:changes) {
            long id=(Long)change[0];
            try {
                try(var p=db.prepareStatement("SELECT 1 FROM identity_rollback WHERE run_id=? AND movie_id=?")){p.setString(1,runId);p.setLong(2,id);try(var r=p.executeQuery()){if(r.next()){counts.merge("ALREADY_ROLLED_BACK",1,Integer::sum);db.rollback();continue;}}}
                Map<String,Object>current=currentMatch(id);
                var expected=EvidenceStore.JSON.readTree((String)change[2]);
                if(!EvidenceStore.JSON.valueToTree(current).equals(expected)){counts.merge("SKIPPED_CONCURRENT_CHANGE",1,Integer::sum);db.rollback();continue;}
                var old=EvidenceStore.JSON.readTree((String)change[1]);
                boolean unchangedIds=Objects.equals(old.get("tmdb_id"),expected.get("tmdb_id"))&&Objects.equals(old.get("imdb_id"),expected.get("imdb_id"));
                if(hasDerivedData(id)&&(!checkedMode||!unchangedIds)){counts.merge("SKIPPED_DERIVED_DATA_REQUIRES_RECONCILIATION",1,Integer::sum);db.rollback();continue;}
                if(old.isEmpty())clearMatch(id);
                else writeMatch(id,old.hasNonNull("tmdb_id")?old.path("tmdb_id").asInt():null,
                        old.hasNonNull("imdb_id")?old.path("imdb_id").asText():null,
                        old.hasNonNull("matched_title")?old.path("matched_title").asText():null,
                        old.hasNonNull("confidence")?old.path("confidence").asDouble():null,
                        old.hasNonNull("status")?old.path("status").asText():null,
                        old.hasNonNull("updated_at")?old.path("updated_at").asText():null);
                if(checkedMode) {
                    setChecked(id,false);String rollbackRun="rollback:"+runId;
                    try(var p=db.prepareStatement("INSERT OR IGNORE INTO identity_run(run_id,created_at,rule_version,manifest_sha256) SELECT ?,?,?,manifest_sha256 FROM identity_run WHERE run_id=?")) {
                        p.setString(1,rollbackRun);p.setString(2,Instant.now().toString());p.setString(3,IdentityApplication.VERSION);p.setString(4,runId);p.executeUpdate();
                    }
                    recordCheck(id,rollbackRun,"REJECT","ROLLBACK_INVALIDATED_IDENTITY_CHECK",null,null,Map.of("originalRunId",runId,"restoredMatch",old,"previousMatch",expected));
                }
                try(var p=db.prepareStatement("INSERT INTO identity_rollback VALUES(?,?,?)")){p.setString(1,runId);p.setLong(2,id);p.setString(3,Instant.now().toString());p.executeUpdate();}
                db.commit();counts.merge("ROLLED_BACK",1,Integer::sum);
            }catch(Exception ex){db.rollback();throw ex;}
        }
        db.setAutoCommit(true);return counts;
    }

    /** The compatibility view is read-only: consolidated match fields live on movie. */
    private boolean matchIsView()throws SQLException {
        try(var p=db.prepareStatement("SELECT type FROM sqlite_master WHERE name='external_match' AND type IN ('table','view')")) {
            try(var r=p.executeQuery()) {
                if(!r.next())throw new SQLException("EXTERNAL_MATCH_STORAGE_NOT_FOUND");
                return "view".equals(r.getString(1));
            }
        }
    }
    private void writeMatch(long id,Integer tmdbId,String imdbId,String title,Double confidence,String status,String updatedAt)throws SQLException {
        boolean consolidated=matchIsView();
        String sql=consolidated
                ?"UPDATE movie SET tmdb_id=?,imdb_id=?,matched_title=?,match_confidence=?,match_status=?,match_updated_at=? WHERE id=?"
                :"INSERT INTO external_match(tmdb_id,imdb_id,matched_title,confidence,status,updated_at,movie_id) VALUES(?,?,?,?,?,?,?) ON CONFLICT(movie_id) DO UPDATE SET tmdb_id=excluded.tmdb_id,imdb_id=excluded.imdb_id,matched_title=excluded.matched_title,confidence=excluded.confidence,status=excluded.status,updated_at=excluded.updated_at";
        try(var p=db.prepareStatement(sql)) {
            p.setObject(1,tmdbId);p.setString(2,imdbId);p.setString(3,title);p.setObject(4,confidence);p.setString(5,status);p.setString(6,updatedAt);p.setLong(7,id);
            if(p.executeUpdate()!=1)throw new SQLException("MATCH_TARGET_NOT_UPDATED:"+id);
        }
    }
    private void clearMatch(long id)throws SQLException {
        if(matchIsView())writeMatch(id,null,null,null,null,null,null);
        else try(var p=db.prepareStatement("DELETE FROM external_match WHERE movie_id=?")) {
            p.setLong(1,id);
            if(p.executeUpdate()!=1)throw new SQLException("MATCH_TARGET_NOT_REMOVED:"+id);
        }
    }
    private boolean hasDerivedData(long id)throws SQLException {
        for(String table:List.of("enrichment_state","enrichment_credit","enrichment_award","movie_metadata","movie_presentation","movie_cast")) {
            try(var p=db.prepareStatement("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?")){p.setString(1,table);try(var r=p.executeQuery()){if(!r.next())continue;}}
            String where=table.equals("enrichment_state")?" AND last_success IS NOT NULL":table.startsWith("enrichment_")?" AND active=1":"";
            try(var p=db.prepareStatement("SELECT COUNT(*) FROM "+table+" WHERE movie_id=?"+where)){p.setLong(1,id);try(var r=p.executeQuery()){if(r.next()&&r.getInt(1)>0)return true;}}
        }
        return false;
    }
    @Override public void close()throws SQLException{db.close();}
}
