package com.musicupdater.app;

import android.app.Application;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

public final class App extends Application {
    public static final String CHANNEL = "music-updates";
    public static final ReentrantLock SYNC_LOCK = new ReentrantLock();
    /** Serializes a settings change with the next session's configuration snapshot. */
    public static final Object SETTINGS_LOCK = new Object();
    public static final AtomicLong CANCEL_GENERATION = new AtomicLong();
    public static volatile boolean running;
    @Override public void onCreate() {
        super.onCreate();
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager != null) {
            NotificationChannel channel = new NotificationChannel(CHANNEL, getString(R.string.sync_channel), NotificationManager.IMPORTANCE_LOW);
            channel.setDescription(getString(R.string.sync_channel_description)); manager.createNotificationChannel(channel);
        }
        Store store = Store.get(this); store.recoverInterrupted();
        store.finishNetworkTransfer("", NetworkUsage.INTERRUPTED);
        // Old refresh summaries counted the entire fetched catalog. Recalculate the screen on upgrade.
        boolean catalogPolicyChanged = !"2".equals(store.readState("catalogPolicyVersion", ""));
        store.state("catalogPolicyVersion", "2");
        try {
            org.json.JSONObject previous = new org.json.JSONObject(store.readState("sync", "{}"));
            if (previous.optBoolean("running") || "queued".equals(previous.optString("phase"))
                    || "starting".equals(previous.optString("phase"))) {
                SyncSession.writeState(this, "stopped", AppText.app_app, 0, false, 0, 0);
            } else if (!previous.has("phase") || catalogPolicyChanged) {
                SyncSession.writeState(this, "idle", AppText.sync_idle, 0, false, 0, 0);
            }
        } catch (org.json.JSONException invalidState) {
            SyncSession.writeState(this, "idle", AppText.sync_idle, 0, false, 0, 0);
        }
        try {
            org.json.JSONObject previousSearch = new org.json.JSONObject(store.readState("search", "{}"));
            if ("running".equals(previousSearch.optString("status")))
                store.finishSearch(store.searchQuery(), "cancelled", AppText.app_app_2);
        } catch (org.json.JSONException | IllegalArgumentException invalidSearchState) {
            store.state("search", "{}");
        }
        Scheduler.cancelLegacyManual(this);
        Scheduler.configure(this);
    }
}
