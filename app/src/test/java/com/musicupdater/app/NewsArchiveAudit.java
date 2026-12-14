package com.musicupdater.app;

import java.net.URI;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.zip.ZipFile;
import java.nio.charset.StandardCharsets;
import org.json.JSONArray;
import org.json.JSONObject;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.Document;

/** Reconcile the original monthly capture with the publisher's retained
 * archive inventory. This is an as-of-snapshot audit, not a new live scan. */
final class NewsArchiveAudit {
    private static final String BASE = "https://newsmusic.blogspot.com/";
    private static final ZoneId BLOG_ZONE=ZoneId.of("America/Los_Angeles");
    private static final YearMonth FIRST=YearMonth.of(2015,2), LAST=YearMonth.of(2026,12);
    private final Map<YearMonth,Integer> advertised=new TreeMap<>();
    private final Map<Integer,Integer> years=new TreeMap<>();
    private final Map<YearMonth,List<String>> advertisedTitles=new TreeMap<>();
    private final Map<YearMonth,List<String>> rawTitles=new TreeMap<>();
    private final Set<String> rawPostKeys=new HashSet<>(), rawAudioIds=new HashSet<>();
    private final Map<YearMonth,Integer> excludedByMonth=new TreeMap<>();
    private int rawRows, parsedRows, noAudio, invalidDates, duplicatePosts, untitledPosts, recoveredAudioTitles;
    private final JSONArray issues=new JSONArray();

    static JSONObject verify(Connection index,ZipFile archive,Connection prepared,long checked) throws Exception {
        NewsArchiveAudit audit=new NewsArchiveAudit();
        audit.readAdvertised(archive);
        audit.readRaw(index);
        return audit.reconcile(prepared,checked);
    }

    private void issue(String message) { issues.put(message); }
    private static String key(String title) {
        return java.text.Normalizer.normalize(title,java.text.Normalizer.Form.NFKC)
                .replaceAll("[\\p{Z}\\s]+"," ").trim();
    }

    private void readAdvertised(ZipFile archive) throws Exception {
        for(int i=0;i<3;i++) {
            java.util.zip.ZipEntry entry=archive.getEntry("news-"+i);
            if(entry==null)throw new IllegalStateException("Missing independent source inventory");
            Document doc;
            try(java.io.InputStream stream=archive.getInputStream(entry)) {
                doc=Jsoup.parse(new String(stream.readAllBytes(),StandardCharsets.UTF_8),BASE);
            }
            Element inventory=doc.selectFirst("#BlogArchive1_ArchiveList");
            if(inventory==null)throw new IllegalStateException("Missing Blogger archive widget in news-"+i);
            Map<YearMonth,Integer> local=new TreeMap<>();
            Map<Integer,Integer> localYears=new TreeMap<>();
            for(Element link:inventory.select("a.post-count-link[href]")) {
                URI uri=URI.create(link.absUrl("href"));
                if(!"newsmusic.blogspot.com".equals(uri.getHost()))continue;
                Element count=link.nextElementSibling();
                if(count==null||!count.hasClass("post-count"))continue;
                String path=uri.getPath(), number=count.text().replaceAll("[^0-9]","");
                if(number.isEmpty())continue;
                int n=Integer.parseInt(number);
                if(path.matches("/[0-9]{4}/")) {
                    localYears.put(Integer.parseInt(path.substring(1,5)),n);
                    continue;
                }
                if(!path.matches("/[0-9]{4}/[0-9]{2}/"))continue;
                YearMonth month=YearMonth.parse(path.substring(1,8).replace('/','-'));
                if(local.put(month,n)!=null)issue("Repeated widget month "+month+" in news-"+i);
                Element expanded=link.parent().selectFirst("ul.posts");
                if(expanded!=null) {
                    List<String> titles=new ArrayList<>();
                    for(Element post:expanded.select("li > a[href]"))titles.add(key(post.text()));
                    if(titles.size()!=n)issue("Expanded widget count mismatch "+month);
                    List<String> old=advertisedTitles.putIfAbsent(month,titles);
                    if(old!=null&&!old.equals(titles))issue("Expanded title list changed "+month);
                }
            }
            if(i==0){advertised.putAll(local);years.putAll(localYears);}
            else if(!advertised.equals(local)||!years.equals(localYears))
                issue("The three retained Blogger inventories disagree");
        }
        if(advertised.isEmpty()||!FIRST.equals(advertised.keySet().iterator().next())
                ||!advertised.containsKey(LAST))issue("Unexpected source archive bounds");
        for(Map.Entry<Integer,Integer> year:years.entrySet()) {
            int sum=0;
            for(Map.Entry<YearMonth,Integer> m:advertised.entrySet())
                if(m.getKey().getYear()==year.getKey())sum+=m.getValue();
            if(sum!=year.getValue())issue("Year total does not equal monthly counts: "+year.getKey());
        }
    }

    private void readRaw(Connection index) throws Exception {
        try(Statement statement=index.createStatement();
            ResultSet rows=statement.executeQuery("SELECT month,payload FROM records WHERE source='news' ORDER BY rowid")) {
            while(rows.next()) {
                rawRows++;
                YearMonth month=YearMonth.parse(rows.getString(1));
                String payload=rows.getString(2);
                Document doc=Jsoup.parseBodyFragment(payload,BASE);
                List<Element> posts=doc.select(".post-outer");
                if(posts.size()!=1){issue("Expected exactly one compact post row in "+month);continue;}
                Element post=posts.get(0);
                Element title=post.selectFirst(".post-title, h3.entry-title, h2.entry-title");
                Element date=post.selectFirst("[itemprop=datePublished], time[datetime], .published[title]");
                if(title==null||date==null){invalidDates++;continue;}
                String rawDate=date.hasAttr("datetime")?date.attr("datetime"):
                        date.hasAttr("title")?date.attr("title"):date.attr("content");
                OffsetDateTime stamp;
                try {stamp=OffsetDateTime.parse(rawDate);}
                catch(java.time.format.DateTimeParseException invalid){invalidDates++;continue;}
                if(!YearMonth.from(stamp.toLocalDate()).equals(month))
                    issue("Compact post stored in wrong publication month "+month);
                String name=key(title.text());
                if(name.isEmpty())untitledPosts++;
                if(!rawPostKeys.add(name+"\u0000"+stamp.toInstant()))duplicatePosts++;
                rawTitles.computeIfAbsent(month,m->new ArrayList<>()).add(name);
                List<Song> parsed=SourceRepository.parseNews(payload,BASE);
                if(parsed.isEmpty()){
                    noAudio++;
                    excludedByMonth.merge(month,1,Integer::sum);
                }
                for(Song song:parsed){
                    if(song.date<=0)issue("Eligible audio has no date "+month);
                    if(song.title.trim().isEmpty())issue("Eligible audio has no searchable title "+month);
                    else if(name.isEmpty())recoveredAudioTitles++;
                    parsedRows++;rawAudioIds.add(song.id);
                }
            }
        }
        if(invalidDates!=0)issue("Invalid compact post dates: "+invalidDates);
        if(duplicatePosts!=0)issue("Repeated title and publication timestamp: "+duplicatePosts);
    }

    private static boolean sameTitle(String reference,String actual) {
        if(reference.equals(actual))return true;
        String prefix=reference.endsWith("...")?reference.substring(0,reference.length()-3):
                reference.endsWith("…")?reference.substring(0,reference.length()-1):"";
        return !prefix.isEmpty()&&actual.startsWith(prefix.trim());
    }
    private int matchTitles(List<String> reference,List<String> actual) {
        List<String> remaining=new ArrayList<>(actual);
        int matched=0;
        List<String> sorted=new ArrayList<>(reference);
        sorted.sort((a,b)->Boolean.compare(a.endsWith("...")||a.endsWith("…"),b.endsWith("...")||b.endsWith("…")));
        for(String title:sorted) {
            for(int i=0;i<remaining.size();i++)if(sameTitle(title,remaining.get(i))){
                remaining.remove(i);matched++;break;
            }
        }
        return matched;
    }

    private JSONObject reconcile(Connection prepared,long checked) throws Exception {
        Set<String> finalIds=new HashSet<>();
        List<String> december=new ArrayList<>();
        int dated=0;
        try(Statement statement=prepared.createStatement();
            ResultSet rows=statement.executeQuery("SELECT id,item,start FROM items WHERE source='news'")) {
            while(rows.next()) {
                finalIds.add(rows.getString(1));
                long date=rows.getLong(3);
                if(date<=0)continue;
                dated++;
                Song song=Song.fromJson(new JSONObject(rows.getString(2)));
                if(song.title.trim().isEmpty())issue("Packaged audio without a searchable title: "+song.id);
                if(date<=checked&&YearMonth.from(Instant.ofEpochMilli(date).atZone(BLOG_ZONE)).equals(LAST))
                    december.add(key(song.sourceTitle.isEmpty()?song.title:song.sourceTitle));
            }
        }
        Set<String> missing=new HashSet<>(rawAudioIds);missing.removeAll(finalIds);
        if(!missing.isEmpty())issue("Parsed eligible identities missing from the finished database: "+missing.size());
        if(dated!=finalIds.size())issue("Undated finished News records");
        JSONArray monthReport=new JSONArray();
        int closed=0,advertisedTotal=0,expandedMatches=0;
        for(YearMonth month=FIRST;!month.isAfter(LAST);month=month.plusMonths(1)){
            Integer expected=advertised.get(month);
            List<String> actual=month.equals(LAST)?december:rawTitles.getOrDefault(month,java.util.Collections.emptyList());
            List<String> names=advertisedTitles.get(month);
            int matched=names==null?0:matchTitles(names,actual);
            if(names!=null)expandedMatches+=matched;
            boolean ok=expected!=null&&(month.equals(LAST)?names!=null&&matched==expected:
                    actual.size()==expected&&(names==null||matched==expected));
            if(!ok)issue("Archive inventory mismatch "+month+": expected="+expected+" captured="+actual.size()+" titleMatches="+matched);
            if(expected!=null)advertisedTotal+=expected;
            if(ok&&!month.equals(LAST))closed++;
            JSONObject row=new JSONObject().put("month",month.toString())
                    .put("advertisedPosts",expected==null?-1:expected).put("capturedPosts",actual.size())
                    .put("postsWithoutSupportedAudio",excludedByMonth.getOrDefault(month,0))
                    .put("countMatched",ok);
            if(names!=null)row.put("sidebarTitlesMatched",matched).put("sidebarTitlesExpected",names.size());
            monthReport.put(row);
        }
        if(advertised.size()!=143)issue("Expected all 143 advertised months");
        return new JSONObject().put("source","news").put("snapshotCheckedAt",checked)
                .put("method","three retained Blogger archive inventories compared with compact monthly posts and current-month sidebar membership")
                .put("liveRevalidation","not established")
                .put("advertisedMonths",advertised.size()).put("advertisedPosts",advertisedTotal)
                .put("closedMonthsMatched",closed).put("rawPosts",rawRows).put("distinctRawPostKeys",rawPostKeys.size())
                .put("postsWithoutSupportedAudio",noAudio).put("parsedAudioRows",parsedRows)
                .put("untitledSourcePosts",untitledPosts).put("recoveredAudioTitles",recoveredAudioTitles)
                .put("distinctRawAudioIds",rawAudioIds.size()).put("eligibleIdsMissing",missing.size())
                .put("packagedAudioIds",finalIds.size()).put("datedPackagedIds",dated)
                .put("expandedSidebarTitlesMatched",expandedMatches).put("months",monthReport)
                .put("issues",issues).put("status",issues.length()==0?"snapshot-verified":"partial");
    }
}
