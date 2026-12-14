package com.musicupdater.app;

import org.json.JSONObject;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;
import org.json.JSONArray;
import java.net.URI;
import java.net.URLEncoder;
import java.net.HttpURLConnection;
import java.io.InputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Set;

/** Explicit live acceptance probe, not a network-dependent unit test. */
public final class VerifyLiveNigun {
    private static final String BASE="https://nigun.pages.dev/";
    private static final String FEED=BASE+"api/songs?sort=new&f=mp3&offset=0&limit=40";
    private static final ZoneId ZONE=ZoneId.of("Asia/Jerusalem");
    private static String fetch(String url) throws Exception {
        java.io.IOException last=null;
        for(int i=0;i<3;i++){
            HttpURLConnection c=null;
            try {
                URI uri=URI.create(url);
                if(!"https".equals(uri.getScheme())||!"nigun.pages.dev".equals(uri.getHost()))
                    throw new java.io.IOException("Unexpected provider origin");
                c=(HttpURLConnection)uri.toURL().openConnection();
                c.setConnectTimeout(15000);c.setReadTimeout(35000);c.setInstanceFollowRedirects(false);
                c.setRequestProperty("User-Agent","MusicUpdater-Catalog/1.0 (public metadata verification)");
                c.setRequestProperty("Accept","application/json,text/html;q=0.9");
                int status=c.getResponseCode();
                if(status!=200)throw new java.io.IOException("Unexpected provider response "+status);
                try(InputStream in=c.getInputStream();ByteArrayOutputStream out=new ByteArrayOutputStream()){
                    byte[] buffer=new byte[16384];int n;
                    while((n=in.read(buffer))!=-1){
                        if(out.size()+n>8*1024*1024)throw new java.io.IOException("Oversized provider response");
                        out.write(buffer,0,n);
                    }
                    return new String(out.toByteArray(),StandardCharsets.UTF_8);
                }
            }catch(java.io.IOException transientFailure){last=transientFailure;if(i<2)Thread.sleep((i+1)*1500L);}
            finally{if(c!=null)c.disconnect();}
        }
        throw last;
    }
    private static final class Page {
        final List<Song> songs;
        final int rows,explicitDurationCards;
        final JSONArray durationDiagnostics;
        Page(List<Song> songs,int rows,int explicitDurationCards,JSONArray durationDiagnostics){
            this.songs=songs;this.rows=rows;this.explicitDurationCards=explicitDurationCards;this.durationDiagnostics=durationDiagnostics;
        }
    }
    private static Page parse(String url) throws Exception {
        JSONObject result=new JSONObject(fetch(url));
        String html=result.getString("html");
        int count=result.getInt("count");
        if(count<0||count>40)throw new AssertionError("Invalid indexed provider page count");
        return parseMarkup(html,count);
    }
    private static Page parseMarkup(String html,int expectedCount) throws Exception {
        org.jsoup.select.Elements cards=Jsoup.parse(html,BASE).select("article.song");
        int count=cards.size();
        if(expectedCount>=0&&expectedCount!=count)
            throw new AssertionError("Provider page count disagrees with its HTML");
        List<Song> songs=SourceRepository.parseNigun(html,BASE);
        Map<String,Song> byId=new HashMap<>();
        for(Song s:songs)byId.put(s.id,s);
        int advertised=0;
        JSONArray diagnostics=new JSONArray();
        for(Element card:cards){
            Element button=card.selectFirst("button.pp[data-pid]");
            if(button==null)continue;
            Song song=byId.get("n:"+button.attr("data-pid"));
            if(song==null||CompressedFile.is(song))continue;
            // Independently check the visible stopwatch label when it gives
            // one unambiguous clock. Missing data is not a zero-duration file.
            String visible=card.text().replaceAll("[\\u200e\\u200f\\u061c\\u202a-\\u202e\\u2066-\\u2069\\ufe0f\\u200b]","").replace('\u00a0',' ');
            java.util.regex.Matcher clocks=java.util.regex.Pattern.compile("⏱\\s*(\\d{1,4})\\s*:\\s*([0-5]\\d)(?![\\d:.])").matcher(visible);
            Set<Long> labels=new LinkedHashSet<>();
            while(clocks.find())labels.add((Long.parseLong(clocks.group(1))*60+Long.parseLong(clocks.group(2)))*1000);
            for(Element field:card.select(".durchip,.mdur")){
                String clock=field.text().trim();
                if(clock.matches("[0-9]{1,4}:[0-5][0-9](?::[0-5][0-9])?")){
                    long seconds=0;
                    for(String part:clock.split(":"))seconds=seconds*60+Long.parseLong(part);
                    if(seconds>0&&seconds<=86400)labels.add(seconds*1000);
                }
            }
            if(labels.size()==1){
                long expected=labels.iterator().next();
                if(expected>0&&expected<=86400000L){
                    advertised++;
                    if(song.durationMs<=0||Math.abs(expected-song.durationMs)>1000)
                        throw new AssertionError("Published clock not preserved for "+song.id+": expected "+expected+", got "+song.durationMs);
                }
            }
            // The production parser must also retain any recognized,
            // non-conflicting machine-readable metadata on the same card.
            long declared=SourceRepository.nigunPublishedDuration(card);
            if(declared>0&&song.durationMs<=0)throw new AssertionError("Advertised duration discarded for "+song.id);
            if(diagnostics.length()<6){
                Set<String> attrs=new LinkedHashSet<>(),classes=new LinkedHashSet<>();
                for(Element e:card.getAllElements()){
                    for(org.jsoup.nodes.Attribute attr:e.attributes()){
                        String k=attr.getKey().toLowerCase(java.util.Locale.ROOT);
                        if(k.contains("dur")||k.contains("length")||k.contains("time"))attrs.add(k);
                    }
                    for(String cls:e.classNames())if(cls.contains("dur")||cls.contains("time")||cls.contains("meta"))classes.add(cls);
                }
                diagnostics.put(new JSONObject().put("id",song.id).put("durationMs",song.durationMs)
                        .put("clockLabels",labels).put("metadataAttributeNames",attrs).put("metadataClasses",classes));
            }
        }
        return new Page(songs,count,advertised,diagnostics);
    }
    public static void main(String[] args) throws Exception {
        Page feed=parse(FEED);
        List<Song> latest=feed.songs;
        if(latest.isEmpty())throw new AssertionError("Live audio feed is empty");
        // Inspect the actual public page independently from the indexed API.
        // Compare every duration that is attached to the same source file.
        Page publicPage=parseMarkup(fetch(BASE),-1);
        int recoveredFromPage=SourceRepository.mergeNigunPublishedDetails(latest,publicPage.songs);
        Map<String,Song> publicById=new HashMap<>();
        for(Song s:publicPage.songs)publicById.put(s.id,s);
        int matchedPageDurations=0;
        for(Song s:latest){
            Song pub=publicById.get(s.id);
            if(pub!=null&&s.sameFile(pub)&&pub.durationMs>0
                    &&(s.size<=0||pub.size<=0||s.size==pub.size)){
                matchedPageDurations++;
                if(s.durationMs<=0)throw new AssertionError("Public-page duration lost for "+s.id);
            }
        }
        System.out.println("LIVE_NIGUN_PUBLIC_PAGE cards="+publicPage.rows+" audioRows="+publicPage.songs.size()
                +" matchedDurations="+matchedPageDurations+" recovered="+recoveredFromPage
                +" markup="+publicPage.durationDiagnostics);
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
        Page datePage=parse(FEED+"&from="+day+"&to="+day);
        Page namePage=parse(FEED+"&q="+URLEncoder.encode(newest.title,"UTF-8"));
        List<Song> byDate=datePage.songs,byName=namePage.songs;
        SourceRepository.mergeNigunPublishedDetails(byDate,publicPage.songs);
        SourceRepository.mergeNigunPublishedDetails(byName,publicPage.songs);
        // Missing provider metadata is a distinct state. Exercise the exact
        // bounded production transport for a few fresh audio files; a host JVM
        // cannot emulate Android's native MediaMetadataRetriever. A provider
        // refusing ranges must remain unknown, never a fabricated duration.
        JSONArray samples=new JSONArray();
        int measured=0,attempted=0;
        long[] available={2L*1024*1024};
        NetClient.setBudget(new NetClient.Budget(){
            public int reserve(int requested){int n=(int)Math.max(0,Math.min(available[0],requested));available[0]-=n;return n;}
            public void refund(int unused){available[0]+=unused;}
        });
        try{
            for(Song song:latest){
                if(attempted>=3||available[0]<=0)break;
                if(song.durationMs>0||CompressedFile.is(song))continue;
                attempted++;
                NetClient.SizeProbeScope scope=new NetClient.SizeProbeScope();
                JSONObject sample=new JSONObject().put("id",song.id);
                try{
                    NetClient.HeaderDetails details=NetClient.probeSearchMissingDuration(song.url,()->false,scope,7000);
                    sample.put("size",details.size).put("durationMs",details.duration);
                    if(details.duration>0)measured++;
                    sample.put("status",details.duration>0?"measured":"not-exposed-by-bounded-read");
                }catch(java.io.IOException unavailable){
                    sample.put("status","unavailable").put("errorType",unavailable.getClass().getSimpleName());
                }finally{scope.close();}
                samples.put(sample);
            }
        }finally{NetClient.setBudget(null);}
        if(feed.explicitDurationCards==0||timed==0)throw new AssertionError("No published duration recovered from the current Nigun API");
        System.out.println("LIVE_NIGUN_DURATION declared="+timed+" explicitVisible="+feed.explicitDurationCards+" measured="+measured+" probes="+samples+" markup="+feed.durationDiagnostics);
        final String newestId=newest.id;
        boolean inDate=byDate.stream().anyMatch(s->newestId.equals(s.id));
        boolean inName=byName.stream().anyMatch(s->newestId.equals(s.id));
        Map<String,Song> combined=new LinkedHashMap<>();
        for(List<Song> part:List.of(latest,byDate,byName))for(Song s:part)
            combined.merge(s.id,s,(a,b)->a.durationMs>0?a:b);
        SongSearch.Query query=new SongSearch.Query(newest.title);
        Song retained=combined.get(newestId);
        if(retained==null||!query.matches(retained)||retained.date<=0)
            throw new AssertionError("Recent source result does not survive application name filtering");
        String durationStatus=timed>0||measured>0?"observed":"provider-metadata-unavailable";
        JSONObject evidence=new JSONObject().put("checkedAt",Instant.now().toString())
                .put("latestDate",day.toString()).put("latestId",newestId)
                .put("recentRows",latest.size()).put("undatedRows",undated)
                .put("declaredDurations",timed).put("explicitVisibleDurationCards",feed.explicitDurationCards)
                .put("publicPageRows",publicPage.rows).put("publicPageAudioRows",publicPage.songs.size())
                .put("publicPageVisibleDurationCards",publicPage.explicitDurationCards)
                .put("matchedPublicPageDurations",matchedPageDurations).put("recoveredFromPublicPage",recoveredFromPage)
                .put("publicPageMarkupDiagnostics",publicPage.durationDiagnostics)
                .put("durationVerification",durationStatus).put("boundedDurationProbes",samples)
                .put("measuredDurations",measured).put("metadataBytesRead",2L*1024*1024-available[0])
                .put("sourceMarkupDiagnostics",feed.durationDiagnostics)
                .put("indexedByDate",inDate).put("indexedByName",inName)
                .put("mergedRows",combined.size())
                .put("news",VerifyLiveNews.verify())
                .put("shmil",VerifyLiveShmil.verify());
        System.out.println("LIVE_NIGUN "+evidence);
        java.nio.file.Path path=java.nio.file.Path.of("build","reports","live-nigun.json");
        java.nio.file.Files.createDirectories(path.getParent());java.nio.file.Files.write(path,evidence.toString(2).getBytes(StandardCharsets.UTF_8));
    }
}
