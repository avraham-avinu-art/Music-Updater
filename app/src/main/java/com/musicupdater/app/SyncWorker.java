package com.musicupdater.app;

import android.content.Context;
import android.app.Notification;
import android.app.NotificationManager;
import android.content.pm.ServiceInfo;
import android.os.Build;
import androidx.work.ForegroundInfo;
import java.util.concurrent.ExecutionException;
import androidx.annotation.NonNull;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

/** Deferrable automatic work; manual actions run in ManualUpdateService. */
public final class SyncWorker extends Worker {
    private static final int NOTIFICATION_ID = 2409;
    private volatile SyncSession session;
    public SyncWorker(@NonNull Context context, @NonNull WorkerParameters parameters) { super(context, parameters); }
    @NonNull @Override public Result doWork() {
        Context context = getApplicationContext();
        long generation=App.CANCEL_GENERATION.get();
        AppSettings settings = AppSettings.load(context);
        long next = System.currentTimeMillis() + settings.scanIntervalMillis();
        try {
            if (!settings.autoEnabled || settings.treeUri.isEmpty() || settings.updateDays == 0) return Result.success();
            if (!settings.automaticAllowed(java.time.LocalDateTime.now())) {
                // A job delayed by the OS may arrive after the window closed.
                // Reschedule at the next opening without touching the catalog.
                next = System.currentTimeMillis();
                return Result.success();
            }
            if (!UpdateConditions.blockedReason(context, settings, false).isEmpty()) return Result.success();
            if (App.running || ManualUpdateService.isRequested()) return Result.success();
            App.prepareData(context);
            Store store = Store.get(context);
            if (store.remainingBytes(settings) <= 0) {
                next = Math.max(next, store.nextQuotaOpening(settings));
                return Result.success();
            }
            if(generation!=App.CANCEL_GENERATION.get())return Result.success();
            Result result = runEligible(context,generation);
            next = System.currentTimeMillis() + settings.scanIntervalMillis();
            if (!isStopped() && store.remainingBytes(settings) <= 0)
                next = Math.max(next, store.nextQuotaOpening(settings));
            return result;
        } finally {
            if (!isStopped() && generation==App.CANCEL_GENERATION.get() && getInputData().getBoolean("managedSchedule", false))
                Scheduler.scheduleNext(context, getId(), next, settings);
        }
    }
    private Result runEligible(Context context,long generation) {
        Notification notification = ManualUpdateService.progressNotification(context, AppText.sync_worker_sync_worker, 0, null, NOTIFICATION_ID);
        ForegroundInfo foreground = Build.VERSION.SDK_INT >= 29
                ? new ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                : new ForegroundInfo(NOTIFICATION_ID, notification);
        try {
            setForegroundAsync(foreground).get();
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            return Result.retry();
        } catch (ExecutionException | RuntimeException unavailable) {
            android.util.Log.w("MusicUpdater", "Automatic foreground work deferred", unavailable);
            synchronized(App.SETTINGS_LOCK){
                if(generation!=App.CANCEL_GENERATION.get())return Result.success();
                if (!App.running && !ManualUpdateService.isRequested())
                    SyncSession.writeState(context, "waiting", AppText.sync_worker_set_foreground_async, 0, false, 0, 0);
            }
            return Result.retry();
        }
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        SyncSession active;
        synchronized(App.SETTINGS_LOCK){
            if(generation!=App.CANCEL_GENERATION.get()||isStopped())return Result.success();
            active=new SyncSession(context,"auto","",this::isStopped,(message,progress)->{
                if(manager!=null&&!isStopped()&&generation==App.CANCEL_GENERATION.get())
                    manager.notify(NOTIFICATION_ID,ManualUpdateService.progressNotification(context,message,progress,null,NOTIFICATION_ID));
            });
            session=active;
        }
        try {
            SyncSession.Outcome result = active.run();
            if (result == SyncSession.Outcome.RETRY) return Result.retry();
            return result == SyncSession.Outcome.FAILURE ? Result.failure() : Result.success();
        } finally { session = null; }
    }
    @Override public void onStopped() {
        SyncSession active = session;
        android.util.Log.w("MusicUpdater", "Automatic worker stopped; reason=" + (Build.VERSION.SDK_INT >= 31 ? getStopReason() : "unavailable") + ", activeSession=" + (active != null));
        if (active != null) active.abort();
        super.onStopped();
    }
    static String friendly(Exception error) { return SyncSession.friendly(error); }
}
