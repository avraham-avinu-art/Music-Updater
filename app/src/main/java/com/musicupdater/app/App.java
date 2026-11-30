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
            NotificationChannel channel = new NotificationChannel(CHANNEL, "עדכוני מוזיקה", NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("הורדות ועדכוני מוזיקה"); manager.createNotificationChannel(channel);
        }
        Store store = Store.get(this); store.recoverInterrupted();
        try {
            org.json.JSONObject previous = new org.json.JSONObject(store.readState("sync", "{}"));
            if (previous.optBoolean("running") || "queued".equals(previous.optString("phase"))
                    || "starting".equals(previous.optString("phase"))) {
                SyncSession.writeState(this, "stopped", "העדכון הקודם לא הושלם. אפשר ללחוץ על עדכון עכשיו", 0, false, 0, 0);
            } else if (!previous.has("phase")) {
                SyncSession.writeState(this, "idle", "מוכן לעדכון", 0, false, 0, 0);
            }
        } catch (org.json.JSONException invalidState) {
            SyncSession.writeState(this, "idle", "מוכן לעדכון", 0, false, 0, 0);
        }
        Scheduler.cancelLegacyManual(this);
        Scheduler.configure(this);
    }
}
