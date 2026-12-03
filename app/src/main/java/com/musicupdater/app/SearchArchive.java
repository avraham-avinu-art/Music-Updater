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
    private static final String SEED = "20261203-v2";
    private static final long SNAPSHOT_TIME = java.time.Instant.parse("2026-12-03T09:00:00Z").toEpochMilli();
    private static final long REFRESH_MS = 7L * 24 * 60 * 60 * 1000;
    private static SearchArchive instance;
    private final Context context;
    private final ZoneId zone = ZoneId.systemDefault();

    static synchronized SearchArchive get(Context context) {
        if (instance == null) instance = new SearchArchive(context.getApplicationContext());
        return instance;
    }

    private SearchArchive(Context context) {
        super(context, "search-archive.db", null, 2);
        this.context = context;
        setWriteAheadLoggingEnabled(true);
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
        db.execSQL("CREATE TABLE IF NOT EXISTS seed_imports(source TEXT PRIMARY KEY,version TEXT NOT NULL)");
        db.execSQL("CREATE TABLE IF NOT EXISTS full_catalog(source TEXT PRIMARY KEY,checked_at INTEGER NOT NULL)");
        db.execSQL("CREATE TABLE IF NOT EXISTS query_coverage(source TEXT,query TEXT,checked_at INTEGER NOT NULL,PRIMARY KEY(source,query))");
    }

    @Override public void onUpgrade(SQLiteDatabase db,int before,int after) {
        if (before != 1 || after != 2) throw new IllegalStateException("Unknown archive schema");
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
        return SongSearch.normalize(song.title + " " + song.artist);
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

    private static boolean marker(SQLiteDatabase db,String source) {
        try(Cursor c=db.rawQuery("SELECT version FROM seed_imports WHERE source=?",new String[]{source})) {
            return c.moveToFirst() && SEED.equals(c.getString(0));
        }
    }

    private static void full(SQLiteDatabase db,String source,long checked) {
        db.execSQL("INSERT OR REPLACE INTO full_catalog VALUES(?,?)",new Object[]{source,checked});
    }

    private static void put(SQLiteDatabase db,String source,Song incoming,boolean seed) {
        if(incoming==null || incoming.id.isEmpty() || !source.equals(incoming.source)) return;
        Song song=incoming;
        try(Cursor c=db.rawQuery("SELECT item FROM items WHERE source=? AND id=?",new String[]{source,incoming.id})) {
            if(c.moveToFirst()) {
                try {
                    Song old=Song.fromJson(new JSONObject(c.getString(0)));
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
                        if(song.size<=0 && old.size>0 && song.url.equals(old.url) && song.revision.equals(old.revision))
                            song.size=old.size;
                    }
                } catch(org.json.JSONException invalid) { /* Replace a corrupt observation with a valid one. */ }
            }
        }
        ContentValues row=new ContentValues();
        row.put("source",source); row.put("id",song.id); row.put("start",song.date);
        row.put("end",Math.max(song.date,song.dateEnd)); row.put("item",song.toJson().toString()); row.put("words",words(song));
        db.insertWithOnConflict("items",null,row,SQLiteDatabase.CONFLICT_REPLACE);
    }

    /** Imports in source-sized transactions. Cancellation rolls back that import;
     * earlier sources and live observations remain intact. */
    synchronized void ensureSeed(String source,BooleanSupplier cancelled) throws Exception {
        SQLiteDatabase db=getWritableDatabase();
        if(marker(db,source)) return;
        db.beginTransaction();
        try {
            NetClient.checkCancelled(cancelled);
            if("bot".equals(source)) {
                importBot(db,cancelled);
            } else {
                importOther(db,source,cancelled);
            }
            NetClient.checkCancelled(cancelled);
            db.execSQL("INSERT OR REPLACE INTO seed_imports VALUES(?,?)",new Object[]{source,SEED});
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
    }

    private void importBot(SQLiteDatabase db,BooleanSupplier cancelled) throws Exception {
        try(BundledCatalog pages=new BundledCatalog(context)) {
            String index=pages.read("bot-index");
            if(index!=null) {
                List<BotArchive.Month> months=BotArchive.parseIndex(index,(y,m)->BotArchive.monthBounds(y,m,zone));
                for(BotArchive.Month month:months) {
                    NetClient.checkCancelled(cancelled);
                    String path=new java.net.URI(month.url).getPath().replaceAll("/+$","");
                    String content=pages.read("bot-"+path.substring(path.lastIndexOf('/')+1));
                    if(content==null) continue;
                    try {
                        List<Song> songs=BotArchive.parseSongs(content,month);
                        for(Song song:songs) { NetClient.checkCancelled(cancelled); put(db,"bot",song,true); }
                        if(month.end<SNAPSHOT_TIME) coverage(db,"bot",month.start,month.end,SNAPSHOT_TIME);
                    } catch(java.io.IOException invalid) {
                        NetClient.checkCancelled(cancelled);
                        android.util.Log.w("MusicUpdater","Bundled month not verified: "+month.id);
                    }
                }
            }
        } catch(Exception unavailable) {
            NetClient.checkCancelled(cancelled);
            android.util.Log.w("MusicUpdater","Bundled Bot months unavailable",unavailable);
        }
        // Monthly records precede the name feed to retain actual month precision.
        PackagedSearchIndex.readBot(context,cancelled,song->put(db,"bot",song,true));
        full(db,"bot",SNAPSHOT_TIME);
    }

    private void importOther(SQLiteDatabase db,String source,BooleanSupplier cancelled) throws Exception {
        boolean imported=false;
        try(PackagedSearchIndex index=new PackagedSearchIndex(context)) {
            final int[] count={0};
            index.read(source,"",null,null,cancelled,song->{put(db,source,song,true);count[0]++;},()->false);
            imported=count[0]>0;
            if(imported) for(YearMonth month:index.completeMonths(source)) {
                if(!month.isAfter(YearMonth.of(2026,11))) monthCoverage(db,source,month,SNAPSHOT_TIME);
            }
        } catch(Exception unavailable) {
            NetClient.checkCancelled(cancelled);
            android.util.Log.w("MusicUpdater","Packaged source index unavailable: "+source,unavailable);
        }
        // The measured interval was captured with all reference pages. Import it
        // too: it is independent of the optional broad-month index.
        try(BundledCatalog pages=new BundledCatalog(context)) {
            if("shmil".equals(source)) {
                String html=pages.read("shmil");
                if(html!=null) {
                    org.json.JSONArray rows=MusicShmil.parseCatalog(html,cancelled);
                    for(int i=0;i<rows.length();i++) {
                        NetClient.checkCancelled(cancelled);
                        put(db,source,MusicShmil.song(rows.optJSONObject(i)),true);
                    }
                    long earliest=earliest(db,source);
                    if(earliest>0) coverage(db,source,earliest,CoreRules.endOfDay("2026-11-30",zone),SNAPSHOT_TIME);
                    full(db,source,SNAPSHOT_TIME);
                    imported=true;
                }
            } else {
                int expected="nigun".equals(source)?7:3;
                boolean all=true; int count=0;
                for(int i=0;i<expected;i++) {
                    NetClient.checkCancelled(cancelled);
                    String page=pages.read(source+"-"+i);
                    if(page==null){all=false;continue;}
                    List<Song> songs="nigun".equals(source)
                            ?SourceRepository.parseNigun(page,"https://nigun.pages.dev/")
                            :SourceRepository.parseNews(page,"https://newsmusic.blogspot.com/");
                    for(Song song:songs){NetClient.checkCancelled(cancelled);put(db,source,song,true);count++;}
                }
                if(all && count>0) {
                    coverage(db,source,CoreRules.startOfDay("2026-10-12",zone),
                            CoreRules.endOfDay("2026-11-10",zone),SNAPSHOT_TIME);
                    imported=true;
                }
            }
        } catch(Exception unavailable) {
            NetClient.checkCancelled(cancelled);
            android.util.Log.w("MusicUpdater","Reference snapshot unavailable: "+source,unavailable);
        }
        if(!imported) throw new java.io.IOException("No usable seed records for "+source);
    }

    private static long earliest(SQLiteDatabase db,String source) {
        try(Cursor c=db.rawQuery("SELECT min(start) FROM items WHERE source=? AND start>0",new String[]{source})) {
            return c.moveToFirst()?c.getLong(0):0;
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
        List<String> args=new ArrayList<>();args.add(source);
        StringBuilder sql=new StringBuilder("SELECT item FROM items WHERE source=?");
        if(query==null || query.isEmpty()) {
            sql.append(" AND start>0 AND end>=? AND start<=?");
            args.add(Long.toString(from));args.add(Long.toString(to));
        } else {
            for(String token:SongSearch.normalize(query).split(" +")) {
                sql.append(" AND instr(words,?)>0");args.add(token);
            }
        }
        sql.append(" ORDER BY start DESC,id");
        try(Cursor rows=getReadableDatabase().rawQuery(sql.toString(),args.toArray(new String[0]))) {
            while(!full.getAsBoolean() && rows.moveToNext()) {
                NetClient.checkCancelled(cancelled);
                accept.accept(Song.fromJson(new JSONObject(rows.getString(0))));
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

    long count(String source) {
        try(Cursor c=getReadableDatabase().rawQuery("SELECT count(*) FROM items WHERE source=?",new String[]{source})) {
            return c.moveToFirst()?c.getLong(0):0;
        }
    }
}
