package com.clubhd.catalog.identity;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.*;

/** Immutable credential-free snapshots, bounded requests and offline replay. */
public final class EvidenceStore {
    public static final ObjectMapper JSON=new ObjectMapper();
    private final Path directory;
    private final boolean offline;
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).followRedirects(HttpClient.Redirect.NORMAL).build();
    private final Map<String,Object> locks=new ConcurrentHashMap<>();
    private static final Map<String,Long> NEXT=new ConcurrentHashMap<>();
    private static final Map<String,Long> COOLDOWN=new ConcurrentHashMap<>();
    private static final ThreadLocal<int[]> BUDGET=new ThreadLocal<>();
    public static void beginBudget(int limit){BUDGET.set(new int[]{limit});}
    public static void endBudget(){BUDGET.remove();}
    public record Fetch(String url,int httpStatus,String body,String snapshotPath,String sha256,String fetchedAt,String error) {public String bodyString(){return body;}}
    public EvidenceStore(Path directory,boolean offline)throws IOException {this.directory=directory.toAbsolutePath();this.offline=offline;Files.createDirectories(this.directory);}
    public Fetch fetch(String url,Map<String,String> headers)throws Exception {
        URI uri=URI.create(url);
        if(!"https".equals(uri.getScheme()))throw new IOException("HTTPS_REQUIRED");
        if(!Set.of("club-hd.com","www.club-hd.com","api.themoviedb.org","www.wikidata.org").contains(uri.getHost()))throw new IOException("UNSUPPORTED_SOURCE_HOST");
        int[]budget=BUDGET.get();if(budget!=null&&budget[0]--<=0)return new Fetch(url,0,"",null,null,Instant.now().toString(),"REQUEST_BUDGET_EXHAUSTED");
        String key=sha(url.getBytes(StandardCharsets.UTF_8));
        synchronized(locks.computeIfAbsent(key,k->new Object())) {
            Path pointer=directory.resolve(key+".latest"),meta=Files.exists(pointer)?safePath(Files.readString(pointer).trim()):directory.resolve(key+".json");
            if(Files.exists(meta)) {
                var n=JSON.readTree(meta.toFile());
                if(!url.equals(n.path("url").asText()))throw new IOException("SNAPSHOT_URL_MISMATCH");
                Path bodyFile=n.has("bodyFile")?safePath(n.path("bodyFile").asText()):directory.resolve(key+".body.gz");
                byte[]bytes;try(var in=new GZIPInputStream(Files.newInputStream(bodyFile))){bytes=in.readAllBytes();}
                if(!sha(bytes).equals(n.path("sha256").asText()))throw new IOException("SNAPSHOT_HASH_MISMATCH");
                if(offline||n.path("status").asInt()==200||n.path("retryAtMillis").asLong()>System.currentTimeMillis())return new Fetch(url,n.path("status").asInt(),new String(bytes,StandardCharsets.UTF_8),meta.toString(),n.path("sha256").asText(),n.path("fetchedAt").asText(),n.hasNonNull("error")?n.path("error").asText():null);
            }
            if(offline)return new Fetch(url,0,"",null,null,Instant.now().toString(),"OFFLINE_CACHE_MISS");
            Fetch last=null;
            for(int attempt=0;attempt<3;attempt++) {
                long delay=reserve(uri.getHost());
                if(delay>10_000)return save(url,key,0,new byte[0],"DEFERRED_HOST_COOLDOWN",System.currentTimeMillis()+delay);
                if(delay>0)Thread.sleep(delay);
                while(true) {
                    long blocked=COOLDOWN.getOrDefault(uri.getHost(),0L)-System.currentTimeMillis();
                    if(blocked>10_000)return save(url,key,0,new byte[0],"DEFERRED_HOST_COOLDOWN",System.currentTimeMillis()+blocked);
                    if(blocked<=0)break;Thread.sleep(blocked);
                }
                int status=0;byte[]bytes=new byte[0];String error=null;long retryAt=0;
                var builder=HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(40)).header("User-Agent","ClubHDIdentity/1.0 (local catalog evidence audit)").header("Accept","application/json,text/html;q=0.9").GET();headers.forEach(builder::header);
                try {
                    var response=http.send(builder.build(),HttpResponse.BodyHandlers.ofInputStream());status=response.statusCode();
                    try(var in=response.body()){bytes=in.readNBytes(16*1024*1024+1);}
                    if(bytes.length>16*1024*1024){bytes=new byte[0];error="SOURCE_BODY_TOO_LARGE";}
                    else error=status==200?null:"HTTP_"+status;
                    if(status==429||status>=500){long seconds=retrySeconds(response.headers().firstValue("Retry-After").orElse(null),attempt+1);retryAt=System.currentTimeMillis()+seconds*1000;COOLDOWN.merge(uri.getHost(),retryAt,Math::max);}
                }catch(InterruptedException ex){Thread.currentThread().interrupt();throw ex;}
                catch(IOException ex){error="NETWORK_"+ex.getClass().getSimpleName();retryAt=System.currentTimeMillis()+(attempt+1)*1000L;COOLDOWN.merge(uri.getHost(),retryAt,Math::max);}
                last=save(url,key,status,bytes,error,retryAt);
                if(error==null||status!=0&&status!=429&&status<500||retryAt-System.currentTimeMillis()>10_000)return last;
            }
            return last;
        }
    }
    private Path safePath(String relative)throws IOException {Path p=directory.resolve(relative).normalize();if(!p.startsWith(directory))throw new IOException("INVALID_SNAPSHOT_PATH");return p;}
    private static long reserve(String host){synchronized(NEXT){long now=System.currentTimeMillis(),next=Math.max(now,NEXT.getOrDefault(host,now));NEXT.put(host,next+(host.contains("club-hd")?250:host.contains("wikidata")?200:100));return next-now;}}
    static long retrySeconds(String value,long fallback) {
        if(value==null)return fallback;
        try{return Math.max(0,Long.parseLong(value));}catch(NumberFormatException ignored){}
        try{return Math.max(0,Duration.between(Instant.now(),ZonedDateTime.parse(value,DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()).getSeconds());}catch(Exception ignored){return fallback;}
    }
    private Fetch save(String url,String key,int status,byte[]bytes,String error,long retryAt)throws Exception {
        String suffix=Files.exists(directory.resolve(key+".json"))?"-"+UUID.randomUUID():"";
        Path meta=directory.resolve(key+suffix+".json"),bodyFile=directory.resolve(key+suffix+".body.gz");String fetched=Instant.now().toString(),hash=sha(bytes);
        Path tmp=Files.createTempFile(directory,key,".tmp");try(var out=new GZIPOutputStream(Files.newOutputStream(tmp))){out.write(bytes);}Files.move(tmp,bodyFile,StandardCopyOption.REPLACE_EXISTING);
        ObjectNode n=JSON.createObjectNode();n.put("url",url);n.put("status",status);n.put("fetchedAt",fetched);n.put("sha256",hash);n.put("bodyFile",bodyFile.getFileName().toString());n.put("error",error);n.put("retryAtMillis",retryAt);Files.writeString(meta,JSON.writerWithDefaultPrettyPrinter().writeValueAsString(n),StandardCharsets.UTF_8);
        Path latest=directory.resolve(key+".latest");tmp=Files.createTempFile(directory,key,".pointer");Files.writeString(tmp,meta.getFileName().toString(),StandardCharsets.UTF_8);Files.move(tmp,latest,StandardCopyOption.REPLACE_EXISTING);
        return new Fetch(url,status,new String(bytes,StandardCharsets.UTF_8),meta.toString(),hash,fetched,error);
    }
    public static void verify(String snapshot)throws Exception {
        Path meta=Path.of(snapshot);var n=JSON.readTree(meta.toFile());Path body=n.has("bodyFile")?meta.getParent().resolve(n.path("bodyFile").asText()):Path.of(snapshot.replace(".json",".body.gz"));
        if(!body.normalize().startsWith(meta.getParent().normalize()))throw new IOException("INVALID_SNAPSHOT_BODY_PATH");
        byte[]bytes;
        if(n.path("bodyEncoding").asText().equals("identity"))bytes=Files.readAllBytes(body);
        else try(var in=new GZIPInputStream(Files.newInputStream(body))){bytes=in.readAllBytes();}
        if(!sha(bytes).equals(n.path("sha256").asText()))throw new IOException("SNAPSHOT_HASH_MISMATCH");
        if(n.has("transcriptionFile")&&!sha(Files.readAllBytes(Path.of(n.path("transcriptionFile").asText()))).equals(n.path("transcriptionSha256").asText()))throw new IOException("TRANSCRIPTION_HASH_MISMATCH");
    }
    public static String sha(byte[]bytes){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));}catch(Exception ex){throw new IllegalStateException(ex);}}
}
