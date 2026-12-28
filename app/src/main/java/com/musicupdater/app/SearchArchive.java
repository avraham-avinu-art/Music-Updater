package com.musicupdater.app;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import org.json.JSONObject;
import java.time.LocalDate;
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
    private static final String SEED = CatalogAnalysis.SNAPSHOT_FORMAT;
    private static final String ASSET = "catalog-ready-20261203.db";
    private static final long REFRESH_MS = 7L * 24 * 60 * 60 * 1000;
    private static SearchArchive instance;
    private final java.util.concurrent.locks.ReentrantReadWriteLock access = new java.util.concurrent.locks.ReentrantReadWriteLock();
    private final java.util.concurrent.locks.ReentrantLock deliveryInstall = new java.util.concurrent.locks.ReentrantLock();
    // Catalog readers continue using the old, complete generation while the
    // new prepared asset and its local delta are staged. Serialize only writes.
    private final java.util.concurrent.locks.ReentrantLock mutations = new java.util.concurrent.locks.ReentrantLock(true);
    private final java.util.concurrent.atomic.AtomicInteger waitingWriters=new java.util.concurrent.atomic.AtomicInteger();
    private final java.util.concurrent.atomic.AtomicBoolean upgrading=new java.util.concurrent.atomic.AtomicBoolean();
    // The prepared generation remains readable during staging. Yield disk/CPU
    // to its readers without restarting the copy or delaying queued writes.
    private final java.util.concurrent.atomic.AtomicInteger foregroundReads=new java.util.concurrent.atomic.AtomicInteger();
    private boolean yieldForSearch(){
        for(int i=0;i<8 && foregroundReads.get()>0 && waitingWriters.get()==0;i++){
            try{Thread.sleep(12);}
            catch(InterruptedException stop){Thread.currentThread().interrupt();return true;}
        }
        return false;
    }
    private volatile long nextUpgradeAttempt;
    private volatile boolean packagedSuperseded;
    private void beginMutation(){
        waitingWriters.incrementAndGet();
        try{mutations.lock();}finally{waitingWriters.decrementAndGet();}
        access.readLock().lock();
    }
    private void endMutation(){access.readLock().unlock();mutations.unlock();}

    private static java.util.Set<String> fullSearchPass(String reason){
        if(BuildConfig.DEBUG)android.util.Log.i("CatalogQA","SEARCH_INDEX fallback="+reason);
        return java.util.Collections.emptySet();
    }
    // Store can already hold a write transaction. Never wait on an archive
    // mutation here: an archive writer may need Store to finish its work.
    static java.util.Set<String> outsideSearchCandidates(List<Song> songs,Map<String,String> stamps){
        SearchArchive current;
        synchronized(SearchArchive.class){current=instance;}
        if(current==null)return fullSearchPass("uninitialized");
        if(current.upgrading.get())return fullSearchPass("upgrading");
        if(current.mutations.isHeldByCurrentThread())return fullSearchPass("same_writer");
        if(!current.mutations.tryLock())return current.parallelCandidates(songs,stamps);
        try{
            if(!current.access.readLock().tryLock())return fullSearchPass("replacement");
            try{
                if(PreparedDuplicates.generation().isEmpty()||!PreparedDuplicates.generation().equals(current.activeVersion))
                    return fullSearchPass("generation");
                return ArchiveDuplicateIndex.outsideMetadataCandidates(current.getReadableDatabase(),songs,stamps);
            }catch(android.database.sqlite.SQLiteException|IllegalArgumentException unavailable){
                return fullSearchPass(unavailable.getClass().getSimpleName());
            }finally{current.access.readLock().unlock();}
        }finally{current.mutations.unlock();}
    }

    // A writer may need Store, so never queue for its lock. A separate
    // read-only connection sees committed data only. Discard the entire hint
    // if a commit occurred across the posting and membership reads.
    private final java.util.concurrent.atomic.AtomicBoolean candidateReader=new java.util.concurrent.atomic.AtomicBoolean();
    private java.util.Set<String> parallelCandidates(List<Song> songs,Map<String,String> stamps){
        String version=PreparedDuplicates.generation();
        if(version.isEmpty()||!candidateReader.compareAndSet(false,true))return fullSearchPass("busy_reader");
        List<Song> snapshot=new ArrayList<>(songs);
        Map<String,String> keys=new HashMap<>(stamps);
        java.util.concurrent.FutureTask<java.util.Set<String>> task=new java.util.concurrent.FutureTask<>(()->{
            if(!access.readLock().tryLock())return fullSearchPass("replacement");
            try{
                if(!version.equals(activeVersion)||upgrading.get())return fullSearchPass("generation");
                return readCommittedCandidates(context.getDatabasePath("search-archive.db"),snapshot,keys);
            }finally{access.readLock().unlock();}
        });
        Thread reader=new Thread(()->{
            try{task.run();}finally{candidateReader.set(false);}
        },"catalog-candidates");
        reader.start();
        try{
            java.util.Set<String> result=task.get(600,java.util.concurrent.TimeUnit.MILLISECONDS);
            PageRead.checkpoint();
            return result;
        }catch(InterruptedException interrupted){
            Thread.currentThread().interrupt();
            throw new java.util.concurrent.CancellationException("Interrupted archive read");
        }catch(java.util.concurrent.TimeoutException|java.util.concurrent.ExecutionException ex){
            return fullSearchPass(ex.getClass().getSimpleName());
        }finally{task.cancel(true);}
    }
    static java.util.Set<String> readCommittedCandidates(java.io.File file,List<Song> songs,Map<String,String> keys){
        // Never let a speculative read invoke Android's default corruption
        // handler, which can remove the database owned by the live helper.
        try(SQLiteDatabase db=SQLiteDatabase.openDatabase(file.getPath(),null,
                SQLiteDatabase.OPEN_READONLY|SQLiteDatabase.NO_LOCALIZED_COLLATORS,ignored->{})){
            long before=android.database.DatabaseUtils.longForQuery(db,"PRAGMA data_version",null);
            java.util.Set<String> hints=ArchiveDuplicateIndex.outsideMetadataCandidates(db,songs,keys);
            long after=android.database.DatabaseUtils.longForQuery(db,"PRAGMA data_version",null);
            return before==after?hints:fullSearchPass("concurrent_commit");
        }
    }

    /** Close the read-heavy SQLite pool only between operations. Never wait for a reader
     * while holding the Store monitor: archive visitors can also access Store. */
    static void releaseIdleConnection() {
        SearchArchive current;
        synchronized (SearchArchive.class) { current=instance; }
        if(current==null || current.upgrading.get() || !current.access.writeLock().tryLock()) return;
        try { current.close(); }
        finally { current.access.writeLock().unlock(); }
    }
    private final Context context;
    private volatile String activeVersion;
    private static final String DELIVERY_STATE="catalog_delivery_state";
    private final ZoneId zone = ZoneId.systemDefault();

    static synchronized SearchArchive get(Context context) {
        if(instance==null){
            Context app=context.getApplicationContext();
            if(BuildConfig.PERSONAL_EDITION){
                instance=new SearchArchive(app,"personal");
                PreparedDuplicates.setGeneration("personal");
                return instance;
            }
            java.io.File target=app.getDatabasePath("search-archive.db");
            String version=packagedVersion(app),active=version;
            try{
                cleanupReplacementFiles(app,target);
                if(!target.isFile()){
                    installAsset(app,target);
                    try(SQLiteDatabase db=SQLiteDatabase.openDatabase(target.getPath(),null,SQLiteDatabase.OPEN_READWRITE)){
                        CatalogLocalDelta.create(db);
                    }
                }else active=retainedGeneration(target);
            }catch(Exception failure){
                if(!target.isFile())throw new IllegalStateException("Packaged catalog unavailable",failure);
                active=retainedGeneration(target);
                android.util.Log.w("MusicUpdater","Using retained catalog",failure);
            }
            instance=new SearchArchive(app,active);
            PreparedDuplicates.setGeneration(active);
            instance.resumeIndexing();
        }
        if(!BuildConfig.PERSONAL_EDITION)instance.requestPackagedUpgrade();
        return instance;
    }

    static void scheduleExistingUpgrade(Context context){
        if(BuildConfig.PERSONAL_EDITION)return;
        if(context.getApplicationContext().getDatabasePath("search-archive.db").isFile())get(context);
    }

    private void requestPackagedUpgrade(){
        if(packagedSuperseded||activeVersion.equals(packagedVersion(context)))return;
        long now=android.os.SystemClock.elapsedRealtime();
        if(now<nextUpgradeAttempt||!upgrading.compareAndSet(false,true))return;
        Thread task=new Thread(()->{
            try{
                for(int attempt=0;attempt<4;attempt++){
                    if(activeVersion.equals(packagedVersion(context))||upgradePackaged())return;
                    try{Thread.sleep(1000L*(attempt+1));}catch(InterruptedException stopped){Thread.currentThread().interrupt();return;}
                }
            }catch(Exception failure){
                android.util.Log.w("MusicUpdater","Packaged upgrade deferred; previous catalog remains available",failure);
            }finally{
                nextUpgradeAttempt=android.os.SystemClock.elapsedRealtime()+15000;
                upgrading.set(false);
            }
        },"catalog-generation-upgrade");
        task.setPriority(Thread.MIN_PRIORITY);task.setDaemon(true);task.start();
    }

    private boolean upgradePackaged() throws Exception{
        final long started=android.os.SystemClock.elapsedRealtime();
        if(!deliveryInstall.tryLock())return false;
        java.io.File staged=null;
        try{
            java.io.File target=context.getDatabasePath("search-archive.db");
            String version=packagedVersion(context);
            if(version.equals(activeVersion))return true;
            DeliveryState installed=installedDelivery(target);
            if(installed!=null&&installed.publishedAt>=packagedBuiltAt(context)){packagedSuperseded=true;return true;}
            staged=java.io.File.createTempFile("catalog-replacement-",".db",target.getParentFile());
            // This is the only large copy, and it is not performed under either
            // the reader lock or the mutation gate.
            installAsset(context,staged,this::yieldForSearch);
            // prepareMerged checks the generation immediately on opening and
            // performs the full quick_check after all local observations have
            // been applied, before activation. Do not read the entire bundled
            // database twice just to verify the same immutable seed.
            upgradeMemory("asset-staged");
            boolean replaced=replaceWithStaged(target,version,staged,this::yieldForSearch,null);
            if(replaced)android.util.Log.i("CatalogQA","CATALOG_UPGRADE_COMPLETED elapsedMs="+(android.os.SystemClock.elapsedRealtime()-started));
            return replaced;
        }catch(java.io.InterruptedIOException deferred){
            return false;
        }finally{
            discardStage(staged);
            deliveryInstall.unlock();
        }
    }

    // The only exclusive reader section is closing the old helper and the
    // same-directory atomic rename. Writes arriving during staging take priority.
    private boolean replaceWithStaged(java.io.File target,String version,java.io.File staged,
            BooleanSupplier cancelled,CatalogDeliveryPackage.Manifest delivery) throws Exception{
        if(!mutations.tryLock())return false;
        boolean activated=false;
        try{
            BooleanSupplier stopped=()->cancelled.getAsBoolean()||waitingWriters.get()>0;
            checkReplacement(stopped);
            // Upgrade old SQLite schemas once before the separate staging connection reads them.
            access.readLock().lock();
            try{getWritableDatabase();}finally{access.readLock().unlock();}
            String previous=PreparedDuplicates.useThreadGeneration(version);
            try{MusicIdentity.beginMigration();prepareMerged(target,version,staged,stopped,delivery);}
            finally{MusicIdentity.endMigration();PreparedDuplicates.restoreThreadGeneration(previous);}
            checkReplacement(stopped);
            if(!access.writeLock().tryLock(2,java.util.concurrent.TimeUnit.SECONDS))return false;
            try{
                checkReplacement(stopped);
                close();
                try(SQLiteDatabase old=SQLiteDatabase.openDatabase(target.getPath(),null,SQLiteDatabase.OPEN_READWRITE);
                    Cursor journal=old.rawQuery("PRAGMA journal_mode=DELETE",null)){
                    if(!journal.moveToFirst()||!"delete".equalsIgnoreCase(journal.getString(0)))
                        throw new java.io.IOException("Cannot close previous catalog journal");
                }
                checkReplacement(stopped);
                java.nio.file.Files.move(staged.toPath(),target.toPath(),java.nio.file.StandardCopyOption.ATOMIC_MOVE,java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                botDelta=null;
                activeVersion=version;
                PreparedDuplicates.setGeneration(version);
                activated=true;
                android.util.Log.i("CatalogQA","CATALOG_REPLACED bytes="+target.length()
                        +" elapsedRealtimeMs="+android.os.SystemClock.elapsedRealtime());
            }finally{access.writeLock().unlock();}
        }finally{mutations.unlock();}
        // Store callbacks can acquire their own monitor; never hold archive locks.
        if(activated){
            // Make the new generation available immediately. Closing the staged
            // and old database connections releases their owned resources.
            // Do not force process-wide GC or flush unrelated UI/database caches:
            // a brief migration memory peak is preferable to a user-visible stall.
            Store.get(context).catalogGenerationChanged();
            upgradeMemory("activated");
        }
        return activated;
    }

    @Override public void onConfigure(SQLiteDatabase db) {
        super.onConfigure(db);
        db.execSQL("PRAGMA cache_size=-1024");
    }

    private SearchArchive(Context context,String version) {
        super(context, "search-archive.db", null, 6);
        this.context = context;
        this.activeVersion=version;
        // ATTACH is used only for an upgrade from an earlier snapshot.
    }

    private static String packagedVersion(Context context) {
        try(java.io.InputStream in=context.getAssets().open("catalog-version.txt");
            java.io.BufferedReader reader=new java.io.BufferedReader(new java.io.InputStreamReader(in,java.nio.charset.StandardCharsets.UTF_8))){
            String value=reader.readLine();
            if(value==null||!value.matches(SEED+"-[0-9a-f]{64}"))throw new IllegalStateException("Invalid packaged catalog version");
            return value;
        }catch(java.io.FileNotFoundException legacy){return SEED;}
        catch(java.io.IOException failure){throw new IllegalStateException("Catalog version unavailable",failure);}
    }
    private static long packagedBuiltAt(Context context) throws java.io.IOException {
        try(java.io.InputStream in=context.getAssets().open("catalog-built-at.txt");
            java.io.BufferedReader reader=new java.io.BufferedReader(new java.io.InputStreamReader(in,java.nio.charset.StandardCharsets.UTF_8))){
            long value=Long.parseLong(reader.readLine());
            if(value<=0)throw new java.io.IOException("Invalid bundled catalog time");
            return value;
        }catch(NumberFormatException invalid){throw new java.io.IOException("Invalid bundled catalog time",invalid);}
    }
    private static final class DeliveryState {
        final String generation;final long publishedAt,verifiedAt;
        DeliveryState(String generation,long publishedAt,long verifiedAt){this.generation=generation;this.publishedAt=publishedAt;this.verifiedAt=verifiedAt;}
    }
    private static DeliveryState installedDelivery(java.io.File target) {
        if(!target.isFile())return null;
        try(SQLiteDatabase db=SQLiteDatabase.openDatabase(target.getPath(),null,SQLiteDatabase.OPEN_READONLY)){
            if(db.getVersion()!=6||!table(db,"main",DELIVERY_STATE))return null;
            String verified=column(db,"main",DELIVERY_STATE,"verified_at")?"verified_at":"0";
            try(Cursor rows=db.rawQuery("SELECT generation,published_at,"+verified+" FROM "+DELIVERY_STATE+" WHERE id=1",null)){
                if(!rows.moveToFirst())return null;
                String version=rows.getString(0);long published=rows.getLong(1);
                if(published<=0||!version.matches(java.util.regex.Pattern.quote(SEED)+"-[0-9a-f]{64}")||!current(db,version))return null;
                return new DeliveryState(version,published,rows.getLong(2));
            }
        }catch(RuntimeException invalid){android.util.Log.w("MusicUpdater","Retained catalog delivery marker unavailable",invalid);return null;}
    }
    /** Read only a small local marker if a previously delivered catalog
     * exists. No first-launch copy, indexing, or network work at startup. */
    static synchronized void restoreInstalledGeneration(Context context){
        if(BuildConfig.PERSONAL_EDITION)return;
        if(instance!=null){PreparedDuplicates.setGeneration(instance.activeVersion);return;}
        java.io.File target=context.getApplicationContext().getDatabasePath("search-archive.db");
        if(target.isFile())PreparedDuplicates.setGeneration(retainedGeneration(target));
    }
    private static void checkReplacement(BooleanSupplier cancelled) throws java.io.InterruptedIOException {
        if(cancelled.getAsBoolean()||Thread.currentThread().isInterrupted())
            throw new java.io.InterruptedIOException("Catalog replacement cancelled");
    }
    private static long scalar(SQLiteDatabase db,String sql,String[] args) throws java.io.IOException {
        try(Cursor c=db.rawQuery(sql,args)){if(!c.moveToFirst())throw new java.io.IOException("Missing catalog validation row");return c.getLong(0);}
    }
    private static void requireColumns(SQLiteDatabase db,String table,String... expected) throws java.io.IOException {
        java.util.List<String> names=new java.util.ArrayList<>();
        try(Cursor c=db.rawQuery("PRAGMA table_info("+table+")",null)){
            while(c.moveToNext())names.add(c.getString(1));
        }
        if(!names.equals(java.util.Arrays.asList(expected)))throw new java.io.IOException("Unexpected catalog columns "+table);
    }
    private static void verifyStagedDatabase(java.io.File staged,CatalogDeliveryPackage.Manifest m,BooleanSupplier cancelled) throws Exception {
        checkReplacement(cancelled);
        try(SQLiteDatabase db=SQLiteDatabase.openDatabase(staged.getPath(),null,SQLiteDatabase.OPEN_READONLY)){
            if(db.getVersion()!=6)throw new java.io.IOException("Unexpected catalog schema");
            java.util.Set<String> required=new java.util.HashSet<>(java.util.Arrays.asList("items","coverage","catalog_analysis","catalog_file_info",
                    PreparedDuplicates.TABLE,PreparedDuplicates.KEY_TABLE,PreparedDuplicates.COUNTER,"seed_imports","full_catalog","query_coverage"));
            java.util.Set<String> actual=new java.util.HashSet<>();
            try(Cursor c=db.rawQuery("SELECT type,name FROM sqlite_master WHERE name NOT LIKE 'sqlite_%' AND type IN ('table','trigger','view')",null)){
                while(c.moveToNext()){
                    if(!"table".equals(c.getString(0)))throw new java.io.IOException("Unexpected catalog object");
                    actual.add(c.getString(1));
                }
            }
            // Older schema-6 packages predate the optional artist dictionary.
            if(actual.remove("catalog_artist_aliases")){
                requireColumns(db,"catalog_artist_aliases","canonical","alias");
                if(scalar(db,"SELECT count(*) FROM catalog_artist_aliases WHERE canonical IS NULL OR alias IS NULL OR trim(canonical)='' OR trim(alias)=''",null)!=0)
                    throw new java.io.IOException("Invalid catalog artist alias");
            }
            if(!required.equals(actual))throw new java.io.IOException("Unexpected catalog tables");
            requireColumns(db,"items","source","id","start","end","item","words");
            requireColumns(db,"coverage","source","start","end","checked_at");
            requireColumns(db,"catalog_analysis","source","id","match_key","analysis");
            requireColumns(db,"catalog_file_info","source","id","url","revision","size","estimate","checked_at","duration_ms","observed_md5","method");
            requireColumns(db,PreparedDuplicates.TABLE,"source","id","stamp","smart_group","exact_group","number");
            requireColumns(db,PreparedDuplicates.KEY_TABLE,"key_hash","numbers");
            requireColumns(db,PreparedDuplicates.COUNTER,"id","next");
            requireColumns(db,"seed_imports","source","version");
            requireColumns(db,"full_catalog","source","checked_at");
            requireColumns(db,"query_coverage","source","query","checked_at");
            if(!current(db,m.generation)||scalar(db,"SELECT count(*) FROM seed_imports",null)!=4)
                throw new java.io.IOException("Catalog generation mismatch");
            if(scalar(db,"SELECT count(*) FROM items",null)!=m.rows
                    ||scalar(db,"SELECT count(*) FROM items WHERE source NOT IN ('bot','news','nigun','shmil') OR id=''",null)!=0
                    ||scalar(db,"SELECT count(*) FROM "+PreparedDuplicates.TABLE,null)!=m.rows
                    ||scalar(db,"SELECT count(*) FROM items i LEFT JOIN "+PreparedDuplicates.TABLE+" d USING(source,id) WHERE d.id IS NULL",null)!=0
                    ||scalar(db,"SELECT count(*) FROM "+PreparedDuplicates.TABLE+" WHERE substr(stamp,1,?)<>? OR smart_group<=0 OR exact_group<=0",
                        new String[]{Integer.toString(m.generation.length()+4),"pd:"+m.generation+":"})!=0
                    ||scalar(db,"SELECT count(*) FROM items i LEFT JOIN catalog_analysis a USING(source,id) WHERE a.id IS NULL",null)!=0)
                throw new java.io.IOException("Catalog identity/index coverage mismatch");
            if(scalar(db,"SELECT count(*) FROM sqlite_master WHERE type='index' AND name IN ('item_dates','coverage_dates','catalog_match_key','catalog_observed_md5','catalog_duplicate_smart','catalog_duplicate_exact')",null)!=6)
                throw new java.io.IOException("Required catalog indexes missing");
            checkReplacement(cancelled);
            try(Cursor c=db.rawQuery("PRAGMA integrity_check",null)){
                if(!c.moveToFirst()||!"ok".equalsIgnoreCase(c.getString(0))||c.moveToNext())
                    throw new java.io.IOException("Catalog SQLite integrity failure");
            }
        }
        checkReplacement(cancelled);
    }
    boolean needsDelivery(CatalogDeliveryPackage.Manifest manifest) throws java.io.IOException {
        DeliveryState installed=installedDelivery(context.getDatabasePath("search-archive.db"));
        return CatalogDeliveryPackage.newer(manifest,activeVersion,packagedBuiltAt(context),installed==null?0:installed.publishedAt);
    }
    static long catalogVerificationDate(Context context){
        if(BuildConfig.PERSONAL_EDITION)return 0;
        try {
            java.io.File target=context.getDatabasePath("search-archive.db");
            DeliveryState installed=target.isFile()?installedDelivery(target):null;
            if(installed!=null)return installed.verifiedAt;
            if(target.isFile()&&!packagedVersion(context).equals(retainedGeneration(target)))return 0;
            try(java.io.BufferedReader reader=new java.io.BufferedReader(new java.io.InputStreamReader(
                    context.getAssets().open("catalog-verified-at.txt"),java.nio.charset.StandardCharsets.UTF_8))){
                return Long.parseLong(reader.readLine());
            }
        }catch(Exception unavailable){return 0;}
    }

    /** Production entry point accepts only the pinned signed envelope. The
     * compressed package and stage are app-private files, not the live DB. */
    boolean installSignedCatalog(java.io.File compressed,String envelope,BooleanSupplier cancelled) throws Exception {
        CatalogDeliveryPackage.Manifest m=CatalogDeliveryPackage.verify(envelope,System.currentTimeMillis());
        return installVerifiedCatalog(compressed,m,cancelled);
    }
    private boolean installVerifiedCatalog(java.io.File compressed,CatalogDeliveryPackage.Manifest m,BooleanSupplier cancelled) throws Exception {
        checkReplacement(cancelled);
        if(!deliveryInstall.tryLock())return false;
        try{return installOneVerifiedCatalog(compressed,m,cancelled);}
        finally{deliveryInstall.unlock();}
    }
    private boolean installOneVerifiedCatalog(java.io.File compressed,CatalogDeliveryPackage.Manifest m,BooleanSupplier cancelled) throws Exception {
        checkReplacement(cancelled);
        java.io.File target=context.getDatabasePath("search-archive.db");
        if(compressed.getCanonicalFile().equals(target.getCanonicalFile()))throw new java.io.IOException("Catalog package overlaps live DB");
        long builtAt=packagedBuiltAt(context);
        DeliveryState installed=installedDelivery(target);
        if(!CatalogDeliveryPackage.newer(m,activeVersion,builtAt,installed==null?0:installed.publishedAt))return false;
        java.io.File staged=java.io.File.createTempFile("catalog-delivery-",".db",target.getParentFile());
        try{
            CatalogDeliveryPackage.verifyAndUnpack(compressed,staged,m,cancelled);
            verifyStagedDatabase(staged,m,cancelled);
            installed=installedDelivery(target);
            if(!CatalogDeliveryPackage.newer(m,activeVersion,builtAt,installed==null?0:installed.publishedAt))return false;
            return replaceWithStaged(target,m.generation,staged,cancelled,m);
        }finally{
            discardStage(staged);
        }
    }

    private static void installAsset(Context context,java.io.File target) throws java.io.IOException {
        installAsset(context,target,()->false);
    }
    private static void installAsset(Context context,java.io.File target,BooleanSupplier cancelled) throws java.io.IOException {
        java.io.File dir=target.getParentFile();
        if(!dir.isDirectory() && !dir.mkdirs())throw new java.io.IOException("Cannot create archive directory");
        java.io.File tmp=java.io.File.createTempFile("ready-archive-",".db",dir);
        try {
            try(java.io.InputStream in=context.getAssets().open(ASSET);
                java.io.FileOutputStream out=new java.io.FileOutputStream(tmp)) {
                byte[] buffer=new byte[65536];int n;
                while((n=in.read(buffer))!=-1){checkReplacement(cancelled);out.write(buffer,0,n);}
                out.getFD().sync();
            }
            java.nio.file.Files.move(tmp.toPath(),target.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } finally {tmp.delete();}
    }

    private static boolean table(SQLiteDatabase db,String schema,String name) {
        try(Cursor c=db.rawQuery("SELECT 1 FROM "+schema+".sqlite_master WHERE type='table' AND name=?",new String[]{name})){return c.moveToFirst();}
    }
    private static boolean column(SQLiteDatabase db,String schema,String table,String name) {
        try(Cursor c=db.rawQuery("PRAGMA "+schema+".table_info("+table+")",null)){
            while(c.moveToNext())if(name.equals(c.getString(1)))return true;
        }return false;
    }
    private static boolean current(SQLiteDatabase db,String version) {
        if(!table(db,"main","seed_imports"))return false;
        try(Cursor c=db.rawQuery("SELECT count(*) FROM seed_imports WHERE version=? AND source IN ('bot','news','nigun','shmil')",new String[]{version})){
            return c.moveToFirst()&&c.getInt(0)==4;
        }
    }
    private static String retainedGeneration(java.io.File target){
        try(SQLiteDatabase db=SQLiteDatabase.openDatabase(target.getPath(),null,SQLiteDatabase.OPEN_READONLY)){
            if(!table(db,"main","seed_imports"))return "";
            try(Cursor c=db.rawQuery("SELECT version FROM seed_imports WHERE source IN ('bot','news','nigun','shmil') GROUP BY version HAVING count(*)=4",null)){
                if(c.moveToFirst())return c.getString(0);
            }
        }catch(RuntimeException invalid){android.util.Log.w("CatalogQA","Retained archive marker unreadable",invalid);}
        return "";
    }
    /** Per-generation diagnostics, not periodic sampling or background polling. */
    private static void upgradeMemory(String phase){
        Runtime runtime=Runtime.getRuntime();
        android.util.Log.i("CatalogQA","CATALOG_MEMORY phase="+phase
                +" nativeAllocatedKiB="+android.os.Debug.getNativeHeapAllocatedSize()/1024
                +" nativeHeapKiB="+android.os.Debug.getNativeHeapSize()/1024
                +" javaUsedKiB="+(runtime.totalMemory()-runtime.freeMemory())/1024);
    }

    /** A new host-built SQLite file plus the independently tracked device delta.
     * Legacy installations require a one-time comparison to recover observations
     * made before tracking existed. Subsequent upgrades replay only the delta. */
    private static void prepareMerged(java.io.File target,String version,java.io.File staged,
            BooleanSupplier cancelled,CatalogDeliveryPackage.Manifest delivery) throws Exception {
            checkReplacement(cancelled);
            upgradeMemory("merge-start");
            try(SQLiteDatabase next=SQLiteDatabase.openDatabase(staged.getPath(),null,SQLiteDatabase.OPEN_READWRITE)) {
                // A staged file must have all committed pages in its main file
                // before activation. Do not leave a persistent journal beside it.
                try(Cursor mode=next.rawQuery("PRAGMA journal_mode=DELETE",null)){
                    if(!mode.moveToFirst()||!"delete".equalsIgnoreCase(mode.getString(0)))
                        throw new java.io.IOException("Cannot set staged catalog journal mode");
                }
                next.execSQL("PRAGMA cache_size=-512");
                // Materialize stable read sets containing only identity keys.
                // Drive each read from that key set with indexed lookups. Avoid
                // sorting wide JSON rows, which retains a large native SQLite
                // allocation even after the migration has completed.
                next.execSQL("PRAGMA temp_store=FILE");
                if(!current(next,version))throw new java.io.IOException("Packaged archive marker mismatch");
                next.execSQL("ATTACH DATABASE ? AS previous",new Object[]{target.getPath()});
                try {
                    next.execSQL("PRAGMA previous.cache_size=-384");
                    // RESERVED rather than EXCLUSIVE: the previous generation
                    // remains readable while this separate connection stages data.
                    next.beginTransactionNonExclusive();
                    try {
                        CatalogLocalDelta.create(next);
                        boolean tracked=table(next,"previous",CatalogLocalDelta.TABLE);
                        if(tracked){
                            replayLocalDelta(next,cancelled);
                        }else{
                        // One-time migration of archives written before local tracking.
                        // Rebuild only genuinely new local identities with the
                        // current matcher; no stale analysis or unindexed JSON.
                        // Build this lookup only if an old-only Bot record exists.
                        // A changed source serial is not a new physical Drive file.
                        Map<String,String> packagedBotIds=packagedBotIds(next,oldOnlyBotDriveIds(next));
                        android.util.Log.i("CatalogQA","CATALOG_MERGE merge_old_only");
                        next.execSQL("CREATE TEMP TABLE merge_old_only AS SELECT o.source,o.id FROM previous.items o LEFT JOIN items n ON n.source=o.source AND n.id=o.id WHERE n.id IS NULL");
                        try(Cursor rows=next.rawQuery("SELECT o.item FROM merge_old_only k CROSS JOIN previous.items o ON o.source=k.source AND o.id=k.id",null)){
                            while(rows.moveToNext()){
                                checkReplacement(cancelled);
                                try {
                                    Song song=Song.fromJson(new JSONObject(rows.getString(0)));
                                    if(!retainedSource(song)||song.id.isEmpty()||CatalogRecordPolicy.excluded(song))continue;
                                    if("bot".equals(song.source)&&validBotDriveId(song.botKey())){
                                        String canonical=packagedBotIds.get(song.botKey());
                                        if(canonical!=null&&!canonical.isEmpty()&&!canonical.equals(song.id)){
                                            retainBotSerialAlias(next,song,canonical);
                                            continue;
                                        }
                                    }
                                    put(next,song.source,song,false);
                                } catch(org.json.JSONException malformed){
                                    android.util.Log.w("MusicUpdater","Skipped malformed obsolete public archive record");
                                }
                            }
                        }
                        next.execSQL("DROP TABLE temp.merge_old_only");
                        upgradeMemory("merge_old_only-complete");
                        }
                        if(table(next,"previous","catalog_bot_serial_aliases")){
                            next.execSQL("CREATE TABLE IF NOT EXISTS catalog_bot_serial_aliases(old_id TEXT NOT NULL,drive_id TEXT NOT NULL,canonical_id TEXT NOT NULL,PRIMARY KEY(old_id,drive_id))");
                            next.execSQL("INSERT OR IGNORE INTO catalog_bot_serial_aliases SELECT old_id,drive_id,canonical_id FROM previous.catalog_bot_serial_aliases");
                        }
                        if(table(next,"previous","coverage")&&column(next,"previous","coverage","checked_at"))
                            next.execSQL("INSERT OR REPLACE INTO coverage SELECT p.* FROM previous.coverage p LEFT JOIN coverage c ON c.source=p.source AND c.start=p.start AND c.end=p.end WHERE p.checked_at>0 AND (c.checked_at IS NULL OR c.checked_at<p.checked_at)");
                        if(table(next,"previous","full_catalog"))
                            next.execSQL("INSERT OR REPLACE INTO full_catalog SELECT p.* FROM previous.full_catalog p LEFT JOIN full_catalog c ON c.source=p.source WHERE c.checked_at IS NULL OR c.checked_at<p.checked_at");
                        if(table(next,"previous",NAME_OBSERVATIONS)){
                            next.execSQL(CREATE_NAME_OBSERVATIONS);
                            next.execSQL("INSERT OR IGNORE INTO "+NAME_OBSERVATIONS+" SELECT source,query,checked_at FROM previous."+NAME_OBSERVATIONS);
                        }
                        if(table(next,"previous","query_coverage"))
                            next.execSQL("INSERT OR IGNORE INTO query_coverage SELECT source,query,checked_at FROM previous.query_coverage");
                        if(!tracked){
                        // Enrich new undated rows with earlier local dates without
                        // retaining a second copy of the original item.
                        android.util.Log.i("CatalogQA","CATALOG_MERGE merge_dates");
                        next.execSQL("CREATE TEMP TABLE merge_dates AS SELECT n.source,n.id FROM items n JOIN previous.items o ON n.source=o.source AND n.id=o.id WHERE (o.start>0 AND (n.start<>o.start OR n.end<>o.end OR (instr(o.item,'\"dateKind\":\"user-approved\"')>0 AND instr(n.item,'\"dateKind\":\"user-approved\"')=0) OR (instr(o.item,'\"dateKind\":\"publication\"')>0 AND instr(n.item,'\"dateKind\":\"publication\"')=0))) OR instr(o.item,'\"driveUploadDate\":')>0");
                        try(Cursor rows=next.rawQuery("SELECT n.item,o.item FROM merge_dates k CROSS JOIN main.items n ON n.source=k.source AND n.id=k.id CROSS JOIN previous.items o ON o.source=k.source AND o.id=k.id",null)){
                            while(rows.moveToNext()){
                                checkReplacement(cancelled);
                                Song n=Song.fromJson(new JSONObject(rows.getString(0))),o=Song.fromJson(new JSONObject(rows.getString(1)));
                                if(!n.url.equals(o.url)||!n.revision.equals(o.revision))continue;
                                enrichFileInfo(next,n);
                                String before=CatalogLocalDelta.facts(n);
                                n.retainDriveDate(o);
                                if(n.date<=0&&o.date>0){n.date=o.date;n.dateEnd=o.dateEnd;n.dateKind=o.dateKind;n.archiveMonthId=o.archiveMonthId;n.archiveMonthLabel=o.archiveMonthLabel;n.reconcileBotUploadDate();}
                                if(!before.equals(CatalogLocalDelta.facts(n)))put(next,n.source,n,false);
                            }
                        }
                        next.execSQL("DROP TABLE temp.merge_dates");
                        upgradeMemory("merge_dates-complete");
                        if(table(next,"previous","catalog_file_info")) {
                            boolean hasDuration=column(next,"previous","catalog_file_info","duration_ms");
                            // Identical sizes/durations with different probe timestamps
                            // are not additional local facts. Only consider fills or
                            // genuine newer conflicting byte observations.
                            String changedFields="(p.size>0 AND (COALESCE(f.size,0)=0 OR (p.size<>f.size AND p.checked_at>f.checked_at))) OR (p.estimate>0 AND COALESCE(f.estimate,0)=0)";
                            if(hasDuration)changedFields+=" OR (p.duration_ms>0 AND COALESCE(f.duration_ms,0)=0) OR (p.observed_md5<>'' AND (COALESCE(f.observed_md5,'')='' OR (p.observed_md5<>f.observed_md5 AND p.checked_at>f.checked_at)))";
                            String fields=hasDuration?"p.duration_ms,p.observed_md5,p.method":"0,'',''";
                            android.util.Log.i("CatalogQA","CATALOG_MERGE merge_file_info");
                            next.execSQL("CREATE TEMP TABLE merge_file_info AS SELECT p.source,p.id FROM previous.catalog_file_info p JOIN items n ON n.source=p.source AND n.id=p.id LEFT JOIN main.catalog_file_info f ON f.source=p.source AND f.id=p.id WHERE f.id IS NULL OR "+changedFields);
                            try(Cursor rows=next.rawQuery("SELECT n.item,p.url,p.revision,p.size,p.estimate,p.checked_at,"+fields+" FROM merge_file_info k CROSS JOIN main.items n ON n.source=k.source AND n.id=k.id CROSS JOIN previous.catalog_file_info p ON p.source=k.source AND p.id=k.id",null)){
                                while(rows.moveToNext()){
                                    checkReplacement(cancelled);
                                    Song n=Song.fromJson(new JSONObject(rows.getString(0)));
                                    if(!n.url.equals(rows.getString(1))||!n.revision.equals(rows.getString(2)))continue;
                                    enrichFileInfo(next,n);
                                    String before=CatalogLocalDelta.facts(n);
                                    long size=rows.getLong(3),checked=rows.getLong(5);
                                    String md5=rows.getString(7);
                                    boolean changed=n.size>0&&size>0&&n.size!=size||!n.observedMd5.isEmpty()&&!md5.isEmpty()&&!n.observedMd5.equalsIgnoreCase(md5);
                                    if(changed&&checked<=n.sizeCheckedAt)continue;
                                    if(changed){n.durationMs=0;n.observedMd5="";}
                                    applyFileInfo(n,rows.getString(1),rows.getString(2),size,rows.getLong(4),checked,rows.getLong(6),md5,rows.getString(8),true);
                                    if(!before.equals(CatalogLocalDelta.facts(n))){
                                        storeFileInfo(next,n);
                                        ArchiveDuplicateIndex.observe(next,n);
                                    }
                                }
                            }
                            next.execSQL("DROP TABLE temp.merge_file_info");
                        upgradeMemory("merge_file_info-complete");
                        }
                        // Legacy archives may have file information only inside
                        // their item JSON. Keep it only for the identical file.
                        android.util.Log.i("CatalogQA","CATALOG_MERGE merge_legacy");
                        next.execSQL("CREATE TEMP TABLE merge_legacy AS SELECT n.source,n.id FROM items n JOIN previous.items o USING(source,id) LEFT JOIN main.catalog_file_info f USING(source,id) WHERE n.item<>o.item AND ((COALESCE(f.size,0)=0 AND instr(o.item,'\"size\":')>0 AND instr(o.item,'\"size\":0')=0) OR (COALESCE(f.duration_ms,0)=0 AND instr(o.item,'\"durationMs\":')>0 AND instr(o.item,'\"durationMs\":0')=0) OR (COALESCE(f.estimate,0)=0 AND instr(o.item,'\"sizeEstimate\":')>0 AND instr(o.item,'\"sizeEstimate\":0')=0) OR (instr(n.item,'\"bitrateKbps\":')=0 AND instr(o.item,'\"bitrateKbps\":')>0) OR (instr(n.item,'\"sampleRateHz\":')=0 AND instr(o.item,'\"sampleRateHz\":')>0) OR (instr(n.item,'\"channels\":')=0 AND instr(o.item,'\"channels\":')>0) OR (instr(n.item,'\"codec\":')=0 AND instr(o.item,'\"codec\":')>0))");
                        try(Cursor rows=next.rawQuery("SELECT n.item,o.item FROM merge_legacy k CROSS JOIN main.items n ON n.source=k.source AND n.id=k.id CROSS JOIN previous.items o ON o.source=k.source AND o.id=k.id",null)){
                            while(rows.moveToNext()){
                                checkReplacement(cancelled);
                                Song n=Song.fromJson(new JSONObject(rows.getString(0))),o=Song.fromJson(new JSONObject(rows.getString(1)));
                                if(!n.url.equals(o.url)||!n.revision.equals(o.revision))continue;
                                enrichFileInfo(next,n);
                                if(n.size>0&&o.size>0&&n.size!=o.size)continue;
                                if(!n.observedMd5.isEmpty()&&!o.observedMd5.isEmpty()&&!n.observedMd5.equalsIgnoreCase(o.observedMd5))continue;
                                String before=CatalogLocalDelta.facts(n);
                                applyFileInfo(n,o.url,o.revision,o.size,o.sizeEstimate,o.sizeCheckedAt,o.durationMs,o.observedMd5,o.fileInfoMethod,false);
                                if(n.bitrateKbps==0)n.bitrateKbps=o.bitrateKbps;
                                if(n.sampleRateHz==0)n.sampleRateHz=o.sampleRateHz;
                                if(n.channels==0)n.channels=o.channels;
                                if(n.codec.isEmpty())n.codec=o.codec;
                                n.retainEvidence(o.fileEvidence);
                                if(!before.equals(CatalogLocalDelta.facts(n))){
                                    next.execSQL("UPDATE items SET item=? WHERE source=? AND id=?",
                                            new Object[]{CatalogAnalysis.archiveItem(n).toString(),n.source,n.id});
                                    storeFileInfo(next,n);
                                    ArchiveDuplicateIndex.observe(next,n);
                                }
                            }
                        }
                        next.execSQL("DROP TABLE temp.merge_legacy");
                        upgradeMemory("merge_legacy-complete");
                        }
                        checkReplacement(cancelled);
                        android.util.Log.i("CatalogQA","CATALOG_LOCAL_DELTA count="+scalar(next,"SELECT count(*) FROM "+CatalogLocalDelta.TABLE,null));
                        if(delivery!=null){
                            next.execSQL("CREATE TABLE "+DELIVERY_STATE+"(id INTEGER PRIMARY KEY CHECK(id=1),generation TEXT NOT NULL,published_at INTEGER NOT NULL,package_sha256 TEXT NOT NULL,verified_at INTEGER NOT NULL)");
                            next.execSQL("INSERT INTO "+DELIVERY_STATE+" VALUES(1,?,?,?,?)",
                                    new Object[]{delivery.generation,delivery.publishedAt,delivery.dbSha256,delivery.verifiedAt});
                        }
                        next.setTransactionSuccessful();
                    } finally {next.endTransaction();}
                } finally {next.execSQL("DETACH DATABASE previous");}
                // The staged connection is closed immediately after its
                // integrity check. No explicit cache purge on the critical path.
                upgradeMemory("before-integrity");
                if(!current(next,version))throw new java.io.IOException("Staged generation lost during migration");
                android.util.Log.i("CatalogQA","CATALOG_STAGE verifying "+version);
                try(Cursor c=next.rawQuery("PRAGMA quick_check",null)){
                    if(!c.moveToFirst()||!"ok".equalsIgnoreCase(c.getString(0))||c.moveToNext())throw new java.io.IOException("Staged catalog integrity check failed");
                }
                upgradeMemory("integrity-complete");
            }
            checkReplacement(cancelled);
            // All staged connections/transactions are closed here. A leftover
            // rollback journal belongs solely to this disposable file. DELETE
            // mode plus a committed transaction means its contents are obsolete.
            for(String suffix:new String[]{"-journal","-wal","-shm"}){
                java.io.File sidecar=new java.io.File(staged.getPath()+suffix);
                if(sidecar.exists()&&!sidecar.delete())
                    throw new java.io.IOException("Cannot remove closed stage sidecar "+suffix);
            }
            try(java.io.RandomAccessFile sync=new java.io.RandomAccessFile(staged,"rw")){sync.getFD().sync();}
            checkReplacement(cancelled);
            // Activation happens separately, under the short reader lock.
    }

    private static boolean retainedSource(Song song) {
        return CatalogAnalysis.publicSource(song.source);
    }

    private static void replayLocalDelta(SQLiteDatabase db,BooleanSupplier cancelled) throws Exception {
        java.util.Set<String> wanted=new java.util.HashSet<>();
        try(Cursor c=db.rawQuery("SELECT d.item FROM previous."+CatalogLocalDelta.TABLE+" d LEFT JOIN main.items n ON n.source=d.source AND n.id=d.id WHERE d.source='bot' AND n.id IS NULL",null)){
            while(c.moveToNext()){
                checkReplacement(cancelled);
                String id=Song.fromJson(new JSONObject(c.getString(0))).botKey();
                if(validBotDriveId(id))wanted.add(id);
            }
        }
        Map<String,String> aliases=packagedBotIds(db,wanted);
        int replayed=0;
        String sql="SELECT d.item,p.url,p.revision,p.size,p.estimate,p.checked_at,p.duration_ms,p.observed_md5,p.method FROM previous."+CatalogLocalDelta.TABLE+" d LEFT JOIN previous.catalog_file_info p ON p.source=d.source AND p.id=d.id ORDER BY d.source,d.id";
        try(Cursor c=db.rawQuery(sql,null)){
            while(c.moveToNext()){
                checkReplacement(cancelled);
                Song local=Song.fromJson(new JSONObject(c.getString(0)));
                if(CatalogRecordPolicy.excluded(local)||!retainedSource(local))continue;
                if(!c.isNull(1))applyFileInfo(local,c.getString(1),c.getString(2),c.getLong(3),c.getLong(4),c.getLong(5),c.getLong(6),c.getString(7),c.getString(8),true);
                Song seed=null;
                try(Cursor r=db.rawQuery("SELECT item FROM main.items WHERE source=? AND id=?",new String[]{local.source,local.id})){
                    if(r.moveToFirst())seed=Song.fromJson(new JSONObject(r.getString(0)));
                }
                if(seed==null){
                    String canonical=aliases.get(local.botKey());
                    if("bot".equals(local.source)&&canonical!=null&&!canonical.isEmpty()&&!canonical.equals(local.id))
                        retainBotSerialAlias(db,local,canonical);
                    else put(db,local.source,local,false);
                    replayed++;continue;
                }
                if(!seed.sameFile(local))continue;
                enrichFileInfo(db,seed);
                String before=CatalogLocalDelta.facts(seed);
                seed.retainDriveDate(local);
                if(seed.date<=0&&local.date>0){seed.date=local.date;seed.dateEnd=local.dateEnd;seed.dateKind=local.dateKind;seed.archiveMonthId=local.archiveMonthId;seed.archiveMonthLabel=local.archiveMonthLabel;}
                boolean bytesAgree=(seed.size<=0||local.size<=0||seed.size==local.size)
                        &&(seed.observedMd5.isEmpty()||local.observedMd5.isEmpty()||seed.observedMd5.equalsIgnoreCase(local.observedMd5));
                if(bytesAgree){
                    applyFileInfo(seed,local.url,local.revision,local.size,local.sizeEstimate,local.sizeCheckedAt,local.durationMs,local.observedMd5,local.fileInfoMethod,false);
                    if(seed.bitrateKbps==0)seed.bitrateKbps=local.bitrateKbps;
                    if(seed.sampleRateHz==0)seed.sampleRateHz=local.sampleRateHz;
                    if(seed.channels==0)seed.channels=local.channels;
                    if(seed.codec.isEmpty())seed.codec=local.codec;
                    seed.retainEvidence(local.fileEvidence);
                }
                if(!before.equals(CatalogLocalDelta.facts(seed))){
                    put(db,seed.source,seed,false);
                    // The item may have been enriched through file_info only;
                    // retain an explicit device observation across the next generation.
                    CatalogLocalDelta.remember(db,seed);
                    replayed++;
                }
            }
        }
        android.util.Log.i("CatalogQA","CATALOG_DELTA replayed="+replayed);
    }

    private static final java.util.regex.Pattern BOT_DRIVE_ID=java.util.regex.Pattern.compile("[A-Za-z0-9_-]{10,200}");
    private static boolean validBotDriveId(String id){
        return id!=null&&BOT_DRIVE_ID.matcher(id).matches();
    }
    private static final java.util.regex.Pattern BOT_DRIVE_FIELD=java.util.regex.Pattern.compile("\"(?:botArchiveKey|botIdentity|driveId)\"\\s*:\\s*\"([A-Za-z0-9_-]{10,200})\"");
    private static java.util.Set<String> oldOnlyBotDriveIds(SQLiteDatabase db) throws org.json.JSONException {
        java.util.Set<String> wanted=new java.util.HashSet<>();
        try(Cursor rows=db.rawQuery("SELECT o.item FROM previous.items o LEFT JOIN items n ON n.source=o.source AND n.id=o.id WHERE o.source='bot' AND n.id IS NULL",null)){
            while(rows.moveToNext()){
                try{
                    String drive=Song.fromJson(new JSONObject(rows.getString(0))).botKey();
                    if(validBotDriveId(drive))wanted.add(drive);
                }catch(org.json.JSONException malformed){
                    android.util.Log.w("MusicUpdater","Malformed old-only Bot record");
                }
            }
        }
        return wanted;
    }
    private static Map<String,String> packagedBotIds(SQLiteDatabase db,java.util.Set<String> wanted) throws org.json.JSONException {
        Map<String,String> result=new HashMap<>();
        if(wanted.isEmpty())return result;
        // A typical legacy migration needs only a handful of old identities.
        // Filter those candidates in SQLite instead of transferring every
        // packed Bot JSON row through CursorWindow/JNI. The substring is only
        // a prefilter: still verify the exact field and reject ambiguous IDs.
        String sql="SELECT id,item FROM items WHERE source='bot'";
        String[] arguments=null;
        if(wanted.size()<=32){
            StringBuilder predicate=new StringBuilder();
            arguments=wanted.toArray(new String[0]);
            for(int i=0;i<arguments.length;i++){
                if(i>0)predicate.append(" OR ");
                predicate.append("instr(item,?)>0");
            }
            sql+=" AND ("+predicate+")";
        }
        try(Cursor rows=db.rawQuery(sql,arguments)){
            java.util.regex.Matcher matcher=BOT_DRIVE_FIELD.matcher("");
            while(rows.moveToNext()){
                String item=rows.getString(1);
                matcher.reset(item);
                boolean candidate=false;
                while(matcher.find())if(wanted.contains(matcher.group(1))){candidate=true;break;}
                if(!candidate)continue;
                String drive=Song.fromJson(new JSONObject(item)).botKey();
                if(!wanted.contains(drive))continue;
                if(result.containsKey(drive))result.put(drive,"");
                else result.put(drive,rows.getString(0));
            }
        }
        return result;
    }

    /** The packaged provider identity wins; the old serial is provenance only.
     * Only measurements of the exact same URL/revision and non-conflicting
     * bytes may enrich the new row. History and queued downloads live in Store
     * and are deliberately not changed by archive replacement. */
    private static void retainBotSerialAlias(SQLiteDatabase db,Song old,String canonical) throws org.json.JSONException {
        Song current;
        try(Cursor row=db.rawQuery("SELECT item FROM items WHERE source='bot' AND id=?",new String[]{canonical})){
            if(!row.moveToFirst())throw new IllegalStateException("Missing packaged Bot identity");
            current=Song.fromJson(new JSONObject(row.getString(0)));
        }
        if(!current.botKey().equals(old.botKey()))throw new IllegalStateException("Mismatched Bot alias identity");
        db.execSQL("CREATE TABLE IF NOT EXISTS catalog_bot_serial_aliases(old_id TEXT NOT NULL,drive_id TEXT NOT NULL,canonical_id TEXT NOT NULL,PRIMARY KEY(old_id,drive_id))");
        db.execSQL("INSERT OR REPLACE INTO catalog_bot_serial_aliases VALUES(?,?,?)",new Object[]{old.id,old.botKey(),canonical});
        if(current.url.isEmpty()||!current.url.equals(old.url)||!current.revision.equals(old.revision))return;
        if(table(db,"previous","catalog_file_info")){
            boolean duration=column(db,"previous","catalog_file_info","duration_ms");
            String extra=duration?"duration_ms,observed_md5,method":"0,'',''";
            try(Cursor row=db.rawQuery("SELECT url,revision,size,estimate,checked_at,"+extra+" FROM previous.catalog_file_info WHERE source='bot' AND id=?",new String[]{old.id})){
                if(row.moveToFirst())applyFileInfo(old,row.getString(0),row.getString(1),row.getLong(2),row.getLong(3),row.getLong(4),row.getLong(5),row.getString(6),row.getString(7),false);
            }
        }
        enrichFileInfo(db,current);
        if(current.size>0&&old.size>0&&current.size!=old.size||
                !current.observedMd5.isEmpty()&&!old.observedMd5.isEmpty()&&!current.observedMd5.equalsIgnoreCase(old.observedMd5))return;
        applyFileInfo(current,old.url,old.revision,old.size,old.sizeEstimate,old.sizeCheckedAt,old.durationMs,old.observedMd5,old.fileInfoMethod,false);
        // Exact creation dates concern the identical Drive file. Do not use
        // an old serial's archive-month membership as a publication date.
        current.retainArchiveArrival(old);
        long upload=old.driveUploadDate>0?old.driveUploadDate:"drive-created".equals(old.dateKind)?old.date:0;
        if(upload>0&&current.driveUploadDate<=0)current.applyDriveDate(upload,old.driveUploadDatePrecision);
        current.retainEvidence(old.fileEvidence);
        put(db,current.source,current,false);
    }

    /** Only private, closed, disposable stage files may be removed here.
     * Never delete a journal belonging to the active catalog. */
    private static void discardStage(java.io.File staged){
        if(staged==null)return;
        for(String suffix:new String[]{"-journal","-wal","-shm",""}){
            java.io.File file=new java.io.File(staged.getPath()+suffix);
            if(file.exists()&&!file.delete())
                android.util.Log.w("CatalogQA","Could not remove private stage: "+file.getName());
        }
    }

    private static void cleanupReplacementFiles(Context context,java.io.File target) {
        for(java.io.File dir:new java.io.File[]{context.getCacheDir(),target.getParentFile()}){
            java.io.File[] obsolete=dir.listFiles((folder,name)->name.matches("(catalog-upgrade-|ready-archive-|catalog-replacement-|catalog-delivery-).+\\.db(?:-journal|-wal|-shm)?"));
            if(obsolete!=null)for(java.io.File file:obsolete)file.delete();
        }
    }
    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE items(source TEXT NOT NULL,id TEXT NOT NULL,start INTEGER NOT NULL,end INTEGER NOT NULL,item TEXT NOT NULL,words TEXT NOT NULL,PRIMARY KEY(source,id))");
        db.execSQL("CREATE INDEX item_dates ON items(source,start,end)");
        db.execSQL("CREATE TABLE coverage(source TEXT NOT NULL,start INTEGER NOT NULL,end INTEGER NOT NULL,checked_at INTEGER NOT NULL,PRIMARY KEY(source,start,end))");
        db.execSQL("CREATE INDEX coverage_dates ON coverage(source,start,end)");
        createMeta(db);
        if(BuildConfig.PERSONAL_EDITION)CatalogLocalDelta.create(db);
    }

    private static void createMeta(SQLiteDatabase db) {
        db.execSQL(CatalogAnalysis.CREATE);
        db.execSQL(CatalogAnalysis.INDEX);
        db.execSQL(CatalogAnalysis.FILES);
        db.execSQL(CatalogAnalysis.CHECKSUM_INDEX);
        db.execSQL(PreparedDuplicates.CREATE);
        db.execSQL(PreparedDuplicates.SMART_INDEX);db.execSQL(PreparedDuplicates.EXACT_INDEX);
        db.execSQL(PreparedDuplicates.KEYS);db.execSQL(PreparedDuplicates.CREATE_COUNTER);
        db.execSQL("CREATE TABLE IF NOT EXISTS seed_imports(source TEXT PRIMARY KEY,version TEXT NOT NULL)");
        db.execSQL("CREATE TABLE IF NOT EXISTS full_catalog(source TEXT PRIMARY KEY,checked_at INTEGER NOT NULL)");
        db.execSQL("CREATE TABLE IF NOT EXISTS query_coverage(source TEXT,query TEXT,checked_at INTEGER NOT NULL,PRIMARY KEY(source,query))");
    }

    @Override public void onUpgrade(SQLiteDatabase db,int before,int after) {
        // Normal upgrades replace the seed atomically. If replacement fails,
        // a legacy archive remains readable and falls back for unscreened rows.
        if(after==6){
            if(before==5){createMeta(db);return;}
            onUpgrade(db,before,5);createMeta(db);return;
        }
        if(after==5){
            if(before==4){createMeta(db);return;}
            onUpgrade(db,before,4);createMeta(db);return;
        }
        if(before==3&&after==4) {
            db.execSQL("ALTER TABLE catalog_file_info ADD COLUMN duration_ms INTEGER NOT NULL DEFAULT 0");
            db.execSQL("ALTER TABLE catalog_file_info ADD COLUMN observed_md5 TEXT NOT NULL DEFAULT ''");
            db.execSQL("ALTER TABLE catalog_file_info ADD COLUMN method TEXT NOT NULL DEFAULT ''");
            createMeta(db);return;
        }
        if (before==2 && after==4) {createMeta(db);return;}
        if (before != 1 || after != 4) throw new IllegalStateException("Unknown archive schema");
        db.execSQL("ALTER TABLE items ADD COLUMN words TEXT NOT NULL DEFAULT ''");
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

    // Only the small set of differences survives a search, never the full remote index.
    Map<String,JSONObject> preparedShmil(BooleanSupplier stop) throws Exception {
        Map<String,JSONObject> prepared=new HashMap<>();
        try(Cursor rows=getReadableDatabase().rawQuery(
                "SELECT id,item FROM items WHERE source='shmil' AND substr(words,1,1)=char(10)",null)){
            while(rows.moveToNext()){
                if((rows.getPosition()&63)==0)NetClient.checkCancelled(stop);
                try { prepared.put(rows.getString(0),new JSONObject(rows.getString(1))); }
                catch(org.json.JSONException ignored){ /* Reprocess this record from the live feed. */ }
            }
        } catch(android.database.sqlite.SQLiteException unavailable){
            prepared.clear();
        }
        return prepared;
    }

    static int compareBotRows(SQLiteDatabase db,BotSearchDelta delta,BooleanSupplier stop)throws Exception {
        int count=0;
        // SQLite JSON functions are optional on older devices. Probe once per
        // comparison, before mutating the delta, then use the portable path.
        boolean project;
        try(Cursor probe=db.rawQuery("SELECT json_extract('{\"ok\":1}', '$.ok')",null)){
            project=probe.moveToFirst()&&probe.getInt(0)==1;
        }catch(android.database.sqlite.SQLiteException noJson){project=false;}
        String columns=project?
                "coalesce(json_extract(item,'$.botIdentity'),''),coalesce(json_extract(item,'$.archiveMonthLabel'),''),"+
                "coalesce(json_extract(item,'$.artist'),''),coalesce(json_extract(item,'$.album'),''),"+
                "coalesce(json_extract(item,'$.title'),''),coalesce(json_extract(item,'$.sourceTitle'),''),"+
                "coalesce(json_extract(item,'$.fileName'),'')":"item";
        try(Cursor rows=db.rawQuery("SELECT id,"+columns+
                " FROM items WHERE source='bot' AND substr(words,1,1)=char(10)",null)){
            while(rows.moveToNext()){
                if((count++&63)==0)NetClient.checkCancelled(stop);
                if(project)delta.checkFields(rows.getString(0),rows.getString(1),rows.getString(2),rows.getString(3),
                        rows.getString(4),rows.getString(5),rows.getString(6),rows.getString(7));
                else delta.check(rows.getString(0),new JSONObject(rows.getString(1)));
            }
        }
        return count;
    }

    private volatile BotSearchDelta botDelta;
    private volatile long botChecked;
    BotSearchDelta botChanges(String text,long interval,BooleanSupplier stop) throws Exception {
        access.readLock().lock();
        try{
            long now=android.os.SystemClock.elapsedRealtime();
            BotSearchDelta cached=botDelta;
            if(cached!=null&&now>=botChecked&&now-botChecked<interval)return cached;
            if(text==null)return null;
            byte[] digest=java.security.MessageDigest.getInstance("SHA-256").digest(
                    text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            if(cached!=null&&cached.unchanged(digest)){
                botChecked=now;
                return cached;
            }
            BotSearchDelta delta=new BotSearchDelta(new JSONObject(text),stop);
            int count=compareBotRows(getReadableDatabase(),delta,stop);
            // A truncated index must not suppress the ordinary two-feed fallback.
            if(count==0||delta.total<count)return null;
            NetClient.checkCancelled(stop);
            if(delta.size()<=2500){
                delta.rememberDigest(digest);
                botDelta=delta;
                botChecked=now;
            }
            return delta;
        }finally{access.readLock().unlock();}
    }

    /** A live bot page has at most 256 items. Reuse search aliases only when
     * all their inputs still match. Never call a publisher under the DB lock. */
    Map<String,String> botDocuments(List<Song> page,BooleanSupplier cancelled) throws java.io.InterruptedIOException {
        Map<String,String> documents=new HashMap<>();
        if(page.isEmpty()||page.size()>256)return documents;
        Map<String,Song> unique=new HashMap<>();
        for(Song song:page)if(unique.put(song.id,song)!=null)return documents;
        String[] ids=unique.keySet().toArray(new String[0]);
        String marks=String.join(",",java.util.Collections.nCopies(ids.length,"?"));
        access.readLock().lock();
        try(Cursor rows=getReadableDatabase().rawQuery("SELECT id,item,words FROM items WHERE source='bot' AND id IN ("+marks+")",ids)){
            while(rows.moveToNext()){
                NetClient.checkCancelled(cancelled);
                String words=rows.getString(2);
                if(!SongSearch.preparedDocument(words))continue;
                String id=rows.getString(0);
                try{
                    if(SongSearch.sameDocumentInputs(unique.get(id),new JSONObject(rows.getString(1))))documents.put(id,words);
                }catch(org.json.JSONException ignored){ /* Fall back to the live song. */ }
            }
        }catch(android.database.sqlite.SQLiteException unavailable){documents.clear();}
        finally{access.readLock().unlock();}
        return documents;
    }

    private static String words(Song song) {
        return SongSearch.document(song);
    }

    private static void coverage(SQLiteDatabase db,String source,long from,long to,long checked) {
        if(from<=0 || to<from) return;
        db.execSQL("INSERT OR REPLACE INTO coverage VALUES(?,?,?,?)",new Object[]{source,from,to,checked});
    }


    private boolean marker(SQLiteDatabase db,String source) {
        try(Cursor c=db.rawQuery("SELECT version FROM seed_imports WHERE source=?",new String[]{source})) {
            return c.moveToFirst() && activeVersion.equals(c.getString(0));
        }
    }

    private static void full(SQLiteDatabase db,String source,long checked) {
        db.execSQL("INSERT OR REPLACE INTO full_catalog VALUES(?,?)",new Object[]{source,checked});
    }

    private static void put(SQLiteDatabase db,String source,Song incoming,boolean seed) {
        put(db,source,incoming,seed,null);
    }
    private static void put(SQLiteDatabase db,String source,Song incoming,boolean seed,java.util.function.Predicate<Song> matches) {
        if(incoming==null || incoming.id.isEmpty() || !source.equals(incoming.source)||CatalogRecordPolicy.excluded(incoming)) return;
        Song song=incoming;
        Song prior=null;
        String priorFacts="";
        try(Cursor c=db.rawQuery("SELECT i.item,a.analysis,d.stamp FROM items i LEFT JOIN catalog_analysis a ON i.source=a.source AND i.id=a.id LEFT JOIN "+PreparedDuplicates.TABLE+" d ON i.source=d.source AND i.id=d.id WHERE i.source=? AND i.id=?",new String[]{source,incoming.id})) {
            if(c.moveToFirst()) {
                try {
                    Song old=Song.fromJson(new JSONObject(c.getString(0)));
                    CatalogAnalysis.attach(old,c.getString(1));
                    enrichFileInfo(db,old);
                    PreparedDuplicates.attach(old,c.getString(2));
                    prior=old;priorFacts=CatalogLocalDelta.facts(old);
                    if(seed) {
                        if(!old.sameFile(incoming))return;
                        old.retainDriveDate(incoming);
                        if(old.durationMs<=0)old.durationMs=incoming.durationMs;
                        if(old.size<=0){old.size=incoming.size;old.sizeCheckedAt=incoming.sizeCheckedAt;}
                        old.inheritSizeEstimate(incoming);
                        old.retainEvidence(incoming.fileEvidence);
                        song=old;
                    } else {
                        song.preferMeasuredDuration(old);
                        song.restoreBotDetails(old);
                        song.retainRecordingHint(old);
                        song.retainDriveDate(old);
                        if(song.date<=0 && old.date>0 && song.url.equals(old.url)&&song.revision.equals(old.revision)) {
                            song.date=old.date; song.dateEnd=old.dateEnd; song.dateKind=old.dateKind;
                            song.archiveMonthId=old.archiveMonthId; song.archiveMonthLabel=old.archiveMonthLabel;
                        }
                        if(song.url.equals(old.url) && song.revision.equals(old.revision)
                                && (song.size<=0||old.size<=0||song.size==old.size)
                                && (song.observedMd5.isEmpty()||old.observedMd5.isEmpty()||song.observedMd5.equalsIgnoreCase(old.observedMd5))) {
                            if(song.size<=0 && old.size>0){song.size=old.size;song.sizeCheckedAt=old.sizeCheckedAt;}
                            song.inheritSizeEstimate(old);
                            if(song.durationMs<=0)song.durationMs=old.durationMs;
                            if(song.artist.isEmpty())song.artist=old.artist;
                            if(song.title.isEmpty()){song.title=old.title;song.sourceTitle=old.sourceTitle;}
                            if(song.bitrateKbps==0)song.bitrateKbps=old.bitrateKbps;
                            if(song.sampleRateHz==0)song.sampleRateHz=old.sampleRateHz;
                            if(song.channels==0)song.channels=old.channels;
                            if(song.codec.isEmpty())song.codec=old.codec;
                            if(song.md5.isEmpty())song.md5=old.md5;
                            song.retainRelease(old);
                            song.retainEvidence(old.fileEvidence);
                            if(song.catalogAnalysis==null)song.catalogAnalysis=old.catalogAnalysis;
                            if(song.observedMd5.isEmpty())song.observedMd5=old.observedMd5;
                            if(song.fileInfoMethod.isEmpty())song.fileInfoMethod=old.fileInfoMethod;
                        }
                    }
                } catch(org.json.JSONException invalid) { /* Replace a corrupt observation with a valid one. */ }
            }
        }
        enrichFileInfo(db,song);
        CatalogRecordPolicy.publicationDay(song);
        CatalogRecordPolicy.normalize(song);
        if(prior!=null&&!prior.duplicateStamp.isEmpty()&&CatalogAnalysis.cached(prior)!=null
                &&priorFacts.equals(CatalogLocalDelta.facts(song))){
            PreparedDuplicates.retain(song,prior);
            if(incoming!=song)PreparedDuplicates.retain(incoming,song);
            return;
        }
        JSONObject analysis=CatalogAnalysis.prepare(song);
        db.execSQL("INSERT OR REPLACE INTO catalog_analysis VALUES(?,?,?,?)",
                new Object[]{source,song.id,analysis.optString("group"),CatalogAnalysis.encode(analysis)});
        storeFileInfo(db,song);
        ContentValues row=new ContentValues();
        row.put("source",source); row.put("id",song.id); row.put("start",song.date);
        row.put("end",Math.max(song.date,song.dateEnd));
        JSONObject item=CatalogAnalysis.archiveItem(song);
        row.put("item",item.toString()); row.put("words",words(song));
        if(db.insertWithOnConflict("items",null,row,SQLiteDatabase.CONFLICT_IGNORE)<0)
            db.update("items",row,"source=? AND id=? AND (item IS NOT ? OR start IS NOT ? OR end IS NOT ? OR words IS NOT ?)",
                    new String[]{source,song.id,item.toString(),Long.toString(song.date),Long.toString(Math.max(song.date,song.dateEnd)),words(song)});
        if(matches!=null&&!matches.test(song)&&PreparedDuplicates.indexKey(song).isEmpty()){
            // A stale group cannot participate while the new identity is queued.
            db.delete(PreparedDuplicates.TABLE,"source=? AND id=?",new String[]{source,song.id});
            db.execSQL("INSERT OR IGNORE INTO pending_groups(source,id) VALUES(?,?)",new Object[]{source,song.id});
        }else ArchiveDuplicateIndex.observe(db,song);
        if(incoming!=song)PreparedDuplicates.retain(incoming,song);
    }

    private static void applyFileInfo(Song song,String url,String revision,long size,long estimate,long checked,long duration,String md5,String method,boolean preferObservation) {
        if(!song.url.equals(url)||!song.revision.equals(revision))return;
        boolean conflict=(song.size>0&&size>0&&song.size!=size)
                ||(!song.observedMd5.isEmpty()&&!md5.isEmpty()&&!song.observedMd5.equalsIgnoreCase(md5));
        if(conflict){
            if(!preferObservation||checked<=song.sizeCheckedAt)return;
            // File bytes changed. Never attach the old recording's duration or checksum.
            song.durationMs=0;song.bitrateKbps=0;song.sampleRateHz=0;song.channels=0;song.codec="";song.fileEvidence=null;song.observedMd5="";song.sizeEstimate=0;song.calculatedSize=false;
        }
        if(size>0&&(song.size<=0||preferObservation&&checked>song.sizeCheckedAt)){
            song.size=size;song.sizeCheckedAt=checked;song.fileInfoMethod=method;
        }
        if(song.sizeEstimate<=0)song.sizeEstimate=estimate;
        if(song.durationMs<=0)song.durationMs=duration;
        if(song.observedMd5.isEmpty())song.observedMd5=md5;
    }

    void restoreKnownFileInfo(Song song){
        access.readLock().lock();
        try{enrichFileInfo(getReadableDatabase(),song);}
        finally{access.readLock().unlock();}
    }

    static void enrichFileInfo(SQLiteDatabase db,Song song) {
        try(Cursor row=db.rawQuery("SELECT url,revision,size,estimate,checked_at,duration_ms,observed_md5,method FROM catalog_file_info WHERE source=? AND id=?",new String[]{song.source,song.id})) {
            if(row.moveToFirst())applyFileInfo(song,row.getString(0),row.getString(1),row.getLong(2),row.getLong(3),row.getLong(4),row.getLong(5),row.getString(6),row.getString(7),false);
        }
    }

    private static void storeFileInfo(SQLiteDatabase db,Song song) {
        if(song.size<=0&&song.sizeEstimate<=0&&song.durationMs<=0&&song.observedMd5.isEmpty())return;
        ContentValues row=new ContentValues();
        row.put("source",song.source);row.put("id",song.id);row.put("url",song.url);row.put("revision",song.revision);
        row.put("size",song.size);row.put("estimate",song.sizeEstimate);row.put("checked_at",song.sizeCheckedAt);
        row.put("duration_ms",song.durationMs);row.put("observed_md5",song.observedMd5);row.put("method",song.fileInfoMethod);
        if(db.insertWithOnConflict("catalog_file_info",null,row,SQLiteDatabase.CONFLICT_IGNORE)<0)
            db.update("catalog_file_info",row,"source=? AND id=? AND (url IS NOT ? OR revision IS NOT ? OR size IS NOT ? OR estimate IS NOT ? OR checked_at IS NOT ? OR duration_ms IS NOT ? OR observed_md5 IS NOT ? OR method IS NOT ?)",
                    new String[]{song.source,song.id,song.url,song.revision,Long.toString(song.size),Long.toString(song.sizeEstimate),Long.toString(song.sizeCheckedAt),Long.toString(song.durationMs),song.observedMd5,song.fileInfoMethod});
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

    static void rememberHeaderDetails(Context context,Song observed,long size,long duration) {
        if(size<=0||observed==null||!CatalogAnalysis.publicSource(observed.source))return;
        try{get(context).recordDetails(observed,size,"",duration,"audio-container-header");}
        catch(Exception unavailable){android.util.Log.w("MusicUpdater","Could not persist audio header details",unavailable);}
    }
    static void rememberPlayerDetails(Context context,Song observed,long size,long duration) {
        if(duration<=0||duration>=86400000L||observed==null||!CatalogAnalysis.publicSource(observed.source))return;
        try{get(context).recordDetails(observed,size,"",duration,"inline-media-player");}
        catch(Exception unavailable){android.util.Log.w("MusicUpdater","Could not persist player duration",unavailable);}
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
        beginMutation();
        try {
            boolean player="inline-media-player".equals(method);
            if((exact<=0&&!(player&&duration>0))||!CatalogAnalysis.publicSource(observed.source))return;
            SQLiteDatabase db=getWritableDatabase();db.beginTransaction();
            try {
                try(Cursor row=db.rawQuery("SELECT item FROM items WHERE source=? AND id=?",new String[]{observed.source,observed.id})) {
                    if(row.moveToFirst()) {
                        Song saved=Song.fromJson(new JSONObject(row.getString(0)));
                        if(saved.url.equals(observed.url)&&saved.revision.equals(observed.revision)) {
                            enrichFileInfo(db,saved);
                            // Header observations fill gaps only. A conflicting
                            // length cannot invalidate a stronger measurement.
                            if("audio-container-header".equals(method)||player){
                                if(exact>0&&saved.size>0&&saved.size!=exact&&!saved.priorBotDetails)return;
                                boolean changed=false;
                                long now=System.currentTimeMillis();
                                if("source-modified".equals(observed.dateKind)&&saved.applyModifiedDay(observed,observed.date,now)){
                                    db.execSQL("UPDATE items SET start=?,end=? WHERE source=? AND id=?",new Object[]{saved.date,saved.date,saved.source,saved.id});
                                    changed=true;
                                }
                                if(exact>0&&(saved.size<=0||saved.priorBotDetails)){saved.size=exact;saved.sizeCheckedAt=now;saved.fileInfoMethod="audio-header";saved.recordEvidence("size",exact,"audio-header",now);changed=true;}
                                if((saved.durationMs<=0||saved.priorBotDetails)&&duration>0){saved.priorBotDetails=false;saved.durationMs=duration;saved.durationCheckedAt=Math.max(saved.durationCheckedAt,now);saved.recordEvidence("durationMs",duration,method,now);changed=true;}
                                if(changed){
                                    db.execSQL("UPDATE items SET item=? WHERE source=? AND id=?",
                                            new Object[]{CatalogAnalysis.archiveItem(saved).toString(),saved.source,saved.id});
                                    storeFileInfo(db,saved);
                                    ArchiveDuplicateIndex.observe(db,saved);
                                }
                                db.setTransactionSuccessful();return;
                            }
                            if(saved.size>0&&saved.size!=exact || !checksum.isEmpty()&&!saved.observedMd5.isEmpty()&&!checksum.equalsIgnoreCase(saved.observedMd5)) {
                                // A mutable URL may have changed. Do not keep a checksum
                                // or duration from a different observed byte stream.
                                saved.observedMd5="";saved.durationMs=0;saved.bitrateKbps=0;saved.sampleRateHz=0;saved.channels=0;saved.codec="";saved.fileEvidence=null;
                            }
                            saved.size=exact;saved.sizeCheckedAt=System.currentTimeMillis();saved.fileInfoMethod=method;
                            if(checksum.matches("(?i)[0-9a-f]{32}"))saved.observedMd5=checksum.toLowerCase(java.util.Locale.ROOT);
                            if("validated-download".equals(method)&&observed.fileEvidence!=null){
                                org.json.JSONArray proof=observed.fileEvidence.optJSONArray("sha256");
                                if(proof!=null&&proof.optLong(1)==exact&&checksum.equalsIgnoreCase(proof.optString(2)))
                                    saved.recordFullHash(proof.optString(0),exact,checksum,proof.optLong(3));
                            }
                            if(duration>0){saved.durationMs=duration;saved.priorBotDetails=false;}
                            saved.recordEvidence("size",exact,method,saved.sizeCheckedAt);
                            saved.recordEvidence("durationMs",duration,method,saved.sizeCheckedAt);
                            db.execSQL("UPDATE items SET item=? WHERE source=? AND id=?",
                                    new Object[]{CatalogAnalysis.archiveItem(saved).toString(),saved.source,saved.id});
                            storeFileInfo(db,saved);
                            ArchiveDuplicateIndex.observe(db,saved);
                        }
                    }
                }
                db.setTransactionSuccessful();
            } finally {db.endTransaction();}
        } finally { endMutation(); }
    }

    /** Fresh APKs already contain every seed row and marker. Only an upgrade
     * from an older installed archive needs a bulk SQLite merge; existing live
     * observations and download history are preserved. */
    void ensureSeed(String source,BooleanSupplier cancelled) throws Exception {
        access.readLock().lock();
        try {
            NetClient.checkCancelled(cancelled);
            // Replacement is attempted once, before opening the helper. If storage
            // was exhausted, the old archive remains readable; do not try to copy
            // the entire APK asset four more times in one search.
            if(!marker(getReadableDatabase(),source))
                android.util.Log.w("MusicUpdater","Using retained catalog for "+source);
        } finally { access.readLock().unlock(); }
    }

    private static long earliest(SQLiteDatabase db,String source) {
        try(Cursor c=db.rawQuery("SELECT min(start) FROM items WHERE source=? AND start>0",new String[]{source})) {
            return c.moveToFirst()?c.getLong(0):0;
        }
    }

    /** Start of the first interval not established by complete source observations. */
    long firstMissing(String source,long from,long to) {
        access.readLock().lock();
        try {
            if(from<=0 || to<from)return from;
            try(Cursor rows=getReadableDatabase().rawQuery("SELECT start,end FROM coverage WHERE source=? AND end>=? AND start<=? ORDER BY start",
                    new String[]{source,Long.toString(from),Long.toString(to)})) {
                long next=from;
                try(Cursor mark=getReadableDatabase().rawQuery("SELECT checked_at FROM full_catalog WHERE source=?",new String[]{source})){
                    if(mark.moveToFirst())next=Math.max(next,Math.min(to,mark.getLong(0)+1));
                }
                while(rows.moveToNext()) {
                    if(rows.getLong(0)>next)break;
                    next=advanceCovered(next,to,rows.getLong(0),rows.getLong(1));
                    if(next==to)return to;
                }
                return next;
            }
        } finally { access.readLock().unlock(); }
    }

    boolean covers(String source,long from,long to) { return covers(source,from,to,false); }
    boolean covers(String source,long from,long to,boolean fresh) {
        access.readLock().lock();
        try {
            if(from<=0 || to<from) return false;
            long cutoff=fresh?System.currentTimeMillis()-REFRESH_MS:0;
            long next=from;
            try(Cursor mark=getReadableDatabase().rawQuery("SELECT checked_at FROM full_catalog WHERE source=?",new String[]{source})){
                if(mark.moveToFirst()&&mark.getLong(0)>=cutoff){
                    long verified=mark.getLong(0);
                    if(verified>=to)return true;
                    next=Math.max(from,verified+1);
                }
            }
            try(Cursor rows=getReadableDatabase().rawQuery("SELECT start,end FROM coverage WHERE source=? AND end>=? AND start<=? AND checked_at>=? ORDER BY start",
                    new String[]{source,Long.toString(from),Long.toString(to),Long.toString(cutoff)})) {
                while(rows.moveToNext()) {
                    if(rows.getLong(0)>next) break;
                    if(rows.getLong(1)>=to) return true;
                    next=Math.max(next,rows.getLong(1)+1);
                }
                return false;
            }
        } finally { access.readLock().unlock(); }
    }

    private static final String NAME_OBSERVATIONS="name_observations";
    private static final String CREATE_NAME_OBSERVATIONS="CREATE TABLE IF NOT EXISTS "+NAME_OBSERVATIONS+" (source TEXT NOT NULL,query TEXT NOT NULL,checked_at INTEGER NOT NULL,PRIMARY KEY(source,query))";
    private long nameObservation(SQLiteDatabase db,String source,String key){
        if(!table(db,"main",NAME_OBSERVATIONS))return 0;
        try(Cursor c=db.rawQuery("SELECT checked_at FROM "+NAME_OBSERVATIONS+" WHERE source=? AND query=?",new String[]{source,key})){
            return c.moveToFirst()?c.getLong(0):0;
        }
    }
    boolean recentNameObservation(String source,String query,long now,long interval){
        access.readLock().lock();
        try{
            SQLiteDatabase db=getReadableDatabase();
            long at=Math.max(nameObservation(db,source,SongSearch.normalize(query)),nameObservation(db,source,""));
            return at>0&&now>=at&&now-at<interval;
        }finally{access.readLock().unlock();}
    }
    static long advanceCovered(long next,long to,long start,long end){
        if(start>next||end<next)return next;
        return end>=to?to:end+1;
    }
    static long publicOverlap(long firstMissing){
        ZoneId publicZone=ZoneId.of("Asia/Jerusalem");
        return java.time.Instant.ofEpochMilli(firstMissing).atZone(publicZone).toLocalDate()
                .minusDays(1).atStartOfDay(publicZone).toInstant().toEpochMilli();
    }
    long nameDeltaStart(String source,long now){
        if(!"nigun".equals(source)&&!"news".equals(source))return 0;
        access.readLock().lock();
        try{
            SQLiteDatabase db=getReadableDatabase();long full=0;
            try(Cursor c=db.rawQuery("SELECT checked_at FROM full_catalog WHERE source=?",new String[]{source})){
                if(c.moveToFirst())full=c.getLong(0);
            }
            if(full<=0||full>now)return 0;
            long previous=nameObservation(db,source,"");
            long since=previous>0&&previous<=now?Math.max(full,previous):full;
            // Daily complete ranges extend a weekly snapshot only up to the first gap.
            // Keep the previous Israeli calendar day for late additions.
            return publicOverlap(firstMissing(source,since,now));
        }finally{access.readLock().unlock();}
    }
    void markNameObservation(String source,String query,long at){
        beginMutation();
        try{
            SQLiteDatabase db=getWritableDatabase();
            db.execSQL(CREATE_NAME_OBSERVATIONS);
            db.execSQL("INSERT OR REPLACE INTO "+NAME_OBSERVATIONS+" VALUES(?,?,?)",new Object[]{source,query.isEmpty()?"":SongSearch.normalize(query),at});
            db.execSQL("DELETE FROM "+NAME_OBSERVATIONS+" WHERE query<>'' AND checked_at<?",new Object[]{at-REFRESH_MS});
            db.execSQL("DELETE FROM "+NAME_OBSERVATIONS+" WHERE rowid IN (SELECT rowid FROM "+NAME_OBSERVATIONS+" WHERE query<>'' ORDER BY checked_at DESC LIMIT -1 OFFSET 2048)");
        }finally{endMutation();}
    }
    boolean coversName(String source,String query,boolean fresh) {
        return coversNameSince(source,query,fresh?System.currentTimeMillis()-REFRESH_MS:0);
    }
    boolean coversNameSince(String source,String query,long cutoff) {
        access.readLock().lock();
        try {
            SQLiteDatabase db=getReadableDatabase();
            try(Cursor c=db.rawQuery("SELECT checked_at FROM full_catalog WHERE source=? AND checked_at>=?",new String[]{source,Long.toString(cutoff)})) {
                if(c.moveToFirst()) return true;
            }
            try(Cursor c=db.rawQuery("SELECT checked_at FROM query_coverage WHERE source=? AND query=? AND checked_at>=?",
                    new String[]{source,SongSearch.normalize(query),Long.toString(cutoff)})) {
                return c.moveToFirst();
            }
        } finally { access.readLock().unlock(); }
    }

    void read(String source,long from,long to,String query,BooleanSupplier cancelled,Consumer<Song> accept,BooleanSupplier full) throws Exception {
        read(source,from,to,query,false,cancelled,accept,full);
    }

    void read(String source,long from,long to,String query,boolean includeUndated,BooleanSupplier cancelled,Consumer<Song> accept,BooleanSupplier full) throws Exception {
        access.readLock().lock();
        foregroundReads.incrementAndGet();
        try {
            List<String> args=new ArrayList<>();args.add(source);
            String base="SELECT i.item,CASE WHEN d.stamp IS NULL THEN a.analysis ELSE NULL END,f.url,f.revision,f.size,f.estimate,f.checked_at,f.duration_ms,f.observed_md5,f.method,i.words,d.stamp FROM items i LEFT JOIN catalog_analysis a ON i.source=a.source AND i.id=a.id LEFT JOIN catalog_file_info f ON i.source=f.source AND i.id=f.id LEFT JOIN "+PreparedDuplicates.TABLE+" d ON i.source=d.source AND i.id=d.id WHERE i.source=?";
            if(query==null || query.isEmpty()) {
                String range=includeUndated?" AND ((i.start>0 AND i.end>=? AND i.start<=?) OR i.start=0)":" AND i.start>0 AND i.end>=? AND i.start<=?";
                args.add(Long.toString(from));args.add(Long.toString(to));
                readRows(base+range,args,null,cancelled,accept,full);
            } else {
                SongSearch.Query matcher=new SongSearch.Query(query);
                // Scan the small name documents once. Only materialize matched songs.
                String sql="SELECT id,words,CASE WHEN substr(words,1,1)<>char(10) THEN item END FROM items WHERE source=?";
                String[] fragments=matcher.requiredFragments();
                if(fragments.length>0){
                    // Legacy rows still need their JSON decoded to discover aliases.
                    sql+=" AND (instr(words,?)>0"+(fragments.length==2?" OR instr(words,?)>0":"")
                            +" OR substr(words,1,1)<>char(10))";
                    java.util.Collections.addAll(args,fragments);
                }
                List<String> hits=new ArrayList<>(32);
                // Don't make a rare first hit wait for a second match or the end of the scan.
                // Both SQL queries order by start DESC, id so splitting the first batch is stable.
                int target=1;
                NetClient.checkCancelled(cancelled);
                try(Cursor rows=getReadableDatabase().rawQuery(sql+" ORDER BY start DESC,id",args.toArray(new String[0]))){
                    while(!full.getAsBoolean()&&rows.moveToNext()){
                        NetClient.checkCancelled(cancelled);
                        String text=rows.getString(1);
                        if(SongSearch.preparedDocument(text)?matcher.matchesDocument(text):
                                matcher.matches(Song.fromJson(new JSONObject(rows.getString(2)))))hits.add(rows.getString(0));
                        if(hits.size()==target){
                            readMatches(base,source,hits,cancelled,accept,full);
                            hits.clear();
                            target=32;
                        }
                    }
                }
                if(!hits.isEmpty()&&!full.getAsBoolean())readMatches(base,source,hits,cancelled,accept,full);
            }
        } finally { foregroundReads.decrementAndGet();access.readLock().unlock(); }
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
                if(CatalogRecordPolicy.excluded(song))continue;
                if(!rows.isNull(2))applyFileInfo(song,rows.getString(2),rows.getString(3),rows.getLong(4),rows.getLong(5),rows.getLong(6),rows.getLong(7),rows.getString(8),rows.getString(9),true);
                PreparedDuplicates.attach(song,rows.getString(11));
                // A prepared name document and duplicate membership are
                // sufficient for ordinary results. Decode profiles only
                // for legacy or genuinely changed records.
                if(song.duplicateStamp.isEmpty()||!prepared){
                    CatalogAnalysis.attach(song,rows.getString(1));
                    if(matcher!=null&&!prepared&&!matcher.matches(song))continue;
                    if(CatalogAnalysis.cached(song)==null)CatalogAnalysis.prepare(song);
                }
                accept.accept(song);
            }
        }
    }

    void read(String source,long from,long to,BooleanSupplier cancelled,Consumer<Song> accept) throws Exception {
        read(source,from,to,"",cancelled,accept,()->false);
    }

    // Commit the full observations with their pending work. Until indexed, reads
    // use the existing unprepared-song matcher, never an obsolete membership.
    void saveDiscovery(String source,Collection<Song> songs,java.util.function.Predicate<Song> matches,
                       BooleanSupplier cancelled)throws Exception{
        if(songs.isEmpty())return;
        beginMutation();
        try{
            SQLiteDatabase db=getWritableDatabase();
            db.beginTransaction();
            try{
                db.execSQL("CREATE TABLE IF NOT EXISTS pending_groups(source TEXT NOT NULL,id TEXT NOT NULL,UNIQUE(source,id))");
                for(Song song:songs){NetClient.checkCancelled(cancelled);put(db,source,song,false,matches);}
                NetClient.checkCancelled(cancelled);
                db.setTransactionSuccessful();
            }finally{db.endTransaction();}
        }finally{endMutation();}
    }
    private boolean indexing,indexRequested;
    synchronized void resumeIndexing(){
        if(BuildConfig.PERSONAL_EDITION)return;
        indexRequested=true;
        if(indexing)return;
        indexing=true;
        Thread worker=new Thread(()->{
            try{
                MusicIdentity.beginMigration();
                while(true){
                    synchronized(this){
                        if(!indexRequested){indexing=false;return;}
                        indexRequested=false;
                    }
                    while(indexOne())Thread.yield();
                }
            }catch(Exception failure){
                android.util.Log.w("CatalogQA","Pending group retained",failure);
                synchronized(this){indexing=false;}
            }finally{MusicIdentity.endMigration();}
        },"catalog-groups");
        worker.setPriority(Thread.MIN_PRIORITY);
        worker.setDaemon(true);
        worker.start();
    }
    private boolean indexOne() throws Exception{
        if(yieldForSearch())return false;
        beginMutation();
        try{
            SQLiteDatabase db=getWritableDatabase();
            if(!table(db,"main","pending_groups"))return false;
            db.beginTransactionNonExclusive();
            try{
                String source,id;
                Song song=null;
                try(Cursor row=db.rawQuery("SELECT p.source,p.id,i.item,a.analysis FROM pending_groups p LEFT JOIN items i USING(source,id) LEFT JOIN catalog_analysis a USING(source,id) ORDER BY p.rowid LIMIT 1",null)){
                    if(!row.moveToFirst())return false;
                    source=row.getString(0);id=row.getString(1);
                    if(!row.isNull(2)){
                        song=Song.fromJson(new JSONObject(row.getString(2)));
                        CatalogAnalysis.attach(song,row.getString(3));
                    }
                }
                if(song!=null){enrichFileInfo(db,song);ArchiveDuplicateIndex.observe(db,song);}
                db.delete("pending_groups","source=? AND id=?",new String[]{source,id});
                db.setTransactionSuccessful();
                return true;
            }finally{db.endTransaction();}
        }finally{endMutation();}
    }

    void save(String source,Collection<Song> songs,long from,long to,boolean complete,BooleanSupplier cancelled) throws Exception {
        beginMutation();
        try {
            SQLiteDatabase db=getWritableDatabase();db.beginTransaction();
            try {
                for(Song song:songs){NetClient.checkCancelled(cancelled);put(db,source,song,false);}
                NetClient.checkCancelled(cancelled);
                if(complete)coverage(db,source,from,to,System.currentTimeMillis());
                db.setTransactionSuccessful();
            } finally {db.endTransaction();}
        } finally { endMutation(); }
    }

    void markName(String source,String query) {
        beginMutation();
        try {
            getWritableDatabase().execSQL("INSERT OR REPLACE INTO query_coverage VALUES(?,?,?)",
                    new Object[]{source,SongSearch.normalize(query),System.currentTimeMillis()});
        } finally { endMutation(); }
    }

    void markFull(String source,boolean dated) {
        beginMutation();
        try {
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
        } finally { endMutation(); }
    }

    boolean hasUncertainBotMonth(Store store,long from,long to,ZoneId zone) {
        return hasUncertainBotMonth(store,from,to,zone,false);
    }
    boolean hasUncertainBotMonth(Store store,long from,long to,ZoneId zone,boolean strict) {
        access.readLock().lock();
        try {
            if(to<from)return false;
            try(Cursor c=getReadableDatabase().rawQuery("SELECT DISTINCT start,end FROM items WHERE source='bot' AND start>0 AND end>start AND end>=? AND start<=? AND instr(item,'\"dateKind\":\"archive-month\"')>0",
                    new String[]{Long.toString(from),Long.toString(to)})) {
                while(c.moveToNext()) {
                    long start=c.getLong(0),end=c.getLong(1);
                    int kind=strict?BotRangePolicy.classificationForDateSearch(store,start,end,from,to,zone):
                            BotRangePolicy.classification(store,start,end,from,to,zone);
                    if(end>start&&kind==BotRangePolicy.UNCERTAIN)return true;
                }
            }
            return false;
        } finally { access.readLock().unlock(); }
    }

    long count(String source) {
        access.readLock().lock();
        try {
            try(Cursor c=getReadableDatabase().rawQuery("SELECT count(*) FROM items WHERE source=?",new String[]{source})) {
                return c.moveToFirst()?c.getLong(0):0;
            }
        } finally { access.readLock().unlock(); }
    }
}
