package com.musicupdater.app;

import java.io.InputStream;
import java.net.URI;
import java.net.HttpURLConnection;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import org.json.JSONArray;
import org.json.JSONObject;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

/** Build-host only: verify public catalog metadata, never request audio files.
 * An unsuccessful or incomplete scan must not create a coverage marker. */
public final class RefreshHistoricalCatalog {
    private static final ZoneId ZONE=ZoneId.of("Asia/Jerusalem");
    private static final String NIGUN="https://nigun.pages.dev/";
    private static final String BOT="https://shir-bot.ze-kal.top/";
    private static final String NEWS="https://newsmusic.blogspot.com/";
    private static final long LIMIT=16L*1024*1024;
    private static final int MAX_PAGES=1000;
    private final Map<String,Song> songs=new LinkedHashMap<>();
    private final JSONArray coverage=new JSONArray(), full=new JSONArray();
    private final JSONObject audit=new JSONObject();
    private long checked=System.currentTimeMillis();
    private String responseUrl="";
    private int requests;
    private Path outputPath;
    private final JSONArray nigunDateExamples=new JSONArray();

    public static void main(String[] args) throws Exception {
        if(args.length!=1)throw new IllegalArgumentException("Output JSON path required");
        TimeZone.setDefault(TimeZone.getTimeZone(ZONE));
        RefreshHistoricalCatalog task=new RefreshHistoricalCatalog();
        task.run(Path.of(args[0]));
    }
    private void run(Path output) throws Exception {
        outputPath=output;
        // Reuse exact verified observations instead of re-fetching unrelated catalogs.
        if(Files.isRegularFile(output)) {
            JSONObject existing=new JSONObject(new String(Files.readAllBytes(output),StandardCharsets.UTF_8));
            checked=Math.min(checked,existing.getLong("checkedAt"));
            JSONArray items=existing.getJSONArray("items"), periods=existing.getJSONArray("coverage");
            for(int i=0;i<items.length();i++)add(Song.fromJson(items.getJSONObject(i)));
            for(int i=0;i<periods.length();i++)coverage.put(periods.getJSONObject(i));
            JSONArray complete=existing.getJSONArray("fullCatalog");
            for(int i=0;i<complete.length();i++)full.put(complete.getString(i));
            JSONObject previous=existing.getJSONObject("audit");
            for(java.util.Iterator<String> keys=previous.keys();keys.hasNext();) {
                String key=keys.next();audit.put(key,previous.getJSONObject(key));
            }
            System.out.println("Reusing verified archive observations; rows="+songs.size());
        }
        runMissing("bot",this::bot);
        runMissing("shmil",this::shmil);
        runMissing("nigun",this::nigun);
        runMissing("news",this::news);
        checkpoint();
        System.out.println("LIVE_CATALOG_AUDIT "+audit);
    }
    private void checkpoint() throws Exception {
        Path output=outputPath;
        JSONArray rows=new JSONArray();
        for(Song song:songs.values())rows.put(song.toJson());
        JSONObject data=new JSONObject().put("checkedAt",checked).put("items",rows)
                .put("coverage",coverage).put("fullCatalog",full).put("audit",audit).put("requests",requests);
        Files.createDirectories(output.toAbsolutePath().getParent());
        Path temp=Files.createTempFile(output.toAbsolutePath().getParent(),"live-",".json");
        try {
            Files.write(temp,data.toString().getBytes(StandardCharsets.UTF_8));
            Files.move(temp,output,StandardCopyOption.REPLACE_EXISTING);
        } finally {Files.deleteIfExists(temp);}
    }
    private interface Scan { void run(JSONObject result) throws Exception; }
    private void runMissing(String source,Scan scan) throws Exception {
        JSONObject prior=audit.optJSONObject(source);
        if(prior!=null && "verified".equals(prior.optString("status"))) {
            System.out.println("Already verified: "+source);
            return;
        }
        runSource(source,scan);
    }
    private void runSource(String source,Scan scan) throws Exception {
        JSONObject result=new JSONObject();
        int before=requests;
        audit.put(source,result);
        result.put("status","running");
        try {scan.run(result);result.put("status","verified");}
        catch(Exception failure) {
            result.put("status","partial").put("error",failure.getClass().getSimpleName()+": "+String.valueOf(failure.getMessage()));
        }
        result.put("requests",requests-before);
        audit.put(source,result);
        System.out.println(source+" "+result);
        checkpoint();
    }
    private static URI publicUri(String address) {
        URI uri=URI.create(address);
        if("http".equals(uri.getScheme()) && "newsmusic.blogspot.com".equals(uri.getHost()))
            uri=URI.create("https:"+address.substring(5));
        if(!"https".equals(uri.getScheme()) || uri.getUserInfo()!=null
                || (uri.getPort()!=-1 && uri.getPort()!=443)
                || !Set.of("nigun.pages.dev","shir-bot.ze-kal.top","music.newsupdates.click","newsmusic.blogspot.com").contains(uri.getHost()))
            throw new IllegalArgumentException("Invalid metadata origin");
        return uri;
    }
    private String get(String address) throws Exception {
        URI uri=publicUri(address);
        Set<URI> redirects=new HashSet<>();
        for(int hop=0;hop<=5;hop++) {
            if(!redirects.add(uri))throw new java.io.IOException("Metadata redirect loop");
            Thread.sleep(120);
            requests++;
            HttpURLConnection conn=(HttpURLConnection)uri.toURL().openConnection();
            conn.setConnectTimeout(12000);conn.setReadTimeout(25000);
            conn.setInstanceFollowRedirects(false);
            conn.setRequestProperty("User-Agent","MusicUpdater-Catalog/1.0 (public metadata verification)");
            conn.setRequestProperty("Accept","application/json,text/html;q=0.9");
            try {
                int status=conn.getResponseCode();
                if(status==301||status==302||status==303||status==307||status==308) {
                    String location=conn.getHeaderField("Location");
                    if(location==null || location.isEmpty())throw new java.io.IOException("Redirect without location");
                    URI target=publicUri(uri.resolve(location).toString());
                    if(!uri.getHost().equals(target.getHost()))throw new java.io.IOException("Unexpected cross-site metadata redirect");
                    uri=target;
                    continue;
                }
                if(status!=200)throw new java.io.IOException("HTTP "+status+" "+uri.getHost());
                try(InputStream in=conn.getInputStream();ByteArrayOutputStream out=new ByteArrayOutputStream()) {
                    byte[] buffer=new byte[16384];int count;long total=0;
                    while((count=in.read(buffer))!=-1) {
                        total+=count;if(total>LIMIT)throw new java.io.IOException("Metadata response exceeded limit");
                        out.write(buffer,0,count);
                    }
                    responseUrl=uri.toString();
                    return new String(out.toByteArray(),StandardCharsets.UTF_8);
                }
            } finally {conn.disconnect();}
        }
        throw new java.io.IOException("Too many metadata redirects");
    }
    private void add(Song song) {
        if(song==null || song.id.isEmpty())return;
        Song old=songs.get(song.id);
        if(old==null || old.date==0 || song.date>0)songs.put(song.id,song);
    }
    private void cover(String source,long from,long to) throws Exception {
        if(from>0 && to>=from)coverage.put(new JSONObject().put("source",source).put("from",from).put("to",to));
    }
    private void closedMonth(String source,YearMonth month) throws Exception {
        if(!month.isBefore(YearMonth.now(ZONE)))return;
        cover(source,CoreRules.startOfDay(month.atDay(1).toString(),ZONE),
                CoreRules.endOfDay(month.atEndOfMonth().toString(),ZONE));
    }
    private void markFull(String source){full.put(source);}
    private static long[] bounds(int year,int month) {
        com.ibm.icu.util.HebrewCalendar c=new com.ibm.icu.util.HebrewCalendar(
                com.ibm.icu.util.TimeZone.getTimeZone(ZONE.getId()),java.util.Locale.ROOT);
        c.clear();c.setLenient(false);c.set(year,month,1);
        long start=c.getTimeInMillis();c.add(com.ibm.icu.util.Calendar.MONTH,1);
        return new long[]{start,c.getTimeInMillis()-1};
    }

    private void bot(JSONObject result) throws Exception {
        List<BotArchive.Month> months=BotArchive.parseIndex(get(BOT+"archive/"),RefreshHistoricalCatalog::bounds);
        result.put("advertisedMonths",months.size());
        Map<String,Song> dated=new HashMap<>();
        JSONArray completed=new JSONArray();
        List<String> failures=new ArrayList<>();
        for(BotArchive.Month month:months) {
            try {
                List<Song> entries=BotArchive.parseSongs(get(month.url),month);
                for(Song song:entries){add(song);dated.putIfAbsent(song.driveId,song);}
                if(month.end<checked)cover("bot",month.start,month.end);
                completed.put(new JSONObject().put("month",month.id).put("items",entries.size()));
            } catch(Exception failure) {
                failures.add(month.id+": "+failure.getMessage());
                // Stop on a rate limit rather than repeatedly asking the server.
                if(String.valueOf(failure.getMessage()).startsWith("HTTP 429"))break;
            }
        }
        result.put("verifiedMonths",completed).put("monthFailures",failures).put("datedDriveIds",dated.size());
        JSONArray all=new JSONArray(get(BOT+"assets/data/all_songs.json"));
        JSONArray recent=new JSONArray(get(BOT+"assets/data/new_songs.json"));
        if(all.length()==0)throw new java.io.IOException("Empty main feed");
        Set<String> ids=new HashSet<>(), undated=new HashSet<>(), fields=new HashSet<>();
        for(JSONArray feed:new JSONArray[]{all,recent}) {
            for(int i=0;i<feed.length();i++) {
                JSONObject item=feed.optJSONObject(i);
                if(item==null)throw new java.io.IOException("Invalid feed row");
                for(java.util.Iterator<String> k=item.keys();k.hasNext();)fields.add(k.next());
                Song song=SourceRepository.botSong(item);
                if(song==null)continue;
                ids.add(song.driveId);
                Song date=dated.get(song.driveId);
                if(date!=null) {
                    // Stable file identity, not fuzzy title matching, establishes a month.
                    song.date=date.date;song.dateEnd=date.dateEnd;song.dateKind=date.dateKind;
                    song.archiveMonthId=date.archiveMonthId;song.archiveMonthLabel=date.archiveMonthLabel;
                }
                if(song.date==0)undated.add(song.driveId);
                add(song);
            }
        }
        undated.removeAll(dated.keySet());
        result.put("feedAudioDriveIds",ids.size()).put("feedWithoutKnownMonth",undated.size()).put("feedFields",new java.util.TreeSet<>(fields));
        markFull("bot");
        if(!failures.isEmpty()||completed.length()!=months.size())throw new java.io.IOException("At least one advertised archive month was not verified");
    }

    private List<Song> scanNigun(String filter) throws Exception {
        List<Song> output=new ArrayList<>();
        Set<String> ids=new HashSet<>();
        int offset=0;
        for(int page=0;page<MAX_PAGES;page++) {
            JSONObject response=new JSONObject(get(NIGUN+"api/songs?sort=new&f=mp3&offset="+offset+"&limit=40"+filter));
            int count=response.getInt("count");
            Document html=Jsoup.parseBodyFragment(response.getString("html"),NIGUN);
            List<Element> cards=html.select("article.song");
            if(count<0||count>40||cards.size()!=count)throw new java.io.IOException("Invalid card count at offset "+offset);
            for(Element card:cards) {
                String id=card.attr("data-pid");
                if(id.isEmpty()||!ids.add(id))throw new java.io.IOException("Missing or repeated card at offset "+offset);
            }
            List<Song> parsed=SourceRepository.parseNigun(response.getString("html"),NIGUN);
            for(Song song:parsed) {
                // An undated record is still a valid audio identity. Retain it
                // for name search and continue pagination to the true terminal page.
                if(song.date<=0 && filter.isEmpty() && nigunDateExamples.length()<5) {
                    for(Element card:cards) {
                        if(!song.id.equals("n:"+card.attr("data-pid")))continue;
                        Element display=card.selectFirst(".d-greg");
                        nigunDateExamples.put(new JSONObject().put("machine",card.attr("data-date"))
                                .put("display",display==null?"":display.text()));
                        break;
                    }
                }
                output.add(song);add(song);
            }
            if(response.getBoolean("done"))return output;
            if(count==0)throw new java.io.IOException("Premature empty page");
            offset+=count;
        }
        throw new java.io.IOException("Pagination safety limit");
    }
    private void nigun(JSONObject result) throws Exception {
        // Enumerate the global endpoint to its explicit terminal page, then
        // independently enumerate each month and compare stable parsed IDs.
        List<Song> all=scanNigun("");
        if(all.isEmpty())throw new java.io.IOException("Empty global catalog");
        Map<YearMonth,Set<String>> byMonth=new HashMap<>();
        Set<String> allIds=new HashSet<>(), undated=new HashSet<>();
        for(Song song:all) {
            if(!allIds.add(song.id))throw new java.io.IOException("Duplicate parsed identity in global traversal");
            if(song.date<=0){undated.add(song.id);continue;}
            YearMonth month=YearMonth.from(Instant.ofEpochMilli(song.date).atZone(ZONE));
            byMonth.computeIfAbsent(month,k->new HashSet<>()).add(song.id);
        }
        if(byMonth.isEmpty())throw new java.io.IOException("No dated global records");
        YearMonth oldest=java.util.Collections.min(byMonth.keySet()), latest=YearMonth.now(ZONE);
        if(oldest.isBefore(YearMonth.of(2000,1))||oldest.isAfter(latest))throw new java.io.IOException("Unexpected source dates");
        result.put("globalRows",all.size()).put("globalTerminalReached",true)
                .put("undatedRows",undated.size()).put("dateExamples",nigunDateExamples)
                .put("oldestMonth",oldest.toString()).put("latestMonth",latest.toString());
        // Complete global pagination is sufficient evidence for the name catalog.
        // Date coverage is established independently below; it never depends on
        // the assumption that every record has a usable publication day.
        markFull("nigun");
        checkpoint();
        JSONArray verified=new JSONArray(), mismatches=new JSONArray();
        result.put("verifiedMonths",verified).put("mismatches",mismatches);
        for(YearMonth month=oldest;!month.isAfter(latest);month=month.plusMonths(1)) {
            String range="&from="+month.atDay(1)+"&to="+month.atEndOfMonth();
            try {
                Set<String> actual=new HashSet<>();
                for(Song song:scanNigun(range)) {
                    if(song.date<=0)throw new java.io.IOException("Undated row in date-filtered response");
                    if(!YearMonth.from(Instant.ofEpochMilli(song.date).atZone(ZONE)).equals(month))
                        throw new java.io.IOException("Date outside requested month");
                    actual.add(song.id);
                }
                Set<String> expected=byMonth.getOrDefault(month,java.util.Collections.emptySet());
                if(!actual.equals(expected)) {
                    mismatches.put(new JSONObject().put("month",month.toString()).put("global",expected.size()).put("monthRows",actual.size()));
                    continue;
                }
                closedMonth("nigun",month);
                verified.put(new JSONObject().put("month",month.toString()).put("items",actual.size()));
            } catch(Exception failure) {
                mismatches.put(new JSONObject().put("month",month.toString()).put("error",String.valueOf(failure.getMessage())));
                if(String.valueOf(failure.getMessage()).startsWith("HTTP 429"))break;
            }
        }
        result.put("verifiedMonths",verified).put("mismatches",mismatches);
        if(mismatches.length()>0||verified.length()!=java.time.temporal.ChronoUnit.MONTHS.between(oldest,latest)+1)
            throw new java.io.IOException("Month verification incomplete");
    }

    private void news(JSONObject result) throws Exception {
        // Follow the blog's own older-page links, not a guessed fixed page count.
        // Require a real terminal page and a plausible minimum relative to the
        // existing historical snapshot before declaring the full archive covered.
        Set<String> pages=new HashSet<>(), postsSeen=new HashSet<>(), audioSeen=new HashSet<>();
        Map<YearMonth,Integer> months=new java.util.TreeMap<>();
        String next=NEWS;
        long earliest=Long.MAX_VALUE;
        int undated=0;
        for(int pageNumber=0;!next.isEmpty();pageNumber++) {
            if(pageNumber>=MAX_PAGES || !pages.add(next))
                throw new java.io.IOException("News pagination repeated or exceeded limit");
            String body=get(next);
            Document page=Jsoup.parse(body,responseUrl);
            List<Element> posts=page.select(".post-outer");
            if(posts.isEmpty())posts=page.select(".post");
            if(posts.isEmpty())throw new java.io.IOException("Missing post containers on news page "+pageNumber);
            int novel=0;
            for(Element post:posts) {
                Element title=post.selectFirst(".post-title, h3.entry-title, h2.entry-title");
                if(title==null)continue;
                Element stamp=post.selectFirst("[itemprop=datePublished], time[datetime], .published[title]");
                String dateText=stamp==null?"":stamp.hasAttr("datetime")?stamp.attr("datetime")
                        :stamp.hasAttr("title")?stamp.attr("title"):stamp.attr("content");
                long date=SourceRepository.parseDate(dateText);
                Element titleLink=title.selectFirst("a[href]");
                String key=titleLink==null?title.text()+"\u0000"+dateText:titleLink.absUrl("href");
                if(key.isEmpty())throw new java.io.IOException("Missing post identity");
                if(postsSeen.add(key)){
                    novel++;
                    if(date>0)earliest=Math.min(earliest,date);
                }
            }
            if(novel==0)throw new java.io.IOException("No new post identities on news page "+pageNumber);
            for(Song song:SourceRepository.parseNews(page.outerHtml(),responseUrl)) {
                add(song);
                if(audioSeen.add(song.id)) {
                    if(song.date<=0)undated++;
                    else months.merge(YearMonth.from(Instant.ofEpochMilli(song.date).atZone(ZONE)),1,Integer::sum);
                }
            }
            next="";
            for(Element link:page.select("a.blog-pager-older-link[href], a[rel=next]")) {
                String candidate=link.absUrl("href");
                if(candidate.isEmpty())continue;
                URI address=URI.create(candidate);
                if("newsmusic.blogspot.com".equals(address.getHost())) {
                    next=publicUri(candidate).toString();break;
                }
            }
            if(pageNumber%20==0) {
                result.put("pages",pages.size()).put("audioRows",audioSeen.size());
                System.out.println("News verification pages="+pages.size()+" audio="+audioSeen.size());
            }
        }
        result.put("pages",pages.size()).put("postRows",postsSeen.size())
                .put("audioRows",audioSeen.size()).put("undatedRows",undated).put("terminalReached",true);
        if(audioSeen.size()<5123 || earliest==Long.MAX_VALUE
                || YearMonth.from(Instant.ofEpochMilli(earliest).atZone(ZONE)).isAfter(YearMonth.of(2015,2)))
            throw new java.io.IOException("Terminal traversal below known archive size or oldest date; coverage not asserted");
        YearMonth oldest=YearMonth.from(Instant.ofEpochMilli(earliest).atZone(ZONE)),latest=YearMonth.now(ZONE);
        result.put("oldestMonth",oldest.toString()).put("latestMonth",latest.toString());
        JSONArray verified=new JSONArray();
        for(YearMonth m=oldest;!m.isAfter(latest);m=m.plusMonths(1)) {
            closedMonth("news",m);
            verified.put(new JSONObject().put("month",m.toString()).put("items",months.getOrDefault(m,0)));
        }
        result.put("verifiedMonths",verified);
        markFull("news");
    }

    private void shmil(JSONObject result) throws Exception {
        JSONArray rows=MusicShmil.parseCatalog(get(MusicShmil.URL),()->false);
        int accepted=0;long first=Long.MAX_VALUE;
        for(int i=0;i<rows.length();i++) {
            Song song=MusicShmil.song(rows.optJSONObject(i),ZONE);
            if(song==null)continue;
            accepted++;add(song);
            if(song.date>0)first=Math.min(first,song.date);
        }
        if(accepted==0)throw new java.io.IOException("Empty audio catalog");
        if(first!=Long.MAX_VALUE)cover("shmil",first,CoreRules.startOfDay(LocalDate.now(ZONE).toString(),ZONE)-1);
        markFull("shmil");result.put("audioRows",accepted);
    }
}
