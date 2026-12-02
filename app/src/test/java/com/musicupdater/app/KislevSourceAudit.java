package com.musicupdater.app;

import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.regex.*;
import org.json.*;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;
import org.junit.Test;
import static org.junit.Assert.*;

public class KislevSourceAudit {
    private final Map<String,Map<String,Song>> catalog = new LinkedHashMap<>();
    private static final ZoneId ZONE = ZoneId.of("Asia/Jerusalem");
    private static final LocalDate START = LocalDate.parse("2026-11-11"), END = LocalDate.parse("2026-12-01");
    private static final Pattern DRIVE = Pattern.compile("https://drive\\.google\\.com/(?:file/d/|(?:open|uc)\\?(?:[^#]*?&)?id=)([A-Za-z0-9_-]{10,})");
    private static String read(Path path) throws java.io.IOException { return new String(Files.readAllBytes(path),java.nio.charset.StandardCharsets.UTF_8); }
    private void add(Song s) {
        if (s == null) return;
        if (!s.source.equals("bot")) {
            LocalDate day = Instant.ofEpochMilli(s.date).atZone(ZONE).toLocalDate();
            if (day.isBefore(START) || day.isAfter(END)) return;
        }
        catalog.get(s.source).putIfAbsent(s.id,s);
    }
    private static List<Song> bot(Path path) throws Exception {
        BotArchive.Month m = new BotArchive.Month("5787-2","כסלו תשפז","https://shir-bot.ze-kal.top/archive/כסלו-תשפז/",5787,2,1,2);
        return BotArchive.parseSongs(read(path),m);
    }
    @Test public void count() throws Exception {
        org.junit.Assume.assumeNotNull(System.getenv("MUSIC_AUDIT"));
        Path root = Paths.get(System.getenv("MUSIC_AUDIT"));
        for (String s: Arrays.asList("nigun","news","shmil","bot")) catalog.put(s,new LinkedHashMap<>());
        try (DirectoryStream<Path> pages = Files.newDirectoryStream(root,"nigun-*.json")) {
            for (Path page:pages) {
                JSONObject obj = new JSONObject(read(page));
                assertEquals(obj.getInt("count"),Jsoup.parseBodyFragment(obj.getString("html")).select("article.song").size());
                for (Song s:SourceRepository.parseNigun(obj.getString("html"),"https://nigun.pages.dev/")) add(s);
            }
        }
        for (String month: Arrays.asList("11","12")) {
            String url = "https://newsmusic.blogspot.com/2026/"+month+"/";
            org.jsoup.nodes.Document doc = Jsoup.parse(read(root.resolve("news-"+month+".html")),url);
            List<LocalDate> days = new ArrayList<>();
            for (Element post:doc.select(".post-outer")) {
                Element published=post.selectFirst("[itemprop=datePublished]");
                if (published!=null) {
                    String stamp=published.hasAttr("content")?published.attr("content"):published.attr("title");
                    days.add(OffsetDateTime.parse(stamp).atZoneSameInstant(ZONE).toLocalDate());
                }
                List<Song> tracks=SourceRepository.parseNews(post.outerHtml(),url);
                Set<String> drives=new HashSet<>();
                for(Element link:post.select("a[href]")) {
                    Matcher match=DRIVE.matcher(link.absUrl("href")); if(match.find()) drives.add(match.group(1));
                }
                // A post can list many tracks. Only a single recording with one alternate Drive link is unambiguous.
                if(tracks.size()==1 && drives.size()==1) tracks.get(0).driveId=drives.iterator().next();
                for(Song s:tracks)add(s);
            }
            assertFalse(days.isEmpty());
            LocalDate first=month.equals("11")?START:END;
            assertTrue("Month page must reach the start of its requested interval: "+days, !Collections.min(days).isAfter(first) || doc.select("a.blog-pager-older-link").isEmpty());
        }
        JSONArray data=MusicShmil.parseCatalog(read(root.resolve("shmil.html")),()->false);
        for(int i=0;i<data.length();i++)add(MusicShmil.song(data.getJSONObject(i)));
        List<Song> present=bot(root.resolve("bot.html"));
        Set<String> previous=new HashSet<>();
        if(Files.exists(root.resolve("observed/month.html"))) for(Song s:bot(root.resolve("observed/month.html")))previous.add(s.driveId);
        Set<String> current=new HashSet<>();for(Song s:present){current.add(s.driveId);add(s);}
        JSONObject result=new JSONObject().put("period",START+" through "+END).put("currentBot",current.size())
                .put("observedNovember30",previous.size()).put("oldAlsoCurrent",current.stream().filter(previous::contains).count())
                .put("allCurrentAlreadyObserved",!current.isEmpty() && previous.containsAll(current));
        List<Song> all=new ArrayList<>();
        for(Map<String,Song> source:catalog.values())all.addAll(source.values());
        Map<String,MusicIdentity.Profile> profiles=new HashMap<>();
        Map<String,Set<String>> matches=new HashMap<>();
        for(Song s:all) {
            profiles.put(s.id,MusicIdentity.profile(s.title,MusicIdentity.websiteCredit(s.artist)?"":s.artist,s.album,s.identityFilename()));
            matches.put(s.id,new HashSet<>());
        }
        JSONObject pairs=new JSONObject();
        for(String a:catalog.keySet())for(String b:catalog.keySet()) {
            if(a.compareTo(b)>=0)continue;
            Set<String> aSeen=new HashSet<>(),bSeen=new HashSet<>();int exact=0,meta=0;
            for(Song l:catalog.get(a).values())for(Song r:catalog.get(b).values()) {
                boolean identity=(!l.driveId.isEmpty() && l.driveId.equals(r.driveId)) || (!l.md5.isEmpty() && l.md5.equalsIgnoreCase(r.md5)) || (!l.url.isEmpty() && l.url.equals(r.url));
                if(!identity && !(DuplicateDetector.compatibleDuration(l.durationMs,r.durationMs) && MusicIdentity.compare(profiles.get(l.id),profiles.get(r.id)).automaticMatch())) continue;
                if(identity) exact++;else meta++;
                matches.get(l.id).add(r.id);matches.get(r.id).add(l.id);aSeen.add(l.id);bSeen.add(r.id);
            }
            pairs.put(a+"/"+b,new JSONObject().put("leftRows",aSeen.size()).put("rightRows",bSeen.size()).put("exactLinks",exact).put("strongMetadataLinks",meta));
        }
        JSONObject sites=new JSONObject();
        for(String site:catalog.keySet()) {
            Map<String,Song> songs=catalog.get(site);int overlap=0;
            for(Song s:songs.values())if(!matches.get(s.id).isEmpty())overlap++;
            sites.put(site,new JSONObject().put("eligibleAudio",songs.size()).put("matchedElsewhere",overlap).put("noRecognizedMatch",songs.size()-overlap));
        }
        Files.write(root.resolve("result.json"),(result.put("sites",sites).put("pairs",pairs).toString(2)+"\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
}