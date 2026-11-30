package com.musicupdater.app;

import android.app.Application;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

public final class App extends Application {
    public static final String CHANNEL = "music-updates";
    public static final ReentrantLock SYNC_LOCK = new ReentrantLock();
    public static final AtomicLong CANCEL_GENERATION = new AtomicLong();
    public static volatile boolean running;
    @Override public void onCreate() {
        super.onCreate();
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager != null) {
            NotificationChannel channel = new NotificationChannel(CHANNEL, "עדכוני מוזיקה", NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("מצב הורדות ועדכונים של Music Updater"); manager.createNotificationChannel(channel);
        }
        Store store = Store.get(this); store.recoverInterrupted();
        store.state("sync", "{\"running\":false,\"phase\":\"idle\",\"message\":\"מוכן לעדכון\",\"progress\":0,\"done\":0,\"total\":0}");
        Scheduler.configure(this);
    }
}
