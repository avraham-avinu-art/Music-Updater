package com.musicupdater.app;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import org.json.JSONArray;
import org.json.JSONObject;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Durable catalog, successful-file identities and conservative byte reservations. */
public final class Store extends SQLiteOpenHelper {
    static final int SCHEMA_VERSION = 9;
    private static Store instance;
    private final Context context;
    private static final java.util.concurrent.atomic.AtomicLong UI_REVISION = new java.util.concurrent.atomic.AtomicLong();
    private static final int SONG_PAGE_LIMIT = 1500;
    private long songRevision;
    private long searchMembershipRevision;
    private String nativeGroupingKey = "";
    private int nativeGroupingHiddenCount;
    // A derived disk index contains only duplicate -> representative IDs.
    // It is never part of the authoritative archive or user download history.
    private static final String NATIVE_GROUP_TABLE = "native_search_alternatives";
    private PageCache catalogPage, historyPage, searchPageCache;
    private Set<String> preparedAlternatives;
    private String alternativesKey = "";
    private String summaryKey = "";
    private long summaryRevision = -1;
    private JSONObject cachedSummary;
    private long duplicateRevision, duplicatePageRevision = -1;
    private String duplicatePageKey = "";
    private DuplicateLog.Page duplicatePageCache;
    private long failureRevision, failurePageRevision = -1;
    private String failurePageKey = "";
    private FailureLog.Page failurePageCache;
    private long filteredRevision, filteredPageRevision = -1;
    private String filteredPageKey = "";
    private FilteredLog.Page filteredPageCache;
    private static final class PageCache {
        final String key; final long revision; final SongPage page;
        PageCache(String key, long revision, SongPage page) { this.key = key; this.revision = revision; this.page = page; }
    }
    /** At most one sanitized page per screen is retained between snapshot polls. */
    public static final class SongPage {
        public final JSONArray rows;
        public final JSONObject info;
        SongPage(JSONArray rows, String query, int total) {
            this.rows = rows;
            try {
                info = new JSONObject().put("query", query).put("total", total).put("returned", rows.length())
                        .put("truncated", total > rows.length()).put("limit", SONG_PAGE_LIMIT);
            } catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
        }
    }
    private void songsChanged() {
        songRevision++;
        preparedAlternatives = null;
        catalogPage = null;
        historyPage = null;
        searchPageCache = null;
        uiChanged();
    }
    static long uiRevision() { return UI_REVISION.get(); }
    private static final java.util.concurrent.CopyOnWriteArraySet<java.util.function.Consumer<Boolean>> uiObservers = new java.util.concurrent.CopyOnWriteArraySet<>();
    static void observeUi(java.util.function.Consumer<Boolean> observer) { uiObservers.add(observer); }
    static void forgetUi(java.util.function.Consumer<Boolean> observer) { uiObservers.remove(observer); }
    static void uiChanged() { uiChanged(false); }
    private static void uiChanged(boolean firstResults) {
        UI_REVISION.incrementAndGet();
        for (java.util.function.Consumer<Boolean> observer : uiObservers) observer.accept(firstResults);
    }
    synchronized void releaseInactiveUiPages(String screen,String journal) {
        if(!"home".equals(screen)) {
            catalogPage=null;
            // Retain only a small derived set of IDs and aggregate counts.
            // Clearing them on each navigation was causing repeated full-catalog
            // grouping and avoidable transient allocations when returning Home.
            if(preparedAlternatives!=null&&preparedAlternatives.size()>4096)preparedAlternatives=null;
        }
        if(!"library".equals(screen)) historyPage=null;
        if(!"search".equals(screen)) searchPageCache=null;
        if(!"journal".equals(screen)||!"duplicates".equals(journal)) duplicatePageCache=null;
        if(!"journal".equals(screen)||!"failures".equals(journal)) failurePageCache=null;
        if(!"journal".equals(screen)||!"filtered".equals(journal)) filteredPageCache=null;
    }
    synchronized void releaseUiPages() {releaseUiPages(false);}
    private synchronized void releaseUiPages(boolean retainSmallCatalog) {
        catalogPage = null;
        historyPage = null;
        searchPageCache = null;
        duplicatePageCache = null;
        failurePageCache = null;
        filteredPageCache = null;
        if(!retainSmallCatalog){cachedSummary=null;preparedAlternatives=null;}
        else if(preparedAlternatives!=null&&preparedAlternatives.size()>4096)preparedAlternatives=null;
    }
    /** Release only reconstructible caches; never open the database to trim it. */
    static void trimIdleMemory() {trimIdleMemory(false);}
    static void trimIdleMemory(boolean retainSmallCatalog) {
        Store existing;
        synchronized (Store.class) { existing = instance; }
        if (existing != null) existing.releaseUiPages(retainSmallCatalog);
        SearchArchive.releaseIdleConnection();
        SQLiteDatabase.releaseMemory();
    }
    public static synchronized Store get(Context ctx) {
        if (instance == null) instance = new Store(ctx.getApplicationContext());
        return instance;
    }
    private Store(Context ctx) { super(ctx, "music-updater.db", null, SCHEMA_VERSION); context=ctx; setWriteAheadLoggingEnabled(true); }
    @Override public void onConfigure(SQLiteDatabase db) {
        super.onConfigure(db);
        // Bound SQLite page caches without changing WAL durability or data.
        // Apply to future pooled connections as well on supported Android versions.
        if(android.os.Build.VERSION.SDK_INT>=30) {
            db.execPerConnectionSQL("PRAGMA cache_size=-768",null);
            db.execPerConnectionSQL("PRAGMA temp_store=FILE",null);
        } else {
            db.execSQL("PRAGMA cache_size=-768");
            db.execSQL("PRAGMA temp_store=FILE");
        }
    }
    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE songs(id TEXT PRIMARY KEY, source TEXT NOT NULL, json TEXT NOT NULL, published INTEGER NOT NULL DEFAULT 0, published_end INTEGER NOT NULL DEFAULT 0, archive_month TEXT NOT NULL DEFAULT '', status TEXT NOT NULL DEFAULT 'new', local_uri TEXT NOT NULL DEFAULT '', error TEXT NOT NULL DEFAULT '', updated INTEGER NOT NULL, downloaded_at INTEGER NOT NULL DEFAULT 0, duplicate_of TEXT NOT NULL DEFAULT '', duplicate_kind TEXT NOT NULL DEFAULT '', duplicate_reason TEXT NOT NULL DEFAULT '', catalog_active INTEGER NOT NULL DEFAULT 1, library_visible INTEGER NOT NULL DEFAULT 1, technical_failures INTEGER NOT NULL DEFAULT 0)");
        db.execSQL("CREATE INDEX songs_status ON songs(status, published)");
        db.execSQL("CREATE TABLE identities(identity TEXT PRIMARY KEY, song_id TEXT NOT NULL, uri TEXT NOT NULL)");
        db.execSQL("CREATE TABLE files(uri TEXT PRIMARY KEY, tree_uri TEXT NOT NULL, name TEXT NOT NULL, size INTEGER NOT NULL, modified INTEGER NOT NULL, full_hash TEXT NOT NULL, audio_hash TEXT NOT NULL, md5 TEXT NOT NULL, metadata_json TEXT NOT NULL DEFAULT '{}', duration_ms INTEGER NOT NULL DEFAULT 0, metadata_version INTEGER NOT NULL DEFAULT 0, acoustic_signature TEXT NOT NULL DEFAULT '', acoustic_version INTEGER NOT NULL DEFAULT 0)");
        db.execSQL("CREATE INDEX files_full ON files(full_hash)"); db.execSQL("CREATE INDEX files_audio ON files(audio_hash)"); db.execSQL("CREATE INDEX files_md5 ON files(md5)");
        db.execSQL("CREATE INDEX files_duration ON files(duration_ms)");
        db.execSQL("CREATE TABLE usage(day TEXT PRIMARY KEY, bytes INTEGER NOT NULL DEFAULT 0, download_bytes INTEGER NOT NULL DEFAULT 0)");
        createUsageBreakdown(db);
        db.execSQL("CREATE TABLE state(key TEXT PRIMARY KEY, value TEXT NOT NULL)");
        db.execSQL("CREATE TABLE pending(uri TEXT PRIMARY KEY, song_id TEXT NOT NULL, tree_uri TEXT NOT NULL, expected_size INTEGER NOT NULL)");
        createSearchTable(db);
        createDuplicateTable(db);
        createFailureTable(db);
        createFilteredTable(db);
        createDownloadHistoryTable(db);
        createSourceSnapshotTables(db);
        createLibraryOrderIndex(db);
    }
    private static void createLibraryOrderIndex(SQLiteDatabase db) {
        // Match the actual library predicate and order. This avoids sorting
        // thousands of wide JSON records just to display a small page.
        db.execSQL("CREATE INDEX IF NOT EXISTS songs_library_order ON songs(downloaded_at DESC,updated DESC,id ASC) WHERE library_visible=1 AND status IN ('downloaded','existing')");
    }
    @Override public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if (oldVersion < 2) {
            // SQLiteOpenHelper wraps migration in a transaction. Preserve all delivery, quota and permission state.
            db.execSQL("ALTER TABLE files ADD COLUMN metadata_json TEXT NOT NULL DEFAULT '{}'");
            db.execSQL("ALTER TABLE files ADD COLUMN duration_ms INTEGER NOT NULL DEFAULT 0");
            db.execSQL("ALTER TABLE files ADD COLUMN metadata_version INTEGER NOT NULL DEFAULT 0");
            db.execSQL("ALTER TABLE files ADD COLUMN acoustic_signature TEXT NOT NULL DEFAULT ''");
            db.execSQL("ALTER TABLE files ADD COLUMN acoustic_version INTEGER NOT NULL DEFAULT 0");
            db.execSQL("CREATE INDEX files_duration ON files(duration_ms)");
            db.execSQL("ALTER TABLE songs ADD COLUMN duplicate_kind TEXT NOT NULL DEFAULT ''");
            db.execSQL("ALTER TABLE songs ADD COLUMN duplicate_reason TEXT NOT NULL DEFAULT ''");
            db.execSQL("ALTER TABLE songs ADD COLUMN library_visible INTEGER NOT NULL DEFAULT 1");
            db.execSQL("ALTER TABLE songs ADD COLUMN technical_failures INTEGER NOT NULL DEFAULT 0");
            createSearchTable(db);
            createDuplicateTable(db);
            createFailureTable(db);
            createFilteredTable(db);
            createDownloadHistoryTable(db);
        }
        if (oldVersion < 3) {
            db.execSQL("ALTER TABLE songs ADD COLUMN published_end INTEGER NOT NULL DEFAULT 0");
            db.execSQL("ALTER TABLE songs ADD COLUMN archive_month TEXT NOT NULL DEFAULT ''");
            createSourceSnapshotTables(db);
        }
        if (oldVersion < 4) {
            db.execSQL("ALTER TABLE usage ADD COLUMN download_bytes INTEGER NOT NULL DEFAULT 0");
            if (oldVersion >= 2) db.execSQL("ALTER TABLE filtered_events ADD COLUMN filter_kind TEXT NOT NULL DEFAULT 'word'");
            db.execSQL("DROP INDEX IF EXISTS filtered_events_unresolved");
            db.execSQL("CREATE UNIQUE INDEX filtered_events_unresolved ON filtered_events(song_id,filter_kind,normalized_word) WHERE resolution='blocked'");
        }
        if (oldVersion < 5) createUsageBreakdown(db);
        if(oldVersion>=2 && oldVersion<6) migrateSearchSort(db);
        if(oldVersion>=2 && oldVersion<7) {
            db.execSQL("ALTER TABLE search_results ADD COLUMN group_key TEXT NOT NULL DEFAULT ''");
            db.execSQL("CREATE INDEX search_results_group ON search_results(query,group_key)");
            try(Cursor rows=db.rawQuery("SELECT id,json FROM search_results",null)){
                while(rows.moveToNext())try{
                    Song song=Song.fromJson(new JSONObject(rows.getString(1)));
                    ContentValues v=new ContentValues();v.put("group_key",searchGroupKey(song));
                    db.update("search_results",v,"id=?",new String[]{rows.getString(0)});
                }catch(org.json.JSONException malformed){}
            }
        }
        if(oldVersion<7) pruneUnusedSearchRows(db);
        if(oldVersion<8) createLibraryOrderIndex(db);
        if(oldVersion>=6 && oldVersion<9) refreshSearchSort(db);
    }

    private static void createUsageBreakdown(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS network_usage(day TEXT NOT NULL, purpose TEXT NOT NULL, transfer TEXT NOT NULL DEFAULT '', bytes INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(day,purpose,transfer))");
        db.execSQL("CREATE INDEX IF NOT EXISTS network_usage_transfer ON network_usage(transfer)");
    }
    @Override public void onOpen(SQLiteDatabase db) {
        super.onOpen(db);
        if (db.isReadOnly()) return;
        // Resetting search membership must not rescan all saved identities
        // and blocked events for every unused result of a previous search.
        db.execSQL("CREATE INDEX IF NOT EXISTS identities_song_id ON identities(song_id)");
        db.execSQL("CREATE INDEX IF NOT EXISTS pending_song_id ON pending(song_id)");
        db.execSQL("CREATE INDEX IF NOT EXISTS filtered_events_song_id ON filtered_events(song_id)");
        // Only repair a legacy or missing delivery table, not the entire
        // successful-download history at every process startup.
        boolean exists;
        try (Cursor row = db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='download_history'", null)) {
            exists = row.moveToFirst();
        }
        boolean lookupExists;
        try (Cursor row = db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='duplicate_lookup'", null)) {
            lookupExists = row.moveToFirst();
        }
        boolean referenceExists;
        try (Cursor row = db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='reference_files'", null)) {
            referenceExists = row.moveToFirst();
        }
        if(referenceExists)db.execSQL("CREATE INDEX IF NOT EXISTS reference_name_size ON reference_files(name,size)");
        if (exists && lookupExists && referenceExists) try (Cursor row = db.rawQuery("SELECT value FROM state WHERE key='historyRepairVersion'", null)) {
            if (row.moveToFirst() && "1".equals(row.getString(0))) {ensureDuplicateEvidenceEpoch(db);return;}
        }
        db.beginTransaction();
        try {
            createDownloadHistoryTable(db);
            createDuplicateLookup(db);
            createReferenceTables(db);
            if (!exists || !lookupExists) db.execSQL("DELETE FROM state WHERE key='duplicateLookupVersion'");
            if (!exists || !lookupExists) backfillDownloadedHistory(db, null);
            db.execSQL("INSERT OR REPLACE INTO state(key,value) VALUES('historyRepairVersion','1')");
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
        ensureDuplicateEvidenceEpoch(db);
    }

    /** Transactional invalidation token for in-memory verdicts. This is not an
     * additional search index and never changes the underlying evidence. */
    private static void ensureDuplicateEvidenceEpoch(SQLiteDatabase db) {
        try(Cursor row=db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='duplicate_evidence_epoch'",null)){
            if(row.moveToFirst())return;
        }
        db.beginTransaction();
        try{
            db.execSQL("CREATE TABLE IF NOT EXISTS duplicate_evidence_epoch(id INTEGER PRIMARY KEY CHECK(id=1),revision INTEGER NOT NULL)");
            db.execSQL("INSERT OR IGNORE INTO duplicate_evidence_epoch VALUES(1,0)");
            String bump="UPDATE duplicate_evidence_epoch SET revision=revision+1 WHERE id=1;";
            for(String table:new String[]{"files","download_history","reference_files"})
                for(String action:new String[]{"INSERT","UPDATE","DELETE"})
                    db.execSQL("CREATE TRIGGER IF NOT EXISTS evidence_"+table+"_"+action.toLowerCase(Locale.ROOT)
                            +" AFTER "+action+" ON "+table+" BEGIN "+bump+" END");
            // A saved song's source metadata can change independently of its
            // file record. Mark its existing lookup evidence dirty as well.
            String oldSaved="OLD.status IN ('downloaded','existing') AND OLD.local_uri<>''";
            String newSaved="NEW.status IN ('downloaded','existing') AND NEW.local_uri<>''";
            String oldDirty="INSERT OR IGNORE INTO duplicate_dirty(ref) SELECT OLD.local_uri WHERE ("+oldSaved+") AND EXISTS(SELECT 1 FROM files WHERE uri=OLD.local_uri);";
            String newDirty="INSERT OR IGNORE INTO duplicate_dirty(ref) SELECT NEW.local_uri WHERE ("+newSaved+") AND EXISTS(SELECT 1 FROM files WHERE uri=NEW.local_uri);";
            db.execSQL("CREATE TRIGGER IF NOT EXISTS evidence_song_insert AFTER INSERT ON songs WHEN "+newSaved+" BEGIN "+bump+newDirty+" END");
            db.execSQL("CREATE TRIGGER IF NOT EXISTS evidence_song_delete AFTER DELETE ON songs WHEN "+oldSaved+" BEGIN "+bump+oldDirty+" END");
            db.execSQL("CREATE TRIGGER IF NOT EXISTS evidence_song_update AFTER UPDATE OF json,status,local_uri,library_visible ON songs WHEN ("+oldSaved+" OR "+newSaved+") AND (OLD.json IS NOT NEW.json OR OLD.status IS NOT NEW.status OR OLD.local_uri IS NOT NEW.local_uri OR OLD.library_visible IS NOT NEW.library_visible) BEGIN "+bump+oldDirty+newDirty+" END");
            db.setTransactionSuccessful();
        }finally{db.endTransaction();}
    }
    synchronized long duplicateEvidenceEpoch(){
        try(Cursor c=getReadableDatabase().rawQuery("SELECT revision FROM duplicate_evidence_epoch WHERE id=1",null)){
            if(!c.moveToFirst())throw new IllegalStateException("Missing duplicate evidence epoch");
            return c.getLong(0);
        }
    }

    private static void createSourceSnapshotTables(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE source_snapshots(source TEXT NOT NULL, scope TEXT NOT NULL, refreshed_at INTEGER NOT NULL, month_start INTEGER NOT NULL, month_end INTEGER NOT NULL, month_label TEXT NOT NULL, PRIMARY KEY(source,scope))");
        db.execSQL("CREATE TABLE source_snapshot_items(source TEXT NOT NULL, scope TEXT NOT NULL, identity TEXT NOT NULL, PRIMARY KEY(source,scope,identity))");
        db.execSQL("CREATE TABLE source_seen(source TEXT NOT NULL, identity TEXT NOT NULL, first_seen INTEGER NOT NULL, observed_new INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(source,identity))");
    }

    private static void createDownloadHistoryTable(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS download_history(history_id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "song_id TEXT NOT NULL,remote_identity TEXT NOT NULL,song_json TEXT NOT NULL,metadata_json TEXT NOT NULL,"
                + "original_uri TEXT NOT NULL,original_name TEXT NOT NULL,downloaded_at INTEGER NOT NULL,size INTEGER NOT NULL DEFAULT 0,"
                + "full_hash TEXT NOT NULL DEFAULT '',audio_hash TEXT NOT NULL DEFAULT '',md5 TEXT NOT NULL DEFAULT '',"
                + "acoustic_signature TEXT NOT NULL DEFAULT '',acoustic_version INTEGER NOT NULL DEFAULT 0,duration_ms INTEGER NOT NULL DEFAULT 0,"
                + "legacy INTEGER NOT NULL DEFAULT 0,UNIQUE(song_id,original_uri,downloaded_at))");
        db.execSQL("CREATE INDEX IF NOT EXISTS download_history_time ON download_history(downloaded_at)");
        db.execSQL("CREATE INDEX IF NOT EXISTS download_history_song ON download_history(song_id)");
        db.execSQL("CREATE INDEX IF NOT EXISTS download_history_remote ON download_history(remote_identity)");
        db.execSQL("CREATE INDEX IF NOT EXISTS download_history_full ON download_history(full_hash)");
        db.execSQL("CREATE INDEX IF NOT EXISTS download_history_audio ON download_history(audio_hash)");
        db.execSQL("CREATE INDEX IF NOT EXISTS download_history_md5 ON download_history(md5 COLLATE NOCASE)");
        db.execSQL("CREATE INDEX IF NOT EXISTS identities_uri ON identities(uri)");
        db.execSQL("CREATE INDEX IF NOT EXISTS songs_local_uri ON songs(local_uri)");
    }

    private static void createDuplicateLookup(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS duplicate_lookup(lookup_key TEXT NOT NULL,ref TEXT NOT NULL,PRIMARY KEY(lookup_key,ref)) WITHOUT ROWID");
        db.execSQL("CREATE INDEX IF NOT EXISTS duplicate_lookup_ref ON duplicate_lookup(ref)");
        db.execSQL("CREATE TABLE IF NOT EXISTS duplicate_dirty(ref TEXT PRIMARY KEY) WITHOUT ROWID");
        for (String table : new String[]{"files","download_history"}) {
            boolean local = table.equals("files");
            String ref = local ? "NEW.uri" : "'history:'||NEW.history_id";
            String oldRef = local ? "OLD.uri" : "'history:'||OLD.history_id";
            String changes = local ? "name,metadata_json" : "original_name,metadata_json,song_json";
            String extra = local ? "" : " INSERT OR IGNORE INTO duplicate_dirty(ref) VALUES(NEW.original_uri);";
            db.execSQL("CREATE TRIGGER IF NOT EXISTS duplicate_" + table + "_insert AFTER INSERT ON " + table
                    + " BEGIN INSERT OR IGNORE INTO duplicate_dirty(ref) VALUES(" + ref + ");" + extra + " END");
            db.execSQL("CREATE TRIGGER IF NOT EXISTS duplicate_" + table + "_update AFTER UPDATE OF " + changes + " ON " + table
                    + " BEGIN INSERT OR IGNORE INTO duplicate_dirty(ref) VALUES(" + ref + ");" + extra + " END");
            db.execSQL("CREATE TRIGGER IF NOT EXISTS duplicate_" + table + "_delete AFTER DELETE ON " + table
                    + " BEGIN DELETE FROM duplicate_lookup WHERE ref=" + oldRef
                    + "; DELETE FROM duplicate_dirty WHERE ref=" + oldRef + "; END");
        }
    }
    private static void createReferenceTables(SQLiteDatabase db) {
        String columns = "(uri TEXT PRIMARY KEY,tree_uri TEXT NOT NULL,name TEXT NOT NULL,size INTEGER NOT NULL,modified INTEGER NOT NULL,full_hash TEXT NOT NULL,audio_hash TEXT NOT NULL,md5 TEXT NOT NULL,metadata_json TEXT NOT NULL,duration_ms INTEGER NOT NULL,acoustic_signature TEXT NOT NULL DEFAULT '',acoustic_version INTEGER NOT NULL DEFAULT 0)";
        db.execSQL("CREATE TABLE IF NOT EXISTS reference_files"+columns);
        db.execSQL("CREATE TABLE IF NOT EXISTS reference_stage"+columns);
        db.execSQL("CREATE INDEX IF NOT EXISTS reference_name_size ON reference_files(name,size)");
        for (String column : new String[]{"tree_uri","full_hash","audio_hash","md5"})
            db.execSQL("CREATE INDEX IF NOT EXISTS reference_"+column+" ON reference_files("+column+")");
        db.execSQL("CREATE TRIGGER IF NOT EXISTS reference_insert AFTER INSERT ON reference_files BEGIN INSERT OR IGNORE INTO duplicate_dirty(ref) VALUES('reference:'||NEW.uri); END");
        db.execSQL("CREATE TRIGGER IF NOT EXISTS reference_update AFTER UPDATE OF name,metadata_json ON reference_files BEGIN INSERT OR IGNORE INTO duplicate_dirty(ref) VALUES('reference:'||NEW.uri); END");
        db.execSQL("CREATE TRIGGER IF NOT EXISTS reference_delete AFTER DELETE ON reference_files BEGIN DELETE FROM duplicate_lookup WHERE ref='reference:'||OLD.uri; DELETE FROM duplicate_dirty WHERE ref='reference:'||OLD.uri; END");
    }
    static boolean referenceRef(String ref) { return ref != null && ref.startsWith("reference:"); }
    static String referencePath(String ref) { return referenceRef(ref) ? ref.substring(10) : ref; }
    synchronized long referenceCount() {
        try (Cursor rows = getReadableDatabase().rawQuery("SELECT COUNT(*) FROM reference_files",null)) { rows.moveToFirst(); return rows.getLong(0); }
    }
    private JSONObject scannedReferenceFolders(){
        try{return new JSONObject(readState("referenceScannedFolders","{}"));}
        catch(org.json.JSONException invalid){return new JSONObject();}
    }
    synchronized JSONObject referenceStatus() throws org.json.JSONException {
        String selected=readState("referenceTreeUri",""),name=readState("referenceTreeName","");
        JSONObject scanned=scannedReferenceFolders();
        // Older builds did not keep folder names. Recover the actual roots
        // from the persistent index without inventing a scan time or success.
        try(Cursor c=getReadableDatabase().rawQuery("SELECT tree_uri,COUNT(*) FROM reference_files GROUP BY tree_uri",null)){
            while(c.moveToNext()){
                String uri=c.getString(0);
                if(!scanned.has(uri)){
                    String folderName=uri.equals(selected)?name:android.net.Uri.parse(uri).getLastPathSegment();
                    scanned.put(uri,new JSONObject().put("name",folderName==null?"":folderName).put("count",c.getLong(1)).put("legacy",true));
                }
            }
        }
        JSONArray folders=new JSONArray();java.util.Iterator<String> keys=scanned.keys();
        while(keys.hasNext()){JSONObject folder=scanned.optJSONObject(keys.next());if(folder!=null)folders.put(folder);}
        return new JSONObject().put("count",referenceCount()).put("name",name)
                .put("selected",!selected.isEmpty()).put("lastScan",readState("referenceLastScan",""))
                .put("lastResult",readState("referenceLastResult","")).put("lastCount",readState("referenceLastCount","")).put("scan",new JSONObject(readState("referenceIndexSync","{}"))).put("folders",folders).put("currentScanned",scanned.has(selected));
    }
    synchronized void beginReferenceScan() { getWritableDatabase().delete("reference_stage",null,null); }
    // Defer only database writes. Never hold a transaction across provider or audio I/O.
    final class ReferenceBatch {
        private final String tree;
        private final java.util.ArrayList<Runnable> pending=new java.util.ArrayList<>(64);
        ReferenceBatch(String tree){this.tree=tree;}
        void quick(String uri,String name,long size,long modified){
            pending.add(()->{
                if(!stageUnchangedReference(uri,tree,name,size,modified,false))
                    stageReference(tree,uri,name,size,modified,new AudioHasher.Hashes(),AudioMetadata.empty());
            });
        }
        boolean reuseAudio(String uri,String name,long size,long modified){
            if(modified<=0)return false;
            try(Cursor c=getReadableDatabase().rawQuery(
                    "SELECT 1 FROM reference_files WHERE uri=? AND size=? AND modified=? AND name=? AND full_hash<>''",
                    new String[]{uri,Long.toString(size),Long.toString(modified),name})){
                if(!c.moveToFirst())return false;
            }
            pending.add(()->{
                if(!stageUnchangedReference(uri,tree,name,size,modified,true))
                    throw new IllegalStateException("Reference changed during scan");
            });
            return true;
        }
        void audio(String uri,String name,long modified,AudioHasher.Hashes hash,AudioMetadata.Value tags){
            pending.add(()->stageReference(tree,uri,name,hash.size,modified,hash,tags));
        }
        void flushIfFull(){if(pending.size()>=64)flush();}
        void flush(){
            if(pending.isEmpty())return;
            synchronized(Store.this){
                SQLiteDatabase db=getWritableDatabase();db.beginTransactionNonExclusive();
                try{
                    for(Runnable write:pending)write.run();
                    db.setTransactionSuccessful();
                }finally{db.endTransaction();}
            }
            pending.clear();
        }
    }
    synchronized boolean stageUnchangedReference(String uri,String tree,String name,long size,long modified,boolean requireHash) {
        if (modified <= 0) return false;
        SQLiteDatabase db = getWritableDatabase();
        try(android.database.sqlite.SQLiteStatement stage=db.compileStatement(
                "INSERT OR REPLACE INTO reference_stage SELECT uri,?,name,size,modified,full_hash,audio_hash,md5,metadata_json,duration_ms,acoustic_signature,acoustic_version FROM reference_files WHERE uri=? AND size=? AND modified=? AND name=?"
                        +(requireHash?" AND full_hash<>''":""))){
            stage.bindString(1,tree);stage.bindString(2,uri);stage.bindLong(3,size);
            stage.bindLong(4,modified);stage.bindString(5,name);
            return stage.executeUpdateDelete()>0;
        }
    }
    synchronized void stageReference(String tree,String uri,String name,long size,long modified,AudioHasher.Hashes hash,AudioMetadata.Value metadata) {
        ContentValues v = new ContentValues(); v.put("tree_uri",tree);v.put("uri",uri);v.put("name",name);
        v.put("size",size);v.put("modified",modified);v.put("full_hash",hash.fullSha256);v.put("audio_hash",hash.audioSha256);
        v.put("md5",hash.md5);v.put("metadata_json",metadata.toJson().toString());v.put("duration_ms",metadata.durationMs);
        if(getWritableDatabase().insertWithOnConflict("reference_stage",null,v,SQLiteDatabase.CONFLICT_REPLACE)==-1)
            throw new android.database.sqlite.SQLiteException("Reference staging failed");
    }
    private static void invalidateReferenceDecisions(SQLiteDatabase db,String where,String[] args) {
        String refs="SELECT 'reference:'||uri FROM reference_files"+where;
        db.delete("identities","uri IN ("+refs+")",args);
        db.execSQL("UPDATE songs SET status='new',local_uri='',downloaded_at=0,duplicate_of='',duplicate_kind='',duplicate_reason='',error='' WHERE status='duplicate' AND local_uri IN ("+refs+")",args);
    }
    /** Replace only the selected external folder; partial scans keep earlier evidence. */
    synchronized void finishReferenceScan(String tree,boolean complete) {
        finishReferenceScan(tree,complete,-1);
    }
    synchronized void finishReferenceScan(String tree,boolean complete,int stoppedCount) {
        SQLiteDatabase db=getWritableDatabase();db.beginTransaction();
        try {
            // Discard only decisions whose actual remembered file was removed or changed.
            String changed = " WHERE uri IN (SELECT r.uri FROM reference_files r JOIN reference_stage s ON r.uri=s.uri WHERE r.full_hash<>s.full_hash OR r.metadata_json<>s.metadata_json OR r.name<>s.name"
                    +" OR (s.full_hash='' AND (r.size<>s.size OR r.modified<>s.modified OR s.modified<=0)))"
                    +(complete?" OR (tree_uri=? AND uri NOT IN (SELECT uri FROM reference_stage))":"");
            String[] args = complete?new String[]{tree}:new String[0];
            invalidateReferenceDecisions(db,changed,args);
            db.delete("reference_files",changed.substring(7),args);
            // INSERT OR IGNORE retains unchanged evidence and its cached acoustic analysis.
            db.execSQL("INSERT OR IGNORE INTO reference_files SELECT * FROM reference_stage");
            db.execSQL("UPDATE reference_files SET modified=(SELECT modified FROM reference_stage WHERE uri=reference_files.uri),size=(SELECT size FROM reference_stage WHERE uri=reference_files.uri) WHERE uri IN (SELECT uri FROM reference_stage)");
            db.delete("reference_stage",null,null);
            if(stoppedCount>=0){
                db.execSQL("INSERT OR REPLACE INTO state(key,value) VALUES('referenceLastScan',?),('referenceLastCount',?),('referenceLastResult',?)",
                        new Object[]{Long.toString(System.currentTimeMillis()),Integer.toString(stoppedCount),
                                AppText.format(AppText.reference_scan_stopped_count,stoppedCount)});
            }
            try{
                long count=0;
                try(Cursor c=db.rawQuery("SELECT COUNT(*) FROM reference_files WHERE tree_uri=?",new String[]{tree})){if(c.moveToFirst())count=c.getLong(0);}
                JSONObject scanned=scannedReferenceFolders();
                scanned.put(tree,new JSONObject().put("name",readState("referenceTreeName","")).put("count",count)
                        .put("complete",complete).put("checkedAt",System.currentTimeMillis()));
                ContentValues record=new ContentValues();record.put("key","referenceScannedFolders");record.put("value",scanned.toString());
                db.insertWithOnConflict("state",null,record,SQLiteDatabase.CONFLICT_REPLACE);
            }catch(org.json.JSONException impossible){throw new IllegalStateException(impossible);}
            db.execSQL("INSERT OR REPLACE INTO state(key,value) VALUES('preparedCatalogAt','0')");
            db.setTransactionSuccessful();
        } finally {db.endTransaction();}
        songsChanged();
    }
    synchronized void recheckReferenceMatches(){
        SQLiteDatabase db=getWritableDatabase();
        db.beginTransaction();
        try{
            invalidateReferenceDecisions(db,"",new String[0]);
            db.execSQL("INSERT OR REPLACE INTO state(key,value) VALUES('preparedCatalogAt','0')");
            db.setTransactionSuccessful();
        }finally{db.endTransaction();}
        songsChanged();
    }
    synchronized void discardReferenceStage() {getWritableDatabase().delete("reference_stage",null,null);}
    /** Scope is only the independent external reference catalog. Never delete music or delivery records. */
    synchronized void clearReferenceIndex() {
        SQLiteDatabase db=getWritableDatabase();db.beginTransaction();
        try {
            invalidateReferenceDecisions(db,"",new String[0]);
            db.delete("reference_files",null,null); db.delete("reference_stage",null,null);
            // The scan status is separate; resetting cannot leave a stale summary.
            db.execSQL("DELETE FROM state WHERE key IN ('referenceLastScan','referenceLastResult','referenceLastCount','referenceScannedFolders','referenceIndexSync')");
            db.execSQL("INSERT OR REPLACE INTO state(key,value) VALUES('preparedCatalogAt','0')");
            db.setTransactionSuccessful();
        } finally {db.endTransaction();}
        songsChanged();
    }
    synchronized AudioFile referenceAudio(String ref) {
        if (!referenceRef(ref)) return null;
        try(Cursor row=getReadableDatabase().rawQuery("SELECT name,metadata_json,duration_ms,acoustic_version,size,modified FROM reference_files WHERE uri=?",new String[]{referencePath(ref)})){
            return row.moveToFirst()?new AudioFile(ref,row.getString(0),AudioMetadata.fromJson(row.getString(1)).duration(row.getLong(2)),row.getInt(3),row.getLong(4),row.getLong(5)):null;
        }
    }
    synchronized String referenceFingerprint(String ref) {
        try(Cursor row=getReadableDatabase().rawQuery("SELECT acoustic_signature FROM reference_files WHERE uri=? AND acoustic_version=?",new String[]{referencePath(ref),Integer.toString(AcousticFingerprint.ANALYSIS_VERSION)})){
            return row.moveToFirst()?row.getString(0):"";
        }
    }
    synchronized void recordReferenceFingerprint(String ref,AcousticFingerprint.Result analysis) {
        ContentValues v=new ContentValues();v.put("acoustic_signature",analysis.signature);v.put("acoustic_version",AcousticFingerprint.ANALYSIS_VERSION);
        if(analysis.durationMs>0)v.put("duration_ms",analysis.durationMs);
        getWritableDatabase().update("reference_files",v,"uri=?",new String[]{referencePath(ref)});
    }
    private String referenceHash(String column,String hash) {
        if(hash==null||hash.isEmpty())return "";
        try(Cursor c=getReadableDatabase().rawQuery("SELECT uri FROM reference_files WHERE "+column+"=? LIMIT 1",new String[]{hash})){
            return c.moveToFirst()?"reference:"+c.getString(0):"";
        }
    }
    synchronized String referenceNameSize(String name,long bytes){
        if(name==null||name.isEmpty()||bytes<=0)return "";
        try(Cursor c=getReadableDatabase().rawQuery("SELECT uri FROM reference_files WHERE name=? AND size=? LIMIT 1",
                new String[]{name,Long.toString(bytes)})){
            return c.moveToFirst()?"reference:"+c.getString(0):"";
        }
    }
    synchronized String referenceMd5Uri(String hash) {return referenceHash("md5",hash);}
    synchronized String referenceDuplicateUri(AudioHasher.Hashes hashes,boolean compareAudio) {
        String full=referenceHash("full_hash",hashes.fullSha256);
        return !compareAudio||!full.isEmpty()?full:referenceHash("audio_hash",hashes.audioSha256);
    }

    private static void checkLookup(java.util.function.BooleanSupplier cancelled) throws InterruptedException {
        if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean()) throw new InterruptedException(AppText.duplicate_detector_check);
    }
    /** Rebuild legacy metadata keys only once; subsequent work touches changed records only.
     * No destination traversal or acoustic decoding occurs here. */
    synchronized void prepareDuplicateLookup(java.util.function.BooleanSupplier cancelled) throws InterruptedException {
        SQLiteDatabase db = getWritableDatabase();
        if (!"10".equals(readState("duplicateLookupVersion", ""))) {
            checkLookup(cancelled);
            db.beginTransaction();
            try {
                db.execSQL("DELETE FROM duplicate_lookup");
                db.execSQL("INSERT OR IGNORE INTO duplicate_dirty(ref) SELECT uri FROM files");
                db.execSQL("INSERT OR IGNORE INTO duplicate_dirty(ref) SELECT 'history:'||history_id FROM download_history");
                db.execSQL("INSERT OR IGNORE INTO duplicate_dirty(ref) SELECT 'reference:'||uri FROM reference_files");
                db.execSQL("INSERT OR REPLACE INTO state(key,value) VALUES('duplicateLookupVersion','10')");
                db.setTransactionSuccessful();
            } finally { db.endTransaction(); }
        }
        for (;;) {
            checkLookup(cancelled);
            List<String> refs = new ArrayList<>(96);
            try (Cursor rows = db.rawQuery("SELECT ref FROM duplicate_dirty LIMIT 96", null)) {
                while (rows.moveToNext()) refs.add(rows.getString(0));
            }
            if (refs.isEmpty()) return;
            db.beginTransaction();
            try (android.database.sqlite.SQLiteStatement clear=db.compileStatement("DELETE FROM duplicate_lookup WHERE ref=?");
                 android.database.sqlite.SQLiteStatement insert=db.compileStatement(
                         "INSERT OR IGNORE INTO duplicate_lookup(lookup_key,ref) VALUES(?,?)");
                 android.database.sqlite.SQLiteStatement done=db.compileStatement("DELETE FROM duplicate_dirty WHERE ref=?")) {
                for (String ref : refs) {
                    checkLookup(cancelled);
                    clear.bindString(1,ref);
                    clear.executeUpdateDelete();
                    DuplicateDetector.Evidence candidate = duplicateEvidence(ref);
                    if (candidate != null) {
                        Set<String> keys = new LinkedHashSet<>(MusicIdentity.evidenceArtistKeys(candidate.profiles));
                        keys.addAll(MusicIdentity.evidenceTitleKeys(candidate.profiles));
                        CatalogDuplicateMatch.addDurationHints(keys,candidate.file.metadata.durationMs);
                        if(candidate.origin!=null)CatalogDuplicateMatch.addReleaseHints(keys,candidate.origin);
                        if(candidate.file.size>0)keys.add("a:bytes:"+candidate.file.size);
                        insert.bindString(2,ref);
                        for (String key : keys) {
                            insert.bindString(1,key);
                            insert.execute();
                        }
                    }
                    done.bindString(1,ref);
                    done.executeUpdateDelete();
                }
                db.setTransactionSuccessful();
            } finally { db.endTransaction(); }
        }
    }
    synchronized DuplicateDetector.Evidence duplicateEvidence(String ref) {
        if (referenceRef(ref)) {
            AudioFile file = referenceAudio(ref);
            return file == null ? null : new DuplicateDetector.Evidence(file, null);
        }
        if (ref.startsWith("history:")) {
            DownloadHistory h = historyRecord(ref);
            if (h == null) return null;
            Song source;
            try { source = h.snapshotSong(); } catch (IllegalStateException invalid) { source = null; }
            return new DuplicateDetector.Evidence(new AudioFile(h.ref, h.name, h.metadata, h.acousticVersion, 0, 0), source);
        }
        AudioFile file = audioFile(ref);
        return file == null ? null : new DuplicateDetector.Evidence(file, savedMetadata(ref));
    }
    /** Retrieve only indexed matching clues; never construct a complete in-memory history.
     * Exact/phonetic and spelling hints are merely retrieval criteria. Final judgment
     * still uses all independent evidence and duration. */
    synchronized List<String> duplicateRefs(Set<String> titleKeys, Set<String> artistKeys,
                                            java.util.function.BooleanSupplier cancelled) throws InterruptedException {
        if (titleKeys.isEmpty() || artistKeys != null && artistKeys.isEmpty()) return Collections.emptyList();
        prepareDuplicateLookup(cancelled);
        SQLiteDatabase db = getReadableDatabase();
        List<String> titles = new ArrayList<>(titleKeys), artists = artistKeys == null ? Collections.emptyList() : new ArrayList<>(artistKeys);
        Set<String> refs = new LinkedHashSet<>();
        Map<String,Integer> titleScores = new HashMap<>();
        // For longer titles, trigrams plus exact/phonetic hints avoid enormous
        // two-character unions. Short titles retain bigram hints.
        boolean hasTrigram = titles.stream().anyMatch(k -> k.startsWith("t:g3:"));
        if (hasTrigram && titles.size() > 14) titles.removeIf(k -> k.startsWith("t:g2:"));
        for (int i = 0; i < titles.size(); i += 250) {
            List<String> batch = titles.subList(i, Math.min(i + 250, titles.size()));
            String sql = "SELECT DISTINCT ref FROM duplicate_lookup WHERE lookup_key IN (" + String.join(",", Collections.nCopies(batch.size(), "?")) + ")";
            if (artistKeys == null) {
                checkLookup(cancelled);
                try (Cursor rows = db.rawQuery(sql, batch.toArray(new String[0]))) {
                    while (rows.moveToNext()) { checkLookup(cancelled); refs.add(rows.getString(0)); }
                }
            } else for (int j = 0; j < artists.size(); j += 250) {
                checkLookup(cancelled);
                List<String> artistBatch = artists.subList(j, Math.min(j + 250, artists.size()));
                List<String> args = new ArrayList<>(batch); args.addAll(artistBatch);
                String query = sql.replace("SELECT DISTINCT ref", "SELECT ref,COUNT(*)")
                        + " AND ref IN (SELECT ref FROM duplicate_lookup WHERE lookup_key IN ("
                        + String.join(",", Collections.nCopies(artistBatch.size(), "?")) + ")) GROUP BY ref";
                try (Cursor rows = db.rawQuery(query, args.toArray(new String[0]))) {
                    while (rows.moveToNext()) {
                        checkLookup(cancelled);
                        String ref = rows.getString(0);
                        refs.add(ref);
                        titleScores.merge(ref,rows.getInt(1),Integer::sum);
                    }
                }
            }
        }
        List<String> ordered = new ArrayList<>(refs);
        ordered.sort((a,b) -> {
            // Rank likely metadata matches first without excluding any candidate.
            if (artistKeys != null) {
                int score = Integer.compare(titleScores.getOrDefault(b,0),titleScores.getOrDefault(a,0));
                if (score != 0) return score;
            }
            boolean ah = a.startsWith("history:"), bh = b.startsWith("history:");
            if (ah != bh) return ah ? 1 : -1;
            return ah ? Long.compare(DownloadHistory.identifier(b), DownloadHistory.identifier(a)) : a.compareTo(b);
        });
        return ordered;
    }

    private static void backfillDownloadedHistory(SQLiteDatabase db, String uri) {
        String where = "s.status='downloaded' AND s.source<>'local' AND s.downloaded_at>0"
                + " AND (s.local_uri LIKE 'file:%' OR s.local_uri LIKE 'content:%')"
                + " AND NOT EXISTS(SELECT 1 FROM download_history h WHERE h.song_id=s.id AND h.original_uri=s.local_uri AND h.downloaded_at=s.downloaded_at)";
        if (uri != null) where += " AND s.local_uri=?";
        try (Cursor rows = db.rawQuery("SELECT s.id,s.json,s.local_uri,s.downloaded_at FROM songs s WHERE " + where,
                uri == null ? null : new String[]{uri})) {
            while (rows.moveToNext()) {
                try {
                    Song song = Song.fromJson(new JSONObject(rows.getString(1)));
                    if (rows.getString(0).equals(song.id)) insertDownloadedHistory(db, song, rows.getString(2), rows.getLong(3), true);
                } catch (org.json.JSONException invalid) { /* Preserve an unreadable legacy row; never invent a successful identity. */ }
            }
        }
    }

    private static void insertDownloadedHistory(SQLiteDatabase db, Song song, String uri, long downloadedAt, boolean legacy) {
        if ("local".equals(song.source) || uri == null || !(uri.startsWith("file:") || uri.startsWith("content:"))) return;
        try (Cursor prior = db.rawQuery("SELECT 1 FROM download_history WHERE song_id=? AND original_uri=? AND downloaded_at=?",
                new String[]{song.id, uri, Long.toString(downloadedAt)})) { if (prior.moveToFirst()) return; }
        String name = DuplicateLog.fileName(uri), fullHash = "", audioHash = "", md5 = song.md5;
        String signature = ""; int acousticVersion = 0; long size = song.size;
        AudioMetadata.Value metadata = AudioMetadata.empty().fallback(song);
        try (Cursor file = db.rawQuery("SELECT name,metadata_json,size,full_hash,audio_hash,md5,acoustic_signature,acoustic_version,duration_ms FROM files WHERE uri=?",
                new String[]{uri})) {
            // A legacy files row might already describe a replacement. Only an
            // independently retained source checksum can tie those bytes to the
            // old delivery. Otherwise retain source identity/metadata, not invented audio evidence.
            if (file.moveToFirst() && (!legacy || (!song.md5.isEmpty() && song.md5.equalsIgnoreCase(file.getString(5))))) {
                name = file.getString(0); metadata = AudioMetadata.fromJson(file.getString(1)).duration(file.getLong(8)).fallback(song);
                size = file.getLong(2); fullHash = file.getString(3); audioHash = file.getString(4); md5 = file.getString(5);
                signature = file.getString(6); acousticVersion = file.getInt(7);
            }
        }
        if (name.isEmpty()) name = song.title;
        ContentValues value = new ContentValues(); value.put("song_id", song.id); value.put("remote_identity", remoteIdentity(song));
        value.put("song_json", song.toJson().toString()); value.put("metadata_json", metadata.toJson().toString());
        value.put("original_uri", uri); value.put("original_name", name); value.put("downloaded_at", downloadedAt); value.put("size", size);
        value.put("full_hash", fullHash); value.put("audio_hash", audioHash); value.put("md5", md5);
        value.put("acoustic_signature", signature); value.put("acoustic_version", acousticVersion); value.put("duration_ms", metadata.durationMs);
        value.put("legacy", legacy ? 1 : 0); db.insertOrThrow("download_history", null, value);
    }

    private static void createSearchTable(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE search_results(id TEXT PRIMARY KEY, json TEXT NOT NULL, query TEXT NOT NULL, position INTEGER NOT NULL, handled_sequence INTEGER NOT NULL DEFAULT 0, sort_title TEXT NOT NULL DEFAULT '', sort_artist TEXT NOT NULL DEFAULT '', sort_album TEXT NOT NULL DEFAULT '', sort_date INTEGER NOT NULL DEFAULT 0, sort_size INTEGER NOT NULL DEFAULT 0, sort_duration INTEGER NOT NULL DEFAULT 0, group_key TEXT NOT NULL DEFAULT '')");
        db.execSQL("CREATE INDEX search_results_position ON search_results(query, position)");
        db.execSQL("CREATE INDEX search_results_group ON search_results(query,group_key)");
    }

    private static String searchGroupKey(Song song) {
        String prepared=PreparedDuplicates.indexKey(song);
        if(!prepared.isEmpty())return prepared;
        JSONObject analysis=song.catalogAnalysis;
        return analysis==null?"":analysis.optString("group","");
    }
    private static final java.util.regex.Pattern TRACK_PREFIX=java.util.regex.Pattern.compile("^\\s*\\d{1,3}[.)_-]\\s+");
    private static final java.util.regex.Pattern SORT_NUMBER=java.util.regex.Pattern.compile("[0-9]+");
    static String sortText(String text) {
        String value=MusicIdentity.normalize(text).replace('ך','כ').replace('ם','מ').replace('ן','נ').replace('ף','פ').replace('ץ','צ');
        java.util.regex.Matcher m=SORT_NUMBER.matcher(value);
        StringBuffer out=new StringBuffer();
        while(m.find()){
            String n=m.group().replaceFirst("^0+(?!$)","");
            m.appendReplacement(out,"0"+(100000+n.length())+n);
        }
        m.appendTail(out);
        return out.toString();
    }
    static String titleKey(Song song){
        String t=TRACK_PREFIX.matcher(song.title).replaceFirst("");
        String[] parts=t.split("\\s+[-–—|:]\\s+",2);
        if(parts.length==2&&!song.artist.isEmpty()&&sortText(parts[0]).equals(sortText(song.artist)))t=parts[1];
        return sortText(t);
    }
    private static void searchSortValues(ContentValues v,Song song) {
        v.put("group_key",searchGroupKey(song));
        v.put("sort_title",titleKey(song));
        v.put("sort_artist",sortText(song.artist));
        v.put("sort_album",MusicIdentity.normalize(song.album));
        v.put("sort_date",song.date);
        v.put("sort_size",song.size>0?song.size:song.sizeEstimate);
        v.put("sort_duration",song.durationMs);
    }
    private static void migrateSearchSort(SQLiteDatabase db) {
        for(String field:new String[]{"title","artist","album"}) {
            db.execSQL("ALTER TABLE search_results ADD COLUMN sort_"+field+" TEXT NOT NULL DEFAULT ''");
        }
        for(String field:new String[]{"date","size","duration"}) {
            db.execSQL("ALTER TABLE search_results ADD COLUMN sort_"+field+" INTEGER NOT NULL DEFAULT 0");
        }
        refreshSearchSort(db);
    }
    private static void refreshSearchSort(SQLiteDatabase db) {
        try(Cursor rows=db.rawQuery("SELECT id,json FROM search_results ORDER BY id",null)) {
            while(rows.moveToNext())try {
                ContentValues values=new ContentValues();searchSortValues(values,Song.fromJson(new JSONObject(rows.getString(1))));
                values.remove("group_key");
                db.update("search_results",values,"id=?",new String[]{rows.getString(0)});
            } catch(org.json.JSONException malformed) { /* Preserve legacy result. */ }
        }
    }

    private static void createDuplicateTable(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE duplicate_events(event_id INTEGER PRIMARY KEY AUTOINCREMENT, song_json TEXT NOT NULL, song_id TEXT NOT NULL, existing_uri TEXT NOT NULL, existing_name TEXT NOT NULL, existing_metadata_json TEXT NOT NULL, kind TEXT NOT NULL, reason TEXT NOT NULL, created_at INTEGER NOT NULL, origin TEXT NOT NULL, resolution TEXT NOT NULL DEFAULT 'skipped', retry_uri TEXT NOT NULL DEFAULT '', search_text TEXT NOT NULL)");
        db.execSQL("CREATE INDEX duplicate_events_song ON duplicate_events(song_id,event_id)");
    }

    private static void createFailureTable(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE failure_events(event_id INTEGER PRIMARY KEY AUTOINCREMENT, song_json TEXT NOT NULL, song_id TEXT NOT NULL, created_at INTEGER NOT NULL, attempts INTEGER NOT NULL, reason TEXT NOT NULL, kind TEXT NOT NULL, origin TEXT NOT NULL, resolution TEXT NOT NULL DEFAULT 'failed', retry_uri TEXT NOT NULL DEFAULT '', search_text TEXT NOT NULL)");
        db.execSQL("CREATE INDEX failure_events_song ON failure_events(song_id,resolution)");
    }

    private static void createFilteredTable(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE filtered_events(event_id INTEGER PRIMARY KEY AUTOINCREMENT, song_json TEXT NOT NULL, song_id TEXT NOT NULL, created_at INTEGER NOT NULL, word TEXT NOT NULL, normalized_word TEXT NOT NULL, filter_kind TEXT NOT NULL DEFAULT 'word', reason TEXT NOT NULL, origin TEXT NOT NULL, resolution TEXT NOT NULL DEFAULT 'blocked', retry_uri TEXT NOT NULL DEFAULT '', search_text TEXT NOT NULL)");
        db.execSQL("CREATE UNIQUE INDEX filtered_events_unresolved ON filtered_events(song_id,filter_kind,normalized_word) WHERE resolution='blocked'");
    }

    interface CatalogMutation { void run() throws Exception; }

    synchronized void updateCatalog(CatalogMutation mutation) throws Exception {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            mutation.run();
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
            songsChanged();
        }
    }

    public synchronized void merge(List<Song> songs) {
        SQLiteDatabase db = getWritableDatabase(); db.beginTransaction();
        try {
            deactivateBotAliases(db, songs);
            List<Song> inputs=songs instanceof java.util.RandomAccess?songs:new ArrayList<>(songs);
            Map<String,BotObservation> observations=new HashMap<>();
            for(int index=0;index<inputs.size();index++){
                if(index%128==0){
                    observations.clear();
                    for(int i=index;i<Math.min(index+128,inputs.size());i++){
                        Song row=inputs.get(i);
                        if("bot".equals(row.source))observations.put(row.botKey(),null);
                    }
                    readBotObservations(db,observations);
                }
                Song song=withSourceObservation(db,inputs.get(index),observations);
                Song old = song(song.id);
                song.retainDriveDate(old);
                if(old!=null && old.url.equals(song.url) && old.revision.equals(song.revision)
                        && (song.size<=0||old.size<=0||song.size==old.size)
                        && (song.observedMd5.isEmpty()||old.observedMd5.isEmpty()||song.observedMd5.equalsIgnoreCase(old.observedMd5))) {
                    if(song.size==0){song.size=old.size;song.sizeLowerBound=old.sizeLowerBound;song.sizeCheckedAt=old.sizeCheckedAt;}
                    song.inheritSizeEstimate(old);
                    if(song.durationMs==0)song.durationMs=old.durationMs;
                    song.durationCheckedAt=Math.max(song.durationCheckedAt,old.durationCheckedAt);
                    song.retainRelease(old);
                    song.retainEvidence(old.fileEvidence);
                    if(song.observedMd5.isEmpty())song.observedMd5=old.observedMd5;
                    if(song.fileInfoMethod.isEmpty())song.fileInfoMethod=old.fileInfoMethod;
                    if(song.catalogAnalysis==null)song.catalogAnalysis=old.catalogAnalysis;
                    PreparedDuplicates.retain(song,old);
                }
                ContentValues v = new ContentValues(); v.put("source", song.source); v.put("json", song.toJson().toString());
                v.put("published", song.date); v.put("published_end", song.dateEnd); v.put("archive_month", song.archiveMonthId);
                v.put("updated", System.currentTimeMillis()); v.put("catalog_active", 1);
                if (db.update("songs", v, "id=?", new String[]{song.id}) == 0) {
                    v.put("id", song.id); db.insertOrThrow("songs", null, v);
                }
            }
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
        songsChanged();
    }
    /** A local archive provides candidates, not confirmation that a link is live.
     * Keep already-observed current rows and user history; never deactivate a
     * source because an offline archive is incomplete. */
    synchronized void mergeLocalCatalog(List<Song> local) {
        SQLiteDatabase db=getReadableDatabase();
        List<Song> merged=new ArrayList<>();
        for(Song archived:local) {
            Song existing=song(archived.id);
            if(existing==null||!existing.source.equals(archived.source)){merged.add(archived);continue;}
            if(existing.url.equals(archived.url)&&existing.revision.equals(archived.revision)) {
                if(archived.size>0&&(existing.size==0||archived.sizeCheckedAt>existing.sizeCheckedAt)){
                    existing.size=archived.size;existing.sizeCheckedAt=archived.sizeCheckedAt;existing.fileInfoMethod=archived.fileInfoMethod;
                }
                if(existing.durationMs==0)existing.durationMs=archived.durationMs;
                existing.inheritSizeEstimate(archived);
                if(existing.catalogAnalysis==null)existing.catalogAnalysis=archived.catalogAnalysis;
                if(existing.observedMd5.isEmpty())existing.observedMd5=archived.observedMd5;
                if(existing.md5.isEmpty())existing.md5=archived.md5;
                PreparedDuplicates.retain(existing,archived);
            }
            existing.retainDriveDate(archived);
            if(existing.date<=0&&archived.date>0){
                existing.date=archived.date;existing.dateEnd=archived.dateEnd;existing.dateKind=archived.dateKind;
                existing.archiveMonthId=archived.archiveMonthId;existing.archiveMonthLabel=archived.archiveMonthLabel;
            }
            merged.add(existing);
        }
        merge(merged);
    }

    public synchronized void mergeCatalog(List<Song> songs, JSONArray sourceStates) {
        mergeCatalog(songs, sourceStates, Collections.emptyList());
    }
    public synchronized void mergeCatalog(List<Song> songs, JSONArray sourceStates, List<BotArchive.Snapshot> snapshots) {
        SQLiteDatabase db = getWritableDatabase(); db.beginTransaction();
        try {
            for (int i = 0; i < sourceStates.length(); i++) {
                JSONObject source = sourceStates.optJSONObject(i);
                // Bot discovery is scoped to requested archive months. A refresh
                // must not erase another month's pending or quota-deferred work.
                if (source != null && !"bot".equals(source.optString("id"))
                        && (source.optString("status").equals("ok") || source.optString("status").equals("partial")))
                    db.execSQL("UPDATE songs SET catalog_active=0 WHERE source=?", new Object[]{source.optString("id")});
            }
            acceptBotSnapshots(db, snapshots);
            merge(songs); db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
    }
    /** A short fresh-items poll must never deactivate the older download backlog. */
    public synchronized void mergeIncremental(List<Song> songs) {
        mergeIncremental(songs, Collections.emptyList());
    }
    public synchronized void mergeIncremental(List<Song> songs, List<BotArchive.Snapshot> snapshots) { mergeIncremental(songs, snapshots, 0); }
    public synchronized void mergeIncremental(List<Song> songs, List<BotArchive.Snapshot> snapshots, long newSince) {
        SQLiteDatabase db = getWritableDatabase(); db.beginTransaction();
        try {
            acceptBotSnapshots(db, snapshots, newSince);
            Map<String, Set<String>> driveVersions = new HashMap<>();
            for (Song song : songs) if ("drive".equals(song.source) && !song.driveId.isEmpty())
                driveVersions.computeIfAbsent(song.driveId, ignored -> new HashSet<>()).add(song.id);
            List<String> obsolete = new ArrayList<>();
            if (!driveVersions.isEmpty()) {
                try (Cursor rows = db.query("songs", new String[]{"id", "json"},
                        "source='drive' AND catalog_active=1", null, null, null, null)) {
                    while (rows.moveToNext()) {
                        try {
                            JSONObject value = new JSONObject(rows.getString(1));
                            Set<String> latest = driveVersions.get(value.optString("driveId"));
                            if (latest != null && !latest.contains(rows.getString(0))) obsolete.add(rows.getString(0));
                        } catch (org.json.JSONException malformed) { /* Keep unrelated legacy rows untouched. */ }
                    }
                }
                for (int start = 0; start < obsolete.size(); start += 500) {
                    List<String> part = obsolete.subList(start, Math.min(start + 500, obsolete.size()));
                    db.execSQL("UPDATE songs SET catalog_active=0 WHERE id IN ("
                            + String.join(",", Collections.nCopies(part.size(), "?")) + ")", part.toArray());
                }
            }
            merge(songs); db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
    }

    /** The first complete month is a baseline, never an invented publication date. */
    private static void acceptBotSnapshots(SQLiteDatabase db, List<BotArchive.Snapshot> snapshots) { acceptBotSnapshots(db, snapshots, 0); }
    private static void acceptBotSnapshots(SQLiteDatabase db, List<BotArchive.Snapshot> snapshots, long newSince) {
        if (snapshots == null || snapshots.isEmpty()) return;
        boolean newBaseline = false;
        if (newSince > 0) try (Cursor baseline = db.rawQuery("SELECT value FROM state WHERE key='newBotBaseline'", null)) {
            newBaseline = baseline.moveToFirst() && Long.toString(newSince).equals(baseline.getString(0));
        }
        Map<String, Set<String>> memberships = new LinkedHashMap<>();
        Map<String, Long> firstObservations = new LinkedHashMap<>();
        Set<String> observedAfterBaseline = new HashSet<>();
        Map<String, Long> confirmedArrivalDays = new HashMap<>();
        java.time.ZoneId israel = java.time.ZoneId.of("Asia/Jerusalem");
        for (BotArchive.Snapshot snapshot : snapshots) {
            if (snapshot == null || snapshot.month == null || snapshot.month.id.isEmpty()
                    || snapshot.month.start <= 0 || snapshot.month.end < snapshot.month.start
                    || snapshot.observedAt <= 0 || snapshot.driveIds == null
                    || memberships.containsKey(snapshot.month.id))
                throw new IllegalArgumentException("Invalid complete archive snapshot");
            boolean baselineExists;
            long previousScan = 0;
            try (Cursor prior = db.rawQuery("SELECT refreshed_at FROM source_snapshots WHERE source='bot' AND scope=?",
                    new String[]{snapshot.month.id})) {
                baselineExists = prior.moveToFirst();
                if (baselineExists) previousScan = prior.getLong(0);
            }
            LocalDate today = java.time.Instant.ofEpochMilli(snapshot.observedAt).atZone(israel).toLocalDate();
            String yesterdayKey = "bot-observation-il:" + snapshot.month.id + ":" + today.minusDays(1);
            boolean checkedYesterday = previousScan > 0 && java.time.Instant.ofEpochMilli(previousScan)
                    .atZone(israel).toLocalDate().equals(today.minusDays(1));
            if (!checkedYesterday) try (Cursor priorDay = db.rawQuery("SELECT 1 FROM state WHERE key=?", new String[]{yesterdayKey})) {
                checkedYesterday = priorDay.moveToFirst();
            }
            long arrivalDay = today.atStartOfDay(israel).toInstant().toEpochMilli();
            checkedYesterday = checkedYesterday && snapshot.month.end >= arrivalDay && snapshot.month.start <= snapshot.observedAt;
            if (newSince > 0) baselineExists = newBaseline;
            Set<String> members = new LinkedHashSet<>();
            for (String identity : snapshot.driveIds) {
                if (identity == null || identity.isEmpty()) throw new IllegalArgumentException("Missing archive identity");
                members.add(identity);
                Long prior = firstObservations.get(identity);
                firstObservations.put(identity, prior == null ? snapshot.observedAt : Math.min(prior, snapshot.observedAt));
                if (baselineExists) observedAfterBaseline.add(identity);
                if (checkedYesterday) confirmedArrivalDays.put(identity, arrivalDay);
            }
            memberships.put(snapshot.month.id, members);
        }
        for (Map.Entry<String, Long> observation : firstObservations.entrySet()) {
            ContentValues value = new ContentValues(); value.put("source", "bot"); value.put("identity", observation.getKey());
            value.put("first_seen", observation.getValue()); value.put("observed_new", observedAfterBaseline.contains(observation.getKey()) ? 1 : 0);
            // Stable Drive identity survives renamed aliases, removals and reappearances.
            long inserted = db.insertWithOnConflict("source_seen", null, value, SQLiteDatabase.CONFLICT_IGNORE);
            Long arrival = confirmedArrivalDays.get(observation.getKey());
            if (inserted != -1 && arrival != null)
                db.execSQL("INSERT OR IGNORE INTO state(key,value) VALUES(?,?)",
                        new Object[]{"bot-arrival:" + observation.getKey(), Long.toString(arrival)});
        }
        for (BotArchive.Snapshot snapshot : snapshots) {
            Set<String> members = memberships.get(snapshot.month.id);
            db.delete("source_snapshot_items", "source='bot' AND scope=?", new String[]{snapshot.month.id});
            for (String identity : members) {
                ContentValues value = new ContentValues(); value.put("source", "bot"); value.put("scope", snapshot.month.id); value.put("identity", identity);
                db.insertOrThrow("source_snapshot_items", null, value);
            }
            ContentValues state = new ContentValues(); state.put("source", "bot"); state.put("scope", snapshot.month.id); state.put("refreshed_at", snapshot.observedAt);
            state.put("month_start", snapshot.month.start); state.put("month_end", snapshot.month.end); state.put("month_label", snapshot.month.label);
            db.insertWithOnConflict("source_snapshots", null, state, SQLiteDatabase.CONFLICT_REPLACE);
            java.time.LocalDate day = java.time.Instant.ofEpochMilli(snapshot.observedAt).atZone(java.time.ZoneId.systemDefault()).toLocalDate();
            db.execSQL("INSERT OR REPLACE INTO state(key,value) VALUES(?,?)", new Object[]{"bot-observation:" + snapshot.month.start + ":" + day, Long.toString(snapshot.observedAt)});
            LocalDate israelDay = java.time.Instant.ofEpochMilli(snapshot.observedAt).atZone(israel).toLocalDate();
            db.execSQL("INSERT OR IGNORE INTO state(key,value) VALUES(?,?)",
                    new Object[]{"bot-observation-il:" + snapshot.month.id + ":" + israelDay, Long.toString(snapshot.observedAt)});
        }
        if (newSince > 0 && !newBaseline)
            db.execSQL("INSERT OR REPLACE INTO state(key,value) VALUES('newBotBaseline',?)", new Object[]{Long.toString(newSince)});
        // Reconcile only after all accepted memberships are replaced. A file
        // can appear in several source months; removal from one does not erase
        // the remaining verified month or its pending download.
        for (BotArchive.Snapshot snapshot : snapshots) {
            List<String> unavailable = new ArrayList<>();
            List<Song> restored = new ArrayList<>();
            try (Cursor prior = db.rawQuery("SELECT id,json FROM songs WHERE source='bot' AND archive_month=? AND catalog_active=1",
                    new String[]{snapshot.month.id})) {
                while (prior.moveToNext()) {
                    try {
                        Song song = Song.fromJson(new JSONObject(prior.getString(1)));
                        ArchiveMembership remaining = knownBotMonth(db, song.botKey(), song.archiveMonthId);
                        if (remaining == null) unavailable.add(prior.getString(0));
                        else if (!song.archiveMonthId.equals(remaining.id)) {
                            applyArchiveMembership(song, remaining); restored.add(song);
                        }
                    } catch (org.json.JSONException malformed) { /* Existing malformed rows remain isolated. */ }
                }
            }
            for (String id : unavailable) db.execSQL("UPDATE songs SET catalog_active=0 WHERE id=?", new Object[]{id});
            for (Song song : restored) {
                ContentValues row = new ContentValues(); row.put("json", song.toJson().toString()); row.put("published", song.date);
                row.put("published_end", song.dateEnd); row.put("archive_month", song.archiveMonthId);
                db.update("songs", row, "id=?", new String[]{song.id});
            }
        }
    }

    boolean hasUncertainBotMonth(long from,long to,java.time.ZoneId zone) {
        return SearchArchive.get(context).hasUncertainBotMonth(this,from,to,zone);
    }

    boolean hasUncertainBotDateSearch(long from,long to,java.time.ZoneId zone) {
        return SearchArchive.get(context).hasUncertainBotMonth(this,from,to,zone,true);
    }

    public synchronized boolean hasBotObservationDays(long monthStart, LocalDate from, LocalDate to) {
        // Need a preceding baseline and an observation for every requested day.
        // A single monthly snapshot never claims daily coverage.
        java.time.ZoneId zone = java.time.ZoneId.systemDefault();
        String prefix = "bot-observation:" + monthStart + ":";
        LocalDate day = from.minusDays(1);
        for (; !day.isAfter(to); day = day.plusDays(1)) {
            if (readState(prefix + day, "").isEmpty()) return false;
        }
        return true;
    }
    synchronized Song observedBotSong(Song song) { return withSourceObservation(getReadableDatabase(), song); }
    boolean matchesSettingsDate(AppSettings settings, Song song) {
        if (!settings.matchesUpdate(song)) return false;
        if (!"bot".equals(song.source) || !"archive-month".equals(song.dateKind)) return true;
        if (settings.continuousUpdates && settings.matchesFutureBot(song)) return true;
        if (settings.newOnly()) return !settings.continuousUpdates;
        if (settings.continuousUpdates && !settings.matchesHistory(song)) return false;
        if (song.date <= 0 || song.dateEnd < song.date) return false;
        long from = settings.continuousUpdates ? settings.historyStart() : settings.earliestDate();
        long to = settings.continuousUpdates ? settings.historyEnd() : settings.latestDate();
        int kind = settings.botMonthPolicy.computeIfAbsent(song.archiveMonthId + ":" + song.date + ":" + from + ":" + to, ignored ->
                BotRangePolicy.classification(this, song.date, song.dateEnd, from, to));
        if (kind == BotRangePolicy.FULL) return true;
        if (kind == BotRangePolicy.OBSERVED) return BotRangePolicy.observedWithin(song, from, to);
        return BotRangePolicy.INCLUDE.equals(BotRangePolicy.choice(this, settings));
    }

    private static final class ArchiveMembership {
        final String id, label;
        final long start, end;
        ArchiveMembership(String id, String label, long start, long end) { this.id = id; this.label = label; this.start = start; this.end = end; }
    }
    private static ArchiveMembership knownBotMonth(SQLiteDatabase db, String driveId, String preferred) {
        if (driveId.isEmpty()) return null;
        try (Cursor month = db.rawQuery("SELECT s.scope,s.month_label,s.month_start,s.month_end FROM source_snapshot_items i"
                + " JOIN source_snapshots s ON s.source=i.source AND s.scope=i.scope WHERE i.source='bot' AND i.identity=?"
                + " ORDER BY CASE WHEN s.scope=? THEN 0 ELSE 1 END,s.month_start DESC LIMIT 1", new String[]{driveId, preferred})) {
            return month.moveToFirst() ? new ArchiveMembership(month.getString(0), month.getString(1), month.getLong(2), month.getLong(3)) : null;
        }
    }
    private static void applyArchiveMembership(Song song, ArchiveMembership month) {
        if (song.date <= 0 || "archive-month".equals(song.dateKind)) {
            song.date = month.start; song.dateEnd = month.end; song.dateKind = "archive-month";
        }
        song.archiveMonthId = month.id; song.archiveMonthLabel = month.label;
        song.reconcileBotUploadDate();
    }

    private static final class BotObservation {
        final long firstSeen;
        final boolean observedNew;
        final Long arrival;
        BotObservation(Cursor row){
            firstSeen=row.getLong(1);
            observedNew=row.getInt(2)!=0;
            arrival=row.isNull(3)?null:row.getLong(3);
        }
    }

    // One indexed read per bounded group instead of separate first-seen and
    // arrival lookups for each song. Only retain these inside the transaction.
    private static void readBotObservations(SQLiteDatabase db,Map<String,BotObservation> observations){
        if(observations.isEmpty())return;
        String marks=String.join(",",Collections.nCopies(observations.size(),"?"));
        String sql="SELECT o.identity,o.first_seen,o.observed_new,a.value FROM source_seen o "
                +"LEFT JOIN state a ON a.key='bot-arrival:'||o.identity "
                +"WHERE o.source='bot' AND o.identity IN ("+marks+")";
        try(Cursor rows=db.rawQuery(sql,observations.keySet().toArray(new String[0]))){
            while(rows.moveToNext())observations.put(rows.getString(0),new BotObservation(rows));
        }
    }

    private static Song withSourceObservation(SQLiteDatabase db, Song incoming) {
        return withSourceObservation(db,incoming,null);
    }
    private static Song withSourceObservation(SQLiteDatabase db,Song incoming,Map<String,BotObservation> observations){
        if (!"bot".equals(incoming.source)) return incoming;
        Song song = Song.fromJson(incoming.toJson());
        // A manual name-search result may carry less date metadata than an
        // already verified archive row. Completing it must retain that precision.
        if (song.date <= 0 && song.archiveMonthId.isEmpty()) {
            try (Cursor prior = db.rawQuery("SELECT json FROM songs WHERE id=? AND source='bot'", new String[]{song.id})) {
                if (prior.moveToFirst()) try {
                    Song known = Song.fromJson(new JSONObject(prior.getString(0)));
                    if (!song.botKey().isEmpty() && song.botKey().equals(known.botKey()) && !known.archiveMonthId.isEmpty()) {
                        song.date = known.date; song.dateEnd = known.dateEnd; song.dateKind = known.dateKind;
                        song.archiveMonthId = known.archiveMonthId; song.archiveMonthLabel = known.archiveMonthLabel;
                        song.retainDriveDate(known);
                    }
                } catch (org.json.JSONException malformed) { /* Keep an invalid legacy row isolated. */ }
            }
            if (song.date <= 0 && song.archiveMonthId.isEmpty()) {
                ArchiveMembership known = knownBotMonth(db, song.botKey(), "");
                if (known != null) applyArchiveMembership(song, known);
            }
        }
        if(Song.ARCHIVE_ARRIVAL.equals(song.dateKind))return song;
        String key=song.botKey();
        // A normalized legacy link can have a different key from the raw input.
        if(observations==null||!observations.containsKey(key)){
            observations=new HashMap<>();
            observations.put(key,null);
            readBotObservations(db,observations);
        }
        BotObservation found=observations.get(key);
        song.firstSeenAt=found==null?0:found.firstSeen;
        song.observedNew=found!=null&&found.observedNew;
        if(found!=null&&found.firstSeen>0&&found.arrival!=null&&"archive-month".equals(song.dateKind)){
            song.date=found.arrival;
            song.dateEnd=0;
            song.dateKind=Song.ARCHIVE_ARRIVAL;
            song.observedNew=true;
        }
        return song;
    }

    private static void deactivateBotAliases(SQLiteDatabase db, List<Song> songs) {
        Map<String, Set<String>> current = new HashMap<>();
        for (Song song : songs) if ("bot".equals(song.source) && !song.botKey().isEmpty())
            current.computeIfAbsent(song.botKey(), ignored -> new HashSet<>()).add(song.id);
        if (current.isEmpty()) return;
        List<String> aliases = new ArrayList<>();
        try (Cursor prior = db.rawQuery("SELECT id,json FROM songs WHERE source='bot' AND catalog_active=1", null)) {
            while (prior.moveToNext()) {
                try {
                    Set<String> ids = current.get(Song.fromJson(new JSONObject(prior.getString(1))).botKey());
                    if (ids != null && !ids.contains(prior.getString(0))) aliases.add(prior.getString(0));
                } catch (org.json.JSONException malformed) { /* Do not rewrite invalid historical rows. */ }
            }
        }
        for (String id : aliases) db.execSQL("UPDATE songs SET catalog_active=0 WHERE id=?", new Object[]{id});
    }
    public synchronized void invalidateDriveCatalog() { getWritableDatabase().execSQL("UPDATE songs SET catalog_active=0 WHERE source='drive'"); songsChanged(); }
    public synchronized Song previewSong(String id, String requestKey) {
        if (!requestKey.equals(searchQuery())) return null;
        try (Cursor rows = getReadableDatabase().rawQuery("SELECT json FROM search_results WHERE id=? AND query=?", new String[]{id,requestKey})) {
            return rows.moveToFirst() ? Song.fromJson(new JSONObject(rows.getString(0))) : null;
        } catch (Exception invalid) { return null; }
    }
    public synchronized Song song(String id) {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT json FROM songs WHERE id=?", new String[]{id})) {
            return c.moveToFirst() ? Song.fromJson(new JSONObject(c.getString(0))) : null;
        } catch (Exception e) { return null; }
    }
    private static final long PROBE_TTL_MS = 30L * 60 * 1000;
    // Access-order bound. Cache also covers manual search results before they enter songs.
    private final java.util.LinkedHashMap<String, long[]> recentProbes = new java.util.LinkedHashMap<>(64, 0.75f, true);
    private static String probeKey(Song song) {
        return song.source+"\n"+song.id+"\n"+song.url+"\n"+song.revision;
    }
    synchronized Long cachedProbe(Song song, long now) {
        String key = probeKey(song);
        long[] probe = recentProbes.get(key);
        if (probe == null) return null;
        if (now >= probe[0] && now - probe[0] < (probe[1] > 0 ? PROBE_TTL_MS : 5L * 60 * 1000)) return probe[1];
        recentProbes.remove(key);
        return null;
    }
    private static final String MISSING_PROBES="missing_metadata_probes";
    private boolean missingProbeTableReady;
    private void ensureMissingProbeTable(){
        if(missingProbeTableReady)return;
        getWritableDatabase().execSQL("CREATE TABLE IF NOT EXISTS "+MISSING_PROBES+" (identity TEXT NOT NULL,kind TEXT NOT NULL,checked INTEGER NOT NULL,PRIMARY KEY(identity,kind))");
        missingProbeTableReady=true;
    }
    synchronized boolean recentMissingProbe(Song song,boolean duration,long now){
        ensureMissingProbeTable();
        try(Cursor c=getReadableDatabase().rawQuery("SELECT checked FROM "+MISSING_PROBES+" WHERE identity=? AND kind=?",new String[]{probeKey(song),duration?"duration":"size"})){
            if(!c.moveToFirst())return false;long at=c.getLong(0);return at>0&&now>=at&&now-at<SearchSizeResolver.DURATION_RETRY_MS;
        }
    }
    synchronized void recordMissingProbe(Song song,boolean duration,long now){
        ensureMissingProbeTable();
        SQLiteDatabase db=getWritableDatabase();
        db.execSQL("INSERT OR REPLACE INTO "+MISSING_PROBES+" VALUES(?,?,?)",new Object[]{probeKey(song),duration?"duration":"size",now});
        db.execSQL("DELETE FROM "+MISSING_PROBES+" WHERE checked<?",new Object[]{now-24L*60*60*1000});
        db.execSQL("DELETE FROM "+MISSING_PROBES+" WHERE rowid IN (SELECT rowid FROM "+MISSING_PROBES+" ORDER BY checked DESC LIMIT -1 OFFSET 4096)");
    }
    synchronized void cacheProbe(Song song, long now) {
        recentProbes.put(probeKey(song), new long[]{now, song.size});
        if (recentProbes.size() > 1024) recentProbes.remove(recentProbes.keySet().iterator().next());
    }

    /** Apply a header-derived length only to the exact unchanged catalog identity.
     * Do not reactivate rows or touch completed history, local files or status.
     */
    public synchronized void recordProbedSize(Song probed) {
        if (probed == null || probed.size <= 0) return;
        Song current = song(probed.id);
        if (current == null || current.size > 0 || !current.source.equals(probed.source) || !current.url.equals(probed.url)
                || !current.revision.equals(probed.revision)) return;
        current.size = probed.size;
        current.sizeCheckedAt=System.currentTimeMillis();
        current.recordEvidence("size",current.size,"audio-header",current.sizeCheckedAt);
        ContentValues values = new ContentValues(); values.put("json", current.toJson().toString());
        if (getWritableDatabase().update("songs", values, "id=?", new String[]{current.id}) > 0) songsChanged();
    }

    synchronized void recordProbedDetails(Song probed,long size,long duration,long checkedAt) {
        recordMeasuredDetails(probed,size,duration,checkedAt,false);
    }
    synchronized void recordPlayerDetails(Song probed,long size,long duration,long checkedAt) {
        if(duration<=0||duration>=86400000L)return;
        recordMeasuredDetails(probed,size,duration,checkedAt,true);
    }
    private void recordMeasuredDetails(Song probed,long size,long duration,long checkedAt,boolean player) {
        if(probed==null)return;
        Song current=song(probed.id);
        if(current==null||!current.source.equals(probed.source)||!current.url.equals(probed.url)||!current.revision.equals(probed.revision))return;
        if(size>0&&current.size>0&&current.size!=size&&!current.priorBotDetails)return;
        if(checkedAt<=current.durationCheckedAt&&(size<=0||current.size>0)&&(duration<=0||current.durationMs>0))return;
        boolean validDuration=duration>0&&(size>0||player);
        boolean visibleChange=(size>0&&(current.size<=0||current.priorBotDetails))||(validDuration&&(current.durationMs<=0||current.priorBotDetails));
        current.durationCheckedAt=Math.max(current.durationCheckedAt,checkedAt);
        if(size>0&&(current.size<=0||current.priorBotDetails)){
            current.size=size;current.sizeCheckedAt=checkedAt;
            current.recordEvidence("size",size,"audio-header",checkedAt);
        }
        if(validDuration&&(current.durationMs<=0||current.priorBotDetails)){
            current.priorBotDetails=false;current.durationMs=duration;
            current.recordEvidence("durationMs",duration,player?"inline-media-player":"audio-container-header",checkedAt);
        }
        ContentValues values=new ContentValues();values.put("json",current.toJson().toString());
        if(getWritableDatabase().update("songs",values,"id=?",new String[]{current.id})>0&&visibleChange)songsChanged();
    }
    public synchronized String uriForSong(String id) {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT local_uri FROM songs WHERE id=?", new String[]{id})) { return c.moveToFirst() ? c.getString(0) : ""; }
    }
    public synchronized String statusForSong(String id) {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT status FROM songs WHERE id=?", new String[]{id})) { return c.moveToFirst() ? c.getString(0) : "new"; }
    }

    /** Record only a decision that actually skipped a file; previews and forced immediate saves are not events. */
    public synchronized long recordDuplicate(Song song, String existingUri, String kind, String reason, String origin) {
        if (song == null || existingUri == null || existingUri.isEmpty()) throw new UserMessage.Input(AppText.store_record_duplicate);
        DownloadSelection.validate(Collections.singletonList(song.id));
        if (!java.util.Arrays.asList("auto", "sync", "nameSearch", "dateSearch").contains(origin))
            throw new UserMessage.Input(AppText.store_illegal_argument_exception);
        DuplicateLog event = duplicateSnapshot(song, existingUri, kind, reason, origin);
        SQLiteDatabase db = getWritableDatabase(); db.beginTransaction();
        long id;
        try {
            ContentValues values = new ContentValues(); values.put("song_json", event.snapshotSong().toJson().toString()); values.put("song_id", song.id);
            values.put("existing_uri", event.existingUri); values.put("existing_name", event.existingName);
            values.put("existing_metadata_json", event.existingMetadataJson); values.put("kind", event.kind); values.put("reason", event.reason);
            values.put("created_at", event.createdAt); values.put("origin", event.origin); values.put("resolution", "skipped"); values.put("retry_uri", "");
            AudioMetadata.Value metadata = AudioMetadata.fromJson(event.existingMetadataJson);
            values.put("search_text", SongSearch.normalize(song.title + " " + song.artist + " " + song.album + " " + event.existingName
                    + " " + metadata.title + " " + metadata.artist + " " + metadata.album + " " + event.reason));
            id = db.insertOrThrow("duplicate_events", null, values);
            // The sync lock serializes decisions/retries. The newest event is retained even if clocks move backwards.
            db.execSQL("DELETE FROM duplicate_events WHERE event_id IN (SELECT event_id FROM duplicate_events ORDER BY event_id DESC LIMIT -1 OFFSET " + DuplicateLog.MAX_EVENTS + ")");
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
        duplicateChanged(); return id;
    }

    /** A pending manual decision uses the same comparison display without creating a historical event. */
    public synchronized JSONObject duplicateComparison(Song song, String existingUri, String kind, String reason) {
        if (song == null || existingUri == null || existingUri.isEmpty()) throw new UserMessage.Input(AppText.store_record_duplicate);
        return duplicateSnapshot(song, existingUri, kind, reason, "").comparison();
    }

    private DuplicateLog duplicateSnapshot(Song song, String uri, String kind, String reason, String origin) {
        String name = "", metadataJson = "{}";
        if (referenceRef(uri)) {
            AudioFile file = referenceAudio(uri);
            if (file != null) return new DuplicateLog(0,song,referencePath(uri),file.name,file.metadata.toJson().toString(),
                    kind == null || kind.isEmpty() ? "metadata" : kind,AppText.reference_duplicate_reason,
                    System.currentTimeMillis(),origin,"skipped","");
        }
        DownloadHistory historical = historyRecord(uri);
        if (historical != null) {
            try {
                JSONObject details = historical.metadata.toJson().put("evidence", "history").put("downloadedAt", historical.downloadedAt);
                return new DuplicateLog(0, song, uri, historical.name, details.toString(),
                        kind == null || kind.isEmpty() ? "exact" : kind,
                        reason == null || reason.isEmpty() ? AppText.store_duplicate_log : reason,
                        System.currentTimeMillis(), origin, "skipped", "");
            } catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
        }
        try (Cursor file = getReadableDatabase().rawQuery("SELECT name,metadata_json FROM files WHERE uri=?", new String[]{uri})) {
            if (file.moveToFirst()) { name = file.getString(0); metadataJson = file.getString(1); }
        }
        AudioMetadata.Value metadata = AudioMetadata.fromJson(metadataJson).fallback(savedMetadata(uri));
        if (name == null || name.isEmpty()) name = DuplicateLog.fileName(uri);
        String matchKind = kind == null || kind.isEmpty() ? "exact" : kind;
        String explanation = reason == null || reason.isEmpty() ? AppText.store_duplicate_log_2 : reason;
        return new DuplicateLog(0, song, uri, name, metadata.toJson().toString(), matchKind, explanation,
                System.currentTimeMillis(), origin, "skipped", "");
    }

    public synchronized DuplicateLog duplicateEvent(long eventId) {
        if (eventId <= 0) return null;
        try (Cursor rows = getReadableDatabase().rawQuery("SELECT event_id,song_json,song_id,existing_uri,existing_name,existing_metadata_json,kind,reason,created_at,origin,resolution,retry_uri FROM duplicate_events WHERE event_id=?", new String[]{Long.toString(eventId)})) {
            return rows.moveToFirst() ? duplicateEvent(rows) : null;
        }
    }

    private static DuplicateLog duplicateEvent(Cursor row) {
        try {
            Song song = Song.fromJson(new JSONObject(row.getString(1)));
            if (!row.getString(2).equals(song.id)) return null;
            return new DuplicateLog(row.getLong(0), song, row.getString(3), row.getString(4), row.getString(5),
                    row.getString(6), row.getString(7), row.getLong(8), row.getString(9), row.getString(10), row.getString(11));
        } catch (org.json.JSONException malformed) { return null; }
    }

    /** Resolution changes only this historical event; ordinary identities/status are handled by the successful save. */
    public synchronized void markDuplicateRetryDownloaded(long eventId, String savedUri) {
        if (eventId <= 0 || savedUri == null || savedUri.isEmpty()) throw new UserMessage.Input(AppText.store_mark_duplicate_retry_downloaded);
        ContentValues values = new ContentValues(); values.put("resolution", "downloaded"); values.put("retry_uri", savedUri);
        if (getWritableDatabase().update("duplicate_events", values, "event_id=? AND resolution='skipped'", new String[]{Long.toString(eventId)}) > 0)
            duplicateChanged();
    }

    public synchronized DuplicateLog.Page duplicateLogPage(AppSettings settings, String query) {
        return duplicateLogPageInternal(settings,query,0,DuplicateLog.PAGE_LIMIT);
    }
    synchronized DuplicateLog.Page nativeDuplicateLogPage(AppSettings settings,String query,int offset) {
        return duplicateLogPageInternal(settings,query,Math.max(0,offset),40);
    }
    private DuplicateLog.Page duplicateLogPageInternal(AppSettings settings,String query,int offset,int limit) {
        String original = query == null ? "" : query.trim();
        if (original.length() > SongSearch.MAX_QUERY_CHARS) throw new UserMessage.Input(AppText.store_duplicate_log_page);
        StringBuilder policy = new StringBuilder(enabledSources(settings).toString());
        for (DriveSource source : settings.effectiveDriveSources()) policy.append('|').append(source.id).append(':').append(source.enabled);
        String key = original + "\u0000" + policy + "\u0000" + new JSONArray(settings.excludedTitleWords);
        key+="|"+offset+"|"+limit;
        if (duplicatePageCache != null && duplicatePageRevision == duplicateRevision && duplicatePageKey.equals(key)) return duplicatePageCache;
        String normalized = SongSearch.normalize(original), where = "1";
        List<String> parameters = new ArrayList<>();
        if (!normalized.isEmpty()) {
            StringBuilder condition = new StringBuilder();
            for (String token : normalized.split(" +")) {
                if (condition.length() > 0) condition.append(" AND ");
                condition.append("search_text LIKE ?"); parameters.add("%" + token + "%");
            }
            where = condition.toString();
        }
        String[] args = parameters.toArray(new String[0]); int total = 0;
        try (Cursor count = getReadableDatabase().rawQuery("SELECT COUNT(*) FROM duplicate_events WHERE " + where, args)) {
            if (count.moveToFirst()) total = count.getInt(0);
        }
        JSONArray events = new JSONArray();
        try (Cursor rows = getReadableDatabase().rawQuery("SELECT event_id,song_json,song_id,existing_uri,existing_name,existing_metadata_json,kind,reason,created_at,origin,resolution,retry_uri"
                + " FROM duplicate_events WHERE " + where + " ORDER BY event_id DESC LIMIT " + limit + " OFFSET " + offset, args)) {
            while (rows.moveToNext()) { DuplicateLog event = duplicateEvent(rows); if (event != null) events.put(event.toJson(settings)); }
        }
        duplicatePageCache = new DuplicateLog.Page(events, original, total);
        duplicatePageRevision = duplicateRevision; duplicatePageKey = key; return duplicatePageCache;
    }

    private void duplicateChanged() { duplicateRevision++; duplicatePageCache = null; uiChanged(); }

    /** Recover a private journal snapshot without activating it in ordinary updates or replacing a live row. */
    public synchronized void ensureRetrySong(Song song) {
        if (song == null) throw new UserMessage.Input(AppText.store_ensure_retry_song);
        DownloadSelection.validate(Collections.singletonList(song.id));
        ContentValues values = new ContentValues(); values.put("id", song.id); values.put("source", song.source);
        values.put("json", song.toJson().toString()); values.put("published", song.date);
        values.put("published_end", song.dateEnd); values.put("archive_month", song.archiveMonthId);
        values.put("updated", System.currentTimeMillis()); values.put("catalog_active", 0);
        if (getWritableDatabase().insertWithOnConflict("songs", null, values, SQLiteDatabase.CONFLICT_IGNORE) != -1) songsChanged();
    }

    public synchronized int technicalFailures(String songId) {
        try (Cursor row = getReadableDatabase().rawQuery("SELECT technical_failures FROM songs WHERE id=?", new String[]{songId})) {
            return row.moveToFirst() ? Math.max(0, row.getInt(0)) : 0;
        }
    }

    /** Called only for classified technical failures; network, quota and cancellation never reach this API. */
    public synchronized int recordTechnicalFailure(Song song, String reason, String kind, String origin) {
        return recordTechnicalFailure(song,reason,kind,origin,false);
    }
    synchronized int recordTechnicalFailure(Song song,String reason,String kind,String origin,boolean terminal) {
        if (song == null) throw new UserMessage.Input(AppText.store_record_technical_failure);
        if (!java.util.Arrays.asList("auto", "sync", "nameSearch", "dateSearch").contains(origin))
            throw new UserMessage.Input(AppText.store_illegal_argument_exception_2);
        SQLiteDatabase db = getWritableDatabase(); db.beginTransaction(); int attempts;
        try {
            ensureRetrySong(song);
            int before = technicalFailures(song.id); attempts = before == Integer.MAX_VALUE ? before : before + 1;
            ContentValues count = new ContentValues(); count.put("technical_failures", attempts);
            db.update("songs", count, "id=?", new String[]{song.id});
            if (terminal || attempts >= FailureLog.MAX_ATTEMPTS || "http_404".equals(kind) || "drive_quota".equals(kind)) {
                String detail = reason == null || reason.isEmpty() ? AppText.store_ensure_retry_song_2 : reason;
                ContentValues event = new ContentValues(); event.put("song_json", song.toJson().toString()); event.put("song_id", song.id);
                event.put("created_at", System.currentTimeMillis()); event.put("attempts", attempts); event.put("reason", detail);
                event.put("kind", kind == null ? "technical" : kind); event.put("origin", origin);
                event.put("resolution", "failed"); event.put("retry_uri", "");
                event.put("search_text", SongSearch.normalize(song.title + " " + song.artist + " " + song.album + " " + detail));
                long previousId = 0;
                try (Cursor previous = db.rawQuery("SELECT event_id FROM failure_events WHERE song_id=? AND resolution='failed' ORDER BY event_id DESC LIMIT 1", new String[]{song.id})) {
                    if (previous.moveToFirst()) previousId = previous.getLong(0);
                }
                if (previousId > 0) db.update("failure_events", event, "event_id=?", new String[]{Long.toString(previousId)});
                else db.insertOrThrow("failure_events", null, event);
                db.execSQL("DELETE FROM failure_events WHERE event_id IN (SELECT event_id FROM failure_events ORDER BY created_at DESC,event_id DESC LIMIT -1 OFFSET " + FailureLog.MAX_EVENTS + ")");
            }
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
        songsChanged(); if (terminal || attempts >= FailureLog.MAX_ATTEMPTS) failureChanged(); return attempts;
    }

    public synchronized void resetTechnicalFailures(String songId) {
        DownloadSelection.validate(Collections.singletonList(songId));
        ContentValues values = new ContentValues(); values.put("technical_failures", 0);
        if (getWritableDatabase().update("songs", values, "id=? AND technical_failures<>0", new String[]{songId}) > 0) songsChanged();
    }

    public synchronized FailureLog failureEvent(long eventId) {
        if (eventId <= 0) return null;
        try (Cursor rows = getReadableDatabase().rawQuery("SELECT event_id,song_json,song_id,created_at,attempts,reason,kind,origin,resolution,retry_uri FROM failure_events WHERE event_id=?", new String[]{Long.toString(eventId)})) {
            return rows.moveToFirst() ? failureEvent(rows) : null;
        }
    }
    private static FailureLog failureEvent(Cursor row) {
        try {
            Song song = Song.fromJson(new JSONObject(row.getString(1)));
            if (!row.getString(2).equals(song.id)) return null;
            return new FailureLog(row.getLong(0), song, row.getLong(3), row.getInt(4), row.getString(5), row.getString(6),
                    row.getString(7), row.getString(8), row.getString(9));
        } catch (org.json.JSONException malformed) { return null; }
    }

    public synchronized void markFailureRetryDownloaded(long eventId, String savedUri) { resolveFailure(eventId, savedUri, "downloaded"); }
    public synchronized void markFailureRetryExisting(long eventId, String existingUri) { resolveFailure(eventId, existingUri, "existing"); }
    private void resolveFailure(long eventId, String uri, String resolution) {
        if (eventId <= 0 || uri == null || uri.isEmpty()) throw new UserMessage.Input(AppText.store_mark_duplicate_retry_downloaded);
        ContentValues values = new ContentValues(); values.put("resolution", resolution); values.put("retry_uri", uri);
        if (getWritableDatabase().update("failure_events", values, "event_id=? AND resolution='failed'", new String[]{Long.toString(eventId)}) > 0) failureChanged();
    }

    public synchronized FailureLog.Page failureLogPage(AppSettings settings, String query) {
        return failureLogPageInternal(settings,query,0,FailureLog.PAGE_LIMIT);
    }
    synchronized FailureLog.Page nativeFailureLogPage(AppSettings settings,String query,int offset) {
        return failureLogPageInternal(settings,query,Math.max(0,offset),40);
    }
    private FailureLog.Page failureLogPageInternal(AppSettings settings,String query,int offset,int limit) {
        String original = query == null ? "" : query.trim();
        if (original.length() > SongSearch.MAX_QUERY_CHARS) throw new UserMessage.Input(AppText.store_duplicate_log_page);
        StringBuilder policy = new StringBuilder(enabledSources(settings).toString());
        for (DriveSource source : settings.effectiveDriveSources()) policy.append('|').append(source.id).append(':').append(source.enabled);
        String key = original + "\u0000" + policy + "\u0000" + new JSONArray(settings.excludedTitleWords);
        key+="|"+offset+"|"+limit;
        if (failurePageCache != null && failurePageRevision == failureRevision && failurePageKey.equals(key)) return failurePageCache;
        String normalized = SongSearch.normalize(original), where = "1";
        List<String> parameters = new ArrayList<>();
        if (!normalized.isEmpty()) {
            StringBuilder condition = new StringBuilder();
            for (String token : normalized.split(" +")) {
                if (condition.length() > 0) condition.append(" AND ");
                condition.append("search_text LIKE ?"); parameters.add("%" + token + "%");
            }
            where = condition.toString();
        }
        String[] args = parameters.toArray(new String[0]); int total = 0;
        try (Cursor count = getReadableDatabase().rawQuery("SELECT COUNT(*) FROM failure_events WHERE " + where, args)) {
            if (count.moveToFirst()) total = count.getInt(0);
        }
        JSONArray events = new JSONArray();
        try (Cursor rows = getReadableDatabase().rawQuery("SELECT event_id,song_json,song_id,created_at,attempts,reason,kind,origin,resolution,retry_uri"
                + " FROM failure_events WHERE " + where + " ORDER BY created_at DESC,event_id DESC LIMIT " + limit + " OFFSET " + offset, args)) {
            while (rows.moveToNext()) { FailureLog event = failureEvent(rows); if (event != null) events.put(event.toJson(settings)); }
        }
        failurePageCache = new FailureLog.Page(events, original, total);
        failurePageRevision = failureRevision; failurePageKey = key; return failurePageCache;
    }
    private void failureChanged() { failureRevision++; failurePageCache = null; uiChanged(); }

    /** Only a real ordinary update calls this: discovery/search does not create skipped-download events. */
    public synchronized int recordFilteredSkips(AppSettings settings, String origin) {
        if (!"auto".equals(origin) && !"sync".equals(origin)) throw new UserMessage.Input(AppText.store_record_filtered_skips);
        if (settings.excludedTitleWords.isEmpty() && settings.maxFileMb == 0) return 0;
        long earliest = settings.earliestDate(), latest = settings.latestDate();
        SQLiteDatabase db = getWritableDatabase(); db.beginTransaction(); int recorded = 0, matching = 0;
        try {
            try (Cursor rows = db.rawQuery("SELECT id,source,json FROM songs WHERE catalog_active=1 AND technical_failures<"
                    + FailureLog.MAX_ATTEMPTS + " AND status NOT IN ('downloaded','duplicate','existing','queued','downloading')"
                    + " ORDER BY published DESC,updated DESC,id ASC", null)) {
                while (matching < FilteredLog.MAX_EVENTS && rows.moveToNext()) {
                    if (Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException(AppText.sync_stopped);
                    Song song;
                    try { song = Song.fromJson(new JSONObject(rows.getString(2))); }
                    catch (org.json.JSONException malformed) { continue; }
                    if (!song.id.equals(rows.getString(0)) || !song.source.equals(rows.getString(1))
                            || !settings.sourceEnabled(song.source)
                            || !matchesSettingsDate(settings, song)) continue;
                    if ("drive".equals(song.source)) {
                        boolean enabled = false;
                        for (DriveSource folder : settings.effectiveDriveSources())
                            if (folder.enabled && (song.driveSourceId.isEmpty() || folder.id.equals(song.driveSourceId))) { enabled = true; break; }
                        if (!enabled) continue;
                    }
                    boolean size = settings.sizeBlocked(song);
                    String word = size ? settings.maxFileMb + " " + AppText.unit_mb : TitleFilter.matchedWord(song.title, settings.excludedTitleWords);
                    if (word.isEmpty()) continue;
                    matching++; // Count prior unresolved matches too, so large repeated updates do not churn the journal.
                    String reason = size ? AppText.format(AppText.journal_filtered_size_reason, word) : AppText.format(AppText.journal_filtered_word_reason, word);
                    ContentValues event = new ContentValues(); event.put("song_json", song.toJson().toString()); event.put("song_id", song.id);
                    event.put("created_at", System.currentTimeMillis()); event.put("word", word); event.put("normalized_word", size ? word : TitleFilter.normalize(word));
                    event.put("filter_kind", size ? "size" : "word"); event.put("reason", reason); event.put("origin", origin); event.put("resolution", "blocked"); event.put("retry_uri", "");
                    event.put("search_text", SongSearch.normalize(song.title + " " + song.artist + " " + song.album + " " + word + (size ? AppText.store_record_filtered_skips_4 : "")));
                    if (db.insertWithOnConflict("filtered_events", null, event, SQLiteDatabase.CONFLICT_IGNORE) != -1) recorded++;
                }
            }
            db.execSQL("DELETE FROM filtered_events WHERE event_id IN (SELECT event_id FROM filtered_events ORDER BY event_id DESC LIMIT -1 OFFSET " + FilteredLog.MAX_EVENTS + ")");
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
        if (recorded > 0) filteredChanged(); return recorded;
    }

    public synchronized void recordSizeFiltered(Song song, AppSettings settings, String origin) {
        String limit = settings.maxFileMb + " " + AppText.unit_mb;
        SQLiteDatabase db = getWritableDatabase();
        ContentValues event = new ContentValues(); event.put("song_json", song.toJson().toString()); event.put("song_id", song.id);
        event.put("created_at", System.currentTimeMillis()); event.put("word", limit); event.put("normalized_word", limit);
        event.put("filter_kind", "size"); event.put("reason", AppText.format(AppText.journal_filtered_size_reason, limit));
        event.put("origin", origin); event.put("resolution", "blocked"); event.put("retry_uri", "");
        event.put("search_text", SongSearch.normalize(song.title + " " + song.artist + " " + song.album + " " + limit + AppText.store_record_filtered_skips_4));
        db.insertWithOnConflict("filtered_events", null, event, SQLiteDatabase.CONFLICT_IGNORE);
        db.execSQL("DELETE FROM filtered_events WHERE event_id IN (SELECT event_id FROM filtered_events ORDER BY event_id DESC LIMIT -1 OFFSET " + FilteredLog.MAX_EVENTS + ")");
        ContentValues observed = new ContentValues(); observed.put("json", song.toJson().toString());
        db.update("songs", observed, "id=?", new String[]{song.id});
        filteredChanged(); songsChanged();
    }

    public synchronized FilteredLog filteredEvent(long eventId) {
        if (eventId <= 0) return null;
        try (Cursor rows = getReadableDatabase().rawQuery("SELECT event_id,song_json,song_id,created_at,word,reason,origin,resolution,retry_uri,filter_kind FROM filtered_events WHERE event_id=?", new String[]{Long.toString(eventId)})) {
            return rows.moveToFirst() ? filteredEvent(rows) : null;
        }
    }
    private static FilteredLog filteredEvent(Cursor row) {
        try {
            Song song = Song.fromJson(new JSONObject(row.getString(1)));
            if (!row.getString(2).equals(song.id)) return null;
            return new FilteredLog(row.getLong(0), song, row.getLong(3), row.getString(4), row.getString(5),
                    row.getString(6), row.getString(7), row.getString(8), row.getString(9));
        } catch (org.json.JSONException malformed) { return null; }
    }
    public synchronized void markFilteredRetryDownloaded(long eventId, String savedUri) { resolveFiltered(eventId, savedUri, "downloaded"); }
    public synchronized void markFilteredRetryExisting(long eventId, String existingUri) { resolveFiltered(eventId, existingUri, "existing"); }
    private void resolveFiltered(long eventId, String uri, String resolution) {
        if (eventId <= 0 || uri == null || uri.isEmpty()) throw new UserMessage.Input(AppText.store_mark_duplicate_retry_downloaded);
        ContentValues values = new ContentValues(); values.put("resolution", resolution); values.put("retry_uri", uri);
        if (getWritableDatabase().update("filtered_events", values, "event_id=? AND resolution='blocked'", new String[]{Long.toString(eventId)}) > 0) filteredChanged();
    }

    public synchronized FilteredLog.Page filteredLogPage(AppSettings settings, String query) {
        return filteredLogPageInternal(settings,query,0,FilteredLog.PAGE_LIMIT);
    }
    synchronized FilteredLog.Page nativeFilteredLogPage(AppSettings settings,String query,int offset) {
        return filteredLogPageInternal(settings,query,Math.max(0,offset),40);
    }
    private FilteredLog.Page filteredLogPageInternal(AppSettings settings,String query,int offset,int limit) {
        String original = query == null ? "" : query.trim();
        if (original.length() > SongSearch.MAX_QUERY_CHARS) throw new UserMessage.Input(AppText.store_duplicate_log_page);
        StringBuilder policy = new StringBuilder(enabledSources(settings).toString());
        for (DriveSource source : settings.effectiveDriveSources()) policy.append('|').append(source.id).append(':').append(source.enabled);
        String key = original + "\u0000" + policy + "\u0000" + new JSONArray(settings.excludedTitleWords);
        key+="|"+offset+"|"+limit;
        if (filteredPageCache != null && filteredPageRevision == filteredRevision && filteredPageKey.equals(key)) return filteredPageCache;
        String normalized = SongSearch.normalize(original), where = "1";
        List<String> parameters = new ArrayList<>();
        if (!normalized.isEmpty()) {
            StringBuilder condition = new StringBuilder();
            for (String token : normalized.split(" +")) {
                if (condition.length() > 0) condition.append(" AND ");
                condition.append("search_text LIKE ?"); parameters.add("%" + token + "%");
            }
            where = condition.toString();
        }
        String[] args = parameters.toArray(new String[0]); int total = 0;
        try (Cursor count = getReadableDatabase().rawQuery("SELECT COUNT(*) FROM filtered_events WHERE " + where, args)) {
            if (count.moveToFirst()) total = count.getInt(0);
        }
        JSONArray events = new JSONArray();
        try (Cursor rows = getReadableDatabase().rawQuery("SELECT event_id,song_json,song_id,created_at,word,reason,origin,resolution,retry_uri,filter_kind"
                + " FROM filtered_events WHERE " + where + " ORDER BY event_id DESC LIMIT " + limit + " OFFSET " + offset, args)) {
            while (rows.moveToNext()) { FilteredLog event = filteredEvent(rows); if (event != null) events.put(event.toJson(settings)); }
        }
        filteredPageCache = new FilteredLog.Page(events, original, total);
        filteredPageRevision = filteredRevision; filteredPageKey = key; return filteredPageCache;
    }
    private void filteredChanged() { filteredRevision++; filteredPageCache = null; uiChanged(); }

    public synchronized List<Song> candidates(AppSettings settings, String requestedId) {
        return candidates(settings,requestedId,false);
    }
    synchronized List<Song> candidates(AppSettings settings, String requestedId,boolean scheduled) {
        List<Song> list = new ArrayList<>();
        long earliest = settings.earliestDate(), latest = settings.latestDate();
        // Apply a conservative indexed prefilter before decoding wide JSON and sorting.
        // Keep the Java policy below authoritative, particularly Bot's observed
        // arrivals/partial archive months and per-folder Drive eligibility.
        final boolean automatic=requestedId.isEmpty();
        List<String> enabled=automatic?enabledSources(settings):Collections.emptyList();
        if(automatic&&enabled.isEmpty())return list;
        String where;
        String[] args;
        if(automatic){
            String range="("+publishedRange(earliest,latest)
                    +(!settings.continuousUpdates&&!settings.newOnly()&&settings.includeUndated?" OR (published<=0 AND source<>'bot')":"")+")";
            // Observation timestamps, rather than the publication interval, can
            // qualify Bot records for continuous or new-arrivals-only updates.
            if(settings.continuousUpdates||settings.newOnly())range="(source='bot' OR "+range+")";
            String eligible=statusPredicate("new");
            if(settings.filterDuplicates&&settings.driveAlbums&&settings.completeAlbums){
                eligible="("+eligible+" OR (status IN ('duplicate','existing') AND technical_failures<"
                        +FailureLog.MAX_ATTEMPTS+" AND "+ALBUM_EVIDENCE+"))";
            }
            if(!settings.filterDuplicates){
                eligible="status NOT IN ('queued','downloading') AND technical_failures<"+FailureLog.MAX_ATTEMPTS;
                if(scheduled)eligible+=" AND status<>'downloaded' AND NOT EXISTS "
                        +"(SELECT 1 FROM download_history h WHERE h.song_id=songs.id)";
            }
            where=sourcePredicate(enabled)+" AND "+eligible+" AND "+range;
            args=enabled.toArray(new String[0]);
        }else{
            where="id=? AND catalog_active=1 AND status NOT IN ('queued','downloading')"
                    +(settings.filterDuplicates?" AND status NOT IN ('downloaded','duplicate','existing')":"");
            args=new String[]{requestedId};
        }
        try (Cursor c = getReadableDatabase().query("songs", new String[]{"json"}, where,
                args, null, null, "published DESC, updated DESC")) {
            while (c.moveToNext()) {
                PageRead.checkpoint();
                try {
                    Song s = Song.fromJson(new JSONObject(c.getString(0)));
                    if (settings.acceptsFile(s) && sourceEnabledForSong(settings,s.source,s.driveSourceId) && (requestedId.length() > 0
                            || (matchesSettingsDate(settings, s)
                            && !settings.sizeBlocked(s) && !TitleFilter.matches(s.title, settings.excludedTitleWords)))) list.add(s);
                } catch (Exception ignored) { /* A malformed legacy row is isolated. */ }
            }
        }
        return list;
    }

    /** Explicit ids override dates only. Missing or currently unavailable rows are never substituted. */
    public synchronized List<Song> selectedCandidates(AppSettings settings, List<String> ids) {
        List<String> requested = DownloadSelection.validate(ids);
        Map<String, Song> eligible = new HashMap<>();
        for (int start = 0; start < requested.size(); start += 500) {
            List<String> chunk = requested.subList(start, Math.min(start + 500, requested.size()));
            String placeholders = String.join(",", Collections.nCopies(chunk.size(), "?"));
            try (Cursor rows = getReadableDatabase().query("songs", new String[]{"id", "json", "source", "status", "catalog_active"},
                    "id IN (" + placeholders + ") AND catalog_active=1 AND status NOT IN ('queued','downloading')"
                            +(settings.filterDuplicates?" AND status NOT IN ('downloaded','duplicate','existing')":""),
                    chunk.toArray(new String[0]), null, null, null)) {
                while (rows.moveToNext()) {
                    try {
                        Song song = Song.fromJson(new JSONObject(rows.getString(1)));
                        if (!rows.getString(0).equals(song.id) || !rows.getString(2).equals(song.source)) continue;
                        if (settings.acceptsFile(song) && selectionEligible(song.source, rows.getString(3), rows.getInt(4) != 0, song.url,
                                song.driveSourceId, settings)) eligible.put(song.id, song);
                    } catch (org.json.JSONException malformed) { /* An invalid requested row is excluded, never broadened. */ }
                }
            }
        }
        List<Song> result = new ArrayList<>();
        for (String id : requested) { Song song = eligible.get(id); if (song != null) result.add(song); }
        return result;
    }

    /** Reconcile only the accepted selection; cleared library visibility does not erase completion identity. */
    public synchronized List<String> completedSelectionIds(List<String> ids) {
        if (ids != null && ids.isEmpty()) return Collections.emptyList();
        List<String> requested = DownloadSelection.validate(ids);
        Set<String> complete = new HashSet<>();
        for (int start = 0; start < requested.size(); start += 500) {
            List<String> chunk = requested.subList(start, Math.min(start + 500, requested.size()));
            String placeholders = String.join(",", Collections.nCopies(chunk.size(), "?"));
            try (Cursor rows = getReadableDatabase().query("songs", new String[]{"id"},
                    "id IN (" + placeholders + ") AND status IN ('downloaded','duplicate','existing')",
                    chunk.toArray(new String[0]), null, null, null)) {
                while (rows.moveToNext()) complete.add(rows.getString(0));
            }
        }
        List<String> result = new ArrayList<>();
        for (String id : requested) if (complete.contains(id)) result.add(id);
        return Collections.unmodifiableList(result);
    }

    /** A saved catalog row remains historical evidence, not permission to download
     * from a subsequently disabled or removed Drive folder. Legacy rows without
     * a folder ID remain eligible only while at least one configured root is on. */
    static boolean sourceEnabledForSong(AppSettings settings,String source,String driveSourceId) {
        if(!settings.sourceEnabled(source))return false;
        if(!"drive".equals(source))return true;
        for(DriveSource root:settings.effectiveDriveSources())
            if(root.enabled&&(driveSourceId.isEmpty()||root.id.equals(driveSourceId)))return true;
        return false;
    }

    // Source switches govern discovery and automatic updates, not explicit actions
    // on a retained search result. A removed Drive root is still unavailable.
    static boolean retainedSearchSource(AppSettings settings,String source,String driveSourceId) {
        if ("nigun".equals(source)||"news".equals(source)||"bot".equals(source)||"shmil".equals(source)) return true;
        if (!"drive".equals(source)) return false;
        for (DriveSource root:settings.effectiveDriveSources())
            if (driveSourceId.isEmpty()||root.id.equals(driveSourceId)) return true;
        return false;
    }
    private static boolean searchSelectionEligible(String source,String status,boolean active,String url,String driveSourceId,AppSettings settings) {
        if(!active||!newStatus(status)||!retainedSearchSource(settings,source,driveSourceId))return false;
        try { NetClient.validatedUrl(url); return true; }
        catch(Exception invalidUrl){return false;}
    }
    private static boolean selectionEligible(String source, String status, boolean active, String url,
                                             String driveSourceId, AppSettings settings) {
        if (!active || (settings.filterDuplicates && !newStatus(status)) || !sourceEnabledForSong(settings,source,driveSourceId)) return false;
        try { NetClient.validatedUrl(url); return true; }
        catch (Exception invalidUrl) { return false; }
    }

    // Only unused, never-downloaded search placeholders. Retain every
    // row referenced by history, a duplicate decision, a pending transfer or log.
    private static void pruneUnusedSearchRows(SQLiteDatabase db) {
        db.execSQL("DELETE FROM songs WHERE catalog_active=0 AND status='new' AND local_uri='' AND downloaded_at=0 AND duplicate_of='' AND technical_failures=0 AND NOT EXISTS(SELECT 1 FROM search_results r WHERE r.id=songs.id) AND NOT EXISTS(SELECT 1 FROM identities i WHERE i.song_id=songs.id) AND NOT EXISTS(SELECT 1 FROM pending p WHERE p.song_id=songs.id) AND NOT EXISTS(SELECT 1 FROM download_history h WHERE h.song_id=songs.id) AND NOT EXISTS(SELECT 1 FROM duplicate_events e WHERE e.song_id=songs.id) AND NOT EXISTS(SELECT 1 FROM failure_events e WHERE e.song_id=songs.id) AND NOT EXISTS(SELECT 1 FROM filtered_events e WHERE e.song_id=songs.id)");
    }
    synchronized void settingsCatalogChanged() {songsChanged();cachedSummary=null;}
    synchronized void catalogGenerationChanged(){
        // Existing visible results are a consistent snapshot. Do not rebuild their
        // grouping merely because the archive was atomically replaced.
        state("preparedCatalogAt","0");state("preparedCatalogLiveAt","0");uiChanged();
    }

    /** Search membership is separate from the normal update catalog and its date range. */
    public synchronized void beginSearch(String query) {
        String validated = SongSearch.validateRequestKey(query);
        SQLiteDatabase db = getWritableDatabase(); db.beginTransaction();
        try {
            db.delete("search_results", null, null);
            clearNativeGrouping(db);
            pruneUnusedSearchRows(db);
            state("search", searchState(validated, "running", AppText.sync_search_active).toString());
            state("searchSources", "[]");
            state("searchDownloadSync","{}");
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
        // Only inactive, never-downloaded placeholders were pruned.
        searchPageCache=null;uiChanged();
    }

    static final class SavedList {
        final long id;
        final String name,query,sort;
        SavedList(Cursor c){
            id=c.getLong(0);name=c.getString(1);query=c.getString(2);sort=c.getString(3);
        }
    }

    // Keep immutable membership separate from the working list, download history
    // and mutable catalog. SQL copies every page, including alternative sources.
    private static final String RESULT_COLUMNS="id,json,query,position,handled_sequence,sort_title,sort_artist,sort_album,sort_date,sort_size,sort_duration,group_key";
    private SQLiteDatabase savedListsDb(){
        SQLiteDatabase db=getWritableDatabase();
        db.execSQL("CREATE TABLE IF NOT EXISTS saved_lists(list_id INTEGER PRIMARY KEY AUTOINCREMENT,name TEXT NOT NULL,query TEXT NOT NULL,ordering TEXT NOT NULL,search_state TEXT NOT NULL,sources TEXT NOT NULL)");
        db.execSQL("CREATE TABLE IF NOT EXISTS saved_rows AS SELECT CAST(0 AS INTEGER) AS list_id,r.*,s.source,s.published,s.published_end,s.archive_month FROM search_results r JOIN songs s ON s.id=r.id WHERE 0");
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS saved_row_id ON saved_rows(list_id,id)");
        return db;
    }
    synchronized void exportLists(PortableBackup file)throws Exception{
        file.exportLists(savedListsDb());
    }
    synchronized void importLists(PortableBackup file)throws Exception{
        SQLiteDatabase db=savedListsDb();db.beginTransaction();
        try{file.importLists(db);db.setTransactionSuccessful();}
        finally{db.endTransaction();}
        uiChanged();
    }
    synchronized List<SavedList> savedLists(){
        List<SavedList> lists=new ArrayList<>();
        try(Cursor c=savedListsDb().rawQuery("SELECT list_id,name,query,ordering FROM saved_lists ORDER BY list_id DESC",null)){
            while(c.moveToNext())lists.add(new SavedList(c));
        }
        return lists;
    }
    synchronized boolean saveList(String name,String query,String sort){
        if(SavedSearches.title(name).isEmpty()||query.isEmpty())return false;
        SQLiteDatabase db=savedListsDb();
        db.beginTransaction();
        try{
            JSONObject snapshot=currentSearchState();
            if(!query.equals(snapshot.optString("query"))||"running".equals(snapshot.optString("status")))return false;
            long count=android.database.DatabaseUtils.longForQuery(db,"SELECT count(*) FROM search_results WHERE query=?",new String[]{query});
            if(count==0)return false;
            ContentValues v=new ContentValues();
            v.put("name",SavedSearches.title(name));v.put("query",query);v.put("ordering",sort);
            v.put("search_state",snapshot.toString());v.put("sources",readState("searchSources","[]"));
            long id=db.insertOrThrow("saved_lists",null,v);
            db.execSQL("INSERT INTO saved_rows SELECT ?,r.*,s.source,s.published,s.published_end,s.archive_month FROM search_results r JOIN songs s ON s.id=r.id WHERE r.query=?",new Object[]{id,query});
            if(android.database.DatabaseUtils.longForQuery(db,"SELECT changes()",null)!=count)return false;
            db.setTransactionSuccessful();
            return true;
        }finally{db.endTransaction();}
    }
    synchronized boolean changeList(long id,String name){
        String[] args={Long.toString(id)};
        SQLiteDatabase db=savedListsDb();
        if(name!=null){
            if(SavedSearches.title(name).isEmpty())return false;
            ContentValues v=new ContentValues();v.put("name",SavedSearches.title(name));
            return db.update("saved_lists",v,"list_id=?",args)==1;
        }
        db.beginTransaction();
        try{
            db.execSQL("DELETE FROM saved_rows WHERE list_id=?",new Object[]{id});
            if(db.delete("saved_lists","list_id=?",args)!=1)return false;
            db.setTransactionSuccessful();
            return true;
        }finally{db.endTransaction();}
    }
    synchronized boolean restoreList(long id){
        SQLiteDatabase db=savedListsDb();
        String[] args={Long.toString(id)};
        db.beginTransaction();
        try(Cursor c=db.rawQuery("SELECT search_state,sources FROM saved_lists WHERE list_id=?",args)){
            if(!c.moveToFirst()||"running".equals(currentSearchState().optString("status")))return false;
            db.delete("search_results",null,null);
            clearNativeGrouping(db);
            // Existing local URIs, successful downloads and failures always win.
            db.execSQL("INSERT INTO songs(id,source,json,published,updated,published_end,archive_month,catalog_active) SELECT id,source,json,published,?,published_end,archive_month,0 FROM saved_rows r WHERE list_id=? AND NOT EXISTS (SELECT 1 FROM songs s WHERE s.id=r.id)",new Object[]{System.currentTimeMillis(),id});
            db.execSQL("INSERT INTO search_results("+RESULT_COLUMNS+") SELECT "+RESULT_COLUMNS+" FROM saved_rows WHERE list_id=?",new Object[]{id});
            if(android.database.DatabaseUtils.longForQuery(db,"SELECT changes()",null)==0)return false;
            pruneUnusedSearchRows(db);
            state("search",c.getString(0));state("searchSources",c.getString(1));
            state("searchSelectedDownloads","[]");state("searchDownloadSync","{}");state("clearSearchAfterWork","0");
            db.setTransactionSuccessful();
        }finally{db.endTransaction();}
        searchPageCache=null;uiChanged();
        return true;
    }

    /** Clear search membership only; preserve downloads and archive. */
    public synchronized void clearSearch() {
        SQLiteDatabase db=getWritableDatabase();db.beginTransaction();
        try {
            db.delete("search_results",null,null);
            clearNativeGrouping(db);
            pruneUnusedSearchRows(db);
            state("search",searchState("","idle","").toString());
            state("searchSources","[]");
            state("searchSelectedDownloads","[]");
            state("searchDownloadSync","{}");
            state("clearSearchAfterWork","0");
            db.setTransactionSuccessful();
        } finally {db.endTransaction();}
        searchPageCache=null;uiChanged();
    }
    public synchronized String searchQuery() { return currentSearchState().optString("query", ""); }

    synchronized boolean searchRunning(String query) {
        JSONObject current = currentSearchState();
        return query.equals(current.optString("query")) && "running".equals(current.optString("status"));
    }
    synchronized void updateSearchMessage(String query, String message) {
        JSONObject current=currentSearchState();
        if (!query.equals(current.optString("query")) || !"running".equals(current.optString("status"))
                || message.equals(current.optString("message"))) return;
        state("search", searchState(query, "running", message).toString());
        searchPageCache = null;
    }

    public synchronized void finishSearch(String expectedQuery, String status, String message) {
        String validated = SongSearch.validateRequestKey(expectedQuery);
        if (!validated.equals(searchQuery())) return;
        if (!java.util.Arrays.asList("complete", "partial", "error", "cancelled").contains(status))
            throw new UserMessage.Input(AppText.store_illegal_argument_exception_3);
        if ("cancelled".equals(currentSearchState().optString("status")) && !"cancelled".equals(status)) return;
        if ("cancelled".equals(status)) {
            JSONArray sources=searchSourceStates();
            java.util.Map<String,Integer> counts=new java.util.LinkedHashMap<>();
            try(Cursor c=getReadableDatabase().rawQuery("SELECT s.source,count(*) FROM search_results r JOIN songs s ON s.id=r.id WHERE r.query=? GROUP BY s.source",new String[]{validated})){
                while(c.moveToNext())counts.put(c.getString(0),c.getInt(1));
            }
            try {
                for(int i=0;i<sources.length();i++){
                    JSONObject item=sources.optJSONObject(i);
                    if(item==null)continue;
                    Integer count=counts.remove(item.optString("id"));
                    item.put("count",count==null?0:count);
                    if(!java.util.Arrays.asList("disabled","ok","error","partial").contains(item.optString("status")))
                        item.put("status","cancelled").put("message",AppText.search_cancelled);
                }
                for(java.util.Map.Entry<String,Integer> row:counts.entrySet())
                    sources.put(new JSONObject().put("id",row.getKey()).put("count",row.getValue()).put("status","cancelled").put("message",AppText.search_cancelled));
                state("searchSources",sources.toString());
            }catch(org.json.JSONException impossible){throw new IllegalStateException(impossible);}
        }
        state("search", searchState(validated, status, message == null ? "" : message).toString());
        searchPageCache = null;
    }

    public synchronized JSONArray searchSourceStates() {
        try { return new JSONArray(readState("searchSources", "[]")); }
        catch (org.json.JSONException invalid) { return new JSONArray(); }
    }

    /** Existing song metadata, active membership, progress and completion are never replaced by search. */
    public synchronized void mergeSearchResults(String query, List<Song> songs, JSONArray statuses) {
        writeSearchResults(query, songs, statuses, true, "");
    }
    synchronized void appendSearchResults(String query, List<Song> songs, JSONArray statuses, String message) {
        writeSearchResults(query, songs, statuses, false, message);
    }
    // Probe primary keys in bounded batches. Most incoming IDs have no previous
    // row. Keep only IDs, not the potentially large JSON payloads, in memory.
    private static final class SearchBatch {
        final java.util.Set<String> songs=new java.util.HashSet<>();
        final java.util.Set<String> members=new java.util.HashSet<>();
        final Map<String,BotObservation> observations=new HashMap<>();
    }
    private static SearchBatch existingSearchIds(SQLiteDatabase db,List<Song> rows,int first) {
        SearchBatch present=new SearchBatch();
        List<String> ids=new ArrayList<>();
        for(int i=first;i<Math.min(first+128,rows.size());i++){
            Song row=rows.get(i);
            if(row!=null&&"bot".equals(row.source))present.observations.put(row.botKey(),null);
            if(row!=null&&row.id!=null&&!row.id.isEmpty()&&row.id.length()<=DownloadSelection.MAX_ID_CHARS)ids.add(row.id);
        }
        if(!ids.isEmpty()){
            String params=String.join(",",Collections.nCopies(ids.size(),"?"));
            String sql="SELECT id,0 FROM songs WHERE id IN ("+params+") UNION ALL SELECT id,1 FROM search_results WHERE id IN ("+params+")";
            ids.addAll(new ArrayList<>(ids));
            try(Cursor c=db.rawQuery(sql,ids.toArray(new String[0]))){
                while(c.moveToNext())(c.getInt(1)==0?present.songs:present.members).add(c.getString(0));
            }
        }
        readBotObservations(db,present.observations);
        return present;
    }
    private void writeSearchResults(String query, List<Song> songs, JSONArray statuses, boolean finalResult, String progressMessage) {
        String validated = SongSearch.validateRequestKey(query);
        JSONObject current = currentSearchState();
        if (!validated.equals(current.optString("query")) || !"running".equals(current.optString("status"))) return;
        if(!finalResult&&songs.isEmpty()&&statuses==null)return;
        boolean firstResults=false;
        SQLiteDatabase db = getWritableDatabase(); db.beginTransaction();
        try {
            if (finalResult) db.execSQL("UPDATE search_results SET position=-1 WHERE query=?",new Object[]{validated});
            int position = 0;
            if (!finalResult&&!songs.isEmpty()) try (Cursor last = db.rawQuery("SELECT COALESCE(MAX(position),-1)+1 FROM search_results WHERE query=?", new String[]{validated})) {
                if (last.moveToFirst()) position = last.getInt(0);
            }
            firstResults=!finalResult && !songs.isEmpty() && position==0;
            List<Song> batch=songs instanceof java.util.RandomAccess?songs:new ArrayList<>(songs);
            SearchBatch existing=null;
            for(int index=0;index<batch.size();index++){
                if(index%128==0)existing=existingSearchIds(db,batch,index);
                Song raw=batch.get(index);
                Song song = raw == null ? null : withSourceObservation(db,raw,existing.observations);
                if (song == null || song.id == null || song.id.isEmpty() || song.id.length() > DownloadSelection.MAX_ID_CHARS) continue;
                // Rows inserted earlier in this transaction count too.
                boolean knownSong=existing.songs.contains(song.id);
                boolean knownMember=existing.members.contains(song.id);
                if (!song.url.isEmpty()) {
                    Long length = song.size<=0?cachedProbe(song, System.currentTimeMillis()):null;
                    if (song.size<=0 && length != null && length > 0) song.size = length;
                    Song previous = knownMember?readSearchMember(db,validated,song.id):null;
                    Song stored = knownSong&&(previous==null||previous.durationMs<=0||previous.size<=0||"bot".equals(song.source))?song(song.id):null;
                    // Date precision must survive live rows and enrichment, even
                    // when both size and duration are already populated.
                    if(song.sameFile(previous))song.retainDriveDate(previous);
                    if(song.sameFile(stored))song.retainDriveDate(stored);
                    for(Song observed:new Song[]{previous,stored}){
                    previous=observed;
                    song.preferMeasuredDuration(previous);
                    song.restoreBotDetails(previous);
                    if (previous != null && previous.source.equals(song.source) && previous.url.equals(song.url) && previous.revision.equals(song.revision)
                            && (song.size<=0||previous.size<=0||song.size==previous.size)
                            && (song.observedMd5.isEmpty()||previous.observedMd5.isEmpty()||song.observedMd5.equalsIgnoreCase(previous.observedMd5))) {
                        if(song.size<=0)song.size=previous.size;
                        song.inheritSizeEstimate(previous);
                        if(song.durationMs<=0)song.durationMs=previous.durationMs;
                        song.durationCheckedAt=Math.max(song.durationCheckedAt,previous.durationCheckedAt);
                        song.retainEvidence(previous.fileEvidence);
                        if(song.observedMd5.isEmpty())song.observedMd5=previous.observedMd5;
                        if(song.sizeCheckedAt<=0) { song.sizeCheckedAt=previous.sizeCheckedAt; }
                        if(song.fileInfoMethod.isEmpty()) { song.fileInfoMethod=previous.fileInfoMethod; }
                        PreparedDuplicates.retain(song,previous);
                    }
                    }
                }
                String json = song.toJson().toString();
                if(!knownSong){
                    ContentValues row = new ContentValues(); row.put("id", song.id); row.put("source", song.source);
                    row.put("json", json); row.put("published", song.date); row.put("updated", System.currentTimeMillis());
                    row.put("published_end", song.dateEnd); row.put("archive_month", song.archiveMonthId);
                    row.put("catalog_active", 0);
                    if(db.insertWithOnConflict("songs",null,row,SQLiteDatabase.CONFLICT_IGNORE)>=0)existing.songs.add(song.id);
                }
                ContentValues member = new ContentValues(); member.put("id", song.id); member.put("json", json);
                int rowPosition=position++;member.put("query", validated); member.put("position", rowPosition); searchSortValues(member,song);
                // The batch query and writes share this transaction, so an existing
                // member can go straight to UPDATE without two conflicting INSERTs.
                if(!knownMember&&db.insertWithOnConflict("search_results",null,member,SQLiteDatabase.CONFLICT_IGNORE)>=0){
                    existing.members.add(song.id);
                }else{
                    member.remove("id");member.remove("query");if(!finalResult)member.remove("position");
                    db.update("search_results",member,"query=? AND id=?",new String[]{validated,song.id});
                }
            }
            if(finalResult)db.delete("search_results","query<>? OR position<0",new String[]{validated});
            // Row arrivals do not rewrite source progress or invalidate the ordinary catalog.
            if (statuses != null || finalResult) {
            JSONArray sourceStates = statuses == null ? new JSONArray() : statuses;
            state("searchSources", sourceStates.toString());
            boolean usable = false, partial = false, enabled = false;
            for (int i = 0; i < sourceStates.length(); i++) {
                JSONObject source = sourceStates.optJSONObject(i); if (source == null) continue;
                String status = source.optString("status");
                if (!"disabled".equals(status)) enabled = true;
                if ("ok".equals(status) || "partial".equals(status)) usable = true;
                if ("partial".equals(status) || "error".equals(status)) partial = true;
            }
            String status = !finalResult ? "running" : enabled && !usable ? "error" : partial ? "partial" : "complete";
            String message = !finalResult ? progressMessage : !enabled ? AppText.store_state
                    : !usable ? AppText.store_state_2
                    : partial ? AppText.store_state_3
                    : position == 0 ? AppText.store_state_4 : AppText.store_state_5;
            state("search", searchState(validated, status, message).toString());
            }
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
        // A source-status notification is not a membership change.
        // Keep the duplicate index intact while the source reports progress.
        if(finalResult||!songs.isEmpty())searchMembershipRevision++;
        // Search writes add only inactive placeholders and search membership.
        // They cannot invalidate the prepared Home list or visible history.
        searchPageCache=null;uiChanged(firstResults);
    }

    // Read the exact search membership, not the possibly different automatic catalog record.
    synchronized List<String> searchMissingMetadataIds(String query,int limit){
        List<String> ids=new ArrayList<>();
        if(!query.equals(searchQuery()))return ids;
        try(Cursor c=getReadableDatabase().rawQuery("SELECT id FROM search_results WHERE query=? AND (sort_duration<=0 OR sort_size<=0 OR (instr(json,'\"calculatedSize\"')>0 AND instr(json,'\"size\":0,')>0) OR instr(json,'archive-month')>0) ORDER BY sort_date DESC,CASE WHEN sort_duration<=0 THEN 0 ELSE 1 END,position,id LIMIT ?",
                new String[]{query,Integer.toString(Math.max(1,limit))})){
            while(c.moveToNext())ids.add(c.getString(0));
        }
        return ids;
    }
    synchronized Song searchSizeCandidate(String query, String id) {
        if (!query.equals(searchQuery())) return null;
        return readSearchMember(getReadableDatabase(),query,id);
    }
    private static Song readSearchMember(SQLiteDatabase db,String query,String id){
        try (Cursor c = db.rawQuery("SELECT json FROM search_results WHERE query=? AND id=?", new String[]{query,id})) {
            return c.moveToFirst() ? Song.fromJson(new JSONObject(c.getString(0))) : null;
        } catch (org.json.JSONException invalid) { return null; }
    }

    synchronized void applySearchSize(String query, Song probed, long length, java.util.function.BooleanSupplier current) {
        applySearchDetails(query,probed,length,0,0,current);
    }

    /** Update only the exact search membership. A header probe may fill missing
     * fields but cannot replace existing measurements or a different revision. */
    synchronized boolean applySearchDetails(String query,Song probed,long length,long duration,long durationChecked,
                                            java.util.function.BooleanSupplier current) {
        return applyMeasuredSearchDetails(query,probed,length,duration,durationChecked,current,false);
    }
    synchronized boolean applySearchPlayerDetails(String query,Song probed,long length,long duration,long durationChecked,
                                            java.util.function.BooleanSupplier current) {
        if(duration<=0||duration>=86400000L)return false;
        return applyMeasuredSearchDetails(query,probed,length,duration,durationChecked,current,true);
    }
    private boolean applyMeasuredSearchDetails(String query,Song probed,long length,long duration,long durationChecked,
                                            java.util.function.BooleanSupplier current,boolean player) {
        if(probed==null||!current.getAsBoolean())return false;
        Song member=searchSizeCandidate(query,probed.id);
        if(member==null||!member.source.equals(probed.source)||!member.url.equals(probed.url)
                ||!member.revision.equals(probed.revision)||(length>0&&member.size>0&&member.size!=length&&!member.priorBotDetails))return false;
        boolean changed=false;
        long now=System.currentTimeMillis();
        if(length>0&&(member.size<=0||member.priorBotDetails)){
            member.size=length;member.sizeCheckedAt=now;
            member.recordEvidence("size",length,"audio-header",now);changed=true;
        }
        if((length>0||player)&&duration>0&&(member.durationMs<=0||member.priorBotDetails)){
            member.priorBotDetails=false;member.durationMs=duration;member.recordEvidence("durationMs",duration,player?"inline-media-player":"audio-container-header",now);changed=true;
        }
        if(length>0&&"source-modified".equals(probed.dateKind)&&member.applyModifiedDay(probed,probed.date,now))changed=true;
        boolean visibleChange=changed;
        if(durationChecked>member.durationCheckedAt){member.durationCheckedAt=durationChecked;changed=true;}
        if(changed&&current.getAsBoolean()){
            ContentValues value=new ContentValues();value.put("json",member.toJson().toString());
            if(visibleChange)searchSortValues(value,member);
            if(getWritableDatabase().update("search_results",value,"query=? AND id=?",new String[]{query,member.id})>0&&visibleChange){
                searchMembershipRevision++;searchPageCache=null;uiChanged();
            }
        }
        return current.getAsBoolean();
    }

    public synchronized SongPage searchPage(AppSettings settings) {
        return searchPage(settings,SONG_PAGE_LIMIT);
    }
    public synchronized int searchResultCount() {
        try(Cursor count=getReadableDatabase().rawQuery("SELECT COUNT(*) FROM search_results WHERE query=?",new String[]{searchQuery()})) {
            return count.moveToFirst()?count.getInt(0):0;
        }
    }
    public synchronized SongPage searchPage(AppSettings settings,int requestedLimit) {
        return searchPage(settings,requestedLimit,"relevance");
    }
    private static String searchOrder(String sort) {
        switch(sort==null?"":sort) {
            case "title":return "r.sort_title='',r.sort_title,r.sort_artist,r.id";
            case "artist":return "r.sort_artist='',r.sort_artist,r.sort_title,r.id";
            case "album":return "r.sort_album='',r.sort_album,r.sort_artist,r.sort_title";
            case "source":return "s.source,r.sort_artist,r.sort_title";
            case "newest":return "r.sort_date<=0,r.sort_date DESC";
            case "oldest":return "r.sort_date<=0,r.sort_date ASC";
            case "smallest":return "r.sort_size<=0,r.sort_size ASC";
            case "largest":return "r.sort_size<=0,r.sort_size DESC";
            case "shortest":return "r.sort_duration<=0,r.sort_duration ASC";
            case "longest":return "r.sort_duration<=0,r.sort_duration DESC";
            default:return "r.position";
        }
    }
    public synchronized SongPage searchPage(AppSettings settings,int requestedLimit,String requestedSort) {
        return searchPageInternal(settings, requestedLimit, requestedSort, 0, false);
    }

    /** Native screens fetch one bounded page; no growing prefix or whole-list JSON crosses the UI. */
    synchronized SongPage nativeSearchPage(AppSettings settings,int offset,String sort) {
        return nativeSearchPage(settings,offset,sort,40);
    }
    synchronized SongPage nativeSearchPage(AppSettings settings,int offset,String sort,int requestedLimit) {
        return searchPageInternal(settings, requestedLimit, sort, Math.max(0, offset), true);
    }

    private String searchPolicy(AppSettings settings){
        StringBuilder policy = new StringBuilder(enabledSources(settings).toString());
        for (DriveSource source : settings.effectiveDriveSources()) policy.append('|').append(source.id).append(':').append(source.enabled);
        return policy.append('|').append(settings.filterDuplicates).toString();
    }

    synchronized int visibleSearchCount(AppSettings settings,String query){
        if(!query.equals(searchQuery()))return 0;
        int total=(int)android.database.DatabaseUtils.longForQuery(getReadableDatabase(),
                "SELECT COUNT(*) FROM search_results WHERE query=?",new String[]{query});
        if(total==0||!settings.filterDuplicates)return total;
        ensureNativeGrouping(settings,query,searchPolicy(settings),false);
        return Math.max(0,total-nativeGroupingHiddenCount);
    }

    private SongPage searchPageInternal(AppSettings settings,int requestedLimit,String requestedSort,int offset,boolean nativePage) {
        String order=searchOrder(requestedSort),sort="r.position".equals(order)?"relevance":requestedSort;
        int limit=nativePage?Math.max(1,Math.min(50,requestedLimit)):Math.max(40,Math.min(50000,requestedLimit));
        JSONObject state = currentSearchState(); String query = state.optString("query", "");
        String policy=searchPolicy(settings);
        String key = query + "\u0000" + state + "\u0000" + policy + "\u0000" + new JSONArray(settings.excludedTitleWords) + "\u0000" + limit + "\u0000" + sort;
        key+="|"+settings.sourceOrder+"|"+settings.preferSmaller+"|"+settings.duplicatePriority+"|"+settings.duplicateMode+"|"+settings.deferFileMb+"|"+offset+"|"+nativePage;
        if (searchPageCache != null && searchPageCache.revision == songRevision && searchPageCache.key.equals(key))
            return searchPageCache.page;
        JSONArray rows = new JSONArray(); int total = 0;
        try (Cursor count = getReadableDatabase().rawQuery("SELECT COUNT(*) FROM search_results WHERE query=?", new String[]{query})) {
            if (count.moveToFirst()) total = count.getInt(0);
        }
        int rawTotal=total;
        // The native path uses a disk-backed ID index. Build only when the
        // search membership or duplicate preference changes, not on each page.
        if(nativePage) return readNativeSearchPage(settings,offset,limit,order,sort,key,state,query,rawTotal,policy.toString());
        // Both interfaces use the same global representative index, before
        // sorting or pagination. The compatibility path only expands the
        // alternatives of returned rows.
        ensureNativeGrouping(settings,query,policy.toString());
        total=Math.max(0,rawTotal-nativeGroupingHiddenCount);
        try (Cursor c = getReadableDatabase().rawQuery("SELECT r.id,r.json,s.source,s.status,s.local_uri,s.error,s.downloaded_at,s.duplicate_reason,s.technical_failures"
                + " FROM search_results r JOIN songs s ON s.id=r.id LEFT JOIN "+NATIVE_GROUP_TABLE+" g ON g.id=r.id WHERE r.query=? AND g.id IS NULL ORDER BY " + order + ",r.position,r.id",
                new String[]{query})) {
            int skipped=0;
            while (rows.length()<limit && c.moveToNext()) {
                if(skipped<offset){skipped++;continue;}
                try {
                    JSONObject song = new JSONObject(c.getString(1)); String status = c.getString(3);
                    song.put("album",Song.albumLabel(song.optString("album","")));
                    boolean validIdentity = c.getString(0).equals(song.optString("id")) && c.getString(2).equals(song.optString("source"));
                    boolean canSelect = settings.acceptsFile(song) && validIdentity && !"queued".equals(status) && !"downloading".equals(status) && searchSelectionEligible(c.getString(2), "new", true,
                            song.optString("url", ""), song.optString("driveSourceId", ""), settings);
                    String reason = canSelect ? "" : AppText.store_reason;
                    JSONObject analysis=song.optJSONObject("catalogAnalysis");
                    if(analysis!=null)song.put("catalogGroup",analysis.optString("group"))
                            .put("catalogTitle",analysis.optString("title")).put("catalogArtist",analysis.optString("artist"));
                    song.remove("catalogAnalysis");
                    song.remove("url"); song.remove("resourceKey");
                    song.put("status", status).put("localUri", c.getString(4)).put("error", c.getString(5))
                            .put("downloadedAt", c.getLong(6)).put("duplicateReason", c.getString(7))
                            .put("technicalFailures", c.getInt(8)).put("autoBlocked", c.getInt(8) >= FailureLog.MAX_ATTEMPTS)
                            .put("updateBlockedByWord", TitleFilter.matchedWord(song.optString("title", ""), settings.excludedTitleWords))
                            .put("selectionEligible", canSelect).put("downloadAllowed", reason.isEmpty())
                            .put("downloadBlockedReason", reason).put("sourceLabel", sourceLabel(settings,c.getString(2)));
                    JSONArray other=new JSONArray();
                    try(Cursor alt=getReadableDatabase().rawQuery("SELECT r.json FROM "+NATIVE_GROUP_TABLE+" a JOIN search_results r ON r.id=a.id WHERE a.representative=? AND a.priority>=0 AND r.query=? ORDER BY a.priority",new String[]{c.getString(0),query})){
                        while(alt.moveToNext()){
                            JSONObject row=new JSONObject(alt.getString(0));
                            row.remove("url");row.remove("resourceKey");row.remove("catalogAnalysis");
                            row.put("sourceLabel",sourceLabel(settings,row.optString("source")));other.put(row);
                        }
                    }
                    if(other.length()>0)song.put("catalogAlternatives",other);
                    rows.put(song);
                } catch (org.json.JSONException invalid) { /* Isolate malformed search metadata. */ }
            }
        }
        SongPage page = new SongPage(rows, SongSearch.displayQuery(query), total);
        try {
            page.info.put("count", total).put("rawTotal",rawTotal).put("limit",limit).put("offset",offset).put("hasMore",offset+rows.length()<total).put("sort",sort).put("paged",true).put("requestKey", query).put("mode", SongSearch.isDateRequest(query) ? "dates" : "name")
                    .put("dateFrom", SongSearch.isDateRequest(query) ? SongSearch.dateFrom(query) : "")
                    .put("dateTo", SongSearch.isDateRequest(query) ? SongSearch.dateTo(query) : "")
                    .put("status", state.optString("status", "idle")).put("message", state.optString("message", ""));
        }
        catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
        searchPageCache = new PageCache(key, songRevision, page); return page;
    }

    private void clearNativeGrouping(SQLiteDatabase db) {
        searchMembershipRevision++;
        nativeGroupingKey = "";
        nativeGroupingHiddenCount = 0;
        try(Cursor c=db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?",new String[]{NATIVE_GROUP_TABLE})){
            if(c.moveToFirst())db.delete(NATIVE_GROUP_TABLE,null,null);
        }
    }
    private void ensureNativeGrouping(AppSettings settings,String query,String sourcePolicy) {
        ensureNativeGrouping(settings,query,sourcePolicy,true);
    }
    private void ensureNativeGrouping(AppSettings settings,String query,String sourcePolicy,boolean releaseAfterGrouping) {
        String groupingKey=query+"|"+searchMembershipRevision+"|"+sourcePolicy+"|"+settings.sourceOrder+"|"+settings.preferSmaller+"|"+settings.duplicatePriority+"|"+settings.duplicateMode+"|"+settings.deferFileMb;
        PageRead.checkpoint();
        if(groupingKey.equals(nativeGroupingKey))return;
        SQLiteDatabase db=getWritableDatabase();
        db.beginTransaction();
        int count=0;
        long started=BuildConfig.DEBUG?android.os.SystemClock.elapsedRealtime():0;
        try {
            db.execSQL("CREATE TABLE IF NOT EXISTS "+NATIVE_GROUP_TABLE+" (id TEXT PRIMARY KEY, representative TEXT NOT NULL, priority INTEGER NOT NULL)");
            db.execSQL("CREATE INDEX IF NOT EXISTS native_search_representative ON "+NATIVE_GROUP_TABLE+"(representative,priority)");
            db.delete(NATIVE_GROUP_TABLE,null,null);
            count=SearchGrouping.build(db,query,settings,NATIVE_GROUP_TABLE);
            db.setTransactionSuccessful();
        } finally {db.endTransaction();}
        if(BuildConfig.DEBUG)android.util.Log.i("CatalogQA","SEARCH_GROUP hidden="+count
                +" elapsedMs="+(android.os.SystemClock.elapsedRealtime()-started));
        nativeGroupingHiddenCount=count;nativeGroupingKey=groupingKey;
        // Page readers immediately query this table. Trim after the page,
        // not between building the grouping and consuming it.
        if(releaseAfterGrouping)SQLiteDatabase.releaseMemory();
    }
    private SongPage readNativeSearchPage(AppSettings settings,int offset,int limit,String order,String sort,String key,JSONObject state,String query,int rawTotal,String sourcePolicy){
        ensureNativeGrouping(settings,query,sourcePolicy,false);
        long pageStarted=BuildConfig.DEBUG?android.os.SystemClock.elapsedRealtime():0;
        final int total=Math.max(0,rawTotal-nativeGroupingHiddenCount);
        JSONArray rows=new JSONArray();
        // Sort only the representative IDs and sort keys; attach the wide JSON
        // records after LIMIT, avoiding large temporary allocations for retained searches.
        try(Cursor c=getReadableDatabase().rawQuery("WITH page_ids AS (SELECT r.id FROM search_results r JOIN songs s ON s.id=r.id LEFT JOIN "+NATIVE_GROUP_TABLE+" g ON g.id=r.id"
                +" WHERE r.query=? AND g.id IS NULL ORDER BY "+order+",r.position,r.id LIMIT ? OFFSET ?)"
                +" SELECT r.id,r.json,s.source,s.status,s.local_uri,s.error,s.downloaded_at,s.duplicate_reason,s.technical_failures,"
                +"(SELECT COUNT(*) FROM "+NATIVE_GROUP_TABLE+" a WHERE a.representative=r.id AND a.priority>=0),r.handled_sequence"
                +" FROM page_ids p JOIN search_results r ON r.id=p.id JOIN songs s ON s.id=r.id WHERE r.query=?"
                +" ORDER BY "+order+",r.position,r.id",
                new String[]{query,Integer.toString(limit),Integer.toString(offset),query})){
            while(c.moveToNext())try{
                JSONObject song=new JSONObject(c.getString(1));String status=c.getString(3);
                song.put("album",Song.albumLabel(song.optString("album","")));
                boolean valid=c.getString(0).equals(song.optString("id"))&&c.getString(2).equals(song.optString("source"));
                boolean selectable=settings.acceptsFile(song)&&valid&&!"queued".equals(status)&&!"downloading".equals(status)&&searchSelectionEligible(c.getString(2),"new",true,song.optString("url",""),song.optString("driveSourceId",""),settings);
                String reason=selectable?"":AppText.store_reason;
                JSONObject analysis=song.optJSONObject("catalogAnalysis");
                if(analysis!=null)song.put("catalogGroup",analysis.optString("group")).put("catalogTitle",analysis.optString("title")).put("catalogArtist",analysis.optString("artist"));
                song.remove("catalogAnalysis");song.remove("url");song.remove("resourceKey");
                song.put("status",status).put("localUri",c.getString(4)).put("error",c.getString(5))
                    .put("downloadedAt",c.getLong(6)).put("duplicateReason",c.getString(7))
                    .put("technicalFailures",c.getInt(8)).put("autoBlocked",c.getInt(8)>=FailureLog.MAX_ATTEMPTS)
                    .put("updateBlockedByWord",TitleFilter.matchedWord(song.optString("title",""),settings.excludedTitleWords))
                    .put("selectionEligible",selectable).put("downloadAllowed",reason.isEmpty()).put("downloadBlockedReason",reason)
                    .put("sourceLabel",sourceLabel(settings,c.getString(2))).put("catalogAlternativeCount",c.getInt(9)).put("handledSequence",c.getLong(10));
                rows.put(song);
            }catch(org.json.JSONException malformed){}
        }
        long eligibleBytes=0,unknownSizeCount=0;
        try(Cursor totals=getReadableDatabase().rawQuery("SELECT COALESCE(SUM(CASE WHEN r.sort_size>0 THEN r.sort_size ELSE 0 END),0),COALESCE(SUM(CASE WHEN r.sort_size<=0 THEN 1 ELSE 0 END),0) FROM search_results r JOIN songs s ON s.id=r.id LEFT JOIN "+NATIVE_GROUP_TABLE+" g ON g.id=r.id WHERE r.query=? AND g.id IS NULL",new String[]{query})){if(totals.moveToFirst()){eligibleBytes=totals.getLong(0);unknownSizeCount=totals.getLong(1);}}
        SongPage page=new SongPage(rows,SongSearch.displayQuery(query),total);
        try {
            page.info.put("eligibleBytes",eligibleBytes).put("unknownSizeCount",unknownSizeCount);
            page.info.put("count",total).put("rawTotal",rawTotal).put("limit",limit).put("offset",offset)
                .put("hasMore",offset+rows.length()<total).put("sort",sort).put("paged",true).put("requestKey",query)
                .put("mode",SongSearch.isDateRequest(query)?"dates":"name")
                .put("dateFrom",SongSearch.isDateRequest(query)?SongSearch.dateFrom(query):"")
                .put("dateTo",SongSearch.isDateRequest(query)?SongSearch.dateTo(query):"")
                .put("status",state.optString("status","idle")).put("message",state.optString("message",""));
        }catch(org.json.JSONException impossible){throw new IllegalStateException(impossible);}
        searchPageCache=new PageCache(key,songRevision,page);
        if(BuildConfig.DEBUG)android.util.Log.i("CatalogQA","SEARCH_PAGE raw="+rawTotal
                +" elapsedMs="+(android.os.SystemClock.elapsedRealtime()-pageStarted));
        // Preserve hot SQLite pages while matching and inserting the next batch.
        // Large result sets still get bounded intermediate memory reclamation.
        if(rawTotal>=1000 || !"running".equals(state.optString("status")))SQLiteDatabase.releaseMemory();
        return page;
    }
    // Outside a search, narrow the scan before applying the normal duplicate policy.
    synchronized Song fallbackCatalogSong(AppSettings settings,Song original,SourceFallback chain,boolean download){
        boolean general=download?settings.fallbackDownload:settings.fallbackPlayback;
        if(original.title.trim().isEmpty()||!general&&!chain.hasBackupProof())return null;
        Song ordinary=null;
        try(Cursor c=getReadableDatabase().rawQuery("SELECT json FROM songs WHERE catalog_active=1 AND id<>? AND (instr(json,?)>0 OR (local_uri<>'' AND local_uri=(SELECT local_uri FROM songs WHERE id=?))) ORDER BY local_uri<>'' DESC,updated DESC",
                new String[]{original.id,JSONObject.quote(original.title),original.id})){
            while(c.moveToNext())try{
                Song s=Song.fromJson(new JSONObject(c.getString(0)));
                if(!chain.accepts(s)||!retainedSearchSource(settings,s.source,s.driveSourceId))continue;
                if(download&&(settings.sizeBlocked(s)||selectedCandidates(settings,Collections.singletonList(s.id)).isEmpty()))continue;
                if(chain.backup(s))return s;
                if(general&&ordinary==null&&SourceFallback.grouped(original,s,settings)){
                    if(!chain.hasBackupProof())return s;
                    ordinary=s;
                }
            }catch(org.json.JSONException invalid){}
        }
        return ordinary;
    }

    synchronized Song fallbackSearchSong(AppSettings settings,String query,String id,SourceFallback chain,boolean download){
        boolean general=download?settings.fallbackDownload:settings.fallbackPlayback;
        if(query.isEmpty()||!query.equals(searchQuery())||!general&&!chain.hasBackupProof())return null;
        Song ordinary=null;
        StringBuilder policy=new StringBuilder(enabledSources(settings).toString());
        for(DriveSource source:settings.effectiveDriveSources())policy.append('|').append(source.id).append(':').append(source.enabled);
        ensureNativeGrouping(settings,query,policy.toString());
        SQLiteDatabase db=getReadableDatabase();
        String root=id;
        try(Cursor c=db.rawQuery("SELECT representative FROM "+NATIVE_GROUP_TABLE+" WHERE id=?",new String[]{id})){
            if(c.moveToFirst())root=c.getString(0);
        }
        List<String> ids=new ArrayList<>();
        ids.add(root);
        try(Cursor c=db.rawQuery("SELECT id FROM "+NATIVE_GROUP_TABLE+" WHERE representative=? ORDER BY priority",new String[]{root})){
            while(c.moveToNext())ids.add(c.getString(0));
        }
        for(String candidate:ids){
            if(id.equals(candidate))continue;
            Song s=previewSong(candidate,query);
            if(!chain.accepts(s)||!retainedSearchSource(settings,s.source,s.driveSourceId))continue;
            if(download&&(settings.sizeBlocked(s)||searchReviewCandidates(settings,Collections.singletonList(candidate)).isEmpty()))continue;
            if(chain.backup(s))return s;
            if(general&&ordinary==null){
                if(!chain.hasBackupProof())return s;
                ordinary=s;
            }
        }
        return ordinary;
    }

    /** Load a single recording's alternatives on demand into a scrollable dialog. */
    synchronized SongPage nativeSearchAlternatives(AppSettings settings,String query,String representative,int offset){
        if(!query.equals(searchQuery()))return new SongPage(new JSONArray(),"",0);
        StringBuilder policy=new StringBuilder(enabledSources(settings).toString());
        for(DriveSource source:settings.effectiveDriveSources())policy.append('|').append(source.id).append(':').append(source.enabled);
        ensureNativeGrouping(settings,query,policy.toString());
        JSONArray rows=new JSONArray();int total=0;
        try(Cursor count=getReadableDatabase().rawQuery("SELECT COUNT(*) FROM "+NATIVE_GROUP_TABLE+" WHERE representative=? AND priority>=0",new String[]{representative})){
            if(count.moveToFirst())total=count.getInt(0);
        }
        try(Cursor c=getReadableDatabase().rawQuery("SELECT r.json,r.handled_sequence,s.local_uri,s.status FROM "+NATIVE_GROUP_TABLE+" a JOIN search_results r ON r.id=a.id JOIN songs s ON s.id=r.id WHERE a.representative=? AND a.priority>=0 AND r.query=? ORDER BY a.priority",
                new String[]{representative,query})){
            while(c.moveToNext())try{
                JSONObject item=new JSONObject(c.getString(0));
                boolean eligible=settings.acceptsFile(item)&&searchSelectionEligible(item.optString("source"),"new",true,item.optString("url"),item.optString("driveSourceId"),settings)
                        &&!"queued".equals(c.getString(3))&&!"downloading".equals(c.getString(3));
                item.remove("url");item.remove("resourceKey");item.remove("catalogAnalysis");
                item.put("sourceLabel",sourceLabel(settings,item.optString("source"))).put("selectionEligible",eligible)
                        .put("handledSequence",c.getLong(1)).put("localUri",c.getString(2));rows.put(item);
            }catch(org.json.JSONException malformed){}
        }
        return new SongPage(rows,query,total);
    }



    /** Resolve all displayed groups from the complete retained result set.
     * Do not expose URLs or thousands of full records to the Activity. */
    synchronized List<String> nativeAllSearchIds(AppSettings settings,String query,JSONArray alternatives){
        if(!query.equals(searchQuery())||"running".equals(currentSearchState().optString("status")))return Collections.emptyList();
        StringBuilder policy=new StringBuilder(enabledSources(settings).toString());
        for(DriveSource source:settings.effectiveDriveSources())policy.append('|').append(source.id).append(':').append(source.enabled);
        ensureNativeGrouping(settings,query,policy.toString());
        SQLiteDatabase db=getReadableDatabase();
        Map<String,String> replacements=new HashMap<>();
        if(alternatives!=null)for(int i=0;i<alternatives.length()&&i<DownloadSelection.MAX_IDS;i++){
            JSONObject option=alternatives.optJSONObject(i);if(option==null)continue;
            String representative=option.optString("representative"),id=option.optString("id");
            try(Cursor c=db.rawQuery("SELECT 1 FROM "+NATIVE_GROUP_TABLE+" g JOIN search_results r ON r.id=g.id WHERE g.representative=? AND g.priority>=0 AND g.id=? AND r.query=?",new String[]{representative,id,query})){
                if(c.moveToFirst())replacements.put(representative,id);
            }
        }
        List<String> ids=new ArrayList<>();
        try(Cursor c=db.rawQuery("SELECT r.id,r.json,s.status FROM search_results r JOIN songs s ON s.id=r.id LEFT JOIN "+NATIVE_GROUP_TABLE+" g ON g.id=r.id WHERE r.query=? AND g.id IS NULL ORDER BY r.position,r.id",new String[]{query})){
            while(c.moveToNext())try{
                String id=c.getString(0),replacement=replacements.get(id);
                if(replacement!=null){
                    if(!searchReviewCandidates(settings,Collections.singletonList(replacement)).isEmpty()){ids.add(replacement);continue;}
                }
                Song song=Song.fromJson(new JSONObject(c.getString(1)));
                if(settings.acceptsFile(song)&&id.equals(song.id)&&!"queued".equals(c.getString(2))&&!"downloading".equals(c.getString(2))
                        &&searchSelectionEligible(song.source,"new",true,song.url,song.driveSourceId,settings))ids.add(id);
            }catch(org.json.JSONException malformed){}
        }
        return ids;
    }

    /** Explicit search downloads may ignore dates, but can only use the current search result set. */
    public synchronized List<Song> selectedSearchCandidates(AppSettings settings, List<String> ids) {
        return searchCandidates(settings, ids, false);
    }

    /** A deliberate search choice can review a prior saved/duplicate result without changing its state. */
    public synchronized List<Song> searchReviewCandidates(AppSettings settings, List<String> ids) {
        return searchCandidates(settings, ids, true);
    }

    private List<Song> searchCandidates(AppSettings settings, List<String> ids, boolean reviewCompleted) {
        reviewCompleted |= !settings.filterDuplicates;
        List<String> requested = DownloadSelection.validate(ids); String query = searchQuery();
        Map<String, Song> eligible = new HashMap<>();
        for (int start = 0; start < requested.size(); start += 500) {
            List<String> chunk = requested.subList(start, Math.min(start + 500, requested.size()));
            List<String> args = new ArrayList<>(); args.add(query); args.addAll(chunk);
            String placeholders = String.join(",", Collections.nCopies(chunk.size(), "?"));
            try (Cursor rows = getReadableDatabase().rawQuery("SELECT r.id,r.json,s.source,s.status FROM search_results r"
                    + " JOIN songs s ON s.id=r.id WHERE r.query=? AND r.id IN (" + placeholders + ")"
                    + (reviewCompleted ? " AND s.status NOT IN ('queued','downloading')"
                    : " AND s.status NOT IN ('downloaded','duplicate','existing','queued','downloading')"), args.toArray(new String[0]))) {
                while (rows.moveToNext()) {
                    try {
                        Song song = Song.fromJson(new JSONObject(rows.getString(1)));
                        if (!rows.getString(0).equals(song.id) || !rows.getString(2).equals(song.source)) continue;
                        if (settings.acceptsFile(song)&&searchSelectionEligible(song.source, reviewCompleted ? "new" : rows.getString(3), true, song.url, song.driveSourceId, settings)) eligible.put(song.id, song);
                    } catch (org.json.JSONException invalid) { /* Never replace an unavailable choice with an ordinary catalog song. */ }
                }
            }
        }
        List<Song> result = new ArrayList<>();
        for (String id : requested) { Song song = eligible.get(id); if (song != null) result.add(song); }
        return result;
    }

    /** Only an actual save/confirmed skip consumes a search choice; pre-existing completion never does. */
    public synchronized long markSearchHandled(String id) {
        DownloadSelection.validate(Collections.singletonList(id));
        SQLiteDatabase db = getWritableDatabase(); db.beginTransaction();
        try {
            String query = searchQuery();
            try (Cursor member = db.rawQuery("SELECT 1 FROM search_results WHERE id=? AND query=?", new String[]{id, query})) {
                if (!member.moveToFirst()) { db.setTransactionSuccessful(); return 0; }
            }
            long previous;
            try { previous = Math.max(0, Long.parseLong(readState("searchHandledSequence", "0"))); }
            catch (NumberFormatException malformed) { previous = 0; }
            try (Cursor maximum = db.rawQuery("SELECT MAX(handled_sequence) FROM search_results", null)) {
                if (maximum.moveToFirst()) previous = Math.max(previous, maximum.getLong(0));
            }
            if (previous == Long.MAX_VALUE) throw new UserMessage.State(AppText.store_mark_search_handled);
            long next = previous + 1;
            ContentValues value = new ContentValues(); value.put("handled_sequence", next);
            db.update("search_results", value, "id=? AND query=?", new String[]{id, query});
            state("searchHandledSequence", Long.toString(next));
            db.setTransactionSuccessful(); return next;
        } finally { db.endTransaction(); }
    }

    public synchronized JSONArray searchCompletionEvents() {
        JSONArray events = new JSONArray();
        try (Cursor rows = getReadableDatabase().rawQuery("SELECT id,handled_sequence FROM search_results WHERE query=? AND handled_sequence>0 ORDER BY handled_sequence", new String[]{searchQuery()})) {
            while (rows.moveToNext()) {
                try { events.put(new JSONObject().put("id", rows.getString(0)).put("sequence", rows.getLong(1))); }
                catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
            }
        }
        return events;
    }

    // Only selected IDs can affect the current native checkbox state. Do not
    // transfer the entire completion history to the UI after each state change.
    synchronized Set<String> nativeHandledSelections(String query,Map<String,Long> baseline){
        List<String> ids=new ArrayList<>(baseline.keySet());
        Set<String> result=new HashSet<>();
        if(!query.equals(searchQuery()))return result;
        for(int at=0;at<ids.size();at+=200){
            List<String> chunk=ids.subList(at,Math.min(at+200,ids.size()));
            List<String> args=new ArrayList<>();args.add(query);args.addAll(chunk);
            String slots=String.join(",",Collections.nCopies(chunk.size(),"?"));
            try(Cursor c=getReadableDatabase().rawQuery("SELECT id,handled_sequence FROM search_results WHERE query=? AND handled_sequence>0 AND id IN ("+slots+")",args.toArray(new String[0]))){
                while(c.moveToNext())if(c.getLong(1)>baseline.getOrDefault(c.getString(0),0L))result.add(c.getString(0));
            }
        }
        return result;
    }
    synchronized JSONObject nativeSearchState() { return currentSearchState(); }

    private JSONObject currentSearchState() {
        try { return new JSONObject(readState("search", "{}")); }
        catch (org.json.JSONException invalid) { return new JSONObject(); }
    }
    private static JSONObject searchState(String query, String status, String message) {
        try { return new JSONObject().put("query", query).put("status", status).put("message", message); }
        catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
    }
    private static String sourceLabel(AppSettings settings,String source) {
        switch (source) {
            case "nigun": return AppText.source_nigun;
            case "news": return AppText.source_news;
            case "bot": return AppText.source_bot;
            case "shmil": return AppText.source_shmil;
            case "drive": return AppText.source_drive;
            default: return source;
        }
    }

    public synchronized JSONArray songList(boolean history, AppSettings settings) {
        return songPage(history, settings, "").rows;
    }
    // SQL is a prefilter. A publication day starts at Israeli midnight even
    // on a device west of Israel. The precise dateKind policy runs on the row.
    static String publishedRange(long from,long to){
        String local="(published>0 AND MAX(published,published_end)>="+from+" AND published<="+to+")";
        long first=AppSettings.publicationBoundary(from,false),last=AppSettings.publicationBoundary(to,true);
        if(first==from&&last==to)return local;
        return "("+local+" OR (source IN ('nigun','news') AND published>0 AND MAX(published,published_end)>="+first+" AND published<="+last+"))";
    }
    private static boolean shiftedPublicationDays(AppSettings settings){
        long start=settings.earliestDate(),end=settings.latestDate();
        return start!=AppSettings.publicationBoundary(start,false)||end!=AppSettings.publicationBoundary(end,true);
    }
    private static String datePredicate(AppSettings settings) {
        if (settings.newOnly()) return "1"; // observation dates live in source JSON
        return "("+publishedRange(settings.earliestDate(),settings.latestDate())
                + (settings.includeUndated ? " OR (published<=0 AND source<>'bot')" : "") + ")";
    }
    private static List<String> enabledSources(AppSettings settings) {
        List<String> enabled = new ArrayList<>();
        for(String source:settings.scanOrder())if(settings.sourceEnabled(source))enabled.add(source);
        return enabled;
    }
    private static String sourcePredicate(List<String> enabled) {
        return enabled.isEmpty() ? "0" : "catalog_active=1 AND source IN ("
                + String.join(",", java.util.Collections.nCopies(enabled.size(), "?")) + ")";
    }
    // Completed or previously identified duplicate recordings never enter the update list or its totals.
    private static final String ALBUM_EVIDENCE="(instr(json,'\"releaseId\":')>0 OR instr(json,'\"multiTrackFolder\":true')>0)";
    private static String visibleForUpdate(AppSettings settings){
        if(settings.filterDuplicates)return settings.driveAlbums&&settings.completeAlbums
                ?"("+CATALOG_VISIBLE+" OR (status IN ('duplicate','existing') AND "+ALBUM_EVIDENCE+"))":CATALOG_VISIBLE;
        return "status NOT IN ('queued','downloading')"+(settings.autoEnabled
                ?" AND status<>'downloaded' AND NOT EXISTS (SELECT 1 FROM download_history h WHERE h.song_id=songs.id)":"");
    }
    private static final String CATALOG_VISIBLE = "status NOT IN ('downloaded','duplicate','existing')";

    private static String statusPredicate(String filter) {
        if ("new".equals(filter)) return "status NOT IN ('downloaded','duplicate','existing') AND technical_failures<" + FailureLog.MAX_ATTEMPTS;
        if ("downloaded".equals(filter)) return "status IN ('downloaded','existing')";
        return "1";
    }
    private static String catalogFilter(String value) {
        return "new".equals(value) || "downloaded".equals(value) ? value : "all";
    }
    private static boolean savedStatus(String status) { return "downloaded".equals(status) || "existing".equals(status); }
    private static boolean newStatus(String status) { return !savedStatus(status) && !"duplicate".equals(status); }

    private String pendingPolicyKey(AppSettings settings) {
        return settings.catalogPreparationKey() + "|" + BotRangePolicy.choice(this, settings);
    }

    private Set<String> pendingAlternatives(AppSettings settings, String policy) {
        if(!settings.filterDuplicates)return Collections.emptySet();
        if (preparedAlternatives == null || !policy.equals(alternativesKey)) {
            preparedAlternatives = UpdateQueue.alternativeIds(candidates(settings, ""), settings);
            alternativesKey = policy;
        }
        return preparedAlternatives;
    }

    /** Counts use exactly the same date/source policy as the automatic queue. No network refresh is needed after a settings change. */
    public synchronized JSONObject catalogSummary(AppSettings settings) {
        long earliest = settings.earliestDate(), latest = settings.latestDate();
        String key = pendingPolicyKey(settings);
        if (cachedSummary != null && summaryRevision == songRevision && key.equals(summaryKey)) return cachedSummary;
        JSONObject filtered = wordFilteredSummary(settings, earliest, latest, pendingAlternatives(settings, key));
        cachedSummary = filtered; summaryKey = key; summaryRevision = songRevision; return filtered;
    }

    /** Keyword filtering needs the full title; use one cached JSON pass before all counts/caps. */
    private JSONObject wordFilteredSummary(AppSettings settings, long earliest, long latest, Set<String> alternatives) {
        JSONObject total = summaryCount(), sources = new JSONObject(), folders = new JSONObject();
        try (Cursor rows = getReadableDatabase().rawQuery("SELECT source,json,published,status,technical_failures,id FROM songs WHERE catalog_active=1 AND " + visibleForUpdate(settings), null)) {
            while (rows.moveToNext()) {
                try {
                    if (alternatives.contains(rows.getString(5))) continue;
                    JSONObject song = new JSONObject(rows.getString(1)); String sourceId = rows.getString(0);
                    Song dated = Song.fromJson(song); dated.source = sourceId; dated.date = rows.getLong(2);
                    if(!settings.acceptsFile(dated))continue;
                    boolean blocked = settings.sizeBlocked(dated) || TitleFilter.matches(song.optString("title", ""), settings.excludedTitleWords);
                    JSONObject source = sources.optJSONObject(sourceId);
                    if (source == null) { source = summaryCount(); sources.put(sourceId, source); }
                    addSummaryCount(source, dated, rows.getString(3), rows.getInt(4), blocked, settings, earliest, latest);
                    if (sourceEnabledForSong(settings,sourceId,dated.driveSourceId)) addSummaryCount(total, dated, rows.getString(3), rows.getInt(4), blocked, settings, earliest, latest);
                    String folderId = song.optString("driveSourceId", "");
                    if ("drive".equals(sourceId) && !folderId.isEmpty()) {
                        JSONObject folder = folders.optJSONObject(folderId);
                        if (folder == null) { folder = summaryCount(); folders.put(folderId, folder); }
                        addSummaryCount(folder, dated, rows.getString(3), rows.getInt(4), blocked, settings, earliest, latest);
                    }
                } catch (org.json.JSONException malformed) { /* Match the queue's exclusion of malformed legacy rows. */ }
            }
        }
        try { return total.put("rangeStart", earliest).put("rangeEnd", latest).put("includeUndated", settings.includeUndated)
                .put("bySource", sources).put("byDriveSource", folders); }
        catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
    }
    private static JSONObject summaryCount() {
        JSONObject count = new JSONObject();
        try {
            for (String field : new String[]{"totalAvailable", "matchingCount", "undatedCount", "eligibleCount", "includedUndatedCount", "outsideRangeCount", "wordFilteredCount", "eligibleBytes", "unknownSizeCount"}) count.put(field, 0);
            return count;
        } catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
    }
    private void addSummaryCount(JSONObject count, Song song, String status, int technicalFailures,
                                        boolean blocked, AppSettings settings, long earliest, long latest) throws org.json.JSONException {
        count.put("totalAvailable", count.optLong("totalAvailable") + 1);
        if (song.date <= 0) count.put("undatedCount", count.optLong("undatedCount") + 1);
        if (!matchesSettingsDate(settings, song)) {
            count.put("outsideRangeCount", count.optLong("outsideRangeCount") + 1); return;
        }
        if (blocked) { count.put("wordFilteredCount", count.optLong("wordFilteredCount") + 1); return; }
        count.put("matchingCount", count.optLong("matchingCount") + 1);
        if (song.date <= 0) count.put("includedUndatedCount", count.optLong("includedUndatedCount") + 1);
        if ((!settings.filterDuplicates || settings.driveAlbums&&settings.completeAlbums || newStatus(status)) && technicalFailures < FailureLog.MAX_ATTEMPTS) {
            count.put("eligibleCount", count.optLong("eligibleCount") + 1);
            if (song.catalogSize() > 0) count.put("eligibleBytes", count.optLong("eligibleBytes") + song.catalogSize());
            else count.put("unknownSizeCount", count.optLong("unknownSizeCount") + 1);
        }
    }
    public synchronized JSONArray sourceStates(AppSettings settings) {
        JSONObject summary = catalogSummary(settings), counts = summary.optJSONObject("bySource");
        JSONObject folders = summary.optJSONObject("byDriveSource");
        JSONArray result = new JSONArray();
        try {
            JSONArray recorded = new JSONArray(readState("sources", "[]"));
            for (int i = 0; i < recorded.length(); i++) {
                JSONObject item = recorded.optJSONObject(i);
                if (item == null) continue;
                JSONObject count = counts.optJSONObject(item.optString("id"));
                for (String field : new String[]{"totalAvailable","matchingCount","undatedCount","eligibleCount","includedUndatedCount","outsideRangeCount","wordFilteredCount"})
                    item.put(field, count == null ? 0 : count.optLong(field));
                if ("drive".equals(item.optString("id"))) {
                    JSONArray recordedFolders = item.optJSONArray("folders");
                    if (recordedFolders != null) for (int n = 0; n < recordedFolders.length(); n++) {
                        JSONObject folder = recordedFolders.optJSONObject(n);
                        if (folder == null) continue;
                        JSONObject folderCounts = folders.optJSONObject(folder.optString("id"));
                        for (String field : new String[]{"totalAvailable","matchingCount","undatedCount","eligibleCount","includedUndatedCount","outsideRangeCount","wordFilteredCount"})
                            folder.put(field, folderCounts == null ? 0 : folderCounts.optLong(field));
                    }
                }
                result.put(item);
            }
        } catch (org.json.JSONException malformedState) { return result; }
        return result;
    }
    public synchronized SongPage songPage(boolean history, AppSettings settings, String query) {
        return songPage(history, settings, query, "all");
    }
    /** Filter the complete catalog by dates, source, search and chip before the bridge response cap. */
    public synchronized SongPage songPage(boolean history, AppSettings settings, String query, String requestedFilter) {
        return songPageInternal(history,settings,query,requestedFilter,0,SONG_PAGE_LIMIT,false);
    }
    synchronized SongPage nativeSongPage(boolean history,AppSettings settings,String query,int offset) {
        return nativeSongPage(history,settings,query,offset,40);
    }
    synchronized SongPage nativeSongPage(boolean history,AppSettings settings,String query,int offset,int requestedLimit) {
        return songPageInternal(history,settings,query,history?"all":"new",Math.max(0,offset),Math.max(1,Math.min(50,requestedLimit)),true);
    }
    private SongPage songPageInternal(boolean history,AppSettings settings,String query,String requestedFilter,int offset,int limit,boolean nativePage) {
        String originalQuery = query == null ? "" : query;
        String search = normalizeSearch(originalQuery), filter = history ? "all" : catalogFilter(requestedFilter);
        List<String> enabled = enabledSources(settings);
        String policy = history ? "" : pendingPolicyKey(settings);
        String key = originalQuery + "\u0000" + filter + "|" + policy + "|" + offset + "|" + limit + "|" + nativePage;
        PageCache cached = history ? historyPage : catalogPage;
        if (cached != null && cached.revision == songRevision && cached.key.equals(key)) return cached.page;
        String baseWhere = history ? "library_visible=1 AND status IN ('downloaded','existing')"
                : sourcePredicate(enabled) + " AND " + datePredicate(settings) + " AND " + visibleForUpdate(settings);
        String[] args = history || enabled.isEmpty() ? null : enabled.toArray(new String[0]);
        String order = history ? "downloaded_at DESC, updated DESC, id ASC"
                : "CASE WHEN " + statusPredicate("new") + " THEN 0 WHEN status IN ('downloaded','existing') THEN 1 ELSE 2 END, published DESC, updated DESC, id ASC";
        boolean inspectTitles = !history && (shiftedPublicationDays(settings) || !settings.includeArchives || !settings.excludedTitleWords.isEmpty() || settings.maxFileMb > 0 || settings.newOnly() || settings.continuousUpdates || settings.sourceBot || settings.driveEnabled);
        Set<String> alternatives = history ? Collections.emptySet() : pendingAlternatives(settings, policy);
        boolean inspectRows = inspectTitles || !search.isEmpty() || !alternatives.isEmpty();
        int total = 0, all = 0, fresh = 0, downloaded = 0;
        long pendingBytes=0, pendingUnknown=0;
        if (!inspectRows) {
            try (Cursor count = getReadableDatabase().rawQuery("SELECT COUNT(*),SUM(CASE WHEN " + statusPredicate("new")
                    + " THEN 1 ELSE 0 END),SUM(CASE WHEN " + statusPredicate("downloaded") + " THEN 1 ELSE 0 END) FROM songs WHERE " + baseWhere, args)) {
                if (count.moveToFirst()) { all = count.getInt(0); fresh = count.getInt(1); downloaded = count.getInt(2); }
            }
            total = "new".equals(filter) ? fresh : "downloaded".equals(filter) ? downloaded : all;
        }
        String where = baseWhere + (!inspectRows && !history ? " AND " + statusPredicate(filter) : "");
        JSONArray rows = new JSONArray();
        try (Cursor c = getReadableDatabase().query("songs", new String[]{"id","json","status","local_uri","error","downloaded_at","source","catalog_active","duplicate_reason","technical_failures"},
                where, args, null, null, order, inspectRows ? null : (offset + "," + limit))) {
            while (c.moveToNext()) {
                PageRead.checkpoint();
                try {
                    if (alternatives.contains(c.getString(0))) continue;
                    JSONObject j = new JSONObject(c.getString(1)); String status = c.getString(2);
                    j.put("album",Song.albumLabel(j.optString("album","")));
                    if (inspectTitles) {
                        Song candidate = Song.fromJson(j);
                        if (!settings.acceptsFile(candidate) || !sourceEnabledForSong(settings,candidate.source,candidate.driveSourceId) || !matchesSettingsDate(settings, candidate) || settings.sizeBlocked(candidate) || TitleFilter.matches(candidate.title, settings.excludedTitleWords)) continue;
                    }
                    if (!search.isEmpty()) {
                        String searchable = j.optString("title", "") + " " + j.optString("artist", "") + " " + j.optString("album", "");
                        if (!normalizeSearch(searchable).contains(search)) continue;
                    }
                    if (inspectRows) {
                        boolean pending = ((!history&&!settings.filterDuplicates)||newStatus(status)) && c.getInt(9) < FailureLog.MAX_ATTEMPTS;
                        all++; if (pending) {fresh++;if(!history&&nativePage){long size=j.optLong("size");if(size<=0)size=j.optLong("sizeEstimate");if(size>0)pendingBytes+=size;else pendingUnknown++;}} if (savedStatus(status)) downloaded++;
                        if (("new".equals(filter) && !pending) || ("downloaded".equals(filter) && !savedStatus(status))) continue;
                        total++; if (total<=offset || rows.length() >= limit) continue;
                    }
                    String reason = blockedReason(c.getString(6), status, c.getInt(7) != 0, j.optString("url", ""), settings);
                    boolean canSelect = settings.acceptsFile(j)&&c.getString(0).equals(j.optString("id")) && c.getString(6).equals(j.optString("source"))
                            && selectionEligible(c.getString(6), status, c.getInt(7) != 0, j.optString("url", ""),
                                    j.optString("driveSourceId", ""), settings);
                    JSONObject analysis=j.optJSONObject("catalogAnalysis");
                    if(!history&&analysis!=null)j.put("catalogTitle",analysis.optString("title")).put("catalogArtist",analysis.optString("artist"));
                    j.remove("catalogAnalysis");
                    j.remove("url"); j.remove("resourceKey");
                    if(history&&nativePage){
                        String other=otherLibraryCopy(c.getString(3));
                        if(!other.isEmpty())j.put("libraryTwin",other);
                    }
                    j.put("status", status).put("localUri", c.getString(3)).put("error", c.getString(4))
                            .put("downloadedAt", c.getLong(5)).put("downloadBlockedReason", reason).put("duplicateReason", c.getString(8))
                            .put("technicalFailures", c.getInt(9)).put("autoBlocked", c.getInt(9) >= FailureLog.MAX_ATTEMPTS)
                            .put("selectionEligible", canSelect);
                    rows.put(j);
                } catch (org.json.JSONException malformedRow) { /* Isolate an invalid catalog row. */ }
            }
        }
        SongPage page = new SongPage(rows, originalQuery, total);
        try {
            page.info.put("filter", filter).put("offset",offset).put("limit",limit).put("hasMore",offset+rows.length()<total).put("byStatus", new JSONObject().put("all", all).put("new", fresh).put("downloaded", downloaded));
            if(!history&&nativePage){
                if(inspectRows)page.info.put("eligibleBytes",pendingBytes).put("unknownSizeCount",pendingUnknown);
                else if(total==0)page.info.put("eligibleBytes",0).put("unknownSizeCount",0);
                else {JSONObject summary=catalogSummary(settings);page.info.put("eligibleBytes",summary.optLong("eligibleBytes")).put("unknownSizeCount",summary.optLong("unknownSizeCount"));}
            }
            if (!history && !nativePage) {
                JSONObject summary = catalogSummary(settings);
                for (String field : new String[]{"totalAvailable","matchingCount","undatedCount","eligibleCount","includedUndatedCount","outsideRangeCount","wordFilteredCount","eligibleBytes","unknownSizeCount","rangeStart","rangeEnd","includeUndated"})
                    page.info.put(field, summary.get(field));
            }
        } catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
        PageCache entry = new PageCache(key, songRevision, page);
        if (history) historyPage = entry; else catalogPage = entry;
        if(nativePage) SQLiteDatabase.releaseMemory();
        return page;
    }

    /** Explicit selection may override dates, but never a disabled/stale/completed item. */
    public synchronized String selectedDownloadBlockedReason(String id, AppSettings settings) {
        try (Cursor c = getReadableDatabase().query("songs", new String[]{"source","status","catalog_active","json"},
                "id=?", new String[]{id}, null, null, null)) {
            if (!c.moveToFirst()) return AppText.store_selected_download_blocked_reason;
            JSONObject item = new JSONObject(c.getString(3));
            if(!sourceEnabledForSong(settings,c.getString(0),item.optString("driveSourceId")))return AppText.duplicate_log_source_blocked_reason;
            return blockedReason(c.getString(0), c.getString(1), c.getInt(2) != 0, item.optString("url", ""), settings);
        } catch (org.json.JSONException malformed) {
            return AppText.store_blocked_reason;
        }
    }

    private static String blockedReason(String source, String status, boolean active, String url, AppSettings settings) {
        if (status.equals("downloaded") || status.equals("duplicate") || status.equals("existing"))
            return AppText.store_blocked_reason_2;
        if (!settings.sourceEnabled(source)) return AppText.duplicate_log_source_blocked_reason;
        if (!active) return AppText.store_blocked_reason_3;
        if (status.equals("downloading") || status.equals("queued")) return AppText.store_blocked_reason_4;
        if (CoreRules.canonicalUrl(url).isEmpty()) return AppText.store_blocked_reason_5;
        return "";
    }

    static String normalizeSearch(String value) {
        return Normalizer.normalize(value == null ? "" : value, Normalizer.Form.NFKD)
                .replaceAll("[\\u0591-\\u05c7]", "").toLowerCase(Locale.getDefault())
                .replaceAll("^[\\s\\p{Z}\\uFEFF]+|[\\s\\p{Z}\\uFEFF]+$", "");
    }

    public synchronized void status(String id, String status, String error) {
        ContentValues v = new ContentValues(); v.put("status", status); v.put("error", error == null ? "" : error); v.put("updated", System.currentTimeMillis());
        if ("error".equals(status)) v.put("library_visible", 1);
        if (getWritableDatabase().update("songs", v, "id=?", new String[]{id}) > 0) songsChanged();
    }
    public synchronized void recoverInterrupted() {
        ContentValues recovered=new ContentValues();recovered.put("status","new");recovered.put("error","");
        if(getWritableDatabase().update("songs",recovered,"status IN ('downloading','queued')",null)>0)songsChanged();
    }
    public synchronized void clearErrors() { getWritableDatabase().execSQL("UPDATE songs SET status='new',error='' WHERE status='error'"); songsChanged(); }

    /** Clear only the displayed library. Completed identities, content indexes and physical files remain intact. */
    public synchronized void clearLibraryListing() {
        SQLiteDatabase db=getWritableDatabase();db.beginTransaction();
        try{db.execSQL("UPDATE songs SET library_visible=0 WHERE status IN ('downloaded','duplicate','existing','error')");db.delete("state","key=?",new String[]{"libraryIndexSync"});db.setTransactionSuccessful();}finally{db.endTransaction();}
        songsChanged();
    }
    /** Only an explicit user library scan reveals old entries; automatic duplicate scans leave a cleared view alone. */
    public synchronized void revealLibraryFile(String uri) {
        ContentValues value = new ContentValues(); value.put("library_visible", 1);
        if (getWritableDatabase().update("songs", value,
                "library_visible=0 AND local_uri=? AND status IN ('downloaded','existing')", new String[]{uri}) > 0) songsChanged();
    }
    public synchronized long visibleLibrarySavedCount() {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT COUNT(*) FROM songs WHERE library_visible=1 AND status IN ('downloaded','existing')", null)) {
            c.moveToFirst(); return c.getLong(0);
        }
    }

    public synchronized long downloadedThisMonth(long now, ZoneId zone) {
        LocalDate today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate();
        long start = NativeCalendar.monthStart(today, zone).atStartOfDay(zone).toInstant().toEpochMilli();
        try (Cursor c = getReadableDatabase().rawQuery("SELECT COUNT(*) FROM download_history WHERE downloaded_at BETWEEN ? AND ?",
                new String[]{Long.toString(start), Long.toString(now)})) {
            c.moveToFirst(); return c.getLong(0);
        }
    }

    private static String remoteIdentity(Song s) {
        if(s.id.startsWith("extracted:") && s.url.isEmpty())return "local:"+s.id;
        if("bot".equals(s.source)&&!s.botIdentity.isEmpty())return "bot:"+s.botIdentity;
        if (!s.driveId.isEmpty()) {
            String revision = !s.md5.isEmpty() ? s.md5 : s.revision;
            return "drive:" + s.driveId + (revision.isEmpty() ? "" : ":" + revision);
        }
        return "url:" + CoreRules.canonicalUrl(s.url);
    }

    /** Small session candidates; large acoustic signatures remain in SQLite until compared. */
    public static final class HistoricalAudio {
        public final String ref, name, originalUri;
        public final AudioMetadata.Value metadata;
        public final int acousticVersion;
        public final long downloadedAt;
        HistoricalAudio(String ref, String name, AudioMetadata.Value metadata, int acousticVersion, String originalUri, long downloadedAt) {
            this.ref = ref; this.name = name; this.metadata = metadata; this.acousticVersion = acousticVersion;
            this.originalUri = originalUri; this.downloadedAt = downloadedAt;
        }
    }

    public synchronized String historicalUri(Song song) {
        if (song == null) return "";
        List<String> args = new ArrayList<>(); args.add(song.id);
        String where = "song_id=?", remote = remoteIdentity(song);
        if (!song.driveId.isEmpty() || !song.url.isEmpty()) { where += " OR remote_identity=?"; args.add(remote); }
        if (!song.md5.isEmpty()) { where += " OR md5=? COLLATE NOCASE"; args.add(song.md5); }
        try (Cursor rows = getReadableDatabase().rawQuery("SELECT history_id FROM download_history WHERE " + where
                + " ORDER BY history_id DESC LIMIT 1", args.toArray(new String[0]))) {
            return rows.moveToFirst() ? DownloadHistory.reference(rows.getLong(0)) : "";
        }
    }

    public synchronized String historicalDuplicateUri(AudioHasher.Hashes hashes) {
        if (hashes == null) return "";
        List<String> terms = new ArrayList<>(), args = new ArrayList<>();
        if (!hashes.fullSha256.isEmpty()) { terms.add("full_hash=?"); args.add(hashes.fullSha256); }
        if (!hashes.audioSha256.isEmpty()) { terms.add("audio_hash=?"); args.add(hashes.audioSha256); }
        if (!hashes.md5.isEmpty()) { terms.add("md5=? COLLATE NOCASE"); args.add(hashes.md5); }
        if (terms.isEmpty()) return "";
        try (Cursor rows = getReadableDatabase().rawQuery("SELECT history_id FROM download_history WHERE " + String.join(" OR ", terms)
                + " ORDER BY history_id DESC LIMIT 1", args.toArray(new String[0]))) {
            return rows.moveToFirst() ? DownloadHistory.reference(rows.getLong(0)) : "";
        }
    }

    public synchronized List<HistoricalAudio> downloadedAudioHistory() {
        List<HistoricalAudio> result = new ArrayList<>();
        try (Cursor rows = getReadableDatabase().rawQuery("SELECT history_id,original_name,metadata_json,duration_ms,acoustic_version,original_uri,downloaded_at"
                + " FROM download_history ORDER BY history_id DESC", null)) {
            while (rows.moveToNext()) result.add(historicalAudio(rows));
        }
        return result;
    }

    public synchronized HistoricalAudio historicalAudio(String ref) {
        long id = DownloadHistory.identifier(ref); if (id == 0) return null;
        try (Cursor rows = getReadableDatabase().rawQuery("SELECT history_id,original_name,metadata_json,duration_ms,acoustic_version,original_uri,downloaded_at"
                + " FROM download_history WHERE history_id=?", new String[]{Long.toString(id)})) {
            return rows.moveToFirst() ? historicalAudio(rows) : null;
        }
    }
    private static HistoricalAudio historicalAudio(Cursor row) {
        return new HistoricalAudio(DownloadHistory.reference(row.getLong(0)), row.getString(1),
                AudioMetadata.fromJson(row.getString(2)).duration(row.getLong(3)), row.getInt(4), row.getString(5), row.getLong(6));
    }

    public synchronized String historicalFingerprintFor(String ref) {
        long id = DownloadHistory.identifier(ref); if (id == 0) return "";
        try (Cursor rows = getReadableDatabase().rawQuery("SELECT acoustic_signature FROM download_history WHERE history_id=? AND acoustic_version=?",
                new String[]{Long.toString(id), Integer.toString(AcousticFingerprint.ANALYSIS_VERSION)})) {
            return rows.moveToFirst() ? rows.getString(0) : "";
        }
    }

    public synchronized DownloadHistory historyRecord(String ref) {
        long id = DownloadHistory.identifier(ref); if (id == 0) return null;
        try (Cursor rows = getReadableDatabase().rawQuery("SELECT history_id,song_json,original_uri,original_name,downloaded_at,metadata_json,"
                + "full_hash,audio_hash,md5,size,duration_ms,acoustic_version,legacy FROM download_history WHERE history_id=?",
                new String[]{Long.toString(id)})) {
            return rows.moveToFirst() ? new DownloadHistory(rows.getLong(0), rows.getString(1), rows.getString(2), rows.getString(3), rows.getLong(4),
                    rows.getString(5), rows.getString(6), rows.getString(7), rows.getString(8), rows.getLong(9), rows.getLong(10), rows.getInt(11), rows.getInt(12) != 0) : null;
        }
    }

    public synchronized String knownUri(Song s) {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT uri FROM identities WHERE identity=? OR identity=? LIMIT 1",
                new String[]{"id:" + s.id, remoteIdentity(s)})) { return c.moveToFirst() ? c.getString(0) : ""; }
    }
    /** A repeated manual review must retain the evidence of its earlier duplicate decision. */
    public synchronized JSONObject knownDuplicateDecision(String songId, String uri) {
        String kind = "exact", reason = DownloadHistory.identifier(uri) > 0
                ? AppText.store_duplicate_log : AppText.store_known_duplicate_decision;
        try (Cursor c = getReadableDatabase().rawQuery("SELECT duplicate_kind,duplicate_reason FROM songs WHERE id=? AND local_uri=? AND status='duplicate'",
                new String[]{songId, uri})) {
            if (c.moveToFirst()) {
                if (!c.getString(0).isEmpty()) kind = c.getString(0);
                if (!c.getString(1).isEmpty()) reason = c.getString(1);
            }
        }
        try { return new JSONObject().put("kind", kind).put("reason", reason); }
        catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
    }
    public synchronized String md5DuplicateUri(String md5) { return hashUri("md5", md5); }
    private String hashUri(String column, String hash) {
        if (hash == null || hash.isEmpty()) return "";
        try (Cursor c = getReadableDatabase().rawQuery("SELECT uri FROM files WHERE " + column + "=? LIMIT 1", new String[]{hash})) { return c.moveToFirst() ? c.getString(0) : ""; }
    }
    synchronized java.util.Set<String> exactCopies(String hash){
        java.util.Set<String> result=new java.util.HashSet<>();
        if(hash!=null && hash.length()==64){
            try(Cursor c=getReadableDatabase().rawQuery("SELECT uri FROM files WHERE full_hash=?",new String[]{hash})){
                while(c.moveToNext())result.add(c.getString(0));
            }
        }
        return result;
    }
    public synchronized String duplicateUri(AudioHasher.Hashes hashes) {
        String full = hashUri("full_hash", hashes.fullSha256);
        return !full.isEmpty() ? full : hashUri("audio_hash", hashes.audioSha256);
    }
    synchronized java.util.Set<String> indexedUris(String tree) {
        java.util.Set<String> uris = new java.util.HashSet<>();
        try (Cursor rows = getReadableDatabase().rawQuery("SELECT uri FROM files WHERE tree_uri=?", new String[]{tree})) {
            while (rows.moveToNext()) uris.add(rows.getString(0));
        }
        return uris;
    }

    public synchronized void forgetUnavailableFile(String uri) {
        SQLiteDatabase db = getWritableDatabase(); db.beginTransaction(); boolean changed = false;
        try {
            backfillDownloadedHistory(db, uri);
            db.delete("files", "uri=?", new String[]{uri});
            changed = db.delete("songs", "source='local' AND local_uri=?", new String[]{uri}) > 0;
            ContentValues hidden = new ContentValues();
            hidden.put("library_visible", 0);
            changed |= db.update("songs", hidden, "status='downloaded' AND library_visible=1 AND local_uri=?",
                    new String[]{uri}) > 0;
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
        if (changed) songsChanged();
        // Keep delivered identities: a user-deleted song must not return on every automatic update.
    }
    enum LibraryIndex { CHANGED, TAGS_NEEDED, HIDDEN, CURRENT }
    synchronized LibraryIndex libraryIndex(String uri,long size,long modified){
        if(modified<=0)return LibraryIndex.CHANGED;
        // Join the indexed file and its saved rows in one consistent lookup.
        // A hidden alias still needs to be revealed during an explicit scan.
        String sql="SELECT f.metadata_version,MIN(s.library_visible) FROM files f "
                +"JOIN songs s ON s.local_uri=f.uri AND s.status IN ('downloaded','existing') "
                +"WHERE f.uri=? AND f.size=? AND f.modified=? GROUP BY f.uri";
        try(Cursor row=getReadableDatabase().rawQuery(sql,new String[]{uri,Long.toString(size),Long.toString(modified)})){
            if(!row.moveToFirst())return LibraryIndex.CHANGED;
            if(row.getInt(0)<AudioMetadata.VERSION)return LibraryIndex.TAGS_NEEDED;
            return row.getInt(1)==0?LibraryIndex.HIDDEN:LibraryIndex.CURRENT;
        }
    }
    public synchronized boolean indexedUnchanged(String uri, long size, long modified) {
        if (modified <= 0) return false;
        try (Cursor c = getReadableDatabase().rawQuery("SELECT 1 FROM files WHERE uri=? AND size=? AND modified=?", new String[]{uri, Long.toString(size), Long.toString(modified)})) { return c.moveToFirst(); }
    }
    public synchronized boolean metadataCurrent(String uri) {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT metadata_version FROM files WHERE uri=?", new String[]{uri})) {
            return c.moveToFirst() && c.getInt(0) >= AudioMetadata.VERSION;
        }
    }
    public synchronized Song savedMetadata(String uri) {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT json FROM songs WHERE local_uri=? AND status IN ('downloaded','existing') ORDER BY CASE WHEN status='downloaded' THEN 0 ELSE 1 END LIMIT 1", new String[]{uri})) {
            return c.moveToFirst() ? Song.fromJson(new JSONObject(c.getString(0))) : null;
        } catch (org.json.JSONException malformed) { return null; }
    }
    public synchronized void recordMetadata(String uri, AudioMetadata.Value metadata) {
        ContentValues values = new ContentValues();
        values.put("metadata_json", metadata.toJson().toString()); values.put("metadata_version", AudioMetadata.VERSION);
        if (metadata.durationMs > 0) values.put("duration_ms", metadata.durationMs);
        getWritableDatabase().update("files", values, "uri=?", new String[]{uri});
    }
    public synchronized void recordFingerprint(String uri, AcousticFingerprint.Result analysis) {
        ContentValues values = new ContentValues();
        values.put("acoustic_signature", analysis.signature); values.put("acoustic_version", AcousticFingerprint.ANALYSIS_VERSION);
        if (analysis.durationMs > 0) values.put("duration_ms", analysis.durationMs);
        SQLiteDatabase db = getWritableDatabase(); db.beginTransaction();
        try {
            db.update("files", values, "uri=?", new String[]{uri});
            // Legacy analysis can be filled later, but only for the same verified
            // bytes/payload. A replacement never rewrites its predecessor's history.
            try (Cursor file = db.rawQuery("SELECT full_hash,audio_hash FROM files WHERE uri=?", new String[]{uri})) {
                if (file.moveToFirst()) {
                    ContentValues history = new ContentValues(); history.put("acoustic_signature", analysis.signature);
                    history.put("acoustic_version", AcousticFingerprint.ANALYSIS_VERSION);
                    if (analysis.durationMs > 0) { history.put("duration_ms", analysis.durationMs); }
                    db.update("download_history", history,
                            "((full_hash<>'' AND full_hash=?) OR (audio_hash<>'' AND audio_hash=?)) AND (acoustic_version<? OR acoustic_signature='')",
                            new String[]{file.getString(0), file.getString(1), Integer.toString(AcousticFingerprint.ANALYSIS_VERSION)});
                }
            }
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
    }
    public static final class AudioFile {
        public final String uri, name;
        public final AudioMetadata.Value metadata;
        public final int acousticVersion;
        public final long size, modified;
        AudioFile(String uri, String name, AudioMetadata.Value metadata, int acousticVersion, long size, long modified) {
            this.uri = uri; this.name = name; this.metadata = metadata; this.acousticVersion = acousticVersion;
            this.size = size; this.modified = modified;
        }
    }
    /** Large acoustic strings stay in SQLite; only small metadata records are retained per update. */
    public synchronized List<AudioFile> audioFiles() {
        List<AudioFile> result = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery("SELECT uri,name,metadata_json,duration_ms,acoustic_version,size,modified FROM files", null)) {
            while (c.moveToNext()) result.add(new AudioFile(c.getString(0), c.getString(1),
                    AudioMetadata.fromJson(c.getString(2)).duration(c.getLong(3)), c.getInt(4), c.getLong(5), c.getLong(6)));
        }
        return result;
    }
    public synchronized AudioFile audioFile(String uri) {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT uri,name,metadata_json,duration_ms,acoustic_version,size,modified FROM files WHERE uri=?", new String[]{uri})) {
            return c.moveToFirst() ? new AudioFile(c.getString(0), c.getString(1), AudioMetadata.fromJson(c.getString(2)).duration(c.getLong(3)),
                    c.getInt(4), c.getLong(5), c.getLong(6)) : null;
        }
    }
    public synchronized String fingerprintFor(String uri) {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT acoustic_signature FROM files WHERE uri=? AND acoustic_version=?", new String[]{uri, Integer.toString(AcousticFingerprint.ANALYSIS_VERSION)})) {
            return c.moveToFirst() ? c.getString(0) : "";
        }
    }
    public synchronized void recordFile(String uri, String tree, String name, long size, long modified, AudioHasher.Hashes hashes) {
        SQLiteDatabase db = getWritableDatabase(); db.beginTransaction(); boolean changedSongs = false;
        try {
            // Preserve the completed delivery before changing its current-file evidence.
            backfillDownloadedHistory(db, uri);
            boolean replaced = false, hadPrior = false;
            try (Cursor prior = db.rawQuery("SELECT full_hash,audio_hash FROM files WHERE uri=?", new String[]{uri})) {
                if (prior.moveToFirst()) {
                    hadPrior = true;
                    String full = prior.getString(0), audio = prior.getString(1);
                    // Only MP3 has a separate payload hash. Empty audio hashes are unknown,
                    // not evidence that two different WAV/AAC files contain the same recording.
                    boolean sameAudio = !audio.isEmpty() && audio.equals(hashes.audioSha256);
                    replaced = !full.isEmpty() && !hashes.fullSha256.isEmpty()
                            && !full.equals(hashes.fullSha256) && !sameAudio;
                }
            }
            boolean unverifiableBinding = false;
            if (!hadPrior) try (Cursor bound = db.rawQuery("SELECT 1 FROM identities WHERE uri=? LIMIT 1", new String[]{uri})) {
                unverifiableBinding = bound.moveToFirst();
            }
            if (replaced || unverifiableBinding) {
                // Only current-file associations are detached. download_history retains
                // the original successful delivery regardless of replacement or deletion.
                // A previously forgotten file has no old hash evidence left to prove its binding.
                db.delete("identities", "uri=?", new String[]{uri});
                changedSongs = db.delete("songs", "source='local' AND local_uri=?", new String[]{uri}) > 0;
                db.execSQL("UPDATE songs SET status=CASE WHEN status IN ('downloaded','duplicate','existing') THEN 'new' ELSE status END,"
                                + "local_uri='',downloaded_at=0,duplicate_of='',duplicate_kind='',duplicate_reason='',error='' WHERE local_uri=?",
                        new Object[]{uri});
                changedSongs = true;
            }
            ContentValues v = new ContentValues(); v.put("uri", uri); v.put("tree_uri", tree); v.put("name", name); v.put("size", size); v.put("modified", modified);
            v.put("full_hash", hashes.fullSha256); v.put("audio_hash", hashes.audioSha256); v.put("md5", hashes.md5);
            if (db.insertWithOnConflict("files", null, v, SQLiteDatabase.CONFLICT_REPLACE) < 0)
                throw new android.database.sqlite.SQLiteException("Could not record current file evidence");
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
        if (changedSongs) songsChanged();
    }
    // Use the existing indexed full-file hashes only when a library page is displayed.
    synchronized boolean matchesIndexedContent(String uri,String fullHash){
        try(Cursor c=getReadableDatabase().rawQuery("SELECT 1 FROM files WHERE uri=? AND full_hash=?",new String[]{uri,fullHash})){
            return c.moveToFirst();
        }
    }
    synchronized String otherLibraryCopy(String uri){
        if(uri==null||uri.isEmpty())return "";
        try(Cursor c=getReadableDatabase().rawQuery("SELECT b.uri FROM files a JOIN files b"
                +" ON b.full_hash=a.full_hash AND b.size=a.size AND b.uri<>a.uri"
                +" WHERE a.uri=? AND length(a.full_hash)=64 AND a.size>0"
                +" AND EXISTS(SELECT 1 FROM songs s WHERE s.local_uri=b.uri AND s.library_visible=1"
                +" AND s.status IN ('downloaded','existing')) ORDER BY b.uri LIMIT 1",new String[]{uri})){
            return c.moveToFirst()?c.getString(0):"";
        }
    }
    public synchronized boolean hasSavedFile(String uri) {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT 1 FROM songs WHERE local_uri=? AND status IN ('downloaded','existing') LIMIT 1", new String[]{uri})) { return c.moveToFirst(); }
    }
    public synchronized void recordExisting(String uri, String name, AudioHasher.Hashes hashes) {
        // Retain the historical ID for the first copy. A second file must
        // not overwrite that row. Fold collision detection into the existing lookup.
        String id="local:"+hashes.fullSha256;
        try(Cursor c=getReadableDatabase().rawQuery("SELECT EXISTS(SELECT 1 FROM songs WHERE local_uri=?"
                +" AND status IN ('downloaded','existing')),EXISTS(SELECT 1 FROM songs WHERE id=?)",new String[]{uri,id})){
            c.moveToFirst();
            if(c.getInt(0)!=0)return;
            if(c.getInt(1)!=0)id="local:copy:"+java.util.UUID.randomUUID();
        }
        Song song = new Song(); song.id = id; song.source = "local";
        song.title = name; song.mime = hashes.mime.isEmpty() ? "audio/*" : hashes.mime; song.size = hashes.size;
        merge(java.util.Collections.singletonList(song));
        ContentValues v = new ContentValues(); v.put("status", "existing"); v.put("local_uri", uri); v.put("downloaded_at", System.currentTimeMillis());
        getWritableDatabase().update("songs", v, "id=?", new String[]{song.id});
        songsChanged();
    }
    public synchronized void updateExistingMetadata(String uri, AudioMetadata.Value metadata) {
        Song song = savedMetadata(uri);
        if (song == null || !"local".equals(song.source)) return;
        if (!metadata.title.isEmpty()) song.title = metadata.title;
        if (!metadata.artist.isEmpty()) song.artist = metadata.artist;
        if (!metadata.album.isEmpty()) song.album = metadata.album;
        if (!metadata.albumArtist.isEmpty()) song.albumArtist = metadata.albumArtist;
        if (metadata.durationMs > 0) song.durationMs = metadata.durationMs;
        ContentValues values = new ContentValues(); values.put("json", song.toJson().toString());
        if (getWritableDatabase().update("songs", values, "id=?", new String[]{song.id}) > 0) songsChanged();
    }
    public synchronized void complete(Song song, String uri, boolean duplicate) {
        complete(song, uri, duplicate, duplicate ? "exact" : "", "");
    }
    public synchronized void complete(Song song, String uri, boolean duplicate, String kind, String reason) {
        complete(song, uri, duplicate, kind, reason, "");
    }
    synchronized void completeSaved(Song song, String uri, String transfer) {
        complete(song, uri, false, "", "", transfer);
    }
    synchronized void completeExtracted(Song song,String transfer){
        if(!CompressedFile.is(song))throw new IllegalArgumentException();
        complete(song,"",false,"","",transfer,true);
    }
    private void complete(Song song, String uri, boolean duplicate, String kind, String reason, String transfer) {
        complete(song,uri,duplicate,kind,reason,transfer,false);
    }
    private void complete(Song song, String uri, boolean duplicate, String kind, String reason, String transfer,boolean extracted) {
        SQLiteDatabase db = getWritableDatabase(); db.beginTransaction();
        boolean resolvedFailure = false, resolvedDuplicate = false, resolvedFilter = false;
        try {
            song = withSourceObservation(db, song);
            boolean preserveSaved = false;
            if(extracted)try(Cursor prior=db.rawQuery("SELECT local_uri FROM songs WHERE id=?",new String[]{song.id})){
                if(prior.moveToFirst()&&!prior.getString(0).isEmpty())uri=prior.getString(0);
            }
            if (duplicate) try (Cursor prior = db.rawQuery("SELECT status,local_uri FROM songs WHERE id=?", new String[]{song.id})) {
                preserveSaved = prior.moveToFirst() && savedStatus(prior.getString(0)) && uri.equals(prior.getString(1));
            }
            long completedAt = System.currentTimeMillis();
            ContentValues v = new ContentValues(); v.put("status", duplicate ? "duplicate" : "downloaded"); v.put("local_uri", uri); v.put("error", ""); v.put("downloaded_at", completedAt);
            v.put("library_visible", 1);
            v.put("duplicate_of", duplicate ? uri : ""); v.put("duplicate_kind", duplicate ? kind : ""); v.put("duplicate_reason", duplicate ? reason : "");
            v.put("json", song.toJson().toString());
            if ("bot".equals(song.source)) {
                v.put("published", song.date); v.put("published_end", song.dateEnd); v.put("archive_month", song.archiveMonthId);
            }
            if (!duplicate) v.put("technical_failures", 0);
            if(song.id.startsWith("extracted:") && song.url.isEmpty() && !duplicate){
                // Each saved copy belongs in the library, independently of the catalog source.
                Song local=Song.fromJson(song.toJson());
                local.source="local";
                local.id="local:extracted:"+java.util.UUID.randomUUID();
                v.put("id",local.id);
                v.put("source",local.source);
                v.put("json",local.toJson().toString());
                v.put("published",local.date);
                v.put("updated",completedAt);
                v.put("catalog_active",0);
                db.insertOrThrow("songs",null,v);
            } else if (!preserveSaved) db.update("songs", v, "id=?", new String[]{song.id});
            // Only a completed app save creates successful-delivery history. Local
            // indexing and skipped duplicates (including history refs) never do.
            if (!duplicate && !extracted) insertDownloadedHistory(db, song, uri, completedAt, false);
            ContentValues resolved = new ContentValues(); resolved.put("resolution", duplicate ? "existing" : "downloaded");
            resolved.put("retry_uri", uri);
            resolvedFailure = db.update("failure_events", resolved, "song_id=? AND resolution='failed'", new String[]{song.id}) > 0;
            resolvedFilter = db.update("filtered_events", resolved, "song_id=? AND resolution='blocked'", new String[]{song.id}) > 0;
            if (!duplicate) resolvedDuplicate = db.update("duplicate_events", resolved, "song_id=? AND resolution='skipped'", new String[]{song.id}) > 0;
            if(!extracted) for (String identity : new String[]{"id:" + song.id, remoteIdentity(song)}) {
                ContentValues i = new ContentValues(); i.put("identity", identity); i.put("song_id", song.id); i.put("uri", uri);
                db.insertWithOnConflict("identities", null, i, SQLiteDatabase.CONFLICT_REPLACE);
            }
            db.delete("pending", "song_id=?", new String[]{song.id});
            if (!transfer.isEmpty()) reclassifyTransfer(db, transfer, NetworkUsage.SAVED);
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
        songsChanged();
        if (resolvedFailure) failureChanged();
        if (resolvedDuplicate) duplicateChanged();
        if (resolvedFilter) filteredChanged();
    }
    /** Switching to content-only must allow a user to reconsider previous metadata-only decisions. */
    public synchronized void reconsiderMetadataDuplicates() {
        SQLiteDatabase db = getWritableDatabase(); db.beginTransaction();
        try {
            db.execSQL("DELETE FROM identities WHERE song_id IN (SELECT id FROM songs WHERE status='duplicate' AND duplicate_kind='metadata')");
            db.execSQL("UPDATE songs SET status='new',local_uri='',error='',downloaded_at=0,duplicate_of='',duplicate_kind='',duplicate_reason='' WHERE status='duplicate' AND duplicate_kind='metadata'");
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
        songsChanged();
    }
    public synchronized void pending(String uri, String id, String tree, long size) {
        ContentValues v = new ContentValues(); v.put("uri", uri); v.put("song_id", id); v.put("tree_uri", tree); v.put("expected_size", size);
        getWritableDatabase().insertOrThrow("pending", null, v);
    }
    public synchronized JSONArray pendingFiles() {
        JSONArray out = new JSONArray();
        try (Cursor c = getReadableDatabase().rawQuery("SELECT uri,song_id,tree_uri,expected_size FROM pending", null)) {
            while (c.moveToNext()) { try { out.put(new JSONObject().put("uri", c.getString(0)).put("songId", c.getString(1)).put("treeUri", c.getString(2)).put("size", c.getLong(3))); } catch (Exception ignored) {} }
        }
        return out;
    }
    public synchronized void removePending(String uri) { getWritableDatabase().delete("pending", "uri=?", new String[]{uri}); }
    public synchronized long count(String status) {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT COUNT(*) FROM songs WHERE status=?", new String[]{status})) { c.moveToFirst(); return c.getLong(0); }
    }
    public synchronized long todayBytes() { return usage(LocalDate.now().toString()); }
    public synchronized long monthBytes() {
        return monthUsage(LocalDate.now(), 1);
    }
    public synchronized long monthBytes(AppSettings settings) { return monthUsage(LocalDate.now(), settings.quotaResetDay); }
    private long monthUsage(LocalDate day, int resetDay) {
        String start = AppSettings.quotaCycleStart(day, resetDay).toString();
        try (Cursor c = getReadableDatabase().rawQuery("SELECT COALESCE(SUM(bytes),0) FROM usage WHERE day BETWEEN ? AND ?",
                new String[]{start, day.toString()})) { c.moveToFirst(); return c.getLong(0); }
    }
    // Successful delivery history is the sole download quota ledger. Transfer
    // attempts, temporary bytes, duplicate checks and existing-file scans only
    // affect general network usage (where applicable). Clearing the library
    // or deleting a delivered file does not erase its completed usage.
    synchronized long savedBytes(LocalDate from, LocalDate through, java.time.ZoneId zone) {
        long start = from.atStartOfDay(zone).toInstant().toEpochMilli();
        long end = through.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT COALESCE(SUM(MAX(size,0)),0) FROM download_history WHERE downloaded_at>=? AND downloaded_at<?",
                new String[]{Long.toString(start), Long.toString(end)})) {
            c.moveToFirst(); return c.getLong(0);
        }
    }
    public synchronized long downloadTodayBytes() {
        LocalDate day = LocalDate.now(); return savedBytes(day, day, java.time.ZoneId.systemDefault());
    }
    public synchronized long downloadMonthBytes(AppSettings settings) {
        LocalDate day = LocalDate.now(); return savedBytes(AppSettings.quotaCycleStart(day, settings.quotaResetDay), day, java.time.ZoneId.systemDefault());
    }
    public synchronized long generalMonthBytes(AppSettings settings) { return monthColumn(LocalDate.now(), settings.generalQuotaResetDay, false); }
    public synchronized JSONObject networkUsage(AppSettings settings) throws org.json.JSONException {
        LocalDate today = LocalDate.now(), first = AppSettings.quotaCycleStart(today, settings.generalQuotaResetDay);
        return new JSONObject().put("from", first.toString()).put("through", today.toString())
                .put("today", usagePeriod(today, today, todayBytes()))
                .put("cycle", usagePeriod(first, today, generalMonthBytes(settings)));
    }
    private JSONObject usagePeriod(LocalDate first, LocalDate last, long total) throws org.json.JSONException {
        JSONObject breakdown = new JSONObject();
        long allocated = 0;
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT purpose,SUM(bytes) FROM network_usage WHERE day BETWEEN ? AND ? GROUP BY purpose",
                new String[]{first.toString(), last.toString()})) {
            while (c.moveToNext()) {
                long bytes = c.getLong(1);
                breakdown.put(c.getString(0), bytes);
                allocated += bytes;
            }
        }
        breakdown.put(NetworkUsage.UNCLASSIFIED, Math.max(0, total - allocated));
        return new JSONObject().put("total", total).put("breakdown", breakdown);
    }
    public synchronized long remainingGeneralBytes(AppSettings settings) {
        return remainingBytes(LocalDate.now(), settings.generalDailyLimit(), settings.generalMonthlyLimit(), settings.generalQuotaResetDay);
    }
    public synchronized long remainingBytes(AppSettings settings) {
        return Math.min(remainingGeneralBytes(settings), remainingDownloadBytes(settings, LocalDate.now()));
    }
    /** If a quota is exhausted, the next useful automatic check is at
     * the latest applicable reset, not every scan interval until then. */
    synchronized long nextQuotaOpening(AppSettings settings) {
        LocalDate today = LocalDate.now();
        return AutomaticSchedule.quotaOpening(settings, today, java.time.ZoneId.systemDefault(),
                settings.activeDailyLimit() == Long.MAX_VALUE ? 0 : downloadTodayBytes(),
                settings.activeMonthlyLimit() == Long.MAX_VALUE ? 0 : downloadMonthBytes(settings),
                settings.generalMonthlyLimit() == Long.MAX_VALUE ? 0 : generalMonthBytes(settings));
    }
    synchronized long remainingDownloadBytes(AppSettings settings, LocalDate day) {
        java.time.ZoneId zone = java.time.ZoneId.systemDefault();
        return Math.min(settings.activeDailyLimit() == Long.MAX_VALUE ? Long.MAX_VALUE : CoreRules.remaining(settings.activeDailyLimit(), savedBytes(day, day, zone)),
                settings.activeMonthlyLimit() == Long.MAX_VALUE ? Long.MAX_VALUE : CoreRules.remaining(settings.activeMonthlyLimit(), savedBytes(AppSettings.quotaCycleStart(day, settings.quotaResetDay), day, zone)));
    }
    private long monthColumn(LocalDate day, int resetDay, boolean download) {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT COALESCE(SUM(" + (download ? "download_bytes" : "bytes") + "),0) FROM usage WHERE day BETWEEN ? AND ?",
                new String[]{AppSettings.quotaCycleStart(day, resetDay).toString(), day.toString()})) { c.moveToFirst(); return c.getLong(0); }
    }
    private long remainingBytes(LocalDate day, long dailyLimit, long monthlyLimit, int resetDay) {
        long daily = dailyLimit == Long.MAX_VALUE ? Long.MAX_VALUE
                : CoreRules.remaining(dailyLimit, usage(day.toString()));
        long monthly = monthlyLimit == Long.MAX_VALUE ? Long.MAX_VALUE
                : CoreRules.remaining(monthlyLimit, monthUsage(day, resetDay));
        return Math.min(daily, monthly);
    }
    private long usage(String day) {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT bytes FROM usage WHERE day=?", new String[]{day})) { return c.moveToFirst() ? c.getLong(0) : 0L; }
    }
    public static final class Reservation {
        public final String day; public final int amount;
        final String purpose, transfer;
        Reservation(String day, int amount) { this(day, amount, "", ""); }
        Reservation(String day, int amount, String purpose, String transfer) {
            this.day = day; this.amount = amount; this.purpose = purpose; this.transfer = transfer;
        }
    }
    /** Reserve before reading. A killed process may overcount one block but never undercounts it. */
    public synchronized Reservation reserve(int requested, AppSettings settings) {
        return reserve(requested, settings.generalDailyLimit(), settings.generalMonthlyLimit(), LocalDate.now(), settings.generalQuotaResetDay);
    }
    synchronized Reservation reserve(int requested, AppSettings settings, String purpose, String transfer) {
        return reserve(requested, settings.generalDailyLimit(), settings.generalMonthlyLimit(), LocalDate.now(),
                settings.generalQuotaResetDay, purpose, transfer);
    }
    public synchronized Reservation reserveDownload(int requested, AppSettings settings) {
        // Only general usage is charged during a transfer; successful bytes
        // are counted atomically by Store.complete after verified storage.
        return reserve(requested, settings);
    }
    public synchronized Reservation reserve(int requested, long dailyLimit) {
        return reserve(requested, dailyLimit, Long.MAX_VALUE, LocalDate.now());
    }
    synchronized Reservation reserve(int requested, long dailyLimit, long monthlyLimit, LocalDate date) {
        return reserve(requested, dailyLimit, monthlyLimit, date, 1);
    }
    synchronized Reservation reserve(int requested, long dailyLimit, long monthlyLimit, LocalDate date, int resetDay) {
        return reserve(requested, dailyLimit, monthlyLimit, date, resetDay, "", "");
    }
    private Reservation reserve(int requested, long dailyLimit, long monthlyLimit, LocalDate date, int resetDay, String purpose, String transfer) {
        SQLiteDatabase db = getWritableDatabase(); db.beginTransaction();
        try {
            String day = date.toString();
            int n = (int)Math.max(0, Math.min(requested, remainingBytes(date, dailyLimit, monthlyLimit, resetDay)));
            if (n > 0) {
                db.execSQL("INSERT OR IGNORE INTO usage(day,bytes) VALUES(?,0)", new Object[]{day});
                db.execSQL("UPDATE usage SET bytes=bytes+? WHERE day=?", new Object[]{n, day});
                if (!purpose.isEmpty()) assignUsage(db, day, purpose, transfer, n);
                uiChanged();
            }
            db.setTransactionSuccessful(); return new Reservation(day, n, purpose, transfer);
        } finally { db.endTransaction(); }
    }
    public synchronized void refund(Reservation r, int unused) {
        if (r == null || unused <= 0 || unused > r.amount) return;
        SQLiteDatabase db = getWritableDatabase(); db.beginTransaction();
        try {
            db.execSQL("UPDATE usage SET bytes=MAX(0,bytes-?) WHERE day=?", new Object[]{unused, r.day});
            if (!r.purpose.isEmpty())
                db.execSQL("UPDATE network_usage SET bytes=MAX(0,bytes-?) WHERE day=? AND purpose=? AND transfer=?",
                        new Object[]{unused, r.day, r.purpose, r.transfer});
            db.setTransactionSuccessful();
            uiChanged();
        } finally { db.endTransaction(); }
    }
    private static void assignUsage(SQLiteDatabase db, String day, String purpose, String transfer, long bytes) {
        db.execSQL("INSERT OR IGNORE INTO network_usage(day,purpose,transfer,bytes) VALUES(?,?,?,0)",
                new Object[]{day, purpose, transfer});
        db.execSQL("UPDATE network_usage SET bytes=bytes+? WHERE day=? AND purpose=? AND transfer=?",
                new Object[]{bytes, day, purpose, transfer});
    }
    synchronized void finishNetworkTransfer(String transfer, String purpose) {
        SQLiteDatabase db = getWritableDatabase(); db.beginTransaction();
        try {
            reclassifyTransfer(db, transfer, purpose);
            db.setTransactionSuccessful();
            uiChanged();
        } finally { db.endTransaction(); }
    }
    private static void reclassifyTransfer(SQLiteDatabase db, String transfer, String purpose) {
        String condition = transfer.isEmpty() ? "purpose=?" : "purpose=? AND transfer=?";
        String[] args = transfer.isEmpty() ? new String[]{NetworkUsage.TRANSFER} : new String[]{NetworkUsage.TRANSFER, transfer};
        try (Cursor rows = db.rawQuery("SELECT day,SUM(bytes) FROM network_usage WHERE " + condition + " GROUP BY day", args)) {
            while (rows.moveToNext()) {
                long bytes = rows.getLong(1);
                if (bytes > 0) assignUsage(db, rows.getString(0), purpose, "", bytes);
            }
        }
        db.delete("network_usage", condition, args);
    }
    public synchronized void state(String key, String value) {
        ContentValues v = new ContentValues(); v.put("key", key); v.put("value", value);
        getWritableDatabase().insertWithOnConflict("state", null, v, SQLiteDatabase.CONFLICT_REPLACE);
        uiChanged();
    }
    public synchronized String readState(String key, String fallback) {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT value FROM state WHERE key=?", new String[]{key})) { return c.moveToFirst() ? c.getString(0) : fallback; }
    }
}
