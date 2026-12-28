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
    private long blockedUntil;
    private Path outputPath;
    private final JSONArray nigunDateExamples=new JSONArray();
    private final JSONObject recentBotMonths=new JSONObject();
    private String activeBotMonth="";
    private boolean activeBotMonthStartsToday;

    public static void main(String[] args) throws Exception {
        if(args.length!=1 && !(args.length==2 && "--weekly".equals(args[1])))throw new IllegalArgumentException("Output JSON path [--weekly] required");
        TimeZone.setDefault(TimeZone.getTimeZone(ZONE));
        RefreshHistoricalCatalog task=new RefreshHistoricalCatalog();
        if(args.length==2)task.weekly(Path.of(args[0]));else task.run(Path.of(args[0]));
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
    /** Stage each source independently: failed scans cannot replace the last
     * verified rows or falsely renew their coverage timestamps. */
    private void weekly(Path output) throws Exception {
        JSONObject prior=new JSONObject(new String(Files.readAllBytes(output),StandardCharsets.UTF_8));
        long original=prior.getLong("checkedAt"),now=System.currentTimeMillis();
        Map<String,Song> retained=new LinkedHashMap<>();
        BuildHistoricalArchive.BotHistory history=new BuildHistoricalArchive.BotHistory(output,
                output.resolveSibling("verified-live.json.gz"));
        JSONObject audio=BuildHistoricalArchive.readFacts(output.resolveSibling("shirbot-measurements.json.gz"));
        JSONArray oldRows=prior.getJSONArray("items");
        for(int i=0;i<oldRows.length();i++) {
            Song s=Song.fromJson(oldRows.getJSONObject(i));
            history.restore(s);
            if(!CatalogAnalysis.publicSource(s.source)||s.id.isEmpty())throw new IllegalArgumentException("Invalid public identity");
            if(!CatalogRecordPolicy.excluded(s))retained.put(s.source+"\u0000"+s.id,s);
        }
        Map<String,JSONObject> periods=new LinkedHashMap<>();
        JSONArray oldPeriods=prior.getJSONArray("coverage");
        for(int i=0;i<oldPeriods.length();i++) {
            JSONObject c=oldPeriods.getJSONObject(i);
            if(!c.has("checkedAt"))c.put("checkedAt",original);
            periods.put(periodKey(c),c);
        }
        Set<String> complete=new java.util.LinkedHashSet<>();
        JSONArray oldFull=prior.getJSONArray("fullCatalog");
        JSONObject completeAt=prior.optJSONObject("fullCatalogCheckedAt");
        if(completeAt==null)completeAt=new JSONObject();
        for(int i=0;i<oldFull.length();i++) {
            String source=oldFull.getString(i);complete.add(source);
            if(!completeAt.has(source))completeAt.put(source,original);
        }
        JSONObject fresh=prior.optJSONObject("weeklySourceCheckedAt");
        if(fresh==null)fresh=new JSONObject();
        JSONObject report=new JSONObject();int successes=0,totalRequests=0;
        JSONObject botDays=prior.optJSONObject("botDailyArchive");
        if(botDays==null)botDays=new JSONObject();
        JSONObject previousAudit=prior.optJSONObject("weeklyAudit");
        String only=System.getenv().getOrDefault("CATALOG_REFRESH_ONLY","");
        if(!only.isEmpty()&&!Set.of("bot","nigun","shmil","news").contains(only))throw new IllegalArgumentException("Unsupported targeted refresh");
        JSONObject externalPauses=new JSONObject(System.getenv().getOrDefault("CATALOG_PROVIDER_PAUSES","{}"));
        // Daily incremental scans, with a global audit each Wednesday or
        // whenever a source's last complete scan is older than seven days.
        long sevenDays=7L*24*60*60*1000;
        for(String source:new String[]{"bot","shmil","nigun","news"}) {
            String recover=System.getenv().getOrDefault("CATALOG_RECOVER_SOURCES","");
            if(!only.isEmpty()&&!only.equals(source)||!recover.isEmpty()&&!java.util.Arrays.asList(recover.split(",")).contains(source)){
                JSONObject oldAudit=previousAudit==null?null:previousAudit.optJSONObject(source);
                if(oldAudit==null)oldAudit=new JSONObject().put("status","retained");
                report.put(source,oldAudit);continue;
            }
            RefreshHistoricalCatalog staged=new RefreshHistoricalCatalog();
            staged.outputPath=Files.createTempFile(output.toAbsolutePath().getParent(),"weekly-stage-",".json");
            staged.checked=now;
            JSONObject result=new JSONObject();
            long retryAt=externalPauses.optLong(source);
            JSONObject earlier=previousAudit==null?null:previousAudit.optJSONObject(source);
            if(earlier!=null)retryAt=Math.max(retryAt,earlier.optLong("retryAt"));
            if("nigun".equals(source)){
                retryAt=Math.max(retryAt,prior.optJSONObject("recentMediaRetryAt")==null?0:
                        prior.optJSONObject("recentMediaRetryAt").optLong(source));
                if(earlier!=null&&"verified".equals(earlier.optString("status"))&&
                        earlier.optLong("checkedAt")==fresh.optLong(source)&&
                        earlier.optLong("checkedAt")>0&&scanDay(earlier.optLong("checkedAt")).equals(scanDay(now))){
                    report.put(source,new JSONObject(earlier.toString()).put("requests",0).put("reused",true));
                    Files.deleteIfExists(staged.outputPath);continue;
                }
            }
            if(retryAt>now){
                report.put(source,result.put("status","provider-cooldown").put("retryAt",retryAt).put("requests",0));
                Files.deleteIfExists(staged.outputPath);
                continue;
            }
            int added=0;
            boolean fullAudit=LocalDate.now(ZONE).getDayOfWeek()==java.time.DayOfWeek.WEDNESDAY ||
                    now-completeAt.optLong(source,0)>=sevenDays;
            try {
                switch(source) {
                    case "bot":staged.bot(result,!fullAudit);break;
                    case "shmil":staged.shmil(result);break;
                    case "nigun":
                        // Daily refresh consumes the delta only. Full inventory belongs
                        // to the explicit historical scan, never an automatic retry.
                        fullAudit=false;
                        long cursor=fresh.optLong(source);
                        if(earlier!=null && earlier.has("completedThrough") && !"verified".equals(earlier.optString("status"))){
                            LocalDate through=LocalDate.parse(earlier.getString("completedThrough"));
                            if(through.isBefore(scanDay(now)))cursor=Math.max(cursor,through.atStartOfDay(ZONE).toInstant().toEpochMilli());
                        }
                        staged.nigunRecent(result,cursor);
                        break;
                    case "news":
                        JSONObject cache=prior.optJSONObject("newsArticleChecks");
                        if(cache==null){cache=new JSONObject();prior.put("newsArticleChecks",cache);}
                        staged.newsWeekly(result,fresh.optLong(source),cache);
                        if(recentComplete(result)){
                            // Older feed imports saved rows but omitted their date coverage.
                            // Repair that gap via verified monthly pagination, once per month.
                            staged.completeNewsDays(fresh.optLong(source),periods.values(),result);
                        }
                        break;
                    default:throw new IllegalStateException(source);
                }
                if(staged.songs.isEmpty()&&!("news".equals(source)&&result.optInt("reusedArticles")>0&&recentComplete(result)))throw new java.io.IOException("Empty weekly observation");
                for(Song song:staged.songs.values())
                    if(!source.equals(song.source))throw new java.io.IOException("Unexpected source identity");
                if("bot".equals(source)&&recentComplete(result)&&!staged.activeBotMonth.isEmpty()){
                    int arrivals=applyBotDailyArrival(botDays,staged,retained.values(),now);
                    result.put("dailyArchiveArrivals",arrivals);
                }
                for(Song song:staged.songs.values()) {
                    String key=source+"\u0000"+song.id;
                    if(!retained.containsKey(key))added++;
                    Song previous=retained.get(key);
                    if("bot".equals(source))CatalogRecordPolicy.normalize(song);
                    // Do not replace a stable archive identity with a transient search revision.
                    if(previous!=null&&!song.botRevision.isEmpty()&&previous.botRevision.isEmpty()
                            &&previous.recordingKey().equals(song.recordingKey()))continue;
                    retained.put(key,mergeObservation(previous,song));
                }
                for(int i=0;i<staged.coverage.length();i++) {
                    JSONObject c=staged.coverage.getJSONObject(i).put("checkedAt",now);
                    periods.put(periodKey(c),c);
                }
                for(int i=0;i<staged.full.length();i++) {
                    String name=staged.full.getString(i);complete.add(name);completeAt.put(name,now);
                }
                boolean completeRecent=recentComplete(result);
                if(completeRecent){fresh.put(source,now);successes++;result.put("checkedAt",now);}
                result.put("status",completeRecent?"verified":"partial").put("rowsObserved",staged.songs.size()).put("newRows",added).put("attemptedAt",now).put("mode",fullAudit?"wide":"recent");
            } catch(Exception failure) {
                result.put("status","retained").put("error",failure.getClass().getSimpleName()+": "+String.valueOf(failure.getMessage()));
            } finally {Files.deleteIfExists(staged.outputPath);}
            totalRequests+=staged.requests;
            if(staged.blockedUntil>now)result.put("retryAt",staged.blockedUntil);
            if("nigun".equals(source)&&!result.has("completedThrough")&&earlier!=null&&earlier.has("completedThrough"))
                result.put("completedThrough",earlier.getString("completedThrough"));
            result.put("requests",staged.requests);report.put(source,result);
            System.out.println("WEEKLY_SOURCE "+source+" "+result);
        }
        // Persist a failed-source audit and its cooldown too, without renewing any coverage.
        if(successes==0)System.out.println("No verified source refresh; retaining all previous rows and coverage");
        JSONArray items=new JSONArray();
        for(Song s:retained.values())if(!CatalogRecordPolicy.excluded(s)){
            history.restore(s);
            if(!s.botIdentity.isEmpty())BuildHistoricalArchive.applyBotMeasurement(s,audio.optJSONObject(s.botIdentity));
            CatalogRecordPolicy.normalize(s);
            items.put(s.toJson());
        }
        prior.put("items",items).put("coverage",new JSONArray(periods.values()))
            .put("fullCatalog",new JSONArray(complete)).put("fullCatalogCheckedAt",completeAt)
            .put("botDailyArchive",botDays).put("weeklyCheckedAt",now).put("weeklySourceCheckedAt",fresh).put("weeklyAudit",report).put("weeklyRequests",totalRequests);
        Path temp=Files.createTempFile(output.toAbsolutePath().getParent(),"weekly-",".json");
        try {
            Files.write(temp,prior.toString().getBytes(StandardCharsets.UTF_8));
            Files.move(temp,output,StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);
        } finally {Files.deleteIfExists(temp);}
        System.out.println("WEEKLY_CATALOG successfulSources="+successes+" rows="+items.length()+" requests="+totalRequests);
    }
    static LocalDate scanDay(long checkedAt,boolean nightly){
        java.time.ZonedDateTime local=Instant.ofEpochMilli(checkedAt).atZone(ZONE);
        return nightly && local.getHour()<7 ? local.toLocalDate().minusDays(1) : local.toLocalDate();
    }
    private static LocalDate scanDay(long checkedAt){
        return scanDay(checkedAt,"true".equals(System.getenv("NIGHTLY_CATALOG")));
    }
    private static int applyBotDailyArrival(JSONObject days,RefreshHistoricalCatalog scan,
                                             java.util.Collection<Song> retained,long checkedAt) throws Exception {
        LocalDate today=scanDay(checkedAt);
        String yesterday=today.minusDays(1).toString();
        JSONObject previousDay=days.optJSONObject(yesterday);
        int count=0;
        if(previousDay!=null&&!scan.activeBotMonth.isEmpty()) {
            JSONObject previousMonths=previousDay.getJSONObject("months");
            JSONArray before=previousMonths.optJSONArray(scan.activeBotMonth);
            JSONArray after=scan.recentBotMonths.getJSONArray(scan.activeBotMonth);
            Set<String> known=new HashSet<>();
            for(Song old:retained) {
                if("bot".equals(old.source)&&(!old.archiveMonthId.isEmpty()||old.canonicalDateRank()>0))known.add(old.botKey());
            }
            Set<String> arrivals=newBotDriveIds(before,after,known,scan.activeBotMonthStartsToday);
            for(Song song:scan.songs.values()) {
                if(scan.activeBotMonth.equals(song.archiveMonthId)&&arrivals.contains(song.botKey())&&song.canonicalDateRank()==0) {
                    song.date=today.atStartOfDay(ZONE).toInstant().toEpochMilli();
                    song.dateEnd=0;
                    song.dateKind=Song.ARCHIVE_ARRIVAL;
                    song.firstSeenAt=checkedAt;
                    song.observedNew=true;
                }
            }
            count=arrivals.size();
        }
        days.put(today.toString(),new JSONObject().put("checkedAt",checkedAt).put("months",scan.recentBotMonths));
        for(java.util.Iterator<String> dates=days.keys();dates.hasNext();) {
            String day=dates.next();
            if(!day.equals(yesterday)&&!day.equals(today.toString()))dates.remove();
        }
        return count;
    }

    static Set<String> newBotDriveIds(JSONArray before,JSONArray after,Set<String> known,boolean monthStartsToday) {
        Set<String> arrivals=new HashSet<>();
        if(before==null&&!monthStartsToday)return arrivals;
        for(int i=0;i<after.length();i++)arrivals.add(after.optString(i));
        if(before!=null)for(int i=0;i<before.length();i++)arrivals.remove(before.optString(i));
        arrivals.removeAll(known);
        arrivals.remove("");
        return arrivals;
    }

    static String periodKey(JSONObject c) {
        return c.optString("source")+":"+c.optLong("from")+":"+c.optLong("to");
    }
    static Song mergeObservation(Song old,Song fresh) {
        if(old==null)return fresh;
        fresh.preferMeasuredDuration(old);
        fresh.restoreBotDetails(old);
        boolean same=old.source.equals(fresh.source)&&old.id.equals(fresh.id)&&old.url.equals(fresh.url)&&old.revision.equals(fresh.revision);
        if(same&&fresh.date<=0&&old.date>0) {
            fresh.date=old.date;fresh.dateEnd=old.dateEnd;fresh.dateKind=old.dateKind;
            fresh.archiveMonthId=old.archiveMonthId;fresh.archiveMonthLabel=old.archiveMonthLabel;
        }
        if(fresh.title.isEmpty())fresh.title=old.title;
        if(fresh.artist.isEmpty())fresh.artist=old.artist;
        if(fresh.album.isEmpty())fresh.album=old.album;
        if(fresh.fileName.isEmpty())fresh.fileName=old.fileName;
        if(same&&
           (fresh.size==0||old.size==0||fresh.size==old.size)&&
           (fresh.observedMd5.isEmpty()||old.observedMd5.isEmpty()||fresh.observedMd5.equals(old.observedMd5))) {
            if(fresh.size<=0){fresh.size=old.size;fresh.sizeCheckedAt=old.sizeCheckedAt;}
            if(fresh.sizeEstimate<=0)fresh.sizeEstimate=old.sizeEstimate;
            if(fresh.durationMs<=0){fresh.durationMs=old.durationMs;fresh.durationCheckedAt=old.durationCheckedAt;}
            if(fresh.md5.isEmpty())fresh.md5=old.md5;
            if(fresh.observedMd5.isEmpty())fresh.observedMd5=old.observedMd5;
            if(fresh.fileInfoMethod.isEmpty())fresh.fileInfoMethod=old.fileInfoMethod;
            if(fresh.bitrateKbps<=0)fresh.bitrateKbps=old.bitrateKbps;
            if(fresh.sampleRateHz<=0)fresh.sampleRateHz=old.sampleRateHz;
            if(fresh.channels<=0)fresh.channels=old.channels;
            if(fresh.codec.isEmpty())fresh.codec=old.codec;
            fresh.retainEvidence(old.fileEvidence);
        }
        fresh.retainArchiveArrival(old);
        if(same)fresh.retainDriveDate(old);
        fresh.catalogAnalysis=null;return fresh;
    }
    static boolean recentComplete(JSONObject result){return result.optBoolean("recentComplete",true);}
    static String newsArticle(JSONObject entry) throws Exception {
        JSONArray links=entry.getJSONArray("link");
        for(int i=0;i<links.length();i++){
            JSONObject link=links.getJSONObject(i);
            if(!"alternate".equals(link.optString("rel")))continue;
            URI url=publicUri(link.getString("href"));
            if("newsmusic.blogspot.com".equals(url.getHost())&&url.getPath().endsWith(".html"))return url.toString();
        }
        throw new java.io.IOException("No verified NewsMusic article URL");
    }
    static List<Song> articleSongs(String html,String url,JSONObject entry) throws Exception {
        Document page=Jsoup.parse(html,url);
        Element body=page.selectFirst(".post-body, [itemprop=articleBody], article");
        if(body==null)throw new java.io.IOException("Missing article body");
        String title=entry.getJSONObject("title").getString("$t");
        String stamp=entry.getJSONObject("published").getString("$t");
        if(title.isEmpty()||SourceRepository.parseDate(stamp)<=0)throw new java.io.IOException("Invalid article metadata");
        Element post=new Element("div").addClass("post-outer");
        post.appendElement("h3").addClass("post-title").text(title);
        post.appendElement("time").attr("datetime",stamp);
        post.appendChild(body.clone());
        return SourceRepository.parseNews(post.outerHtml(),url);
    }
    private void newsDelta(JSONObject result,long previous,JSONObject cache) throws Exception {
        long cutoff=previous>0?previous-86400000L:checked-7L*86400000;
        boolean covered=false;
        int requested=0,reused=0,start=1;
        Set<String> seen=new HashSet<>();
        result.put("recentComplete",false).put("mode","feed");
        pages: while(true){
            String suffix=start==1?"":"&start-index="+start;
            JSONObject feed=new JSONObject(get(NEWS+"feeds/posts/default?alt=json&max-results=100"+suffix)).getJSONObject("feed");
            JSONArray entries=feed.getJSONArray("entry");
            if(entries.length()==0)throw new java.io.IOException("Empty NewsMusic feed");
            for(int i=0;i<entries.length();i++){
                JSONObject entry=entries.getJSONObject(i);
                long stamp=SourceRepository.parseDate(entry.getJSONObject("published").getString("$t"));
                long updated=SourceRepository.parseDate(entry.getJSONObject("updated").getString("$t"));
                if(stamp<=0||updated<=0)throw new java.io.IOException("Undated news entry");
                // Confirm the newest actual article even on a quiet day.
                if(Math.max(stamp,updated)<cutoff&&!seen.isEmpty()){covered=true;break pages;}
                String url=newsArticle(entry),revision=entry.getJSONObject("updated").getString("$t");
                if(!seen.add(url))throw new java.io.IOException("Repeated news page");
                if(revision.equals(cache.optString(url))){reused++;continue;}
                if(requested>=12)break pages;
                requested++;
                List<Song> parsed=articleSongs(get(url),url,entry);
                if(parsed.isEmpty())throw new java.io.IOException("No verified media in current article");
                for(Song item:parsed)add(item);
                cache.put(url,revision);
            }
            start+=entries.length();
            JSONObject total=feed.optJSONObject("openSearch$totalResults");
            if(total!=null&&total.optInt("$t",-1)==start-1){covered=true;break;}
        }
        result.put("articleRequests",requested).put("reusedArticles",reused)
              .put("recentComplete",covered&&(reused>0||!songs.isEmpty()));
    }
    static long newsClosedStart(long previous){
        if(previous<=0)return 0;
        // The feed overlaps 24 hours. Only certify whole Israel days inside it.
        long cutoff=previous-86400000L;
        LocalDate day=Instant.ofEpochMilli(cutoff).atZone(ZONE).toLocalDate();
        long start=day.atStartOfDay(ZONE).toInstant().toEpochMilli();
        return start==cutoff?start:day.plusDays(1).atStartOfDay(ZONE).toInstant().toEpochMilli();
    }
    private void completeNewsDays(long previous,java.util.Collection<JSONObject> periods,JSONObject result)throws Exception{
        long start=newsClosedStart(previous);
        long today=Instant.ofEpochMilli(checked).atZone(ZONE).toLocalDate().atStartOfDay(ZONE).toInstant().toEpochMilli();
        if(start<=0||start>today||!result.has("articleRequests"))return;
        cover("news",start,today-1);
        LocalDate last=Instant.ofEpochMilli(start).atZone(ZONE).toLocalDate().minusDays(1);
        YearMonth month=YearMonth.from(last);
        long first=month.atDay(1).atStartOfDay(ZONE).toInstant().toEpochMilli();
        long next=first;
        java.util.List<JSONObject> sorted=new java.util.ArrayList<>(periods);
        sorted.sort(java.util.Comparator.comparingLong(row->row.optLong("from")));
        for(JSONObject period:sorted)if("news".equals(period.optString("source"))
                &&period.optLong("from")<=next)next=Math.max(next,period.optLong("to")+1);
        // Do not let an unavailable archive discard the successfully verified feed.
        if(next<start){
            try{
                Set<String> audio=new HashSet<>();
                Map<String,Song> live=new java.util.LinkedHashMap<>(songs);
                JSONObject audit;
                try{ audit=scanNewsMonth(month,audio); }
                finally{ songs.putAll(live); }
                if(!audio.isEmpty()&&audit.optBoolean("terminal")){
                    cover("news",first,start-1);
                    result.put("reconciledMonth",month.toString());
                }
            }catch(Exception failure){result.put("archiveRepair",failure.getClass().getSimpleName());}
        }
    }
    private void newsWeekly(JSONObject result,long previous,JSONObject cache) throws Exception {
        try{
            newsDelta(result,previous,cache);
            return;
        }catch(Exception unavailable){
            result.put("feedFailure",String.valueOf(unavailable.getMessage()));
            if(!songs.isEmpty()||blockedUntil>System.currentTimeMillis())return;
        }
        YearMonth latest=YearMonth.now(ZONE);
        Set<String> seen=new HashSet<>();
        JSONArray verified=new JSONArray(),failures=new JSONArray();
        // Keep identities parsed from valid pages if a later page is blocked.
        // Incomplete pagination must never renew source coverage.
        int months=previous<=0?3:Math.max(1,Math.min(3,1+(int)java.time.temporal.ChronoUnit.MONTHS.between(
                YearMonth.from(Instant.ofEpochMilli(previous).atZone(ZONE).minusDays(1)),latest)));
        for(int i=0;i<months;i++){
            YearMonth month=latest.minusMonths(i);
            try{verified.put(scanNewsMonth(month,seen));}
            catch(Exception failure){
                failures.put(new JSONObject().put("month",month.toString()).put("error",String.valueOf(failure.getMessage())));
                break;
            }
        }
        if(verified.length()>=2)closedMonth("news",latest.minusMonths(1));
        result.put("verifiedMonths",verified).put("monthFailures",failures)
                .put("observedAudio",seen.size()).put("recentComplete",verified.length()==months);
        if(songs.isEmpty())throw new java.io.IOException("No independently observed public News audio identities");
    }
    private void checkpoint() throws Exception {
        Path output=outputPath;
        JSONArray rows=new JSONArray();
        for(Song song:songs.values())if(!CatalogRecordPolicy.excluded(song)){CatalogRecordPolicy.normalize(song);rows.put(song.toJson());}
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
        if("news".equals(source) && audit.optJSONObject(source)!=null) {
            JSONArray saved=audit.getJSONObject(source).optJSONArray("verifiedMonths");
            if(saved!=null)result.put("verifiedMonths",saved);
        }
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
            throw new IllegalArgumentException("Invalid metadata origin: "+uri.getScheme()+"://"+uri.getHost());
        return uri;
    }
    static List<Song> latestNewsArticle() throws Exception {
        RefreshHistoricalCatalog client=new RefreshHistoricalCatalog();
        JSONObject entry=new JSONObject(client.get(NEWS+"feeds/posts/default?alt=json&max-results=10"))
                .getJSONObject("feed").getJSONArray("entry").getJSONObject(0);
        String url=newsArticle(entry);
        return articleSongs(client.get(url),url,entry);
    }
    private String get(String address) throws Exception {
        if(blockedUntil>System.currentTimeMillis())throw new java.io.IOException("Provider cooldown active");
        URI uri=publicUri(address);
        Set<URI> redirects=new HashSet<>();
        for(int hop=0;hop<=5;hop++) {
            if(!redirects.add(uri))throw new java.io.IOException("Metadata redirect loop");
            Thread.sleep(1000);
            requests++;
            HttpURLConnection conn=(HttpURLConnection)uri.toURL().openConnection();
            conn.setConnectTimeout(12000);conn.setReadTimeout(25000);
            conn.setInstanceFollowRedirects(false);
            if(!uri.getHost().equals("newsmusic.blogspot.com")||!uri.getPath().endsWith(".html"))
                conn.setRequestProperty("User-Agent",(uri.getHost().equals("music.newsupdates.click")||uri.getHost().equals("newsmusic.blogspot.com"))?
                    "Mozilla/5.0 (Linux; Android) AppleWebKit/537.36 MusicUpdater/1.0":"MusicUpdater-Catalog/1.0 (public metadata verification)");
            conn.setRequestProperty("Accept","application/json,text/html;q=0.9");
            try {
                int status=conn.getResponseCode();
                if(status==301||status==302||status==303||status==307||status==308) {
                    String location=conn.getHeaderField("Location");
                    if(location==null || location.isEmpty())throw new java.io.IOException("Redirect without location");
                    URI target;
                    try{target=publicUri(uri.resolve(location).toString());}
                    catch(IllegalArgumentException blocked){blockedUntil=Math.max(blockedUntil,System.currentTimeMillis()+3600000L);throw new java.io.IOException(blocked.getMessage(),blocked);}
                    if(!uri.getHost().equals(target.getHost())){blockedUntil=Math.max(blockedUntil,System.currentTimeMillis()+3600000L);throw new java.io.IOException("Unexpected cross-site metadata redirect to "+target.getHost());}
                    uri=target;
                    continue;
                }
                if(status!=200){
                    String retry=conn.getHeaderField("Retry-After");
                    if(status==429||status==403||status==503||retry!=null){
                        long now=System.currentTimeMillis();
                        blockedUntil=Math.max(blockedUntil,now+3600000L);
                        if(retry!=null)try{
                            blockedUntil=Math.max(blockedUntil,now+Math.max(0,Long.parseLong(retry))*1000L);
                        }catch(NumberFormatException ignored){
                            try{blockedUntil=Math.max(blockedUntil,java.time.ZonedDateTime.parse(retry,java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli());}catch(Exception bad){}
                        }
                    }
                    throw new java.io.IOException("HTTP "+status+" "+uri.getHost());
                }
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
        if(song==null || song.id.isEmpty()||CatalogRecordPolicy.excluded(song))return;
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

    private void bot(JSONObject result) throws Exception {bot(result,false);}
    private void bot(JSONObject result,boolean recentOnly) throws Exception {
        List<BotArchive.Month> months=new ArrayList<>(BotArchive.parseIndex(get(BOT+"archive/"),RefreshHistoricalCatalog::bounds));
        result.put("advertisedMonths",months.size());
        months.sort((a,b)->Long.compare(b.start,a.start));
        Set<String> recentMonths=new HashSet<>();
        for(int i=0;i<Math.min(2,months.size());i++)recentMonths.add(months.get(i).id);
        if(recentOnly) {
            if(months.size()>2)months=new ArrayList<>(months.subList(0,2));
        }
        result.put("requestedMonths",months.size());
        Map<String,Song> dated=new HashMap<>();
        JSONArray completed=new JSONArray();
        List<String> failures=new ArrayList<>();
        for(BotArchive.Month month:months) {
            try {
                List<Song> entries=BotArchive.parseSongs(get(month.url),month);
                for(Song song:entries){add(song);dated.putIfAbsent(song.botKey(),song);}
                if(recentMonths.contains(month.id)) {
                    Set<String> members=new java.util.TreeSet<>();
                    for(Song song:entries)members.add(song.botKey());
                    recentBotMonths.put(month.id,new JSONArray(members));
                    long target=scanDay(checked).atStartOfDay(ZONE).toInstant().toEpochMilli();
                    if(month.start<=target&&target<=month.end) {
                        activeBotMonth=month.id;
                        activeBotMonthStartsToday=Instant.ofEpochMilli(month.start).atZone(ZONE).toLocalDate()
                                .equals(scanDay(checked));
                    }
                }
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
        if(all.getJSONObject(0).optString("driveId").isEmpty()){
            JSONObject index=new JSONObject(get(BOT+"assets/data/search-index.json"));
            all=SourceRepository.indexedFeed(index,all);
            recent=SourceRepository.indexedFeed(index,recent);
            if(all.length()==0||recent.length()==0)throw new java.io.IOException("ShirBot index mismatch");
        }
        Set<String> ids=new HashSet<>(), undated=new HashSet<>(), fields=new HashSet<>();
        for(JSONArray feed:new JSONArray[]{all,recent}) {
            for(int i=0;i<feed.length();i++) {
                JSONObject item=feed.optJSONObject(i);
                if(item==null)throw new java.io.IOException("Invalid feed row");
                for(java.util.Iterator<String> k=item.keys();k.hasNext();)fields.add(k.next());
                Song song=SourceRepository.botSong(item);
                if(song==null)continue;
                if(!song.botRevision.isEmpty()&&songs.containsKey(song.id)){
                    ids.add(songs.get(song.id).botKey());
                    continue;
                }
                ids.add(song.botKey());
                Song date=dated.get(song.botKey());
                if(date!=null) {
                    // Stable file identity, not fuzzy title matching, establishes a month.
                    if(song.date<=0){song.date=date.date;song.dateEnd=date.dateEnd;song.dateKind=date.dateKind;}
                    song.archiveMonthId=date.archiveMonthId;song.archiveMonthLabel=date.archiveMonthLabel;song.album="";
                }else if(feed==recent){
                    if(!BotArchive.attachFeedMonth(song,item,RefreshHistoricalCatalog::bounds))
                        throw new java.io.IOException("Invalid month in recent ShirBot feed");
                }
                if(song.date==0)undated.add(song.botKey());
                add(song);
            }
        }
        undated.removeAll(dated.keySet());
        result.put("feedAudioDriveIds",ids.size()).put("feedWithoutKnownMonth",undated.size()).put("feedFields",new java.util.TreeSet<>(fields));
        // The global feed has names even when the older archive months were
        // not rechecked. Retain the older full-coverage timestamp on daily runs.
        if(!recentOnly&&failures.isEmpty()&&completed.length()==months.size())markFull("bot");
        if(!failures.isEmpty()||completed.length()!=months.size()){
            // Valid source-feed records survive a failed monthly page, but
            // the incomplete archive must not renew complete coverage.
            result.put("recentComplete",false);
        }
    }

    private List<Song> scanNigun(String filter) throws Exception {return scanNigun(filter,null);}
    private List<Song> scanNigun(String filter,YearMonth expectedMonth) throws Exception {
        return scanNigun(filter,expectedMonth,null,null);
    }
    private List<Song> scanNigun(String filter,YearMonth expectedMonth,LocalDate start,LocalDate end) throws Exception {
        List<Song> output=new ArrayList<>();
        Set<String> ids=new HashSet<>();
        int offset=0;
        for(int page=0;page<MAX_PAGES;page++) {
            if(start!=null&&page>0&&page%12==0){
                if(System.currentTimeMillis()-checked>600000L)throw new java.io.IOException("Provider time budget reached");
                Thread.sleep(5000); // Keep the validated offset across the pause.
            }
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
            // Validate the entire page before retaining any of its rows. A later
            // page failing must not discard earlier independently validated pages.
            if(start!=null)for(Song song:parsed){
                LocalDate date=Instant.ofEpochMilli(song.date).atZone(ZONE).toLocalDate();
                if(song.date<=0||date.isBefore(start)||date.isAfter(end))
                    throw new java.io.IOException("Unverified date in delta page "+offset);
            }
            if(expectedMonth!=null)for(Song song:parsed)
                if(!nigunDateInMonth(song,expectedMonth))throw new java.io.IOException("Invalid dated daily observation at offset "+offset);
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
    static boolean nigunDateInMonth(Song song,YearMonth month){
        return song.date>0&&YearMonth.from(Instant.ofEpochMilli(song.date).atZone(ZONE)).equals(month);
    }
    static LocalDate deltaStart(LocalDate day,long previous){
        if(previous<=0)return day.minusDays(6);
        LocalDate last=Instant.ofEpochMilli(previous).atZone(ZONE).toLocalDate();
        return last.isAfter(day)?day:last.minusDays(1);
    }
    private void nigunRecent(JSONObject result,long previous) throws Exception {
        LocalDate target=scanDay(checked),start=deltaStart(target,previous);
        LocalDate end=target.isAfter(start.plusDays(6))?start.plusDays(6):target;
        JSONArray failures=new JSONArray();
        result.put("from",start.toString()).put("to",end.toString()).put("monthFailures",failures)
              .put("recentComplete",false);
        try{
            List<Song> rows=scanNigun("&from="+start+"&to="+end,null,start,end);
            // Do not interpret an empty response as proof of a successful scan.
            if(rows.isEmpty())throw new java.io.IOException("Empty recent audio feed");
            LocalDate closed=end.isBefore(LocalDate.now(ZONE))?end:end.minusDays(1);
            if(!closed.isBefore(start))cover("nigun",CoreRules.startOfDay(start.toString(),ZONE),
                    CoreRules.endOfDay(closed.toString(),ZONE));
            result.put("recentComplete",end.equals(target)).put("deltaRows",rows.size())
                    .put("completedThrough",end.toString());
        }catch(Exception failure){
            failures.put(new JSONObject().put("error",String.valueOf(failure.getMessage())));
            if(songs.isEmpty())throw failure;
        }
    }
    private void nigun(JSONObject result) throws Exception {nigun(result,false);}
    private void nigun(JSONObject result,boolean recentOnly) throws Exception {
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
        YearMonth first=recentOnly&&latest.minusMonths(1).isAfter(oldest)?latest.minusMonths(1):oldest;
        for(YearMonth month=first;!month.isAfter(latest);month=month.plusMonths(1)) {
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
        if(mismatches.length()>0||verified.length()!=java.time.temporal.ChronoUnit.MONTHS.between(first,latest)+1)
            throw new java.io.IOException("Month verification incomplete");
    }

    private Map<YearMonth,Set<String>> priorNews() throws Exception {
        Map<YearMonth,Set<String>> expected=new java.util.TreeMap<>();
        Path raw=Files.createTempFile("news-reference-",".db");
        try {
            try(InputStream in=new java.util.zip.GZIPInputStream(Files.newInputStream(outputPath.resolveSibling("history-index-20261203.db.gz")))) {
                Files.copy(in,raw,StandardCopyOption.REPLACE_EXISTING);
            }
            Class.forName("org.sqlite.JDBC");
            try(java.sql.Connection db=java.sql.DriverManager.getConnection("jdbc:sqlite:"+raw.toAbsolutePath());
                java.sql.Statement statement=db.createStatement();
                java.sql.ResultSet rows=statement.executeQuery("SELECT payload FROM records WHERE source='news'")) {
                while(rows.next())for(Song song:SourceRepository.parseNews(rows.getString(1),NEWS)) {
                    if(song.date>0)expected.computeIfAbsent(YearMonth.from(Instant.ofEpochMilli(song.date).atZone(ZONE)),k->new HashSet<>()).add(song.id);
                    // Retain the original historical observation, even if a post
                    // has since been removed from the public website.
                    if(!songs.containsKey(song.id))add(song);
                }
            }
        } finally {Files.deleteIfExists(raw);}
        return expected;
    }

    private static String olderNewsPage(Document page) throws Exception {
        for(Element link:page.select("a.blog-pager-older-link[href], a[rel=next]")) {
            String candidate=link.absUrl("href");
            if(candidate.isEmpty())continue;
            return publicUri(candidate).toString();
        }
        return "";
    }

    private static String newsDateText(Element post) {
        Element stamp=post.selectFirst("[itemprop=datePublished], time[datetime], .published[title]");
        return stamp==null?"":stamp.hasAttr("datetime")?stamp.attr("datetime")
                :stamp.hasAttr("title")?stamp.attr("title"):stamp.attr("content");
    }
    private static LocalDate blogDay(String stamp) throws Exception {
        try{return java.time.OffsetDateTime.parse(stamp).toLocalDate();}
        catch(java.time.format.DateTimeParseException ignored) {
            long date=SourceRepository.parseDate(stamp);
            if(date<=0)throw new java.io.IOException("Blog post without publication date");
            return Instant.ofEpochMilli(date).atZone(java.time.ZoneId.of("America/Los_Angeles")).toLocalDate();
        }
    }

    private JSONObject scanNewsMonth(YearMonth month,Set<String> seenAudio) throws Exception {
        // The site's own public monthly archive supplies the entry point;
        // use its older-page links and stop only at the date boundary.
        String next=NEWS+month.toString().replace('-','/')+"/";
        Set<String> pages=new HashSet<>(), postsSeen=new HashSet<>(), audio=new HashSet<>();
        LocalDate start=month.atDay(1);
        boolean terminal=false;
        for(int pageNumber=0;!next.isEmpty();pageNumber++) {
            if(pageNumber>=80 || !pages.add(next))throw new java.io.IOException("Repeated or excessive monthly pagination "+month);
            String body=get(next);
            Document page=Jsoup.parse(body,responseUrl);
            List<Element> posts=page.select(".post-outer");
            if(posts.isEmpty())posts=page.select(".post");
            if(posts.isEmpty() && page.select(".blog-posts, #Blog1").isEmpty())
                throw new java.io.IOException("Missing public blog content");
            boolean older=false;int novel=0;
            for(Element post:posts) {
                Element title=post.selectFirst(".post-title, h3.entry-title, h2.entry-title");
                if(title==null)continue;
                String dateText=newsDateText(post);
                LocalDate day=blogDay(dateText);
                if(day.isBefore(start))older=true;
                Element anchor=title.selectFirst("a[href]");
                String identity=anchor==null?title.text()+"\u0000"+dateText:anchor.absUrl("href");
                if(postsSeen.add(identity))novel++;
            }
            for(Song song:SourceRepository.parseNews(body,responseUrl)) {
                add(song);seenAudio.add(song.id);
                if(song.date>0 && YearMonth.from(Instant.ofEpochMilli(song.date).atZone(ZONE)).equals(month))audio.add(song.id);
            }
            if(older){terminal=true;break;}
            String nextPage=olderNewsPage(page);
            if(nextPage.isEmpty()){terminal=true;break;}
            if(novel==0 && pageNumber>0)throw new java.io.IOException("Monthly pager did not advance "+month);
            // A next-page upper bound strictly before the requested month
            // proves the month has been exhausted without fetching an older one.
            String bound=SourceRepository.queryValue(nextPage,"updated-max");
            if(!bound.isEmpty()) {
                try {if(blogDay(bound).isBefore(start)){terminal=true;break;}}
                catch(Exception ignored) { /* Follow the advertised page instead. */ }
            }
            next=nextPage;
        }
        if(!terminal)throw new java.io.IOException("No terminal date boundary "+month);
        return new JSONObject().put("month",month.toString()).put("items",audio.size())
                .put("pages",pages.size()).put("terminal",true).put("ids",new JSONArray(audio));
    }

    private void news(JSONObject result) throws Exception {
        Map<YearMonth,Set<String>> expected=priorNews();
        if(expected.isEmpty())throw new java.io.IOException("Missing original historical news reference");
        YearMonth oldest=java.util.Collections.min(expected.keySet()),latest=YearMonth.now(ZONE);
        result.put("oldestMonth",oldest.toString()).put("latestMonth",latest.toString());
        Set<String> allSeen=new HashSet<>();
        Map<YearMonth,JSONObject> verified=new java.util.TreeMap<>();
        JSONArray prior=result.optJSONArray("verifiedMonths");
        if(prior!=null)for(int i=0;i<prior.length();i++) {
            JSONObject month=prior.getJSONObject(i);
            if(!month.optBoolean("terminal"))continue;
            JSONArray ids=month.optJSONArray("ids");if(ids==null)continue;
            for(int j=0;j<ids.length();j++)allSeen.add(ids.getString(j));
            verified.put(YearMonth.parse(month.getString("month")),month);
        }
        JSONArray failures=new JSONArray();
        result.put("monthFailures",failures);
        int monthCount=0;
        // Scan the new month first, then each older month independently.
        for(YearMonth month=latest;!month.isBefore(oldest);month=month.minusMonths(1)) {
            if(verified.containsKey(month))continue;
            try {
                JSONObject observation=scanNewsMonth(month,allSeen);
                verified.put(month,observation);
            } catch(Exception failure) {
                String reason=String.valueOf(failure.getMessage());
                failures.put(new JSONObject().put("month",month.toString()).put("error",reason));
                // A rate limit, access restriction or cross-origin challenge is
                // not an invitation to make more requests or bypass it.
                if(reason.startsWith("HTTP 429")||reason.startsWith("HTTP 403")
                        ||reason.contains("Invalid metadata origin")||reason.contains("cross-site"))break;
            }
            if(++monthCount%8==0) {
                result.put("verifiedMonths",new JSONArray(verified.values()));
                System.out.println("News monthly verification "+verified.size()+" months; failures="+failures.length());
                checkpoint();
            }
        }
        result.put("verifiedMonths",new JSONArray(verified.values()));
        int wanted=(int)java.time.temporal.ChronoUnit.MONTHS.between(oldest,latest)+1;
        result.put("monthsExpected",wanted).put("monthsVerified",verified.size());
        int missing=0,oldCount=0;
        for(Map.Entry<YearMonth,Set<String>> e:expected.entrySet()) {
            oldCount+=e.getValue().size();
            for(String id:e.getValue())if(!allSeen.contains(id))missing++;
        }
        result.put("referenceMonthMemberships",oldCount).put("referenceNotSeenAgain",missing).put("observedAudio",allSeen.size());
        // Independently verified adjacent months establish Israeli civil-date
        // coverage despite Blogger's Pacific-time publication boundaries.
        for(YearMonth m=oldest;!m.isAfter(latest);m=m.plusMonths(1)) {
            if(!verified.containsKey(m)||(!m.equals(oldest)&&!verified.containsKey(m.minusMonths(1))))continue;
            Set<String> known=expected.getOrDefault(m,java.util.Collections.emptySet());
            if(allSeen.containsAll(known))closedMonth("news",m);
        }
        if(verified.size()!=wanted||failures.length()>0||missing>0)
            throw new java.io.IOException("News monthly verification incomplete: "+verified.size()+"/"+wanted+", "+missing+" prior memberships not re-observed");
        result.put("terminalReached",true);
        markFull("news");
    }

    private void shmil(JSONObject result) throws Exception {
        int[] rejected={0};
        JSONArray rows=MusicShmil.parseCatalog(get(MusicShmil.URL),()->false,rejected);
        int accepted=0;long first=Long.MAX_VALUE;
        for(int i=0;i<rows.length();i++) {
            if(rows.optJSONObject(i)==null)continue;
            Song song=MusicShmil.song(rows.optJSONObject(i),ZONE);
            if(song==null)continue;
            accepted++;add(song);
            if(song.date>0)first=Math.min(first,song.date);
        }
        if(accepted==0)throw new java.io.IOException("Empty audio catalog");
        if(rejected[0]>0){result.put("rejected",rejected[0]).put("recentComplete",false);return;}
        if(first!=Long.MAX_VALUE)cover("shmil",first,CoreRules.startOfDay(LocalDate.now(ZONE).toString(),ZONE)-1);
        markFull("shmil");result.put("audioRows",accepted);
    }
}
