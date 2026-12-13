package com.musicupdater.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Build;
import androidx.work.NetworkType;
import java.time.ZoneId;
import java.util.UUID;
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
    private static final int SCHEDULE_POLICY = 2;
    private static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences("automatic-scheduler", Context.MODE_PRIVATE);
    }
    static String error(Context context) { return preferences(context).getString("error", ""); }
    private static void setError(Context context, String error) {
        SharedPreferences preferences = preferences(context);
        if (!error.equals(preferences.getString("error", ""))) {
            preferences.edit().putString("error", error).apply();
            Store.uiChanged();
        }
    }
    static Constraints constraints(AppSettings settings, boolean indexOnly) {
        Constraints.Builder builder = new Constraints.Builder().setRequiresStorageNotLow(true);
        if (!indexOnly) {
            builder.setRequiresCharging(settings.chargingOnly);
            NetworkType fallback = settings.wifiOnly ? NetworkType.UNMETERED : NetworkType.CONNECTED;
            // Ask Android to wait for an Internet-capable route, not an external
            // validation probe. Filtered networks may deliberately block that probe.
            if (Build.VERSION.SDK_INT >= 28) {
                NetworkRequest.Builder network = new NetworkRequest.Builder()
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN);
                if (settings.wifiOnly) network.addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                        .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                        .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET);
                builder.setRequiredNetworkRequest(network.build(), fallback);
            } else builder.setRequiredNetworkType(fallback);
        }
        return builder.build();
    }
    private static boolean enabled(AppSettings settings) {
        return settings.autoEnabled && !settings.treeUri.isEmpty() && settings.updateDays != 0;
    }
    private static PeriodicWorkRequest.Builder request(AppSettings settings, long earliest) {
        return new PeriodicWorkRequest.Builder(SyncWorker.class, settings.scanIntervalMinutes, TimeUnit.MINUTES)
                .setConstraints(constraints(settings, false))
                .setInputData(new Data.Builder().putString("mode", "auto").putBoolean("managedSchedule", true).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
                .setNextScheduleTimeOverride(AutomaticSchedule.nextAllowedAt(settings, earliest, ZoneId.systemDefault()))
                .addTag("music-update");
    }
    // Only a known-empty scheduler can avoid initializing WorkManager.
    // Never assume that a disabled toggle implies that legacy jobs are absent.
    static boolean requiresScheduler(boolean enabled, boolean everEnabled, boolean recordedPolicy,
                                     boolean existingDatabase, boolean uncertain) {
        return enabled || everEnabled || recordedPolicy || existingDatabase || uncertain;
    }
    private static boolean hasSchedulerState(Context context, AppSettings settings) {
        try {
            java.io.File legacy = context.getDatabasePath("androidx.work.workdb");
            java.io.File current = new java.io.File(context.getNoBackupFilesDir(), "androidx.work.workdb");
            boolean existing = false;
            for (java.io.File file : new java.io.File[]{legacy,current}) {
                for (String suffix : new String[]{"","-wal","-shm","-journal"})
                    existing |= new java.io.File(file.getPath()+suffix).exists();
            }
            return requiresScheduler(settings.autoEnabled, settings.autoEverEnabled,
                    preferences(context).contains("policy"), existing, !settings.repairWarning.isEmpty());
        } catch (RuntimeException uncertain) {
            // Storage inspection failure is not evidence that the queue is empty.
            return true;
        }
    }
    /** Preserve the existing queue/recovery behavior for any installed scheduler.
     * A genuinely fresh manual-only install does not start the background runtime. */
    static void restore(Context context) {
        if (!hasSchedulerState(context, AppSettings.load(context))) return;
        try {
            // Formerly App Startup did this at every process start. Keep the
            // ForceStopRunnable/reboot recovery path for existing jobs.
            WorkManager.getInstance(context.getApplicationContext());
        } catch (RuntimeException failure) {
            schedulingFailed(context, failure); return;
        }
        if (preferences(context).getInt("policy", 0) == SCHEDULE_POLICY) return;
        cancelLegacyManual(context);
        configure(context);
    }
    public static void configure(Context context) {
        Context app = context.getApplicationContext();
        AppSettings settings = AppSettings.load(app);
        if (!enabled(settings) && !hasSchedulerState(app, settings)) {
            setError(app, ""); return;
        }
        try {
            WorkManager manager = WorkManager.getInstance(app);
            Operation operation = !enabled(settings) ? manager.cancelUniqueWork(PERIODIC)
                    : manager.enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.UPDATE,
                            request(settings, System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(1)).build());
            operation.getResult().addListener(() -> {
                try {
                    operation.getResult().get();
                    preferences(app).edit().putInt("policy", SCHEDULE_POLICY).apply();
                    setError(app, "");
                } catch (Exception failure) { schedulingFailed(app, failure); }
            }, Runnable::run);
        } catch (RuntimeException failure) { schedulingFailed(app, failure); }
    }
    /** Update only the running periodic request. Do not create a new job if
     * the user disabled it while the current run was finishing. */
    static void scheduleNext(Context context, UUID id, long earliest, AppSettings previous) {
        if (Thread.currentThread().isInterrupted()) return;
        try {
            com.google.common.util.concurrent.ListenableFuture<WorkManager.UpdateResult> update;
            synchronized (App.SETTINGS_LOCK) {
                AppSettings settings = AppSettings.load(context);
                // A settings change schedules its own next run. Never overwrite
                // a newly selected time window with an old session's quota delay.
                if (!enabled(settings) || !settings.sameUpdateConfiguration(previous)) return;
                update = WorkManager.getInstance(context).updateWork(request(settings, earliest).setId(id).build());
            }
            update.get();
            setError(context, "");
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } catch (Exception failure) { schedulingFailed(context, failure); }
    }
    private static void schedulingFailed(Context context, Exception failure) {
        android.util.Log.w("MusicUpdater", "Automatic update scheduling failed", failure);
        setError(context, AppText.scheduler_scheduling_failed);
    }
    /** Remove legacy pending manual WorkManager requests after upgrading. */
    static void cancelLegacyManual(Context context) {
        if (!hasSchedulerState(context, AppSettings.load(context))) return;
        try { WorkManager.getInstance(context).cancelUniqueWork(MANUAL); }
        catch (RuntimeException unavailable) { android.util.Log.w("MusicUpdater", "Legacy request cleanup unavailable", unavailable); }
    }
    public static void enqueue(Context context, String mode, String id) {
        if (!java.util.Arrays.asList("sync", "refresh", "download", "index", "referenceIndex", "search").contains(mode))
            throw new UserMessage.Input(AppText.sync_invalid_action);
        if (!ManualUpdateService.start(context, mode, id))
            throw new UserMessage.State(AppText.scheduler_illegal_state_exception);
    }
    public static void enqueueSelected(Context context, java.util.List<String> ids) {
        if (!ManualUpdateService.startSelected(context, ids))
            throw new UserMessage.State(AppText.scheduler_illegal_state_exception);
    }
    public static void enqueueSearchSelected(Context context, java.util.List<String> ids, String requestKey) {
        if (!ManualUpdateService.startSearchSelected(context, ids, requestKey))
            throw new UserMessage.State(AppText.scheduler_illegal_state_exception);
    }
    static void enqueueAllSearchSelected(Context context,java.util.List<String> ids,String requestKey){
        if(!ManualUpdateService.startAllSearchSelected(context,ids,requestKey))
            throw new UserMessage.State(AppText.scheduler_illegal_state_exception);
    }
    public static void enqueueDuplicateRetry(Context context, long id) { enqueueJournalRetry(context, "duplicateRetry", id); }
    public static void enqueueFailureRetry(Context context, long id) { enqueueJournalRetry(context, "failureRetry", id); }
    public static void enqueueFilteredRetry(Context context, long id) { enqueueJournalRetry(context, "filteredRetry", id); }
    private static void enqueueJournalRetry(Context context, String mode, long id) {
        if (!ManualUpdateService.startJournalRetry(context, mode, id))
            throw new UserMessage.State(AppText.scheduler_illegal_state_exception);
    }
    /** Dismiss a finished/waiting attempt without changing the automatic preference.
     * Replace an outstanding retry with the next ordinary scheduled occurrence. */
    static void cancelWaiting(Context context) {
        Context app=context.getApplicationContext();
        synchronized (App.SETTINGS_LOCK) {
            // Dismiss the local UI state first. No network, destination probe,
            // free-space check, foreground launch or remote catalog request.
            if(!ManualUpdateService.isSearchRequested()){
                long generation=App.CANCEL_GENERATION.incrementAndGet();
                App.DISMISSED_WAIT_GENERATION.set(generation);
                UpdatePause.wakeWaiters();
                if(App.running||ManualUpdateService.isRequested()){
                    try{NetClient.cancelActive();ManualUpdateService.cancel(app);}
                    catch(RuntimeException failure){android.util.Log.w("MusicUpdater","Cleanup of dismissed request",failure);}
                }
            }
            SyncSession.writeState(app,"idle",AppText.home_standby,0,false,0,0);
            cancelLegacyManual(app);
            AppSettings settings=AppSettings.load(app);
            if (!enabled(settings) && !hasSchedulerState(app, settings)) { setError(app, ""); return; }
            // Retain automatic enablement, but replace a queued retry with
            // the next normal allowed interval. A scheduling exception cannot
            // undo the locally completed cancellation or show a download error.
            try{
                WorkManager manager=WorkManager.getInstance(app);
                Operation operation=enabled(settings)?manager.enqueueUniquePeriodicWork(PERIODIC,ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE,
                        request(settings,System.currentTimeMillis()+settings.scanIntervalMillis()).build()):manager.cancelUniqueWork(PERIODIC);
                operation.getResult().addListener(()->{
                    try{operation.getResult().get();setError(app,"");}
                    catch(Exception failure){schedulingFailed(app,failure);}
                },Runnable::run);
            }catch(RuntimeException failure){schedulingFailed(app,failure);}
        }
    }
    public static void stop(Context context) {
        if (ManualUpdateService.cancelSearch(context)||ManualUpdateService.cancelLibraryIndex(context)||ManualUpdateService.cancelReferenceIndex(context)||ManualUpdateService.cancelSearchDownload(context)) return;
        App.CANCEL_GENERATION.incrementAndGet();
        UpdatePause.wakeWaiters();
        NetClient.cancelActive();
        ManualUpdateService.cancel(context);
        cancelLegacyManual(context);
        // Automatic work observes the generation too; its later scheduled run remains enabled.
        if (!App.running) SyncSession.writeState(context, "stopped", AppText.sync_stopped, 0, false, 0, 0);
    }
}
