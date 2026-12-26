package com.musicupdater.app;

import android.app.Application;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

public final class App extends Application {
    static android.content.res.Resources textResources;

    @Override protected void attachBaseContext(android.content.Context base) {
        super.attachBaseContext(base);
        textResources = base.getResources();
    }

    public static final String CHANNEL = "music-updates";
    public static final ReentrantLock SYNC_LOCK = new ReentrantLock();
    /** Serializes a settings change with the next session's configuration snapshot. */
    public static final Object SETTINGS_LOCK = new Object();
    public static final AtomicLong CANCEL_GENERATION = new AtomicLong();
    // A dismissed wait is not a failed or stopped download. Older callbacks
    // must never restore the waiting/error state after this generation.
    static final AtomicLong DISMISSED_WAIT_GENERATION = new AtomicLong();
    public static volatile boolean running;
    private static boolean dataPrepared;
    private static final java.util.concurrent.atomic.AtomicBoolean trimming=new java.util.concurrent.atomic.AtomicBoolean();
    private static void trimAsync(){
        if(running||!trimming.compareAndSet(false,true))return;
        new Thread(()->{try{if(!running)Store.trimIdleMemory();}finally{trimming.set(false);}},"music-idle-trim").start();
    }
    @Override public void onCreate() {
        super.onCreate();
        // Small immutable generation marker only; no database work at boot.
        try(java.io.InputStream in=getAssets().open("catalog-version.txt");
            java.io.BufferedReader reader=new java.io.BufferedReader(new java.io.InputStreamReader(in,java.nio.charset.StandardCharsets.UTF_8))){
            PreparedDuplicates.setGeneration(reader.readLine());
        }catch(java.io.IOException unavailable){PreparedDuplicates.setGeneration("");}
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager != null) {
            NotificationChannel channel = new NotificationChannel(CHANNEL, getString(R.string.sync_channel), NotificationManager.IMPORTANCE_LOW);
            channel.setDescription(getString(R.string.sync_channel_description)); manager.createNotificationChannel(channel);
        }
        Scheduler.restore(this);
    }
    /** A process started solely for a system scheduling check does not open
     * SQLite, scan the library or recover old transfers until data is needed. */
    static synchronized void prepareData(android.content.Context context) {
        if (dataPrepared) return;
        SearchArchive.restoreInstalledGeneration(context);
        // Finish the small user-state recovery before launching the separate
        // catalog replacement thread. Avoid overlapping startup database work.
        Store store = Store.get(context); store.recoverInterrupted();
        store.finishNetworkTransfer("", NetworkUsage.INTERRUPTED);
        // Old refresh summaries counted the entire fetched catalog. Recalculate the screen on upgrade.
        boolean catalogPolicyChanged = !"2".equals(store.readState("catalogPolicyVersion", ""));
        store.state("catalogPolicyVersion", "2");
        boolean separatedScans=!"1".equals(store.readState("separateFolderScanStatus",""));
        if(separatedScans){store.state("referenceLastResult","");store.state("referenceLastCount","");store.state("separateFolderScanStatus","1");}
        for(String mode:new String[]{"index","referenceIndex"}){
            try{if(new org.json.JSONObject(store.readState(SyncSession.indexStateKey(mode),"{}")).optBoolean("running"))SyncSession.writeIndexState(store,mode,"stopped",AppText.scan_interrupted,false);}
            catch(org.json.JSONException malformed){store.state(SyncSession.indexStateKey(mode),"{}");}
        }
        try {
            org.json.JSONObject previous = new org.json.JSONObject(store.readState("sync", "{}"));
            if(separatedScans){SyncSession.writeState(context,"idle",AppText.sync_idle,0,false,0,0);}
            else if (previous.optBoolean("running") || "queued".equals(previous.optString("phase"))
                    || "starting".equals(previous.optString("phase"))) {
                SyncSession.writeState(context, "stopped", AppText.app_app, 0, false, 0, 0);
            } else if (!previous.has("phase") || catalogPolicyChanged) {
                SyncSession.writeState(context, "idle", AppText.sync_idle, 0, false, 0, 0);
            }
        } catch (org.json.JSONException invalidState) {
            SyncSession.writeState(context, "idle", AppText.sync_idle, 0, false, 0, 0);
        }
        try {
            org.json.JSONObject previousSearch = new org.json.JSONObject(store.readState("search", "{}"));
            if ("running".equals(previousSearch.optString("status")))
                store.finishSearch(store.searchQuery(), "cancelled", AppText.app_app_2);
        } catch (org.json.JSONException | IllegalArgumentException invalidSearchState) {
            store.state("search", "{}");
        }
        dataPrepared = true;
        SearchArchive.scheduleExistingUpgrade(context);
    }
    @Override public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (!running && level >= android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
            trimAsync();
    }
    @Override public void onLowMemory() {
        super.onLowMemory();
        trimAsync();
    }
}
