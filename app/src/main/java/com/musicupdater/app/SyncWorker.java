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
        AppSettings settings = AppSettings.load(context);
        if (!settings.autoEnabled || !settings.automaticAllowed(java.time.LocalDateTime.now()))
            return Result.success();
        if (!UpdateConditions.blockedReason(context, settings, false).isEmpty()
                || settings.treeUri.isEmpty() || Store.get(context).remainingBytes(settings) <= 0)
            return Result.success();
        if (App.running || ManualUpdateService.isRequested()) return Result.retry();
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
            if (!App.running && !ManualUpdateService.isRequested())
                SyncSession.writeState(context, "waiting", AppText.sync_worker_set_foreground_async, 0, false, 0, 0);
            return Result.retry();
        }
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        SyncSession active = new SyncSession(context, "auto", "", this::isStopped, (message, progress) -> {
            if (manager != null && !isStopped())
                manager.notify(NOTIFICATION_ID, ManualUpdateService.progressNotification(context, message, progress, null, NOTIFICATION_ID));
        });
        session = active;
        try {
            SyncSession.Outcome result = active.run();
            if (result == SyncSession.Outcome.RETRY) return Result.retry();
            return result == SyncSession.Outcome.FAILURE ? Result.failure() : Result.success();
        } finally { session = null; }
    }
    @Override public void onStopped() {
        SyncSession active = session;
        if (active != null) active.abort();
        super.onStopped();
    }
    static String friendly(Exception error) { return SyncSession.friendly(error); }
}
