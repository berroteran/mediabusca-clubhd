package com.clubhd.catalog.enrichment;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.atomic.AtomicLong;
import static com.clubhd.catalog.enrichment.SourceData.*;

/** Bounded retries; credentials are headers only and never part of a cache key or log. */
public class SourceHttp {
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).followRedirects(HttpClient.Redirect.NORMAL).build();
    private final Path cache;
    private final boolean offline;
    private final long minimumInterval;
    private final AtomicLong nextRequest = new AtomicLong();
    private final AtomicLong blockedUntil = new AtomicLong();
    public SourceHttp(Path cache, boolean offline) throws IOException { this(cache,offline,150); }
    public SourceHttp(Path cache,boolean offline,long minimumInterval) throws IOException {this.cache=cache;this.offline=offline;this.minimumInterval=minimumInterval;Files.createDirectories(cache);}
    public JsonNode cached(String url, String token) throws IOException, InterruptedException {
        Path file=cache.resolve(hash(url)+".json.gz");
        if (Files.exists(file)) { JsonNode saved=JSON.readTree(unzip(Files.readAllBytes(file))); if(usable(saved.path("fetchedAt").asText())) return saved; }
        JsonNode data=get(url,token);
        var envelope=JSON.createObjectNode().put("fetchedAt",Instant.now().toString()); envelope.set("data",data);
        atomicWrite(file,zip(envelope.toString())); return envelope;
    }
    public JsonNode get(String url, String token) throws IOException, InterruptedException {
        if (offline) throw new IOException("OFFLINE_CACHE_MISS");
        IOException failure=null;
        Path cooldown=cache.resolve("cooldown-"+hash(URI.create(url).getHost())+".txt");
        for(int attempt=0;attempt<4;attempt++) {
            if(Files.exists(cooldown)) {try{blockedUntil.accumulateAndGet(Long.parseLong(Files.readString(cooldown).trim()),Math::max);}catch(NumberFormatException e){throw new IOException("INVALID_COOLDOWN_FILE",e);}}
            long slot=nextRequest.getAndUpdate(previous->Math.max(previous,System.currentTimeMillis())+minimumInterval);
            long wait=slot-System.currentTimeMillis(); if(wait>0) Thread.sleep(wait);
            long blocked=blockedUntil.get()-System.currentTimeMillis();
            if(blocked>60_000) throw new DeferredException(blocked);
            if(blocked>0) Thread.sleep(blocked);
            var builder=HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(60))
                    .header("User-Agent","ClubHDCatalog/1.0 (personal local catalog; https://github.com/berroteran)")
                    .header("Accept","application/json");
            if(token!=null) builder.header("Authorization","Bearer "+token);
            try {
                var response=client.send(builder.GET().build(),HttpResponse.BodyHandlers.ofString());
                if(response.statusCode()==200) return JSON.readTree(response.body());
                if(response.statusCode()!=429 && response.statusCode()<500) throw new PermanentHttpException(response.statusCode());
                failure=new IOException("HTTP_"+response.statusCode());
                long delay=retryDelay(response.headers().firstValue("Retry-After").orElse(null),attempt);
                if(response.statusCode()==429) synchronized(blockedUntil) {
                    long deadline=blockedUntil.accumulateAndGet(System.currentTimeMillis()+delay,Math::max);
                    atomicWrite(cooldown,Long.toString(deadline).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                }
                // Do not retry earlier than the provider asks. An unusually long pause remains resumable.
                if(delay>60_000) throw new DeferredException(delay);
                Thread.sleep(delay);
            } catch(PermanentHttpException e) { throw e; }
            catch(DeferredException e) { throw e; }
            catch(IOException e) { failure=e; if(attempt<3) Thread.sleep((attempt+1)*1000L); }
        }
        throw new IOException("SOURCE_UNAVAILABLE",failure);
    }
    boolean usable(String fetchedAt) { if(offline) return true;try{return Duration.between(Instant.parse(fetchedAt),Instant.now()).toHours()<24;}catch(Exception e){return false;} }
    static long retryDelay(String value,int attempt) {
        if(value!=null) {
            try { return Math.max(0,Long.parseLong(value)*1000); } catch(NumberFormatException ignored) { }
            try { return Math.max(0,Duration.between(Instant.now(),ZonedDateTime.parse(value,DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()).toMillis()); } catch(Exception ignored) { }
        }
        return (1L<<attempt)*1000;
    }
    static void atomicWrite(Path file,byte[] data) throws IOException {
        Path temp=Files.createTempFile(file.getParent(),"source-",".tmp");
        try { Files.write(temp,data); Files.move(temp,file,StandardCopyOption.REPLACE_EXISTING); }
        finally { Files.deleteIfExists(temp); }
    }
    private static final class PermanentHttpException extends IOException {
        PermanentHttpException(int status) { super("HTTP_"+status); }
    }
    private static final class DeferredException extends IOException { DeferredException(long delay) {super("RETRY_AFTER_DEFERRED_"+delay);} }
}
