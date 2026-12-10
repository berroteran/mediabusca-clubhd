package com.clubhd.catalog.enrichment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.*;
import java.nio.file.*;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import static com.clubhd.catalog.enrichment.SourceData.*;

/** Additive schema: the presentation pipeline can continue using its existing tables. */
public final class EnrichmentRepository implements AutoCloseable {
    private final Connection db;
    private final boolean retainEvidenceLiterals;
    private final boolean retainSourceAudit;
    private final Map<Snapshot,Long> snapshotIds = new IdentityHashMap<>();
    public EnrichmentRepository(Path path) throws SQLException,IOException {
        String fileName = path.getFileName().toString();
        if (fileName.equals("Club-HD 2026.sqlite") || fileName.equals("Club HD 2026.sqlite"))
            throw new IOException("Use el actualizador compacto para Catalogo Club-HD.");
        if(!Files.isRegularFile(path)) throw new IOException("Catalog database does not exist: "+path);
        var config=new org.sqlite.SQLiteConfig();config.setBusyTimeout(60_000);
        // Acquire the writer reservation before reading during migrations. A deferred
        // transaction cannot safely upgrade its read lock while another writer commits.
        config.setTransactionMode(org.sqlite.SQLiteConfig.TransactionMode.IMMEDIATE);
        db=DriverManager.getConnection("jdbc:sqlite:"+path.toAbsolutePath(),config.toProperties());
        retainSourceAudit=scalar("SELECT count(*) FROM sqlite_master WHERE name IN ('enrichment_snapshot','enrichment_evidence')") == 2;
        retainEvidenceLiterals=scalar("SELECT count(*) FROM sqlite_master WHERE type='table' AND name IN ('enrichment_literal','enrichment_evidence')")>0;
        if(retainEvidenceLiterals) org.sqlite.Function.create(db,"evidence_digest",new org.sqlite.Function() {
            @Override protected void xFunc() throws SQLException {
                String value=value_text(0);
                if(value==null) { result(); return; }
                try { result(Arrays.copyOf(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)),8)); }
                catch(java.security.NoSuchAlgorithmException e) { throw new SQLException(e); }
            }
        });
        execute("PRAGMA foreign_keys=ON"); execute("PRAGMA busy_timeout=60000");
        migrate();
    }
    private void migrate() throws SQLException,IOException {
        db.setAutoCommit(false);
        try {
            execute("CREATE TABLE IF NOT EXISTS enrichment_schema(version INTEGER PRIMARY KEY, applied_at TEXT NOT NULL)");
            execute("CREATE TABLE IF NOT EXISTS enrichment_person(id INTEGER PRIMARY KEY,display_name TEXT)");
            execute("CREATE TABLE IF NOT EXISTS enrichment_person_id(provider TEXT NOT NULL,external_id TEXT NOT NULL,person_id INTEGER NOT NULL REFERENCES enrichment_person(id),PRIMARY KEY(provider,external_id))");
            execute("CREATE TABLE IF NOT EXISTS enrichment_credit(id INTEGER PRIMARY KEY,movie_id INTEGER NOT NULL REFERENCES movie(id),provider TEXT NOT NULL,source_key TEXT NOT NULL,person_id INTEGER REFERENCES enrichment_person(id),kind TEXT NOT NULL,department TEXT,job TEXT,character_name TEXT,billing_order INTEGER,active INTEGER NOT NULL DEFAULT 1,issue TEXT,UNIQUE(movie_id,provider,source_key))");
            execute("CREATE TABLE IF NOT EXISTS enrichment_award(id INTEGER PRIMARY KEY,movie_id INTEGER NOT NULL REFERENCES movie(id),provider TEXT NOT NULL,source_key TEXT NOT NULL,category_id TEXT,category TEXT,awarding_body TEXT,ceremony TEXT,award_date TEXT,result TEXT NOT NULL,event_key TEXT NOT NULL,reconciliation_status TEXT NOT NULL DEFAULT 'PENDING',active INTEGER NOT NULL DEFAULT 1,issue TEXT,UNIQUE(movie_id,provider,source_key))");
            execute("CREATE TABLE IF NOT EXISTS enrichment_award_recipient(award_id INTEGER NOT NULL REFERENCES enrichment_award(id),person_id INTEGER NOT NULL REFERENCES enrichment_person(id),PRIMARY KEY(award_id,person_id))");
            execute("CREATE TABLE IF NOT EXISTS enrichment_state(movie_id INTEGER NOT NULL REFERENCES movie(id),provider TEXT NOT NULL,version INTEGER NOT NULL,status TEXT NOT NULL,last_attempt TEXT NOT NULL,last_success TEXT,received_credits INTEGER NOT NULL DEFAULT 0,received_awards INTEGER NOT NULL DEFAULT 0,imported_credits INTEGER NOT NULL DEFAULT 0,imported_awards INTEGER NOT NULL DEFAULT 0,note TEXT,PRIMARY KEY(movie_id,provider))");
            execute("CREATE TABLE IF NOT EXISTS enrichment_issue(id INTEGER PRIMARY KEY,movie_id INTEGER,provider TEXT,issue TEXT NOT NULL,detail TEXT,created_at TEXT NOT NULL,UNIQUE(movie_id,provider,issue,detail))");
            execute("CREATE INDEX IF NOT EXISTS enrichment_credit_movie ON enrichment_credit(movie_id,provider,active)");
            execute("CREATE INDEX IF NOT EXISTS enrichment_award_movie ON enrichment_award(movie_id,provider,active)");
            if(retainSourceAudit) {
                String evidenceTable=scalar("SELECT COUNT(*) FROM sqlite_master WHERE name='enrichment_evidence_record' AND type='table'")>0
                    ?"enrichment_evidence_record":"enrichment_evidence";
                execute("CREATE INDEX IF NOT EXISTS enrichment_evidence_fact ON "+evidenceTable+"(fact_kind,fact_id)");
                execute("CREATE INDEX IF NOT EXISTS enrichment_evidence_snapshot ON "+evidenceTable+"(snapshot_id)");
            }
            execute("CREATE VIEW IF NOT EXISTS enrichment_award_event AS SELECT movie_id,event_key,MAX(result='WIN') AS won,MAX(result='NOMINATION') AS nominated,COUNT(*) AS source_assertions FROM enrichment_award WHERE active=1 AND reconciliation_status='CONFIRMED' GROUP BY movie_id,event_key");
            execute("INSERT OR IGNORE INTO enrichment_schema VALUES(1,'"+Instant.now()+"')");
            migrateEditorial(); db.commit();
        } catch(Exception e) { db.rollback(); throw e; }
        finally { db.setAutoCommit(true); }
    }
    private void migrateEditorial() throws SQLException,IOException {
        if(scalar("SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='movie_award'")==0) return;
        try(var statement=db.createStatement();var rows=statement.executeQuery("SELECT * FROM movie_award WHERE source_kind='EDITORIAL'")) {
            while(rows.next()) {
                long movieId=rows.getLong("movie_id"); String key="legacy:"+rows.getLong("id");
                if(scalar("SELECT COUNT(*) FROM enrichment_award WHERE movie_id=? AND provider='EDITORIAL' AND source_key=?",movieId,key)>0) continue;
                ObjectNode literal=JSON.createObjectNode();
                for(int i=1;i<=rows.getMetaData().getColumnCount();i++) literal.put(rows.getMetaData().getColumnName(i),rows.getString(i));
                Snapshot snapshot=new Snapshot("EDITORIAL",key,rows.getString("source_reference"),null,null,literal);
                saveAward(movieId,"EDITORIAL",new Award(key,null,rows.getString("award_name"),rows.getString("awarding_body"),null,null,rows.getString("result"),List.of(),snapshot,"/",literal,"LEGACY_DATE_AND_RECIPIENTS_UNKNOWN"));
            }
        }
    }
    public List<Movie> movies(Set<Long> selected,int limit,String provider,boolean force) throws SQLException {
        List<Movie> result=new ArrayList<>();
        String query="SELECT m.id,em.tmdb_id,em.imdb_id,m.canonical_title,m.release_year FROM movie m JOIN external_match em ON em.movie_id=m.id WHERE em.status='MATCHED' AND em.tmdb_id IS NOT NULL ORDER BY m.id";
        try(var statement=db.createStatement();var rows=statement.executeQuery(query)) {
            while(rows.next()) {
                long id=rows.getLong(1); if(!selected.isEmpty()&&!selected.contains(id)) continue;
                if(!force&&scalar("SELECT COUNT(*) FROM enrichment_state WHERE movie_id=? AND provider=? AND version=? AND last_success IS NOT NULL AND status IN ('SUCCESS','EMPTY','NOT_FOUND')",id,provider,VERSION)>0) continue;
                result.add(new Movie(id,rows.getInt(2),rows.getString(3),rows.getString(4),rows.getInt(5)));
                if(result.size()>=limit) break;
            }
        } return result;
    }
    public synchronized void save(Movie movie,String provider,Batch batch) throws SQLException,IOException {
        List<Credit> selectedCredits=batch.credits().stream().filter(c->retainCredit(c.kind(),c.job())).toList();
        snapshotIds.clear();
        db.setAutoCommit(false);
        try {
            update("UPDATE enrichment_credit SET active=0 WHERE movie_id=? AND provider=?",movie.id(),provider);
            update("UPDATE enrichment_award SET active=0 WHERE movie_id=? AND provider=?",movie.id(),provider);
            for(Snapshot snapshot:batch.snapshots()) snapshot(snapshot);
            for(Credit credit:selectedCredits) saveCredit(movie.id(),provider,credit);
            for(Award award:batch.awards()) saveAward(movie.id(),provider,award);
            reconcileAwards(movie.id());
            String now=Instant.now().toString();
            update("INSERT INTO enrichment_state(movie_id,provider,version,status,last_attempt,last_success,received_credits,received_awards,imported_credits,imported_awards,note) VALUES(?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT(movie_id,provider) DO UPDATE SET version=excluded.version,status=excluded.status,last_attempt=excluded.last_attempt,last_success=excluded.last_success,received_credits=excluded.received_credits,received_awards=excluded.received_awards,imported_credits=excluded.imported_credits,imported_awards=excluded.imported_awards,note=excluded.note",movie.id(),provider,VERSION,batch.status(),now,now,selectedCredits.size(),batch.receivedAwards(),selectedCredits.size(),batch.awards().size(),creditScopeNote(batch.note()));
            db.commit();
        } catch(Exception e) { db.rollback(); throw e; }
        finally { db.setAutoCommit(true); }
    }
    public synchronized void failed(Movie movie,String provider,String status,String note) throws SQLException {
        update("INSERT INTO enrichment_state(movie_id,provider,version,status,last_attempt,note) VALUES(?,?,?,?,?,?) ON CONFLICT(movie_id,provider) DO UPDATE SET status=excluded.status,last_attempt=excluded.last_attempt,note=excluded.note",movie.id(),provider,VERSION,status,Instant.now().toString(),note);
    }
    public synchronized void failed(Movie movie,String provider,String status,String note,List<Snapshot> sources) throws SQLException,IOException {
        snapshotIds.clear();db.setAutoCommit(false);
        try {
            for(Snapshot source:sources) snapshot(source);
            failed(movie,provider,status,note);issue(movie.id(),provider,status,note);db.commit();
        } catch(Exception e) {db.rollback();throw e;}
        finally {db.setAutoCommit(true);}
    }
    private Long snapshot(Snapshot source) throws SQLException,IOException {
        if(!retainSourceAudit) return null;
        Long known=snapshotIds.get(source); if(known!=null) return known;
        String payload=source.data().toString(); String digest=hash(payload);
        long existing=scalar("SELECT COALESCE(MAX(id),0) FROM enrichment_snapshot WHERE provider=? AND entity_id=? AND sha256=?",source.provider(),source.entityId(),digest);
        if(existing>0) {snapshotIds.put(source,existing);return existing;}
        update("INSERT OR IGNORE INTO enrichment_snapshot(provider,entity_id,url,revision,fetched_at,sha256,payload_gzip) VALUES(?,?,?,?,?,?,?)",source.provider(),source.entityId(),source.url(),source.revision(),source.fetchedAt(),digest,zip(payload));
        long id=scalar("SELECT id FROM enrichment_snapshot WHERE provider=? AND entity_id=? AND sha256=?",source.provider(),source.entityId(),digest);
        snapshotIds.put(source,id); return id;
    }
    private void evidence(String kind,long id,Snapshot source,String path,JsonNode literal,String transform) throws SQLException,IOException {
        if(!retainSourceAudit) return;
        if(retainEvidenceLiterals)
            update("INSERT OR IGNORE INTO enrichment_evidence(fact_kind,fact_id,snapshot_id,source_path,literal_json,transformation) VALUES(?,?,?,?,?,?)",kind,id,snapshot(source),path,literal.toString(),transform);
        else
            update("INSERT OR IGNORE INTO enrichment_evidence(fact_kind,fact_id,snapshot_id,source_path,transformation) VALUES(?,?,?,?,?)",kind,id,snapshot(source),path,transform);
    }
    private Long person(long movieId,String provider,Person person) throws SQLException,IOException {
        if(person==null||person.ids().isEmpty()) return null;
        if(provider.equals("WIKIDATA")) {
            for(String property:List.of("P4985","P345")) if(person.source().data().path("claims").path(property).size()>1)
                issue(movieId,provider,"MULTIPLE_PROVIDER_PERSON_IDS",person.ids().getOrDefault("WIKIDATA","")+":"+property);
        }
        var matches=new TreeSet<Long>();
        for(var id:person.ids().entrySet()) {
            long existing=scalar("SELECT COALESCE(MAX(person_id),0) FROM enrichment_person_id WHERE provider=? AND external_id=?",id.getKey(),id.getValue());
            if(existing>0) matches.add(existing);
        }
        if(matches.size()>1) {
            issue(movieId,provider,"IDENTITY_CONFLICT",JSON.writeValueAsString(person.ids()));
            // Preserve the provider identity; do not fuse two established people automatically.
            long own=scalar("SELECT COALESCE(MAX(person_id),0) FROM enrichment_person_id WHERE provider=? AND external_id=?",provider,person.ids().getOrDefault(provider,""));
            if(own>0) return own;
            matches.clear();
        }
        long id;
        if(matches.isEmpty()) { update("INSERT INTO enrichment_person(display_name) VALUES(?)",person.name()); id=scalar("SELECT last_insert_rowid()"); }
        else id=matches.first();
        for(var external:person.ids().entrySet()) {
            update("INSERT OR IGNORE INTO enrichment_person_id(provider,external_id,person_id) VALUES(?,?,?)",external.getKey(),external.getValue(),id);
            if(scalar("SELECT person_id FROM enrichment_person_id WHERE provider=? AND external_id=?",external.getKey(),external.getValue())!=id)
                issue(movieId,provider,"IDENTITY_CONFLICT",external.getKey()+":"+external.getValue());
        }
        ObjectNode literal=JSON.createObjectNode().put("name",person.name()); literal.set("ids",JSON.valueToTree(person.ids()));
        evidence("PERSON",id,person.source(),person.path(),literal,"v1: labels en, then es, then identifier; external IDs exact; no name merge; _projection=wikidata-identifiers-v1 maps label/labelEs/tmdb/imdb from retained _sourceBindings to labels/P4985/P345, no statement IDs or revisions inferred");
        return id;
    }
    private void saveCredit(long movieId,String provider,Credit value) throws SQLException,IOException {
        Long personId=person(movieId,provider,value.person());
        update("INSERT INTO enrichment_credit(movie_id,provider,source_key,person_id,kind,department,job,character_name,billing_order,issue) VALUES(?,?,?,?,?,?,?,?,?,?) ON CONFLICT(movie_id,provider,source_key) DO UPDATE SET person_id=excluded.person_id,kind=excluded.kind,department=excluded.department,job=excluded.job,character_name=excluded.character_name,billing_order=excluded.billing_order,active=1,issue=excluded.issue",movieId,provider,value.sourceKey(),personId,value.kind(),value.department(),value.job(),value.character(),value.order(),value.issue());
        long id=scalar("SELECT id FROM enrichment_credit WHERE movie_id=? AND provider=? AND source_key=?",movieId,provider,value.sourceKey());
        evidence("CREDIT",id,value.source(),value.path(),value.literal(),"v1: source fields retained; one row per source credit, never per person; all P453 labels and P4633 literal role names retained; multiple P1545 ordinals stay unresolved; Wikidata role mapping in WikidataSource.ROLE_PROPERTIES");
        if(provider.equals("WIKIDATA")) {
            Set<String> characters=WikidataSource.qualifierIds(value.literal(),"P453");
            for(Snapshot support:new ArrayList<>(snapshotIds.keySet())) if(characters.contains(support.entityId()))
                evidence("CREDIT",id,support,"/",support.data(),"v1: P453 entity label en, then es, then QID; character labels joined with ' / '; projections retain original label bindings");
        }
        if(value.issue()!=null) issue(movieId,provider,value.issue(),value.sourceKey());
    }
    private void saveAward(long movieId,String provider,Award value) throws SQLException,IOException {
        List<Long> people=new ArrayList<>();
        for(Person p:value.recipients()) { Long id=person(movieId,provider,p); if(id!=null) people.add(id); }
        String event=eventKey(movieId,value,people);
        update("INSERT INTO enrichment_award(movie_id,provider,source_key,category_id,category,awarding_body,ceremony,award_date,result,event_key,issue) VALUES(?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT(movie_id,provider,source_key) DO UPDATE SET category_id=excluded.category_id,category=excluded.category,awarding_body=excluded.awarding_body,ceremony=excluded.ceremony,award_date=excluded.award_date,result=excluded.result,event_key=excluded.event_key,active=1,issue=excluded.issue",movieId,provider,value.sourceKey(),value.categoryId(),value.category(),value.body(),value.ceremony(),value.date(),value.result(),event,value.issue());
        long id=scalar("SELECT id FROM enrichment_award WHERE movie_id=? AND provider=? AND source_key=?",movieId,provider,value.sourceKey());
        update("DELETE FROM enrichment_award_recipient WHERE award_id=?",id);
        for(long person:people) update("INSERT OR IGNORE INTO enrichment_award_recipient VALUES(?,?)",id,person);
        evidence("AWARD",id,value.source(),value.path(),value.literal(),"v1: P166=WIN, P1411=NOMINATION; no implicit nomination; qualifiers retained; multiple dates/ceremonies remain unresolved, never paired to works by position; no release-year substitution; category+edition+recipients event identity");
        Set<String> supportIds=new HashSet<>();supportIds.add(value.categoryId());supportIds.add(value.ceremony());
        supportIds.addAll(WikidataSource.qualifierIds(value.literal(),"P805"));
        for(Snapshot related:snapshotIds.keySet()) if(Objects.equals(related.entityId(),value.categoryId()))
            for(JsonNode statement:related.data().path("claims").path("P1027")) supportIds.add(statement.path("mainsnak").path("datavalue").path("value").path("id").asText());
        for(Snapshot related:new ArrayList<>(snapshotIds.keySet())) {
            if(supportIds.contains(related.entityId()))
                evidence("AWARD",id,related,"/",related.data(),"v1: category label and conferred-by identity; ceremony P585 fallback date; raw precision retained");
        }
        if(value.issue()!=null) issue(movieId,provider,value.issue(),value.sourceKey());
    }
    static String eventKey(long movie,Award award,List<Long> recipients) {
        var ids=new TreeSet<>(recipients);
        String edition=award.date()!=null?award.date():award.ceremony();
        // Unknown editions cannot safely be reconciled across claims.
        if(edition==null) return hash(movie+"|unknown|"+award.sourceKey());
        return hash(movie+"|"+Objects.toString(award.categoryId(),award.body()+":"+award.category())+"|"+edition+"|"+ids);
    }
    private record AwardIdentity(long id,String category,String year,String ceremony,Set<Long> recipients,boolean categoryKnown) { }
    private void reconcileAwards(long movie) throws SQLException {
        List<AwardIdentity> values=new ArrayList<>();
        try(var s=db.prepareStatement("SELECT id,category_id,category,awarding_body,award_date,ceremony FROM enrichment_award WHERE movie_id=? AND active=1")) {
            s.setLong(1,movie);try(var rows=s.executeQuery()) {while(rows.next()) {
                long id=rows.getLong(1);String category=rows.getString(2);if(category==null) category=Objects.toString(rows.getString(4),"")+":"+Objects.toString(rows.getString(3),"");
                String date=rows.getString(5),edition=null;
                if(date!=null) {var matcher=java.util.regex.Pattern.compile("^\\+?([0-9]{4})-").matcher(date);if(matcher.find()) edition=matcher.group(1);}
                Set<Long> people=new TreeSet<>();try(var p=db.prepareStatement("SELECT person_id FROM enrichment_award_recipient WHERE award_id=?")) {p.setLong(1,id);try(var r=p.executeQuery()){while(r.next()) people.add(r.getLong(1));}}
                values.add(new AwardIdentity(id,category,edition,rows.getString(6),people,rows.getString(2)!=null||(rows.getString(3)!=null&&!rows.getString(3).isBlank())));
            }}
        }
        Map<Long,String> editions=new HashMap<>();Set<Long> pending=new HashSet<>();
        for(AwardIdentity value:values) {
            if(value.ceremony()!=null) {
                editions.put(value.id(),"CEREMONY:"+value.ceremony());
                for(AwardIdentity other:values) if(value.ceremony().equals(other.ceremony())&&value.year()!=null&&other.year()!=null&&!value.year().equals(other.year())) pending.add(value.id());
            } else if(value.year()!=null) {
                Set<String> ceremonies=new TreeSet<>();
                for(AwardIdentity other:values) if(value.category().equals(other.category())&&value.year().equals(other.year())&&other.ceremony()!=null) ceremonies.add(other.ceremony());
                if(ceremonies.size()==1) editions.put(value.id(),"CEREMONY:"+ceremonies.iterator().next());
                else {editions.put(value.id(),"YEAR:"+value.year());if(ceremonies.size()>1) pending.add(value.id());}
            } else {editions.put(value.id(),"UNKNOWN:"+value.id());pending.add(value.id());}
        }
        for(AwardIdentity value:values) {
            String edition=editions.get(value.id());String status=pending.contains(value.id())||!value.categoryKnown()?"PENDING":"CONFIRMED";
            for(AwardIdentity other:values) {
                if(value.id()==other.id()||!value.category().equals(other.category())||!edition.equals(editions.get(other.id()))) continue;
                if(value.recipients().equals(other.recipients())) continue;
                // A work-level claim lacking recipients cannot establish an additional individual award.
                if(other.recipients().containsAll(value.recipients())) status="PENDING";
                else if(!Collections.disjoint(value.recipients(),other.recipients())&&!value.recipients().containsAll(other.recipients())) status="PENDING";
            }
            String event=hash(movie+"|"+value.category()+"|"+edition+"|"+value.recipients());
            update("UPDATE enrichment_award SET event_key=?,reconciliation_status=? WHERE id=?",event,status,value.id());
        }
    }
    private void issue(long movie,String provider,String issue,String detail) throws SQLException {
        update("INSERT OR IGNORE INTO enrichment_issue(movie_id,provider,issue,detail,created_at) VALUES(?,?,?,?,?)",movie,provider,issue,detail,Instant.now().toString());
    }
    public ObjectNode report() throws SQLException {
        ObjectNode report=JSON.createObjectNode().put("generatedAt",Instant.now().toString()).put("schemaVersion",VERSION);
        report.put("literalAuditAvailable",retainSourceAudit&&retainEvidenceLiterals);
        report.put("sourceAuditAvailable",retainSourceAudit);
        report.put("creditScope",CREDIT_SCOPE);
        report.put("creditCountMeaning","retained roles only");
        for(String table:List.of("movie","source_link","movie_cast","movie_award","enrichment_person","enrichment_credit","enrichment_award","enrichment_evidence","enrichment_snapshot","enrichment_issue"))
            if(scalar("SELECT COUNT(*) FROM sqlite_master WHERE name=?",table)>0) report.put(table,scalar("SELECT COUNT(*) FROM "+table));
        report.put("activeCredits",scalar("SELECT COUNT(*) FROM enrichment_credit WHERE active=1"));
        report.put("activeAwardAssertions",scalar("SELECT COUNT(*) FROM enrichment_award WHERE active=1"));
        report.put("distinctWinningEvents",scalar("SELECT COUNT(*) FROM enrichment_award_event WHERE won=1"));
        report.put("awardAssertionsPendingReconciliation",scalar("SELECT COUNT(*) FROM enrichment_award WHERE active=1 AND reconciliation_status='PENDING'"));
        if(retainSourceAudit) {
            report.put("orphanCredits",scalar("SELECT COUNT(*) FROM enrichment_credit c WHERE NOT EXISTS(SELECT 1 FROM enrichment_evidence e WHERE e.fact_kind='CREDIT' AND e.fact_id=c.id)"));
            report.put("orphanAwards",scalar("SELECT COUNT(*) FROM enrichment_award a WHERE NOT EXISTS(SELECT 1 FROM enrichment_evidence e WHERE e.fact_kind='AWARD' AND e.fact_id=a.id)"));
        } else { report.putNull("orphanCredits"); report.putNull("orphanAwards"); }
        report.put("creditCountMismatches",scalar("SELECT COUNT(*) FROM enrichment_state s WHERE last_success IS NOT NULL AND (received_credits<>imported_credits OR imported_credits<>(SELECT COUNT(*) FROM enrichment_credit c WHERE c.movie_id=s.movie_id AND c.provider=s.provider AND c.active=1))"));
        report.put("awardCountMismatches",scalar("SELECT COUNT(*) FROM enrichment_state s WHERE last_success IS NOT NULL AND (received_awards<>imported_awards OR imported_awards<>(SELECT COUNT(*) FROM enrichment_award a WHERE a.movie_id=s.movie_id AND a.provider=s.provider AND a.active=1))"));
        var states=report.putArray("states");
        try(var s=db.createStatement();var r=s.executeQuery("SELECT provider,status,COUNT(*),SUM(imported_credits),SUM(imported_awards) FROM enrichment_state GROUP BY provider,status")) {
            while(r.next()) states.addObject().put("provider",r.getString(1)).put("status",r.getString(2)).put("movies",r.getLong(3)).put("credits",r.getLong(4)).put("awards",r.getLong(5));
        }
        var coverage=report.putArray("coverage");
        try(var s=db.createStatement();var r=s.executeQuery("SELECT movie_id,provider,status,received_credits,imported_credits,received_awards,imported_awards,last_success,note FROM enrichment_state ORDER BY movie_id,provider")) {
            while(r.next()) coverage.addObject().put("movieId",r.getLong(1)).put("provider",r.getString(2)).put("status",r.getString(3)).put("receivedCredits",r.getInt(4)).put("credits",r.getInt(5)).put("receivedAwards",r.getInt(6)).put("awards",r.getInt(7)).put("lastSuccess",r.getString(8)).put("note",r.getString(9));
        }
        try(var s=db.createStatement();var r=s.executeQuery("PRAGMA integrity_check")) { report.put("integrity",r.next()?r.getString(1):"UNKNOWN"); }
        report.put("foreignKeyErrors",scalar("SELECT COUNT(*) FROM pragma_foreign_key_check"));
        return report;
    }
    public void verify() throws SQLException,IOException {
        ObjectNode r=report();
        if(!"ok".equals(r.path("integrity").asText())||r.path("foreignKeyErrors").asLong()!=0||(retainSourceAudit&&(r.path("orphanCredits").asLong()!=0||r.path("orphanAwards").asLong()!=0))||r.path("creditCountMismatches").asLong()!=0||r.path("awardCountMismatches").asLong()!=0) throw new IOException("ENRICHMENT_VERIFICATION_FAILED");
        if(!retainSourceAudit) return;
        // Validate that the stored compressed evidence is still recoverable and hash-consistent.
        try(var s=db.createStatement();var rows=s.executeQuery("SELECT id,sha256,payload_gzip FROM enrichment_snapshot")) {
            while(rows.next()) {
                String payload=unzip(rows.getBytes(3));if(!hash(payload).equals(rows.getString(2))) throw new IOException("SNAPSHOT_HASH_MISMATCH");
                JsonNode source=JSON.readTree(payload);
                try(var e=db.prepareStatement("SELECT fact_kind,source_path,literal_json FROM enrichment_evidence WHERE snapshot_id=?")) {
                    e.setLong(1,rows.getLong(1));try(var evidence=e.executeQuery()) {while(evidence.next()) {
                        String path=evidence.getString(2);JsonNode input=path.equals("/")?source:source.at(path);
                        if(input.isMissingNode()) throw new IOException("EVIDENCE_PATH_NOT_FOUND");
                        String literal=evidence.getString(3);
                        if(literal!=null&&!evidence.getString(1).equals("PERSON")&&!input.equals(JSON.readTree(literal))) throw new IOException("EVIDENCE_LITERAL_MISMATCH");
                    }}
                }
            }
        }
    }
    long scalar(String sql,Object...args) throws SQLException {
        try(var s=db.prepareStatement(sql)) { bind(s,args);try(var r=s.executeQuery()) { return r.next()?r.getLong(1):0; } }
    }
    private void update(String sql,Object...args) throws SQLException { try(var s=db.prepareStatement(sql)) { bind(s,args);s.executeUpdate(); } }
    private static void bind(PreparedStatement s,Object[] args) throws SQLException { for(int i=0;i<args.length;i++) s.setObject(i+1,args[i]); }
    private void execute(String sql) throws SQLException { try(var s=db.createStatement()) { s.execute(sql); } }
    @Override public void close() throws SQLException { db.close(); }
}
