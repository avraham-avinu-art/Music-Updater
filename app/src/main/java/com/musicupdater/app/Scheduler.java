package com.musicupdater.app;

import android.content.Context;
import androidx.work.BackoffPolicy;
import androidx.work.Constraints;
import androidx.work.Data;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.ExistingWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkManager;
import java.util.concurrent.TimeUnit;

public final class Scheduler {
    static final String PERIODIC = "automatic-music-update", MANUAL = "manual-music-update";
    private Scheduler() {}
    static Constraints constraints(AppSettings s, boolean indexOnly) {
        Constraints.Builder b = new Constraints.Builder().setRequiresStorageNotLow(true);
        if (!indexOnly) b.setRequiredNetworkType(s.wifiOnly ? NetworkType.UNMETERED : NetworkType.CONNECTED).setRequiresCharging(s.chargingOnly);
        return b.build();
    }
    public static void configure(Context context) {
        AppSettings s = AppSettings.load(context); WorkManager manager = WorkManager.getInstance(context);
        if (!s.autoEnabled || s.treeUri.isEmpty()) { manager.cancelUniqueWork(PERIODIC); return; }
        PeriodicWorkRequest work = new PeriodicWorkRequest.Builder(SyncWorker.class, 15, TimeUnit.MINUTES)
                .setConstraints(constraints(s, false)).setInputData(new Data.Builder().putString("mode", "auto").build())
                .setInitialDelay(1, TimeUnit.MINUTES).setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
                .addTag("music-update").build();
        manager.enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.UPDATE, work);
    }
    public static void enqueue(Context context, String mode, String id) {
        AppSettings s = AppSettings.load(context);
        OneTimeWorkRequest work = new OneTimeWorkRequest.Builder(SyncWorker.class)
                .setConstraints(constraints(s, "index".equals(mode)))
                .setInputData(new Data.Builder().putString("mode", mode).putString("songId", id).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES).addTag("music-update").build();
        WorkManager.getInstance(context).enqueueUniqueWork(MANUAL, ExistingWorkPolicy.KEEP, work);
    }
    public static void stop(Context context) {
        App.CANCEL_GENERATION.incrementAndGet();
        NetClient.cancelActive();
        WorkManager.getInstance(context).cancelUniqueWork(MANUAL);
        // Automatic work observes the generation too; its next scheduled run remains enabled.
        if (!App.running) Store.get(context).state("sync", "{\"running\":false,\"phase\":\"stopped\",\"message\":\"העדכון נעצר\",\"progress\":0,\"done\":0,\"total\":0}");
    }
}
