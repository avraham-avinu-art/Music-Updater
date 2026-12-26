package com.musicupdater.app;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/** Immediately runs a visible user request, independently of background job admission. */
public final class ManualUpdateService extends Service {
    private static final String TAG = "MusicUpdater";
    private static final String ACTION_RUN = "com.musicupdater.app.RUN_MANUAL_UPDATE";
    private static final String ACTION_STOP = "com.musicupdater.app.STOP_MANUAL_UPDATE";
    private static final String EXTRA_TOKEN = "requestToken";
    private static final int NOTIFICATION_ID = 43;
    private static final Object REQUESTS = new Object();
    private static final java.util.concurrent.ScheduledThreadPoolExecutor STARTUP_TIMER = startupTimer();
    private static java.util.concurrent.ScheduledThreadPoolExecutor startupTimer() {
        java.util.concurrent.ScheduledThreadPoolExecutor timer =
                new java.util.concurrent.ScheduledThreadPoolExecutor(1, task -> {
                    Thread thread = new Thread(task, "manual-update-startup");
                    thread.setDaemon(true); return thread;
                });
        timer.setRemoveOnCancelPolicy(true);
        timer.setKeepAliveTime(2, TimeUnit.SECONDS);
        timer.allowCoreThreadTimeOut(true);
        return timer;
    }
    private static long nextToken;
    private static volatile Request requested;

    private static final class Request {
        final long token, generation;
        final String mode, songId;
        final List<String> selectedIds;
        volatile boolean cancelled, started;
        volatile int startId;
        volatile ManualUpdateService service;
        volatile SyncSession session;
        volatile Future<?> task;
        volatile PowerManager.WakeLock wakeLock;
        ScheduledFuture<?> watchdog;
        Request(long token, String mode, String songId, List<String> selectedIds) {
            this.token = token; this.mode = mode; this.songId = songId;
            this.selectedIds = selectedIds;
            generation = App.CANCEL_GENERATION.get();
        }
        boolean cancelled() {
            return cancelled || generation != App.CANCEL_GENERATION.get()
                    || Thread.currentThread().isInterrupted();
        }
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor(task ->
            new Thread(task, "manual-music-update"));
    private volatile Request owned;

    /** Call only for an explicit action while an Activity is visible. */
    public static boolean start(Context context, String mode, String songId) {
        if (!java.util.Arrays.asList("sync", "refresh", "download", "index", "referenceIndex", "search").contains(mode))
            throw new UserMessage.Input(AppText.sync_invalid_action);
        if ("download".equals(mode)) DownloadSelection.validate(Collections.singletonList(songId));
        if ("search".equals(mode)) songId = SongSearch.validateRequestKey(songId);
        return startRequest(context, mode, songId, Collections.emptyList());
    }

    public static boolean startSelected(Context context, List<String> ids) {
        return startRequest(context, "selected", "", DownloadSelection.validate(ids));
    }
    public static boolean startSearchSelected(Context context, List<String> ids, String requestKey) {
        return startRequest(context, "searchSelected", SongSearch.validateRequestKey(requestKey), DownloadSelection.validate(ids));
    }
    static boolean startAllSearchSelected(Context context,List<String> ids,String requestKey){
        return startRequest(context,"searchSelected",SongSearch.validateRequestKey(requestKey),DownloadSelection.validateCatalogSelection(ids));
    }
    public static boolean startJournalRetry(Context context, String mode, long id) {
        if (!("duplicateRetry".equals(mode) || "failureRetry".equals(mode) || "filteredRetry".equals(mode)) || id <= 0)
            throw new UserMessage.Input(AppText.manual_update_service_illegal_argument_exception);
        return startRequest(context, mode, Long.toString(id), Collections.emptyList());
    }

    private static boolean startRequest(Context context, String mode, String songId, List<String> selectedIds) {
        Context app = context.getApplicationContext();
        Request request;
        synchronized (App.SETTINGS_LOCK) {
            synchronized (REQUESTS) {
                if (App.running || App.SYNC_LOCK.isLocked() || requested != null) return false;
                request = new Request(++nextToken, mode, songId == null ? "" : songId, selectedIds);
                requested = request;
                request.watchdog = STARTUP_TIMER.schedule(() -> {
                    synchronized (REQUESTS) {
                        if (requested != request || request.started) return;
                        request.cancelled = true;
                        requested = null;
                        if (!App.running) startupError(app, request, AppText.manual_update_service_start_request);
                    }
                    abort(request);
                    ManualUpdateService service = request.service;
                    if (service != null) service.finish(request);
                }, 15, TimeUnit.SECONDS);
            }
        }
        try {
            synchronized (REQUESTS) {
                if (requested != request || request.cancelled()) return true;
                // Accepted requests are visible and cancellable immediately.
                // The watchdog bounds this state if the OS never delivers start.
                if ("search".equals(request.mode)) {
                    App.prepareData(app);
                    SearchSizeResolver.cancelCurrent();
                    Store.get(app).beginSearch(request.songId);
                } else if("searchSelected".equals(request.mode)){
                    // Search metadata uses its own scoped connections and quota reservations.
                    SyncSession.writeSearchDownloadState(app,request.songId,"starting",SyncSession.initialMessage(request.mode),0,true,0,request.selectedIds.size());
                } else if(SyncSession.localIndexMode(request.mode))SyncSession.writeIndexState(Store.get(app),request.mode,"starting",SyncSession.initialMessage(request.mode),true);
                else SyncSession.writeState(app, "starting", AppText.sync_start, 0, true, 0, 0);
            }
            Intent intent = new Intent(context, ManualUpdateService.class)
                    .setAction(ACTION_RUN).putExtra(EXTRA_TOKEN, request.token);
            ComponentName component = context.startForegroundService(intent);
            if (component == null) throw new UserMessage.State(AppText.manual_update_service_abort);
            return true;
        } catch (RuntimeException failure) {
            failStartup(app, request, AppText.manual_update_service_fail_startup);
            throw failure;
        }
    }

    public static boolean isRequested() { return requested != null; }

    // UI-only snapshot. Admission remains serialized by SETTINGS_LOCK and REQUESTS.
    static boolean retryingFailure(long eventId) {
        Request current=requested;
        return current!=null && "failureRetry".equals(current.mode)
                && current.songId.equals(Long.toString(eventId));
    }

    static boolean isSearchRequested() {
        synchronized (REQUESTS) { return requested != null && "search".equals(requested.mode); }
    }

    static boolean isSearchDownloadRequested(){synchronized(REQUESTS){return requested!=null&&"searchSelected".equals(requested.mode);}}
    static boolean isPreparedMetadata(){synchronized(REQUESTS){return requested!=null&&requested.session!=null&&requested.session.isPreparedMetadata();}}
    static boolean preparedDownloadQueued(){synchronized(REQUESTS){return requested!=null&&requested.session!=null&&requested.session.preparedDownloadQueued();}}
    static boolean requestPreparedDownload(){synchronized(REQUESTS){if(requested==null||requested.session==null)return false;return requested.session.requestPreparedDownload();}}
    static boolean cancelSearchDownload(Context context){return cancelRequest(context,"searchSelected");}
    static boolean isReferenceIndexRequested(){
        synchronized(REQUESTS){return requested!=null&&"referenceIndex".equals(requested.mode);}
    }
    static boolean cancelSearch(Context context) { return cancelRequest(context,"search"); }
    static boolean cancelReferenceIndex(Context context){return cancelRequest(context,"referenceIndex");}
    static boolean isLibraryIndexRequested(){synchronized(REQUESTS){return requested!=null&&"index".equals(requested.mode);}}
    static boolean cancelLibraryIndex(Context context){return cancelRequest(context,"index");}
    static boolean isRefreshRequested(){synchronized(REQUESTS){return requested!=null&&"refresh".equals(requested.mode)&&!preparedDownloadQueued();}}
    static boolean isHomeUpdateRequested(){synchronized(REQUESTS){return requested!=null&&!SyncSession.localIndexMode(requested.mode)&&!"search".equals(requested.mode)&&!"searchSelected".equals(requested.mode);}}

    private static void startupError(Context context, Request request, String message) {
        if ("search".equals(request.mode)) Store.get(context).finishSearch(request.songId, "error", message);
        else if("searchSelected".equals(request.mode))SyncSession.writeSearchDownloadState(context,request.songId,"error",message,0,false,0,request.selectedIds.size());
        else if(SyncSession.localIndexMode(request.mode))SyncSession.writeIndexState(Store.get(context),request.mode,"error",message,false);
        else SyncSession.startupError(context, message);
    }

    /** Invalidates pending intents before stopping only this request's session. */
    public static void cancel(Context context) { cancelRequest(context,null); }
    private static boolean cancelRequest(Context context, String onlyMode) {
        Request request;
        // Keep admission serialized until the durable cancellation is written,
        // but never hold the request monitor during network or database cleanup.
        synchronized(App.SETTINGS_LOCK){
            synchronized(REQUESTS){
                request=requested;
                if(request==null||onlyMode!=null&&!onlyMode.equals(request.mode))return false;
                request.cancelled=true;
                requested=null;
                cancelWatchdog(request);
            }
            Future<?> task=request.task;
            if(task!=null)task.cancel(true);
            abort(request);
            if("search".equals(request.mode)){
                SearchSizeResolver.cancelCurrent();
                Store.get(context).finishSearch(request.songId,"cancelled",AppText.search_cancelled);
            }else if("searchSelected".equals(request.mode))SyncSession.writeSearchDownloadState(context,request.songId,"stopped",AppText.sync_stopped,0,false,0,request.selectedIds.size());
            else if(SyncSession.localIndexMode(request.mode))SyncSession.writeIndexState(Store.get(context),request.mode,"stopped",AppText.scan_stopped,false);
        }
        ManualUpdateService service = request.service;
        if (service != null) service.finish(request);
        // If Android has not delivered onStartCommand yet, the invalid token
        // makes that eventual delivery stop without running any session.
        Store.uiChanged();
        return true;
    }

    private static void cancelWatchdog(Request request) {
        if (request.watchdog != null) request.watchdog.cancel(false);
    }

    private static void abort(Request request) {
        request.cancelled = true;
        SyncSession session = request.session;
        if (session != null) session.abort();
        Future<?> task = request.task;
        if (task != null) task.cancel(true);
    }

    private static void failStartup(Context context, Request request, String message) {
        synchronized (REQUESTS) {
            if (requested == request) {
                request.cancelled = true;
                requested = null;
                cancelWatchdog(request);
                if (!App.running) startupError(context, request, message);
            }
        }
        abort(request);
        ManualUpdateService service = request.service;
        if (service != null) service.finish(request);
    }

    @android.annotation.SuppressLint("WakelockTimeout")
    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        long token = intent == null ? 0 : intent.getLongExtra(EXTRA_TOKEN, 0);
        Request request;
        synchronized (REQUESTS) {
            request = requested;
            if (request == null || request.token != token || request.cancelled()) {
                // Every delivered startForegroundService intent must be promoted,
                // even if its token was cancelled before Android dispatched it.
                // Otherwise Android 11 can kill the process on the FGS deadline.
                if (owned != null && owned == requested) {
                    owned.startId = startId;
                } else {
                    if(intent!=null && ACTION_RUN.equals(intent.getAction())) {
                        promote(progressNotification(this, AppText.search_cancelled, 0, null));
                    }
                    if(stopSelfResult(startId)) stopForeground(STOP_FOREGROUND_REMOVE);
                }
                return START_NOT_STICKY;
            }
            request.startId = startId;
            if (ACTION_STOP.equals(intent.getAction())) {
                // The request token also prevents an old notification stopping a new run.
                Scheduler.stop(this);
                return START_NOT_STICKY;
            }
            if (!ACTION_RUN.equals(intent.getAction())) return START_NOT_STICKY;
            if (request.service != null) return START_NOT_STICKY;
            request.service = this;
            owned = request;
        }
        try {
            Notification notification = notification(request, SyncSession.initialMessage(request.mode), 0);
            // Promotion happens on the service main thread, before any disk/network work.
            promote(notification);
            PowerManager power = getSystemService(PowerManager.class);
            if (power != null) {
                PowerManager.WakeLock wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,
                        getPackageName() + ":manual-update");
                wakeLock.setReferenceCounted(false);
                // The foreground request owns the lock through finish(), stop, timeout and destruction.
                wakeLock.acquire();
                request.wakeLock = wakeLock;
            }
            request.session = new SyncSession(this, request.mode, request.songId, request.selectedIds, request::cancelled,
                    (message, progress) -> updateNotification(request, message, progress));
            request.task = worker.submit(() -> {
                try {
                    synchronized (REQUESTS) {
                        if (requested != request || request.cancelled()) return;
                        request.started = true;
                        cancelWatchdog(request);
                    }
                    request.session.run();
                } catch (RuntimeException failure) {
                    Log.e(TAG, "Manual update failed outside the update session", failure);
                    synchronized (REQUESTS) {
                        if (requested == request && !request.cancelled() && !App.running)
                            startupError(this, request, SyncSession.friendly(failure));
                    }
                } finally { finish(request); }
            });
            // Cancellation can race promotion/submission, before these handles exist.
            if (request.cancelled()) { abort(request); finish(request); }
        } catch (RuntimeException failure) {
            Log.e(TAG, "Manual foreground update could not start", failure);
            failStartup(this, request, AppText.manual_update_service_fail_startup_2);
        }
        return START_NOT_STICKY;
    }

    private void promote(Notification notification) {
        if (Build.VERSION.SDK_INT >= 29)
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        else startForeground(NOTIFICATION_ID, notification);
    }

    private void updateNotification(Request request, String message, int progress) {
        if (request.cancelled() || owned != request) return;
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager != null) manager.notify(NOTIFICATION_ID, notification(request, message, progress));
    }

    private Notification notification(Request request, String message, int progress) {
        Intent stop = new Intent(this, ManualUpdateService.class).setAction(ACTION_STOP)
                .setData(Uri.parse("music-updater://manual-update/" + request.token))
                .putExtra(EXTRA_TOKEN, request.token);
        PendingIntent cancel = PendingIntent.getService(this, 0, stop,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return progressNotification(this, message, progress, cancel, NOTIFICATION_ID);
    }

    static Notification progressNotification(Context context, String message, int progress, PendingIntent cancel) {
        return progressNotification(context, message, progress, cancel, 43);
    }
    static Notification progressNotification(Context context, String message, int progress, PendingIntent cancel, int id) {
        PendingIntent open = PendingIntent.getActivity(context, 0, new Intent(context, MainActivity.class),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder builder = new Notification.Builder(context, App.CHANNEL)
                .setSmallIcon(R.drawable.ic_notification).setContentTitle(context.getString(R.string.app_name))
                .setContentText(message).setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
                .setWhen(0).setShowWhen(false)
                .setCategory(Notification.CATEGORY_PROGRESS)
                .setProgress(100, Math.max(0, Math.min(100, progress)), progress <= 0);
        UpdatePause.decorate(context, builder, message, progress, cancel, id);
        if (cancel != null) builder.addAction(new Notification.Action.Builder(R.drawable.ic_notification, AppText.manual_update_service_progress_notification, cancel).build());
        if (Build.VERSION.SDK_INT >= 31)
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        return builder.build();
    }

    private void finish(Request request) {
        synchronized (REQUESTS) {
            cancelWatchdog(request);
            if (requested == request) requested = null;
            // Busy can become false after the terminal search/update snapshot.
            Store.uiChanged();
        }
        PowerManager.WakeLock wakeLock = request.wakeLock;
        request.wakeLock = null;
        if (wakeLock != null) {
            try { if (wakeLock.isHeld()) wakeLock.release(); }
            catch (RuntimeException unavailable) { Log.w(TAG, "Could not release update wake lock", unavailable); }
        }
        main.post(() -> {
            if (owned != request) return;
            owned = null;
            // Do not remove foreground status before Android checks the latest
            // start ID. A newer start may already be queued in the OS.
            if(stopSelfResult(request.startId)) stopForeground(STOP_FOREGROUND_REMOVE);
        });
    }

    @Override public void onTimeout(int startId, int foregroundServiceType) {
        Request request = owned;
        if (request != null) {
            abort(request);
            finish(request);
        } else stopSelfResult(startId);
    }

    @Override public void onDestroy() {
        Request request = owned;
        if (request != null) {
            if (!request.started && !request.cancelled)
                failStartup(this, request, AppText.manual_update_service_fail_startup_3);
            else {
                abort(request);
                finish(request);
            }
        }
        worker.shutdownNow();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
