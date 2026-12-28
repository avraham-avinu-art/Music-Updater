package com.musicupdater.app;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.json.JSONArray;
import org.json.JSONObject;

/** Build-host-only tool. Uses the production parsers, never runs in the APK. */
public final class BuildHistoricalArchive {
    private static final String VERSION = CatalogAnalysis.SNAPSHOT_FORMAT;
    private static final long CHECKED = Instant.parse("2026-12-03T09:00:00Z").toEpochMilli();
    private static final ZoneId ZONE = ZoneId.of("Asia/Jerusalem");
    private final Connection db;
    private long verifiedAt;
    private final String snapshotVersion;
    private final Map<String,Long> counts=new LinkedHashMap<>();

    private BuildHistoricalArchive(Connection db,String snapshotVersion) { this.db=db;this.snapshotVersion=snapshotVersion; }
    private static String snapshotVersion(Path seed) throws Exception {
        java.security.MessageDigest hash=java.security.MessageDigest.getInstance("SHA-256");
        // Matching rules are part of the prepared catalog, even when source data is identical.
        hash.update("recording-match-20261222-v14-source-albums-v1".getBytes(StandardCharsets.UTF_8));
        hash.update((byte)0);
        for(String name:new String[]{"history-index-20261203.db.gz","historical-20261203.zip","bot-search-20261203.db","verified-live.json","recording-baseline.json.gz","shirbot-identities.json.gz","shirbot-measurements.json.gz","file-details-20261203.json.gz","reviewed-catalog-cleanup.json","reviewed-recordings.json","recording-groups.txt","recording-links.json","artist-aliases.json"}) {
            Path input=seed.resolve(name);
            if("verified-live.json".equals(name)&&!Files.isRegularFile(input))input=seed.resolve(name+".gz");
            hash.update(name.getBytes(StandardCharsets.UTF_8));hash.update((byte)0);
            if(Files.isRegularFile(input))try(InputStream raw=Files.newInputStream(input);
                    InputStream in="verified-live.json".equals(name)&&input.toString().endsWith(".gz")?new GZIPInputStream(raw):raw){
                byte[] buffer=new byte[65536];int n;while((n=in.read(buffer))!=-1)hash.update(buffer,0,n);
            }
            hash.update((byte)0);
        }
        StringBuilder hex=new StringBuilder();
        for(byte b:hash.digest())hex.append(String.format(java.util.Locale.ROOT,"%02x",b&255));
        return VERSION+"-"+hex;
    }

    public static void main(String[] args) throws Exception {
        if(args.length!=2) throw new IllegalArgumentException("source directory and output SQLite file required");
        TimeZone.setDefault(TimeZone.getTimeZone(ZONE));
        Path seed=Path.of(args[0]), output=Path.of(args[1]);
        Files.createDirectories(output.toAbsolutePath().getParent());
        Path tmp=Files.createTempFile(output.toAbsolutePath().getParent(),"ready-",".db");
        Path raw=Files.createTempFile("history-index-",".db");
        try {
            try(InputStream stream=new GZIPInputStream(Files.newInputStream(seed.resolve("history-index-20261203.db.gz")))) {
                Files.copy(stream,raw,StandardCopyOption.REPLACE_EXISTING);
            }
            Class.forName("org.sqlite.JDBC");
            try(Connection db=DriverManager.getConnection("jdbc:sqlite:"+tmp.toAbsolutePath());
                Connection index=DriverManager.getConnection("jdbc:sqlite:"+raw.toAbsolutePath());
                Connection bot=DriverManager.getConnection("jdbc:sqlite:"+seed.resolve("bot-search-20261203.db").toAbsolutePath());
                ZipFile zip=new ZipFile(seed.resolve("historical-20261203.zip").toFile())) {
                BuildHistoricalArchive tool=new BuildHistoricalArchive(db,snapshotVersion(seed));
                tool.schema();
                db.setAutoCommit(false);
                tool.readIndex(index);
                tool.readReference(zip);
                tool.readBot(zip,bot);
                Path live=seed.resolve("verified-live.json");
                tool.readVerifiedLive(Files.isRegularFile(live)?live:seed.resolve("verified-live.json.gz"));
                Files.write(output.resolveSibling("catalog-verified-at.txt"),(tool.verifiedAt+"\n").getBytes(StandardCharsets.UTF_8));
                JSONObject newsAudit=NewsArchiveAudit.verify(index,zip,db,CHECKED);
                Path auditFile=output.toAbsolutePath().getParent().getParent().resolve("news-archive-audit.json");
                Files.write(auditFile,newsAudit.toString(2).getBytes(StandardCharsets.UTF_8));
                JSONObject summary=new JSONObject(newsAudit.toString());
                summary.remove("months");
                System.out.println("NEWS_SNAPSHOT_AUDIT "+summary);
                if(!"snapshot-verified".equals(newsAudit.getString("status")))
                    throw new IllegalStateException("News snapshot inventory did not reconcile: "+newsAudit.getJSONArray("issues"));
                // This certifies the retained snapshot, not present-day access.
                tool.full("news");
                tool.cover("news",CoreRules.startOfDay("2015-02-01",ZONE),
                        CoreRules.endOfDay("2026-12-02",ZONE));
                tool.finish();
                tool.analyze(seed.resolve("file-details-20261203.json.gz"));
                db.commit();
                db.setAutoCommit(true);
                try(Statement s=db.createStatement()) {
                    s.execute("ANALYZE");
                    s.execute("VACUUM");
                    try(ResultSet result=s.executeQuery("PRAGMA integrity_check")) {
                        if(!result.next() || !"ok".equals(result.getString(1))) throw new IllegalStateException("Archive integrity check failed");
                    }
                }
            }
            Files.move(tmp,output,StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);
            Files.write(output.resolveSibling("catalog-version.txt"),(snapshotVersion(seed)+"\n").getBytes(StandardCharsets.UTF_8));
            Files.write(output.resolveSibling("catalog-built-at.txt"),(System.currentTimeMillis()+"\n").getBytes(StandardCharsets.UTF_8));
        } finally {
            Files.deleteIfExists(tmp);
            Files.deleteIfExists(raw);
        }
    }

    private void schema() throws Exception {
        try(Statement s=db.createStatement()) {
            s.execute("PRAGMA journal_mode=DELETE");
            s.execute("PRAGMA user_version=6");
            s.execute(CatalogAnalysis.CREATE);
            s.execute(CatalogAnalysis.INDEX);
            s.execute(CatalogAnalysis.FILES);
            s.execute(CatalogAnalysis.CHECKSUM_INDEX);
            s.execute(PreparedDuplicates.CREATE);
            s.execute(PreparedDuplicates.SMART_INDEX);s.execute(PreparedDuplicates.EXACT_INDEX);
            s.execute(PreparedDuplicates.KEYS);s.execute(PreparedDuplicates.CREATE_COUNTER);
            s.execute("CREATE TABLE items(source TEXT NOT NULL,id TEXT NOT NULL,start INTEGER NOT NULL,end INTEGER NOT NULL,item TEXT NOT NULL,words TEXT NOT NULL,PRIMARY KEY(source,id))");
            s.execute("CREATE INDEX item_dates ON items(source,start,end)");
            s.execute("CREATE TABLE coverage(source TEXT NOT NULL,start INTEGER NOT NULL,end INTEGER NOT NULL,checked_at INTEGER NOT NULL,PRIMARY KEY(source,start,end))");
            s.execute("CREATE INDEX coverage_dates ON coverage(source,start,end)");
            s.execute("CREATE TABLE seed_imports(source TEXT PRIMARY KEY,version TEXT NOT NULL)");
            s.execute("CREATE TABLE full_catalog(source TEXT PRIMARY KEY,checked_at INTEGER NOT NULL)");
            s.execute("CREATE TABLE query_coverage(source TEXT,query TEXT,checked_at INTEGER NOT NULL,PRIMARY KEY(source,query))");
        }
    }

    private void put(Song song) throws Exception {
        if(song==null || song.id.isEmpty()||CatalogRecordPolicy.excluded(song))return;
        // Prefer a real archived publication interval over the name-only feed.
        // An existing dated source identity is not replaced by an undated alias.
        try(PreparedStatement s=db.prepareStatement("INSERT INTO items VALUES(?,?,?,?,?,?) ON CONFLICT(source,id) DO UPDATE SET start=excluded.start,end=excluded.end,item=excluded.item,words=excluded.words WHERE items.start=0 AND excluded.start>0")) {
            s.setString(1,song.source);s.setString(2,song.id);s.setLong(3,song.date);
            s.setLong(4,Math.max(song.date,song.dateEnd));s.setString(5,CatalogAnalysis.archiveItem(song).toString());
            s.setString(6,SongSearch.normalize(song.title+" "+song.artist));s.executeUpdate();
        }
    }

    private void cover(String source,long from,long to) throws Exception {
        if(from<=0 || to<from)return;
        try(PreparedStatement s=db.prepareStatement("INSERT INTO coverage VALUES(?,?,?,?) ON CONFLICT(source,start,end) DO UPDATE SET checked_at=MAX(checked_at,excluded.checked_at)")) {
            s.setString(1,source);s.setLong(2,from);s.setLong(3,to);s.setLong(4,CHECKED);s.executeUpdate();
        }
    }
    private void coverDays(String source,String first,String last) throws Exception {
        cover(source,CoreRules.startOfDay(first,ZONE),CoreRules.endOfDay(last,ZONE));
    }
    private void full(String source) throws Exception {
        try(PreparedStatement s=db.prepareStatement("INSERT INTO full_catalog VALUES(?,?) ON CONFLICT(source) DO UPDATE SET checked_at=MAX(checked_at,excluded.checked_at)")) {
            s.setString(1,source);s.setLong(2,CHECKED);s.executeUpdate();
        }
    }

    private void readIndex(Connection index) throws Exception {
        try(Statement s=index.createStatement();ResultSet r=s.executeQuery("SELECT source,payload FROM records ORDER BY rowid")) {
            while(r.next()) {
                String source=r.getString(1), payload=r.getString(2);
                if("shmil".equals(source)) put(MusicShmil.song(new JSONObject(payload)));
                else if("news".equals(source)) for(Song song:SourceRepository.parseNews(payload,"https://newsmusic.blogspot.com/"))put(song);
                else if("nigun".equals(source)) for(Song song:SourceRepository.parseNigun(payload,"https://nigun.pages.dev/"))put(song);
                else throw new IllegalStateException("Unexpected seed source "+source);
            }
        }
        try(Statement s=index.createStatement();ResultSet r=s.executeQuery("SELECT source,month FROM complete")) {
            while(r.next()) {
                YearMonth m=YearMonth.parse(r.getString(2));
                if("news".equals(r.getString(1)) || m.isAfter(YearMonth.of(2026,11)))continue;
                coverDays(r.getString(1),m.atDay(1).toString(),m.atEndOfMonth().toString());
            }
        }
    }

    private static String page(ZipFile zip,String name) throws Exception {
        ZipEntry entry=zip.getEntry(name);
        if(entry==null)throw new IllegalStateException("Missing reference page "+name);
        try(InputStream in=zip.getInputStream(entry)){return new String(in.readAllBytes(),StandardCharsets.UTF_8);}
    }

    private void readReference(ZipFile zip) throws Exception {
        for(String source:new String[]{"news","nigun"}) {
            int expected="nigun".equals(source)?7:3, count=0;
            for(int i=0;i<expected;i++) {
                String html=page(zip,source+"-"+i);
                List<Song> songs="nigun".equals(source)
                        ?SourceRepository.parseNigun(html,"https://nigun.pages.dev/")
                        :SourceRepository.parseNews(html,"https://newsmusic.blogspot.com/");
                for(Song song:songs){put(song);count++;}
            }
            if(count==0)throw new IllegalStateException("Empty reference "+source);
            coverDays(source,"2026-10-12","2026-11-10");
        }
        JSONArray shmil=MusicShmil.parseCatalog(page(zip,"shmil"),()->false);
        for(int i=0;i<shmil.length();i++)put(MusicShmil.song(shmil.optJSONObject(i)));
        try(Statement s=db.createStatement();ResultSet r=s.executeQuery("SELECT min(start) FROM items WHERE source='shmil' AND start>0")) {
            if(r.next())cover("shmil",r.getLong(1),CoreRules.endOfDay("2026-11-30",ZONE));
        }
        full("shmil");
    }

    private static long[] monthBounds(int year,int month) {
        com.ibm.icu.util.HebrewCalendar c=new com.ibm.icu.util.HebrewCalendar(
                com.ibm.icu.util.TimeZone.getTimeZone(ZONE.getId()),Locale.ROOT);
        c.clear();c.setLenient(false);c.set(year,month,1);
        long first=c.getTimeInMillis();
        c.add(com.ibm.icu.util.Calendar.MONTH,1);
        return new long[]{first,c.getTimeInMillis()-1};
    }

    private void readBot(ZipFile zip,Connection bot) throws Exception {
        List<BotArchive.Month> months=BotArchive.parseIndex(page(zip,"bot-index"),BuildHistoricalArchive::monthBounds);
        for(BotArchive.Month m:months) {
            String path=new java.net.URI(m.url).getPath().replaceAll("/+$","");
            String name="bot-"+path.substring(path.lastIndexOf('/')+1);
            if(zip.getEntry(name)==null)throw new IllegalStateException("Missing advertised archive "+m.id);
            for(Song song:BotArchive.parseSongs(page(zip,name),m))put(song);
            if(m.end<CHECKED)cover("bot",m.start,m.end);
        }
        try(Statement s=bot.createStatement();ResultSet r=s.executeQuery("SELECT item FROM bot ORDER BY rowid")) {
            int raw=0;
            java.util.Set<String> eligible=new java.util.HashSet<>();
            while(r.next()){
                raw++;
                Song song=SourceRepository.botSong(new JSONObject(r.getString(1)));
                if(song!=null&&!CatalogRecordPolicy.excluded(song))eligible.add(song.id);
                put(song);
            }
            // The raw feed includes artwork and video. Verify the inventory
            // before filtering and each eligible song after ingestion.
            if(raw<10238)throw new IllegalStateException("Incomplete bot feed: "+raw);
            try(Statement query=db.createStatement();ResultSet ids=query.executeQuery("SELECT id FROM items WHERE source='bot'")){
                while(ids.next())eligible.remove(ids.getString(1));
            }
            if(!eligible.isEmpty())throw new IllegalStateException("Missing bot songs: "+eligible);
        }
        full("bot");
    }

    // The current catalog can supply missing metadata to a dated historical
    // row. The legacy put() only replaced undated rows and lost these fields.
    static Song mergeVerifiedLive(Song old,Song fresh){
        fresh.retainRecordingHint(old);
        if(old==null||!fresh.sameFile(old))return fresh;
        fresh.retainDriveDate(old);
        fresh.retainRelease(old);
        if(fresh.size<=0){fresh.size=old.size;fresh.sizeCheckedAt=old.sizeCheckedAt;}
        if(fresh.sizeEstimate<=0)fresh.sizeEstimate=old.sizeEstimate;
        if(fresh.durationMs<=0)fresh.durationMs=old.durationMs;
        if(fresh.artist.isEmpty())fresh.artist=old.artist;
        if(fresh.title.isEmpty())fresh.title=old.title;
        if(fresh.album.isEmpty())fresh.album=old.album;
        if(fresh.fileName.isEmpty())fresh.fileName=old.fileName;
        if(fresh.md5.isEmpty())fresh.md5=old.md5;
        if(fresh.observedMd5.isEmpty())fresh.observedMd5=old.observedMd5;
        fresh.retainEvidence(old.fileEvidence);
        return fresh;
    }
    private void putVerifiedLive(Song fresh) throws Exception {
        if(fresh.id.isEmpty()||CatalogRecordPolicy.excluded(fresh))return;
        // Resolve exact reviewed names before legacy observations can fill
        // an empty field with a partial credit.
        CatalogRecordPolicy.normalize(fresh);
        Song old=null;
        try(PreparedStatement q=db.prepareStatement("SELECT item FROM items WHERE source=? AND id=?")){
            q.setString(1,fresh.source);q.setString(2,fresh.id);
            try(ResultSet r=q.executeQuery()){if(r.next())old=Song.fromJson(new JSONObject(r.getString(1)));}
        }
        Song song=mergeVerifiedLive(old,fresh);
        try(PreparedStatement q=db.prepareStatement("INSERT OR REPLACE INTO items VALUES(?,?,?,?,?,?)")){
            q.setString(1,song.source);q.setString(2,song.id);q.setLong(3,song.date);
            q.setLong(4,Math.max(song.date,song.dateEnd));q.setString(5,CatalogAnalysis.archiveItem(song).toString());
            q.setString(6,SongSearch.normalize(song.title+" "+song.artist));q.executeUpdate();
        }
    }

    /** Shared by the scheduled catalog refresh and the offline database compiler. */
    static final class BotHistory {
        final JSONObject bindings;
        final Map<String,Song> hints=new LinkedHashMap<>();
        BotHistory(Path path,Path baseline) throws Exception {
            bindings=readFacts(path.resolveSibling("shirbot-identities.json.gz"));
            if(Files.isRegularFile(baseline))try(InputStream in=new GZIPInputStream(Files.newInputStream(baseline))){
                JSONArray rows=new JSONObject(new String(in.readAllBytes(),StandardCharsets.UTF_8)).getJSONArray("items");
                for(int i=0;i<rows.length();i++){
                    JSONObject row=rows.getJSONObject(i);
                    Song old=Song.fromJson(row);
                    if("bot".equals(old.source)||old.durationMs>0&&old.fileEvidence!=null)hints.put(old.id,old);
                }
            }
        }
        void restore(Song fresh) throws Exception {
            fresh.preferMeasuredDuration(hints.get(fresh.id));
            if("bot".equals(fresh.source)){
                JSONArray binding=bindings.optJSONArray(fresh.id);
                if(binding!=null&&(fresh.botKey().equals(binding.getString(0))
                        ||fresh.botRevision.equals(binding.getString(2))&&fresh.botKey().equals("shirbot_row_"+fresh.id.substring(2))))
                    fresh.botIdentity=binding.getString(1);
                if(fresh.botKey().matches("[0-9a-f]{32}")){
                    fresh.botIdentity=fresh.botKey();
                    fresh.url=SourceRepository.botPage(fresh.id);
                }
                Song previous=hints.get(fresh.id);
                if(previous!=null&&binding!=null&&previous.botKey().equals(binding.getString(0)))
                    previous.botIdentity=binding.getString(1);
                fresh.restoreBotDetails(previous);
            }
        }
    }
    static JSONObject readFacts(Path file) throws Exception {
        if(!Files.isRegularFile(file))return new JSONObject();
        try(InputStream in=new GZIPInputStream(Files.newInputStream(file))){
            return new JSONObject(new String(in.readAllBytes(),StandardCharsets.UTF_8));
        }
    }

    private void readVerifiedLive(Path path) throws Exception {
        if(!Files.isRegularFile(path))return;
        JSONObject data;
        try(InputStream raw=Files.newInputStream(path);
            InputStream in=path.toString().endsWith(".gz")?new GZIPInputStream(raw):raw) {
            data=new JSONObject(new String(in.readAllBytes(),StandardCharsets.UTF_8));
        }
        JSONObject verified=data.optJSONObject("weeklySourceCheckedAt");
        if(verified!=null){
            verifiedAt=Long.MAX_VALUE;
            for(String source:new String[]{"news","nigun","shmil","bot"})
                verifiedAt=Math.min(verifiedAt,verified.optLong(source,0));
        }
        long checked=data.getLong("checkedAt");
        JSONArray rows=data.getJSONArray("items");
        BotHistory history=new BotHistory(path,path.resolveSibling("recording-baseline.json.gz"));
        for(int i=0;i<rows.length();i++){
            Song fresh=Song.fromJson(rows.getJSONObject(i));
            history.restore(fresh);
            putVerifiedLive(fresh);
        }
        JSONArray periods=data.getJSONArray("coverage");
        for(int i=0;i<periods.length();i++) {
            JSONObject period=periods.getJSONObject(i);
            try(PreparedStatement s=db.prepareStatement("INSERT OR REPLACE INTO coverage VALUES(?,?,?,?)")) {
                s.setString(1,period.getString("source"));s.setLong(2,period.getLong("from"));
                s.setLong(3,period.getLong("to"));s.setLong(4,period.optLong("checkedAt",checked));s.executeUpdate();
            }
        }
        JSONArray complete=data.getJSONArray("fullCatalog");
        JSONObject fullChecked=data.optJSONObject("fullCatalogCheckedAt");
        for(int i=0;i<complete.length();i++) {
            try(PreparedStatement s=db.prepareStatement("INSERT OR REPLACE INTO full_catalog VALUES(?,?)")) {
                s.setString(1,complete.getString(i));s.setLong(2,fullChecked==null?checked:fullChecked.optLong(complete.getString(i),checked));s.executeUpdate();
            }
        }
        System.out.println("Packaged live audit: "+data.getJSONObject("audit"));
    }

    // Measurements belong to one provider object, independent of title, artist or serial.
    // A newer direct observation always wins. A title-derived duration never wins.
    static boolean applyBotMeasurement(Song song,JSONObject measurement){
        if(measurement==null||!"bot".equals(song.source)||song.botIdentity.isEmpty()
                ||!song.botIdentity.equals(measurement.optString("identity")))return false;
        long bytes=measurement.optLong("size"),at=measurement.optLong("time");
        if(at<=0||bytes<=0||bytes>64L*1024*1024*1024||song.size>0&&song.size!=bytes)return false;
        String hash=measurement.optString("md5","");
        if(!hash.isEmpty()&&(!hash.matches("[a-f0-9]{32}")||!song.observedMd5.isEmpty()
                &&!hash.equalsIgnoreCase(song.observedMd5)))return false;
        String sha=measurement.optString("sha256","");
        if(sha.matches("[a-f0-9]{64}")&&!hash.isEmpty()&&(song.md5.isEmpty()||hash.equalsIgnoreCase(song.md5))){
            song.size=bytes;
            song.recordFullHash(sha,bytes,hash,measurement.optLong("hashedAt"));
        }
        song.size=bytes;song.sizeEstimate=0;
        song.sizeCheckedAt=Math.max(song.sizeCheckedAt,at);
        song.recordEvidence("size",bytes,"public-audio-content-range",at);
        int rate=measurement.optInt("rate"),channels=measurement.optInt("channels");
        if(rate<8000||rate>48000||channels<1||channels>2)return true;
        if(song.sampleRateHz<=0){song.sampleRateHz=rate;song.recordEvidence("sampleRateHz",rate,"verified-audio-header",at);}
        if(song.channels<=0){song.channels=channels;song.recordEvidence("channels",channels,"verified-audio-header",at);}
        if(song.codec.isEmpty())song.codec="mp3";
        JSONArray before=song.fileEvidence.optJSONArray("durationMs");
        if(before!=null&&before.optLong(0)==song.durationMs&&!before.optString(1).startsWith("external-audio-")
                &&(before.optLong(2)>at||"full-decoded-audio".equals(before.optString(1))))return true;
        long duration=measurement.optLong("duration");
        if(duration<=0||duration>86400000)return true;
        String method=measurement.optString("method","verified-audio-header");
        if("verified-audio-header".equals(method)){
            long frames=measurement.optLong("frames");
            int samples=measurement.optInt("samples");
            if(frames<=0||frames>10000000||(samples!=576&&samples!=1152)
                    ||Math.abs(Math.round(frames*samples*1000.0/rate)-duration)>1)return true;
        }else if(!"full-decoded-audio".equals(method)||hash.isEmpty())return true;
        if(!hash.isEmpty())song.observedMd5=hash;
        song.durationMs=duration;song.durationCheckedAt=at;song.priorBotDetails=false;
        song.recordEvidence("durationMs",duration,method,at);
        song.fileInfoMethod=method;
        return true;
    }

    private static String detailKey(String source,String id,String url,String revision) {
        return String.join("\n",source,id,url,revision);
    }
    static void applyMeasuredFields(Song song,JSONObject detail) {
        if(detail==null||!detailKey(song.source,song.id,song.url,song.revision).equals(detailKey(
                detail.optString("source"),detail.optString("id"),detail.optString("url"),detail.optString("revision")))
                ||detail.optLong("checkedAt")<=0)return;
        long bytes=detail.optLong("size"),duration=detail.optLong("durationMs");
        JSONObject evidence=detail.optJSONObject("fieldEvidence");
        long date=detail.optLong("date");
        JSONArray dateEvidence=evidence==null?null:evidence.optJSONArray("date");
        if("drive-created".equals(detail.optString("dateKind"))&&dateEvidence!=null&&dateEvidence.optLong(0)==date
                &&"provider-catalog-metadata".equals(dateEvidence.optString(1))&&dateEvidence.optLong(2)>0
                &&dateEvidence.optLong(2)<=detail.optLong("checkedAt")&&date<=detail.optLong("checkedAt")+300000L){
            song.applyDriveDate(date,detail.optString("datePrecision","timestamp"));
            song.recordEvidence("date",date,"provider-catalog-metadata",dateEvidence.optLong(2));
        }
        if(bytes>0&&bytes<=64L*1024*1024*1024){
            if(song.size!=bytes&&song.fileEvidence!=null)song.fileEvidence.remove("size");
            song.size=bytes;
            JSONArray sizeEvidence=evidence==null?null:evidence.optJSONArray("size");
            song.sizeCheckedAt=sizeEvidence!=null&&sizeEvidence.optLong(0)==bytes&&sizeEvidence.optLong(2)>0
                    ?sizeEvidence.optLong(2):detail.optLong("checkedAt");
        }
        JSONArray retainedDuration=song.fileEvidence==null?null:song.fileEvidence.optJSONArray("durationMs");
        JSONArray incomingDuration=evidence==null?null:evidence.optJSONArray("durationMs");
        long measuredAt=incomingDuration!=null&&incomingDuration.optLong(0)==duration&&incomingDuration.optLong(2)>0
                &&incomingDuration.optLong(2)<=detail.optLong("checkedAt")?incomingDuration.optLong(2):detail.optLong("checkedAt");
        boolean newerDuration=retainedDuration!=null&&song.durationMs>0&&retainedDuration.optLong(0)==song.durationMs
                &&!retainedDuration.optString(1).isEmpty()&&retainedDuration.optLong(2)>measuredAt;
        if(retainedDuration!=null&&Song.directDuration(retainedDuration.optString(1))&&incomingDuration!=null
                &&("provider-catalog-metadata".equals(incomingDuration.optString(1))||incomingDuration.optString(1).startsWith("external-audio-")))
            newerDuration=true;
        if(duration>0&&duration<=86400000L&&!newerDuration){
            if(song.durationMs!=duration&&song.fileEvidence!=null)song.fileEvidence.remove("durationMs");
            song.durationMs=duration;
        }
        song.fileInfoMethod=detail.optString("method");
        String md5=detail.optString("md5");
        if(md5.matches("(?i)[0-9a-f]{32}"))song.observedMd5=md5.toLowerCase(Locale.ROOT);
        song.retainEvidence(evidence);
    }

    /** Build every profile before packaging: a fresh installation performs no
     * title parsing, cross-source candidate indexing or bulk insert. */
    private void analyze(Path detailsPath) throws Exception {
        Map<String,JSONObject> details=new LinkedHashMap<>();
        if(Files.isRegularFile(detailsPath)) {
            try(InputStream in=new GZIPInputStream(Files.newInputStream(detailsPath))) {
                JSONObject data=new JSONObject(new String(in.readAllBytes(),StandardCharsets.UTF_8));
                if(data.getInt("version")!=1)throw new IllegalStateException("Unsupported file detail snapshot");
                JSONArray observations=data.getJSONArray("observations");
                for(int i=0;i<observations.length();i++) {
                    JSONObject observation=observations.getJSONObject(i);
                    details.put(detailKey(observation.getString("source"),observation.getString("id"),
                            observation.optString("url"),observation.optString("revision")),observation);
                }
            }
        }
        JSONObject measurements=readFacts(detailsPath.resolveSibling("shirbot-measurements.json.gz"));
        long started=System.nanoTime();int total=0,exact=0,estimated=0,withGroup=0,checksums=0,durations=0;
        java.util.List<Song> duplicateInventory=new java.util.ArrayList<>();
        java.util.Map<String,String> previousBasis=new java.util.HashMap<>();
        try(Statement query=db.createStatement();
            ResultSet rows=query.executeQuery("SELECT source,id,item FROM items ORDER BY source,id");
            PreparedStatement identity=db.prepareStatement("INSERT INTO catalog_analysis VALUES(?,?,?,?)");
            PreparedStatement search=db.prepareStatement("UPDATE items SET words=?,item=?,start=?,end=? WHERE source=? AND id=?");
            PreparedStatement info=db.prepareStatement("INSERT INTO catalog_file_info VALUES(?,?,?,?,?,?,?,?,?,?)")) {
            while(rows.next()) {
                Song song=Song.fromJson(new JSONObject(rows.getString(3)));
                JSONObject stored=CatalogAnalysis.archiveItem(song);
                JSONObject detail=details.get(detailKey(song.source,song.id,song.url,song.revision));
                if(detail!=null&&song.url.equals(detail.optString("url"))&&song.revision.equals(detail.optString("revision"))
                        &&detail.optLong("checkedAt")>0) {
                    if(song.artist.isEmpty())song.artist=detail.optString("artist");
                    if(song.title.isEmpty())song.title=detail.optString("title");
                    if(song.album.isEmpty())song.album=Song.albumLabel(detail.optString("album"));
                    if(song.codec.isEmpty())song.codec=detail.optString("codec");
                    if(song.sampleRateHz==0)song.sampleRateHz=detail.optInt("sampleRateHz");
                    if(song.channels==0)song.channels=detail.optInt("channels");
                    song.bitrateKbps=Math.max(song.bitrateKbps,detail.optInt("bitrateKbps"));
                    stored=CatalogAnalysis.archiveItem(song);
                    applyMeasuredFields(song,detail);
                    if(song.date>0){
                        stored.put("date",song.date).put("dateKind",song.dateKind);
                        if(song.dateEnd>0)stored.put("dateEnd",song.dateEnd);else stored.remove("dateEnd");
                    }
                    // Legacy upload alternatives are migration inputs only.
                    stored.remove("driveUploadDate");stored.remove("driveUploadDatePrecision");stored.remove("driveUploadDateNeedsReview");
                    if(song.fileEvidence!=null)stored.put("fileEvidence",song.fileEvidence);
                }
                if(!song.botIdentity.isEmpty()&&applyBotMeasurement(song,measurements.optJSONObject(song.botIdentity)))
                    stored=CatalogAnalysis.archiveItem(song);
                CatalogRecordPolicy.normalize(song);
                long originalDate=song.date;
                String originalBasis=PreparedDuplicates.basis(song);
                CatalogRecordPolicy.publicationDay(song);
                if(originalDate!=song.date)previousBasis.put(PreparedDuplicates.basis(song),originalBasis);
                if("publication".equals(song.dateKind)&&song.date>0){
                    stored.put("date",song.date);
                    if(song.dateEnd==0)stored.remove("dateEnd");
                }
                // Keep the measured-field overlay and original source filename
                // intact; only canonical naming fields are changed here.
                stored.put("title",song.title);
                if(song.artist.isEmpty())stored.remove("artist");else stored.put("artist",song.artist);
                if(song.album.isEmpty())stored.remove("album");else stored.put("album",song.album);
                if(!song.sourceTitle.isEmpty())stored.put("sourceTitle",song.sourceTitle);
                JSONObject analysis=CatalogAnalysis.prepare(song);
                duplicateInventory.add(song);
                search.setString(1,SongSearch.document(song));search.setString(2,stored.toString());
                search.setLong(3,song.date);search.setLong(4,Math.max(song.date,song.dateEnd));
                search.setString(5,song.source);search.setString(6,song.id);search.addBatch();
                String group=analysis.optString("group");
                identity.setString(1,song.source);identity.setString(2,song.id);
                identity.setString(3,group);identity.setString(4,CatalogAnalysis.encode(analysis));identity.addBatch();
                total++;if(!group.isEmpty())withGroup++;
                if(song.size>0)exact++;
                if(song.sizeEstimate>0)estimated++;
                if(!song.observedMd5.isEmpty())checksums++;
                if(song.durationMs>0)durations++;
                if(song.size>0||song.sizeEstimate>0||song.durationMs>0||!song.observedMd5.isEmpty()) {
                    info.setString(1,song.source);info.setString(2,song.id);info.setString(3,song.url);info.setString(4,song.revision);
                    info.setLong(5,song.size);info.setLong(6,song.sizeEstimate);info.setLong(7,song.sizeCheckedAt);
                    info.setLong(8,song.durationMs);info.setString(9,song.observedMd5);info.setString(10,song.fileInfoMethod);info.addBatch();
                }
                if(total%256==0){identity.executeBatch();info.executeBatch();search.executeBatch();}
            }
            identity.executeBatch();info.executeBatch();search.executeBatch();
        }
        try(Statement s=db.createStatement();ResultSet rows=s.executeQuery("SELECT count(*) FROM (SELECT match_key FROM catalog_analysis WHERE match_key<>'' GROUP BY match_key HAVING count(DISTINCT source)>1)")) {
            rows.next();
            System.out.println("CATALOG_ANALYSIS rows="+total+" exactSizes="+exact+" estimatedSizes="+estimated+
                    " observedChecksums="+checksums+" durations="+durations+" groupedRows="+withGroup+" crossSourceGroups="+rows.getLong(1)+" elapsedMs="+(System.nanoTime()-started)/1000000);
        }
        long expected=0;for(long n:counts.values())expected+=n;
        if(total!=expected)throw new IllegalStateException("Missing prepared catalog analysis");
        try(java.sql.Statement schema=db.createStatement()){
            schema.execute("CREATE TABLE catalog_artist_aliases(canonical TEXT NOT NULL,alias TEXT NOT NULL,PRIMARY KEY(canonical,alias)) WITHOUT ROWID");
        }
        try(java.sql.PreparedStatement insert=db.prepareStatement("INSERT OR IGNORE INTO catalog_artist_aliases VALUES(?,?)")){
            for(java.util.List<String[]> rows:java.util.Arrays.asList(CatalogData.SPELLINGS,CatalogData.FORMS,CatalogData.INITIALS))
                for(String[] row:rows)for(int i=1;i<row.length;i++){
                    insert.setString(1,row[0]);insert.setString(2,row[i]);insert.addBatch();
                }
            insert.executeBatch();
        }
        BuildDuplicateIndex.write(db,duplicateInventory,snapshotVersion,detailsPath.resolveSibling("reviewed-recordings.json"),previousBasis);
    }

    private void finish() throws Exception {
        try(Statement s=db.createStatement();ResultSet r=s.executeQuery("SELECT source,count(*) FROM items GROUP BY source")) {
            while(r.next())counts.put(r.getString(1),r.getLong(2));
        }
        // Fail the APK build instead of silently shipping the short reference interval.
        Map<String,Long> required=Map.of("bot",10234L,"news",5131L,"nigun",9552L,"shmil",915L);
        for(Map.Entry<String,Long> min:required.entrySet()) {
            long n=counts.getOrDefault(min.getKey(),0L);
            if(n<min.getValue())throw new IllegalStateException("Incomplete "+min.getKey()+": "+n+" < "+min.getValue());
            try(PreparedStatement s=db.prepareStatement("INSERT INTO seed_imports VALUES(?,?)")) {
                s.setString(1,min.getKey());s.setString(2,snapshotVersion);s.executeUpdate();
            }
        }
        System.out.println("Ready historical SQLite records: "+counts);
    }
}
