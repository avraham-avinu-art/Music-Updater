package com.musicupdater.app;

import android.content.Context;
import androidx.work.BackoffPolicy;
import androidx.work.Constraints;
import androidx.work.Data;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.Operation;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkManager;
import java.util.concurrent.TimeUnit;

/** Automatic scheduling is deferrable; an explicit user action starts a service now. */
public final class Scheduler {
    static final String PERIODIC = "automatic-music-update", MANUAL = "manual-music-update";
    private Scheduler() {}
    static Constraints constraints(AppSettings settings, boolean indexOnly) {
        Constraints.Builder builder = new Constraints.Builder().setRequiresStorageNotLow(true);
        if (!indexOnly) builder.setRequiresCharging(settings.chargingOnly);
        // The shared session checks the actual route/cost and user policy. A
        // failed system Internet-validation probe must not strand reachable
        // sources in WorkManager's CONNECTED constraint indefinitely.
        return builder.build();
    }
    public static void configure(Context context) {
        Context app = context.getApplicationContext();
        AppSettings settings = AppSettings.load(app);
        try {
            WorkManager manager = WorkManager.getInstance(app);
            if (!settings.autoEnabled || settings.treeUri.isEmpty()) {
                manager.cancelUniqueWork(PERIODIC);
                Store.get(app).state("schedulerError", "");
                return;
            }
            PeriodicWorkRequest work = new PeriodicWorkRequest.Builder(SyncWorker.class, 15, TimeUnit.MINUTES)
                    .setConstraints(constraints(settings, false))
                    .setInputData(new Data.Builder().putString("mode", "auto").build())
                    .setInitialDelay(1, TimeUnit.MINUTES)
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
                    .addTag("music-update").build();
            Operation operation = manager.enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.UPDATE, work);
            operation.getResult().addListener(() -> {
                try { operation.getResult().get(); Store.get(app).state("schedulerError", ""); }
                catch (Exception failure) { schedulingFailed(app, failure); }
            }, Runnable::run);
        } catch (RuntimeException failure) { schedulingFailed(app, failure); }
    }
    private static void schedulingFailed(Context context, Exception failure) {
        android.util.Log.w("MusicUpdater", "Automatic update scheduling failed", failure);
        Store.get(context).state("schedulerError", "לא הצלחנו להפעיל עדכון אוטומטי. אפשר לשמור שוב את ההגדרות או ללחוץ על עדכון עכשיו");
    }
    /** Remove legacy pending manual WorkManager requests after upgrading. */
    static void cancelLegacyManual(Context context) {
        try { WorkManager.getInstance(context).cancelUniqueWork(MANUAL); }
        catch (RuntimeException unavailable) { android.util.Log.w("MusicUpdater", "Legacy request cleanup unavailable", unavailable); }
    }
    public static void enqueue(Context context, String mode, String id) {
        if (!java.util.Arrays.asList("sync", "refresh", "download", "index", "search").contains(mode))
            throw new IllegalArgumentException("פעולת העדכון אינה תקינה");
        if (!ManualUpdateService.start(context, mode, id))
            throw new IllegalStateException("כבר יש עדכון פעיל. אפשר להמתין לסיום או לעצור אותו");
    }
    public static void enqueueSelected(Context context, java.util.List<String> ids) {
        if (!ManualUpdateService.startSelected(context, ids))
            throw new IllegalStateException("כבר יש עדכון פעיל. אפשר להמתין לסיום או לעצור אותו");
    }
    public static void enqueueSearchSelected(Context context, java.util.List<String> ids, String requestKey) {
        if (!ManualUpdateService.startSearchSelected(context, ids, requestKey))
            throw new IllegalStateException("כבר יש עדכון פעיל. אפשר להמתין לסיום או לעצור אותו");
    }
    public static void enqueueDuplicateRetry(Context context, long id) { enqueueJournalRetry(context, "duplicateRetry", id); }
    public static void enqueueFailureRetry(Context context, long id) { enqueueJournalRetry(context, "failureRetry", id); }
    public static void enqueueFilteredRetry(Context context, long id) { enqueueJournalRetry(context, "filteredRetry", id); }
    private static void enqueueJournalRetry(Context context, String mode, long id) {
        if (!ManualUpdateService.startJournalRetry(context, mode, id))
            throw new IllegalStateException("כבר יש עדכון פעיל. אפשר להמתין לסיום או לעצור אותו");
    }
    public static void stop(Context context) {
        App.CANCEL_GENERATION.incrementAndGet();
        NetClient.cancelActive();
        ManualUpdateService.cancel(context);
        cancelLegacyManual(context);
        // Automatic work observes the generation too; its later scheduled run remains enabled.
        if (!App.running) SyncSession.writeState(context, "stopped", "העדכון נעצר", 0, false, 0, 0);
    }
}
