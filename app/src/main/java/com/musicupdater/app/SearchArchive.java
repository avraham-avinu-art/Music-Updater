package com.musicupdater.app;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import org.json.JSONObject;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Single durable searchable archive of public source identities and observed coverage.
 * The packaged snapshots are input only, imported once per source and snapshot version.
 * This database never owns or deletes download history, selections, or the active queue.
 */
final class SearchArchive extends SQLiteOpenHelper {
    private static final String SEED = "20261203-ready-v9";
    private static final String ASSET = "catalog-ready-20261203.db";
    private static final long REFRESH_MS = 7L * 24 * 60 * 60 * 1000;
    private static SearchArchive instance;
    private final Context context;
    private final String packagedVersion;
    private final ZoneId zone = ZoneId.systemDefault();

    static synchronized SearchArchive get(Context context) {
        if (instance == null) {
            Context app=context.getApplicationContext();
            java.io.File target=app.getDatabasePath("search-archive.db");
            // Fresh installations use a complete SQLite file. No parsers,
            // per-row import, indexing, or network requests run on the device.
            if(!target.isFile()) {
                try { installAsset(app,target); }
                catch(java.io.IOException failure) { throw new IllegalStateException("Packaged catalog unavailable",failure); }
            }
            instance = new SearchArchive(app);
        }
        return instance;
    }

    private SearchArchive(Context context) {
        super(context, "search-archive.db", null, 4);
        this.context = context;
        this.packagedVersion=readPackagedVersion(context);
        // ATTACH is used only for an upgrade from an earlier snapshot.
    }

    private static String readPackagedVersion(Context context) {
        try(java.io.InputStream in=context.getAssets().open("catalog-version.txt");
            java.io.BufferedReader reader=new java.io.BufferedReader(new java.io.InputStreamReader(in,java.nio.charset.StandardCharsets.UTF_8))) {
            String value=reader.readLine();
            if(value!=null&&value.matches("20261203-ready-v9-[0-9a-f]{64}"))return value;
            throw new IllegalStateException("Invalid packaged catalog version");
        } catch(java.io.FileNotFoundException legacy) {return SEED;}
        catch(java.io.IOException failure){throw new IllegalStateException("Cannot read catalog version",failure);}
    }

    private static void installAsset(Context context,java.io.File target) throws java.io.IOException {
        java.io.File dir=target.getParentFile();
        if(!dir.isDirectory() && !dir.mkdirs())throw new java.io.IOException("Cannot create archive directory");
        java.io.File tmp=java.io.File.createTempFile("ready-archive-",".db",dir);
        try {
            try(java.io.InputStream in=context.getAssets().open(ASSET);
                java.io.FileOutputStream out=new java.io.FileOutputStream(tmp)) {
                byte[] buffer=new byte[65536];int n;
                while((n=in.read(buffer))!=-1)out.write(buffer,0,n);
                out.getFD().sync();
            }
            java.nio.file.Files.move(tmp.toPath(),target.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } finally {tmp.delete();}
    }

    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE items(source TEXT NOT NULL,id TEXT NOT NULL,start INTEGER NOT NULL,end INTEGER NOT NULL,item TEXT NOT NULL,words TEXT NOT NULL,PRIMARY KEY(source,id))");
        db.execSQL("CREATE INDEX item_dates ON items(source,start,end)");
        db.execSQL("CREATE INDEX item_words ON items(source,words)");
        db.execSQL("CREATE TABLE coverage(source TEXT NOT NULL,start INTEGER NOT NULL,end INTEGER NOT NULL,checked_at INTEGER NOT NULL,PRIMARY KEY(source,start,end))");
        db.execSQL("CREATE INDEX coverage_dates ON coverage(source,start,end)");
        createMeta(db);
    }

    private static void createMeta(SQLiteDatabase db) {
        db.execSQL(CatalogAnalysis.CREATE);
        db.execSQL(CatalogAnalysis.INDEX);
        db.execSQL(CatalogAnalysis.FILES);
        db.execSQL(CatalogAnalysis.CHECKSUM_INDEX);
        db.execSQL("CREATE TABLE IF NOT EXISTS seed_imports(source TEXT PRIMARY KEY,version TEXT NOT NULL)");
        db.execSQL("CREATE TABLE IF NOT EXISTS full_catalog(source TEXT PRIMARY KEY,checked_at INTEGER NOT NULL)");
        db.execSQL("CREATE TABLE IF NOT EXISTS query_coverage(source TEXT,query TEXT,checked_at INTEGER NOT NULL,PRIMARY KEY(source,query))");
    }

    @Override public void onUpgrade(SQLiteDatabase db,int before,int after) {
        if(before==3&&after==4) {
            db.execSQL("ALTER TABLE catalog_file_info ADD COLUMN duration_ms INTEGER NOT NULL DEFAULT 0");
            db.execSQL("ALTER TABLE catalog_file_info ADD COLUMN observed_md5 TEXT NOT NULL DEFAULT ''");
            db.execSQL("ALTER TABLE catalog_file_info ADD COLUMN method TEXT NOT NULL DEFAULT ''");
            createMeta(db);return;
        }
        if (before==2 && after==4) {createMeta(db);return;}
        if (before != 1 || after != 4) throw new IllegalStateException("Unknown archive schema");
        db.execSQL("ALTER TABLE items ADD COLUMN words TEXT NOT NULL DEFAULT ''");
        db.execSQL("CREATE INDEX item_words ON items(source,words)");
        // v1 could claim coverage from a capped or incomplete response.
        // Preserve its item records, but re-establish trustworthy coverage.
        db.execSQL("DELETE FROM coverage");
        db.execSQL("ALTER TABLE coverage ADD COLUMN checked_at INTEGER NOT NULL DEFAULT 0");
        db.execSQL("CREATE INDEX coverage_dates ON coverage(source,start,end)");
        createMeta(db);
        try (Cursor rows=db.rawQuery("SELECT source,id,item FROM items",null)) {
            while(rows.moveToNext()) {
                try {
                    Song song=Song.fromJson(new JSONObject(rows.getString(2)));
                    db.execSQL("UPDATE items SET words=? WHERE source=? AND id=?",
                            new Object[]{words(song),rows.getString(0),rows.getString(1)});
                } catch(org.json.JSONException invalid) { /* Keep the original record for repair. */ }
            }
        }
    }

    private static String words(Song song) {
        return SongSearch.document(song);
    }

    private static void coverage(SQLiteDatabase db,String source,long from,long to,long checked) {
        if(from<=0 || to<from) return;
        db.execSQL("INSERT OR REPLACE INTO coverage VALUES(?,?,?,?)",new Object[]{source,from,to,checked});
    }

    private void monthCoverage(SQLiteDatabase db,String source,YearMonth month,long checked) {
        long from=month.atDay(1).atStartOfDay(zone).toInstant().toEpochMilli();
        long to=month.plusMonths(1).atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()-1;
        coverage(db,source,from,to,checked);
    }

    private boolean marker(SQLiteDatabase db,String source) {
        try(Cursor c=db.rawQuery("SELECT version FROM seed_imports WHERE source=?",new String[]{source})) {
            return c.moveToFirst() && packagedVersion.equals(c.getString(0));
        }
    }

    private static void full(SQLiteDatabase db,String source,long checked) {
        db.execSQL("INSERT OR REPLACE INTO full_catalog VALUES(?,?)",new Object[]{source,checked});
    }

    private static void put(SQLiteDatabase db,String source,Song incoming,boolean seed) {
        if(incoming==null || incoming.id.isEmpty() || !source.equals(incoming.source)) return;
        Song song=incoming;
        try(Cursor c=db.rawQuery("SELECT i.item,a.analysis FROM items i LEFT JOIN catalog_analysis a ON i.source=a.source AND i.id=a.id WHERE i.source=? AND i.id=?",new String[]{source,incoming.id})) {
            if(c.moveToFirst()) {
                try {
                    Song old=Song.fromJson(new JSONObject(c.getString(0)));
                    CatalogAnalysis.attach(old,c.getString(1));
                    if(seed) {
                        // Seed imports must not overwrite newer live metadata, but
                        // a verified month may enrich a previously undated identity.
                        if(old.date>0 || incoming.date<=0) return;
                        old.date=incoming.date; old.dateEnd=incoming.dateEnd; old.dateKind=incoming.dateKind;
                        old.archiveMonthId=incoming.archiveMonthId; old.archiveMonthLabel=incoming.archiveMonthLabel;
                        song=old;
                    } else {
                        if(song.date<=0 && old.date>0) {
                            song.date=old.date; song.dateEnd=old.dateEnd; song.dateKind=old.dateKind;
                            song.archiveMonthId=old.archiveMonthId; song.archiveMonthLabel=old.archiveMonthLabel;
                        }
                        if(song.url.equals(old.url) && song.revision.equals(old.revision)) {
                            if(song.size<=0 && old.size>0){song.size=old.size;song.sizeCheckedAt=old.sizeCheckedAt;}
                            if(song.sizeEstimate<=0)song.sizeEstimate=old.sizeEstimate;
                            if(song.durationMs<=0)song.durationMs=old.durationMs;
                            if(song.md5.isEmpty())song.md5=old.md5;
                            if(song.catalogAnalysis==null)song.catalogAnalysis=old.catalogAnalysis;
                            if(song.observedMd5.isEmpty())song.observedMd5=old.observedMd5;
                            if(song.fileInfoMethod.isEmpty())song.fileInfoMethod=old.fileInfoMethod;
                        }
                    }
                } catch(org.json.JSONException invalid) { /* Replace a corrupt observation with a valid one. */ }
            }
        }
        enrichFileInfo(db,song);
        JSONObject analysis=CatalogAnalysis.prepare(song);
        db.execSQL("INSERT OR REPLACE INTO catalog_analysis VALUES(?,?,?,?)",
                new Object[]{source,song.id,analysis.optString("group"),analysis.toString()});
        storeFileInfo(db,song);
        ContentValues row=new ContentValues();
        row.put("source",source); row.put("id",song.id); row.put("start",song.date);
        row.put("end",Math.max(song.date,song.dateEnd));
        JSONObject item=song.toJson();item.remove("catalogAnalysis");
        row.put("item",item.toString()); row.put("words",words(song));
        db.insertWithOnConflict("items",null,row,SQLiteDatabase.CONFLICT_REPLACE);
    }

    private static void applyFileInfo(Song song,String url,String revision,long size,long estimate,long checked,long duration,String md5,String method,boolean preferObservation) {
        if(!song.url.equals(url)||!song.revision.equals(revision))return;
        if(size>0&&(song.size<=0||preferObservation&&checked>song.sizeCheckedAt)){
            song.size=size;song.sizeCheckedAt=checked;song.fileInfoMethod=method;
        }
        if(song.sizeEstimate<=0)song.sizeEstimate=estimate;
        if(song.durationMs<=0)song.durationMs=duration;
        if(song.observedMd5.isEmpty())song.observedMd5=md5;
    }

    private static void enrichFileInfo(SQLiteDatabase db,Song song) {
        try(Cursor row=db.rawQuery("SELECT url,revision,size,estimate,checked_at,duration_ms,observed_md5,method FROM catalog_file_info WHERE source=? AND id=?",new String[]{song.source,song.id})) {
            if(row.moveToFirst())applyFileInfo(song,row.getString(0),row.getString(1),row.getLong(2),row.getLong(3),row.getLong(4),row.getLong(5),row.getString(6),row.getString(7),false);
        }
    }

    private static void storeFileInfo(SQLiteDatabase db,Song song) {
        if(song.size<=0&&song.sizeEstimate<=0&&song.durationMs<=0&&song.observedMd5.isEmpty())return;
        db.execSQL("INSERT OR REPLACE INTO catalog_file_info VALUES(?,?,?,?,?,?,?,?,?,?)",
                new Object[]{song.source,song.id,song.url,song.revision,song.size,song.sizeEstimate,song.sizeCheckedAt,song.durationMs,song.observedMd5,song.fileInfoMethod});
    }

    /** A confirmed response belongs to the exact current source URL and revision.
     * Its persistence is independent of a particular search or process lifetime. */
    static void rememberSize(Context context,Song observed,long exact) {
        if(exact<=0||observed==null||!CatalogAnalysis.publicSource(observed.source))return;
        try {
            SearchArchive archive=get(context);
            archive.recordSize(observed,exact);
        } catch(Exception unavailable){android.util.Log.w("MusicUpdater","Could not persist catalog size",unavailable);}
    }

    static void rememberDownloadedMetadata(Context context,Song observed,long size,String checksum,long duration) {
        if(size<=0||observed==null||!CatalogAnalysis.publicSource(observed.source))return;
        try {get(context).recordDetails(observed,size,checksum,duration,"validated-download");}
        catch(Exception unavailable){android.util.Log.w("MusicUpdater","Could not persist verified file metadata",unavailable);}
    }

    void recordSize(Song observed,long exact) throws Exception {
        recordDetails(observed,exact,"",0,"audio-header");
    }
    private void recordDetails(Song observed,long exact,String checksum,long duration,String method) throws Exception {
        if(exact<=0||!CatalogAnalysis.publicSource(observed.source))return;
        SQLiteDatabase db=getWritableDatabase();db.beginTransaction();
        try {
            try(Cursor row=db.rawQuery("SELECT item FROM items WHERE source=? AND id=?",new String[]{observed.source,observed.id})) {
                if(row.moveToFirst()) {
                    Song saved=Song.fromJson(new JSONObject(row.getString(0)));
                    if(saved.url.equals(observed.url)&&saved.revision.equals(observed.revision)) {
                        enrichFileInfo(db,saved);
                        if(saved.size>0&&saved.size!=exact || !checksum.isEmpty()&&!saved.observedMd5.isEmpty()&&!checksum.equalsIgnoreCase(saved.observedMd5)) {
                            // A mutable URL may have changed. Do not keep a checksum
                            // or duration from a different observed byte stream.
                            saved.observedMd5="";saved.durationMs=0;
                        }
                        saved.size=exact;saved.sizeCheckedAt=System.currentTimeMillis();saved.fileInfoMethod=method;
                        if(checksum.matches("(?i)[0-9a-f]{32}"))saved.observedMd5=checksum.toLowerCase(java.util.Locale.ROOT);
                        if(duration>0)saved.durationMs=duration;
                        storeFileInfo(db,saved);
                    }
                }
            }
            db.setTransactionSuccessful();
        } finally {db.endTransaction();}
    }

    /** Fresh APKs already contain every seed row and marker. Only an upgrade
     * from an older installed archive needs a bulk SQLite merge; existing live
     * observations and download history are preserved. */
    synchronized void ensureSeed(String source,BooleanSupplier cancelled) throws Exception {
        SQLiteDatabase db=getWritableDatabase();
        if(marker(db,source))return;
        NetClient.checkCancelled(cancelled);
        java.io.File packaged=java.io.File.createTempFile("catalog-upgrade-",".db",context.getCacheDir());
        try {
            installAsset(context,packaged);
            db.execSQL("ATTACH DATABASE ? AS packaged",new Object[]{packaged.getPath()});
            try {
                db.beginTransaction();
                try {
                    db.execSQL("INSERT OR IGNORE INTO items SELECT * FROM packaged.items");
                    // Earlier name-only entries may have no date. Enrich them from
                    // verified dated seed records without deleting live-only rows.
                    // Copy dates without replacing a newer URL or observed metadata.
                    ArrayList<Song> dated=new ArrayList<>();
                    try(Cursor rows=db.rawQuery("SELECT i.item,p.item FROM items i JOIN packaged.items p ON i.source=p.source AND i.id=p.id WHERE i.start=0 AND p.start>0",null)) {
                        while(rows.moveToNext()) {
                            NetClient.checkCancelled(cancelled);
                            Song old=Song.fromJson(new JSONObject(rows.getString(0))),fresh=Song.fromJson(new JSONObject(rows.getString(1)));
                            old.date=fresh.date;old.dateEnd=fresh.dateEnd;old.dateKind=fresh.dateKind;
                            old.archiveMonthId=fresh.archiveMonthId;old.archiveMonthLabel=fresh.archiveMonthLabel;
                            dated.add(old);
                        }
                    }
                    for(Song old:dated)put(db,old.source,old,false);
                    // Copy precomputed name documents only when the original
                    // identity profile is unchanged. Retain newer live metadata.
                    db.execSQL("UPDATE items SET words=(SELECT p.words FROM packaged.items p WHERE p.source=items.source AND p.id=items.id) WHERE EXISTS (SELECT 1 FROM catalog_analysis a JOIN packaged.catalog_analysis b ON a.source=b.source AND a.id=b.id JOIN packaged.items p ON p.source=b.source AND p.id=b.id WHERE a.source=items.source AND a.id=items.id AND a.analysis=b.analysis)");
                    db.execSQL("INSERT OR IGNORE INTO catalog_analysis SELECT * FROM packaged.catalog_analysis");
                    // A legacy literal query did not prove coverage of alternative spellings.
                    db.execSQL("DELETE FROM query_coverage");
                    db.execSQL("INSERT OR IGNORE INTO catalog_file_info SELECT * FROM packaged.catalog_file_info");
                    // A size-only observation must not erase duration or checksum
                    // already measured for the same file. Conflicts use the newer
                    // complete observation rather than combining different bytes.
                    String changed="((i.size>0 AND p.size>0 AND i.size<>p.size) OR (i.observed_md5<>'' AND p.observed_md5<>'' AND i.observed_md5<>p.observed_md5))";
                    String newer="(p.checked_at>i.checked_at)";
                    db.execSQL("INSERT OR REPLACE INTO catalog_file_info SELECT p.source,p.id,p.url,p.revision,"+
                            "CASE WHEN "+changed+" THEN CASE WHEN "+newer+" THEN p.size ELSE i.size END WHEN p.size>0 AND (i.size=0 OR "+newer+") THEN p.size ELSE i.size END,"+
                            "CASE WHEN i.estimate>0 THEN i.estimate ELSE p.estimate END,MAX(i.checked_at,p.checked_at),"+
                            "CASE WHEN "+changed+" THEN CASE WHEN "+newer+" THEN p.duration_ms ELSE i.duration_ms END WHEN i.duration_ms>0 THEN i.duration_ms ELSE p.duration_ms END,"+
                            "CASE WHEN "+changed+" THEN CASE WHEN "+newer+" THEN p.observed_md5 ELSE i.observed_md5 END WHEN i.observed_md5<>'' THEN i.observed_md5 ELSE p.observed_md5 END,"+
                            "CASE WHEN "+newer+" THEN p.method ELSE i.method END FROM packaged.catalog_file_info p JOIN catalog_file_info i ON i.source=p.source AND i.id=p.id AND i.url=p.url AND i.revision=p.revision");
                    // Repair only previously untitled News items; keep their dates,
                    // live URL metadata and any existing file-size observations.
                    ArrayList<Song> repairs=new ArrayList<>();
                    try(Cursor rows=db.rawQuery("SELECT item FROM items WHERE source=? AND item LIKE ?",new String[]{"news","%\"title\":\"\"%"})) {
                        while(rows.moveToNext()) {
                            NetClient.checkCancelled(cancelled);
                            Song repaired=Song.fromJson(new JSONObject(rows.getString(0)));
                            if(!repaired.title.isEmpty())repairs.add(repaired);
                        }
                    }
                    for(Song repaired:repairs) {
                        ContentValues values=new ContentValues();
                        values.put("item",repaired.toJson().toString());
                        values.put("words",words(repaired));
                        db.update("items",values,"source=? AND id=?",new String[]{repaired.source,repaired.id});
                    }
                    db.execSQL("INSERT OR REPLACE INTO coverage SELECT p.* FROM packaged.coverage p LEFT JOIN coverage c ON c.source=p.source AND c.start=p.start AND c.end=p.end WHERE c.checked_at IS NULL OR c.checked_at<p.checked_at");
                    db.execSQL("INSERT OR REPLACE INTO full_catalog SELECT p.* FROM packaged.full_catalog p LEFT JOIN full_catalog c ON c.source=p.source WHERE c.checked_at IS NULL OR c.checked_at<p.checked_at");
                    db.execSQL("INSERT OR REPLACE INTO seed_imports SELECT * FROM packaged.seed_imports");
                    NetClient.checkCancelled(cancelled);
                    db.setTransactionSuccessful();
                } finally {db.endTransaction();}
            } finally {db.execSQL("DETACH DATABASE packaged");}
        } finally {packaged.delete();}
        if(!marker(db,source))throw new java.io.IOException("Missing packaged source "+source);
    }

    private static long earliest(SQLiteDatabase db,String source) {
        try(Cursor c=db.rawQuery("SELECT min(start) FROM items WHERE source=? AND start>0",new String[]{source})) {
            return c.moveToFirst()?c.getLong(0):0;
        }
    }

    /** Start of the first interval not established by complete source observations. */
    long firstMissing(String source,long from,long to) {
        if(from<=0 || to<from)return from;
        try(Cursor rows=getReadableDatabase().rawQuery("SELECT start,end FROM coverage WHERE source=? AND end>=? AND start<=? ORDER BY start",
                new String[]{source,Long.toString(from),Long.toString(to)})) {
            long next=from;
            while(rows.moveToNext()) {
                if(rows.getLong(0)>next)break;
                if(rows.getLong(1)>=to)return to;
                next=Math.max(next,rows.getLong(1)+1);
            }
            return next;
        }
    }

    boolean covers(String source,long from,long to) { return covers(source,from,to,false); }
    boolean covers(String source,long from,long to,boolean fresh) {
        if(from<=0 || to<from) return false;
        long cutoff=fresh?System.currentTimeMillis()-REFRESH_MS:0;
        try(Cursor rows=getReadableDatabase().rawQuery("SELECT start,end FROM coverage WHERE source=? AND end>=? AND start<=? AND checked_at>=? ORDER BY start",
                new String[]{source,Long.toString(from),Long.toString(to),Long.toString(cutoff)})) {
            long next=from;
            while(rows.moveToNext()) {
                if(rows.getLong(0)>next) break;
                if(rows.getLong(1)>=to) return true;
                next=Math.max(next,rows.getLong(1)+1);
            }
            return false;
        }
    }

    boolean coversName(String source,String query,boolean fresh) {
        long cutoff=fresh?System.currentTimeMillis()-REFRESH_MS:0;
        SQLiteDatabase db=getReadableDatabase();
        try(Cursor c=db.rawQuery("SELECT checked_at FROM full_catalog WHERE source=? AND checked_at>=?",new String[]{source,Long.toString(cutoff)})) {
            if(c.moveToFirst()) return true;
        }
        try(Cursor c=db.rawQuery("SELECT checked_at FROM query_coverage WHERE source=? AND query=? AND checked_at>=?",
                new String[]{source,SongSearch.normalize(query),Long.toString(cutoff)})) {
            return c.moveToFirst();
        }
    }

    void read(String source,long from,long to,String query,BooleanSupplier cancelled,Consumer<Song> accept,BooleanSupplier full) throws Exception {
        read(source,from,to,query,false,cancelled,accept,full);
    }

    void read(String source,long from,long to,String query,boolean includeUndated,BooleanSupplier cancelled,Consumer<Song> accept,BooleanSupplier full) throws Exception {
        List<String> args=new ArrayList<>();args.add(source);
        String base="SELECT i.item,a.analysis,f.url,f.revision,f.size,f.estimate,f.checked_at,f.duration_ms,f.observed_md5,f.method,i.words FROM items i LEFT JOIN catalog_analysis a ON i.source=a.source AND i.id=a.id LEFT JOIN catalog_file_info f ON i.source=f.source AND i.id=f.id WHERE i.source=?";
        if(query==null || query.isEmpty()) {
            String range=includeUndated?" AND ((i.start>0 AND i.end>=? AND i.start<=?) OR i.start=0)":" AND i.start>0 AND i.end>=? AND i.start<=?";
            args.add(Long.toString(from));args.add(Long.toString(to));
            readRows(base+range,args,null,cancelled,accept,full);
        } else {
            SongSearch.Query matcher=new SongSearch.Query(query);
            StringBuilder exact=new StringBuilder();
            for(String token:matcher.exactTokens()) {
                if(exact.length()>0)exact.append(" AND ");
                exact.append("instr(i.words,?)>0");args.add(token);
            }
            // Publish literal hits immediately. A second, disjoint streaming
            // pass applies the shared spelling matcher to prebuilt name fields.
            // Nonmatching rows never deserialize song/profile JSON.
            readRows(base+" AND ("+exact+")",args,matcher,cancelled,accept,full);
            if(!full.getAsBoolean()) {
                // Read the compact name documents first, not the entire JSON
                // payload for every miss. Fetch matching identities in batches.
                String sql="SELECT i.id,i.words,CASE WHEN substr(i.words,1,1)<>char(10) THEN i.item ELSE NULL END FROM items i WHERE i.source=? AND NOT ("+exact+") ORDER BY i.start DESC,i.id";
                List<String> ids=new ArrayList<>();
                try(Cursor candidates=getReadableDatabase().rawQuery(sql,args.toArray(new String[0]))) {
                    while(!full.getAsBoolean()&&candidates.moveToNext()) {
                        NetClient.checkCancelled(cancelled);
                        String names=candidates.getString(1);
                        boolean match=SongSearch.preparedDocument(names)?matcher.matchesDocument(names):
                                matcher.matches(Song.fromJson(new JSONObject(candidates.getString(2))));
                        if(match)ids.add(candidates.getString(0));
                        if(ids.size()>=32){readMatches(base,source,ids,cancelled,accept,full);ids.clear();}
                    }
                }
                if(!ids.isEmpty()&&!full.getAsBoolean())readMatches(base,source,ids,cancelled,accept,full);
            }
        }
    }

    private void readMatches(String base,String source,List<String> ids,BooleanSupplier cancelled,Consumer<Song> accept,BooleanSupplier full) throws Exception {
        List<String> args=new ArrayList<>();args.add(source);args.addAll(ids);
        String placeholders=String.join(",",java.util.Collections.nCopies(ids.size(),"?"));
        readRows(base+" AND i.id IN ("+placeholders+")",args,null,cancelled,accept,full);
    }

    private void readRows(String sql,List<String> args,SongSearch.Query matcher,
                          BooleanSupplier cancelled,Consumer<Song> accept,BooleanSupplier full) throws Exception {
        try(Cursor rows=getReadableDatabase().rawQuery(sql+" ORDER BY i.start DESC,i.id",args.toArray(new String[0]))) {
            while(!full.getAsBoolean() && rows.moveToNext()) {
                NetClient.checkCancelled(cancelled);
                String names=rows.getString(10);
                boolean prepared=SongSearch.preparedDocument(names);
                if(matcher!=null&&prepared&&!matcher.matchesDocument(names))continue;
                Song song=Song.fromJson(new JSONObject(rows.getString(0)));
                CatalogAnalysis.attach(song,rows.getString(1));
                if(matcher!=null&&!prepared&&!matcher.matches(song))continue;
                if(CatalogAnalysis.cached(song)==null)CatalogAnalysis.prepare(song);
                if(!rows.isNull(2))applyFileInfo(song,rows.getString(2),rows.getString(3),rows.getLong(4),rows.getLong(5),rows.getLong(6),rows.getLong(7),rows.getString(8),rows.getString(9),true);
                accept.accept(song);
            }
        }
    }

    void read(String source,long from,long to,BooleanSupplier cancelled,Consumer<Song> accept) throws Exception {
        read(source,from,to,"",cancelled,accept,()->false);
    }

    void save(String source,Collection<Song> songs,long from,long to,boolean complete,BooleanSupplier cancelled) throws Exception {
        SQLiteDatabase db=getWritableDatabase();db.beginTransaction();
        try {
            for(Song song:songs){NetClient.checkCancelled(cancelled);put(db,source,song,false);}
            NetClient.checkCancelled(cancelled);
            if(complete)coverage(db,source,from,to,System.currentTimeMillis());
            db.setTransactionSuccessful();
        } finally {db.endTransaction();}
    }

    void markName(String source,String query) {
        getWritableDatabase().execSQL("INSERT OR REPLACE INTO query_coverage VALUES(?,?,?)",
                new Object[]{source,SongSearch.normalize(query),System.currentTimeMillis()});
    }

    void markFull(String source,boolean dated) {
        SQLiteDatabase db=getWritableDatabase();db.beginTransaction();
        try {
            long now=System.currentTimeMillis();
            full(db,source,now);
            if(dated) {
                long from=earliest(db,source),to=LocalDate.now(zone).atStartOfDay(zone).toInstant().toEpochMilli()-1;
                coverage(db,source,from,to,now);
            }
            db.setTransactionSuccessful();
        } finally {db.endTransaction();}
    }

    boolean hasUncertainBotMonth(Store store,long from,long to,ZoneId zone) {
        if(to<from)return false;
        try(Cursor c=getReadableDatabase().rawQuery("SELECT DISTINCT start,end FROM items WHERE source='bot' AND start>0 AND end>start AND end>=? AND start<=? AND json_extract(item,'$.dateKind')='archive-month'",
                new String[]{Long.toString(from),Long.toString(to)})) {
            while(c.moveToNext()) {
                long start=c.getLong(0),end=c.getLong(1);
                if(end>start&&BotRangePolicy.classification(store,start,end,from,to,zone)==BotRangePolicy.UNCERTAIN)return true;
            }
        }
        return false;
    }

    long count(String source) {
        try(Cursor c=getReadableDatabase().rawQuery("SELECT count(*) FROM items WHERE source=?",new String[]{source})) {
            return c.moveToFirst()?c.getLong(0):0;
        }
    }
}
