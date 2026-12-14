package com.musicupdater.app;

import org.json.JSONObject;
import org.jsoup.Jsoup;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;

/** Explicit live acceptance probe, not a network-dependent unit test. */
public final class VerifyLiveNigun {
    private static final String BASE="https://nigun.pages.dev/";
    private static final String FEED=BASE+"api/songs?sort=new&f=mp3&offset=0&limit=40";
    private static final ZoneId ZONE=ZoneId.of("Asia/Jerusalem");
    private static final HttpClient CLIENT=HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15)).followRedirects(HttpClient.Redirect.NEVER).build();
    private static String fetch(String url) throws Exception {
        Exception last=null;
        for(int i=0;i<3;i++){
            try {
                HttpRequest req=HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(35))
                        .header("User-Agent","MusicUpdater-Catalog/1.0 (public metadata verification)")
                        .header("Accept","application/json,text/html;q=0.9").GET().build();
                HttpResponse<String> r=CLIENT.send(req,HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if(r.statusCode()!=200||r.body().length()>8*1024*1024)throw new java.io.IOException("Unexpected provider response "+r.statusCode());
                return r.body();
            }catch(java.io.IOException transientFailure){last=transientFailure;if(i<2)Thread.sleep((i+1)*1500L);}
        }
        throw last;
    }
    private static List<Song> parse(String url) throws Exception {
        JSONObject result=new JSONObject(fetch(url));
        String html=result.getString("html");
        int count=result.getInt("count");
        if(count!=Jsoup.parseBodyFragment(html).select("article.song").size()||count<0||count>40)
            throw new AssertionError("Provider page count disagrees with its HTML");
        return SourceRepository.parseNigun(html,BASE);
    }
    public static void main(String[] args) throws Exception {
        List<Song> latest=parse(FEED);
        if(latest.isEmpty())throw new AssertionError("Live audio feed is empty");
        Song newest=null;
        int timed=0,undated=0;
        for(Song s:latest){
            if(s.id.isEmpty()||s.title.isEmpty()||!s.url.startsWith("https://"))
                throw new AssertionError("Unusable live source item "+s.id);
            if(s.durationMs>0)timed++;
            if(s.date<=0){undated++;continue;}
            if(newest==null||s.date>newest.date)newest=s;
        }
        if(newest==null)throw new AssertionError("No dated live audio items");
        LocalDate day=Instant.ofEpochMilli(newest.date).atZone(ZONE).toLocalDate();
        LocalDate today=LocalDate.now(ZONE);
        if(day.isBefore(today.minusDays(7))||day.isAfter(today.plusDays(1)))
            throw new AssertionError("Live feed unexpectedly stale: "+day);
        if(timed==0)throw new AssertionError("No declared duration recognized in recent audio");
        List<Song> byDate=parse(FEED+"&from="+day+"&to="+day);
        List<Song> byName=parse(FEED+"&q="+URLEncoder.encode(newest.title,StandardCharsets.UTF_8));
        final String newestId=newest.id;
        boolean inDate=byDate.stream().anyMatch(s->newestId.equals(s.id));
        boolean inName=byName.stream().anyMatch(s->newestId.equals(s.id));
        Map<String,Song> combined=new LinkedHashMap<>();
        for(List<Song> part:List.of(latest,byDate,byName))for(Song s:part)
            combined.merge(s.id,s,(a,b)->a.durationMs>0?a:b);
        if(!combined.containsKey(newestId))throw new AssertionError("Recent item lost from merged provider observations");
        JSONObject evidence=new JSONObject().put("checkedAt",Instant.now().toString())
                .put("latestDate",day.toString()).put("latestId",newestId)
                .put("recentRows",latest.size()).put("undatedRows",undated)
                .put("declaredDurations",timed).put("indexedByDate",inDate).put("indexedByName",inName)
                .put("mergedRows",combined.size());
        System.out.println("LIVE_NIGUN "+evidence);
        java.nio.file.Path path=java.nio.file.Path.of("build","reports","live-nigun.json");
        java.nio.file.Files.createDirectories(path.getParent());java.nio.file.Files.writeString(path,evidence.toString(2));
    }
}
