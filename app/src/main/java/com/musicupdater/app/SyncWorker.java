package com.musicupdater.app;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import androidx.annotation.NonNull;
import androidx.work.ForegroundInfo;
import androidx.work.Worker;
import androidx.work.WorkerParameters;
import org.json.JSONObject;
import java.io.File;
import java.time.LocalTime;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** All network and storage work runs here, independent of the Activity or a computer. */
public final class SyncWorker extends Worker {
    private static final int NOTIFICATION_ID = 42;
    private final Context ctx; private final Store store;
    private long generation, deadline; private volatile DownloadEngine engine;
    private int done, total; private boolean manual; private volatile boolean ownsLock;
    public SyncWorker(@NonNull Context context, @NonNull WorkerParameters params) { super(context, params); ctx = context; store = Store.get(context); }
    private boolean cancelled() { return isStopped() || Thread.currentThread().isInterrupted() || generation != App.CANCEL_GENERATION.get() || System.currentTimeMillis() > deadline; }
    private void check() throws InterruptedException { if (cancelled()) throw new InterruptedException("העדכון נעצר"); }

    @NonNull @Override public Result doWork() {
        String mode = getInputData().getString("mode"); if (mode == null) mode = "auto";
        boolean scheduled = mode.equals("auto"); manual = !scheduled;
        AppSettings settings = AppSettings.load(ctx);
        if (scheduled && (!settings.autoEnabled || !CoreRules.inWindow(LocalTime.now(), settings.windowStart, settings.windowEnd))) return Result.success();
        if (!App.SYNC_LOCK.tryLock()) return Result.retry();
        ownsLock = true;
        generation = App.CANCEL_GENERATION.get(); deadline = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(8);
        App.running = true; boolean quota = false, failed = false, completed = false;
        int added = 0, duplicates = 0, errors = 0;
        try {
            // User-initiated sessions expose an ongoing cancellable notification. Scheduled sessions
            // stay within ordinary WorkManager's ten-minute budget and avoid foreground-service quotas.
            if (manual) setForegroundAsync(foreground("מתחיל את העדכון", 0)).get(20, TimeUnit.SECONDS);
            store.recoverInterrupted();
            Storage storage = new Storage(ctx, store, settings); storage.cleanPending();
            if (mode.equals("index")) {
                state("indexing", "בודק אילו שירים כבר נמצאים בתיקייה", 0, true);
                Storage.IndexResult result = storage.index(this::cancelled, message -> state("indexing", message, 0, true));
                state("done", "הסריקה הסתיימה. נמצאו " + result.checked + " קובצי שמע" + (result.failed > 0 ? ". " + result.failed + " קבצים לא נפתחו לבדיקה" : "") + (result.incomplete ? ". יש עוד תיקיות שלא נסרקו. אפשר לבחור תיקייה קטנה יותר" : ""), 100, false);
                completed = true; return Result.success();
            }
            if (store.todayBytes() >= settings.limitBytes()) {
                state("quota", "המכסה היומית נגמרה. אפשר להמשיך מחר או להגדיל אותה בהגדרות", 0, false);
                completed = true; return Result.success();
            }
            if (settings.wifiOnly) {
                android.net.ConnectivityManager cm = ctx.getSystemService(android.net.ConnectivityManager.class);
                android.net.NetworkCapabilities caps = cm == null ? null : cm.getNetworkCapabilities(cm.getActiveNetwork());
                if (caps == null || !CoreRules.networkAllowed(true,
                        caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET),
                        caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
                        caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI),
                        caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET))) {
                    state("waiting", "ממתין לחיבור Wi-Fi או כבל רשת שאינו מוגבל בנפח", 0, false); completed = true; return Result.retry();
                }
            }
            NetClient.setBudget(new NetClient.Budget() {
                private Store.Reservation reservation;
                @Override public int reserve(int requested) { reservation = store.reserve(requested, settings.limitBytes()); return reservation.amount; }
                @Override public void refund(int unused) { store.refund(reservation, unused); }
            });
            state("catalog", "בודק מה חדש במקורות שבחרת", 0, true);
            SourceRepository.Result catalog = new SourceRepository(ctx, settings, this::cancelled).load(); check();
            store.mergeCatalog(catalog.songs, catalog.statuses); store.state("sources", catalog.statuses.toString());
            if (store.todayBytes() >= settings.limitBytes()) {
                state("quota", "המכסה היומית נגמרה בזמן בדיקת המקורות. השירים שכבר נמצאו נשמרו ברשימה", 0, false);
                completed = true; return Result.success();
            }
            if (mode.equals("refresh")) {
                store.state("lastRefresh", Long.toString(System.currentTimeMillis()));
                state("done", "הרשימה עודכנה: " + catalog.songs.size() + " שירים. פרטים נוספים במסך המקורות", 100, false);
                completed = true; return Result.success();
            }
            storage.root();
            state("indexing", "בודק את התיקייה כדי למנוע הורדות כפולות", 0, true);
            Storage.IndexResult index = storage.index(this::cancelled, message -> state("indexing", message, 0, true));
            check();
            if (index.incomplete) throw new java.io.IOException("יש יותר מדי קבצים בתיקייה לסריקה אחת. כדאי לבחור תיקייה קטנה יותר");
            if (index.failed > 0) store.state("indexWarning", "לא היה אפשר לבדוק " + index.failed + " קבצים קיימים");
            else store.state("indexWarning", "");
            String requestedId = getInputData().getString("songId"); if (requestedId == null) requestedId = "";
            List<Song> queue = store.candidates(settings, requestedId); total = queue.size();
            engine = new DownloadEngine(ctx, store, settings, this::cancelled, scheduled);
            for (Song song : queue) {
                check();
                if (scheduled && !CoreRules.inWindow(LocalTime.now(), settings.windowStart, settings.windowEnd)) throw new DownloadEngine.WindowException();
                String known = store.knownUri(song);
                if (!known.isEmpty()) { store.complete(song, known, true); duplicates++; done++; continue; }
                String matchingFile = store.md5DuplicateUri(song.md5);
                while (!matchingFile.isEmpty() && !storage.exists(matchingFile)) { store.forgetUnavailableFile(matchingFile); matchingFile = store.md5DuplicateUri(song.md5); }
                if (!matchingFile.isEmpty()) { store.complete(song, matchingFile, true); duplicates++; done++; continue; }
                if (store.todayBytes() >= settings.limitBytes()) { quota = true; break; }
                File file = null;
                try {
                    store.status(song.id, "downloading", "");
                    state("downloading", "מוריד: " + song.title, 0, true);
                    file = engine.download(song, (received, length) -> state("downloading", "מוריד: " + song.title,
                            length > 0 ? (int)Math.min(99, received * 100 / length) : 0, true));
                    check(); state("checking", "בודק את תוכן הקובץ לפני השמירה", 100, true);
                    AudioHasher.Hashes hashes = AudioHasher.hash(file, this::cancelled);
                    validateAudio(file);
                    song.mime = hashes.mime; song.size = hashes.size;
                    if (!song.md5.isEmpty() && !song.md5.equalsIgnoreCase(hashes.md5)) throw new java.io.IOException("הקובץ שהתקבל לא תואם לקובץ במקור. צריך לרענן את הרשימה ולנסות שוב");
                    String duplicate = store.duplicateUri(hashes);
                    while (!duplicate.isEmpty() && !storage.exists(duplicate)) { store.forgetUnavailableFile(duplicate); duplicate = store.duplicateUri(hashes); }
                    if (!duplicate.isEmpty()) { store.complete(song, duplicate, true); duplicates++; }
                    else { state("saving", "שומר את הקובץ בתיקייה שבחרת", 100, true); storage.save(file, song, hashes, this::cancelled); added++; }
                    done++;
                } catch (DownloadEngine.QuotaException e) {
                    store.status(song.id, "deferred_quota", e.getMessage()); quota = true; done++;
                    // A smaller song may still fit into the remaining daily quota.
                } catch (DownloadEngine.WindowException e) { store.status(song.id, "new", ""); throw e; }
                catch (InterruptedException e) { store.status(song.id, "new", ""); throw e; }
                catch (Exception e) {
                    if (cancelled()) { store.status(song.id, "new", ""); throw new InterruptedException("העדכון נעצר"); }
                    store.status(song.id, "error", friendly(e)); errors++; done++;
                } finally { if (file != null) file.delete(); }
            }
            store.state("lastSync", Long.toString(System.currentTimeMillis()));
            String summary = "נשמרו " + added + " שירים חדשים" + (duplicates > 0 ? ". לא הורדו שוב " + duplicates + " שירים שכבר קיימים" : "")
                    + (errors > 0 ? ". " + errors + " הורדות לא הצליחו. אפשר לנסות שוב" : "")
                    + (quota ? ". לשאר הקבצים לא נשאר מספיק נפח במכסה היומית" : "");
            if (index.failed > 0) summary += ". " + index.failed + " קבצים בתיקייה לא נפתחו לבדיקת כפילויות";
            if (total == 0) summary = "לא נמצאו שירים חדשים לפי ההגדרות שבחרת. אפשר לבדוק את הטווח או את המקורות";
            state(quota ? "quota" : errors > 0 ? "partial" : "done", summary, 100, false);
            completed = true; return Result.success();
        } catch (DownloadEngine.WindowException e) {
            state("waiting", e.getMessage(), 0, false); completed = true; return Result.success();
        } catch (InterruptedException e) {
            if (System.currentTimeMillis() > deadline && generation == App.CANCEL_GENERATION.get() && !isStopped()) {
                state("waiting", "העדכון ימשיך בפעם הבאה", 0, false);
                return getRunAttemptCount() < 3 ? Result.retry() : Result.success();
            }
            state("stopped", "העדכון נעצר. שירים שכבר נשמרו נשארו בתיקייה", 0, false); return Result.success();
        } catch (Exception e) {
            failed = true;
            if (cancelled()) {
                if (System.currentTimeMillis() > deadline && generation == App.CANCEL_GENERATION.get() && !isStopped()) {
                    state("waiting", "הבדיקה תמשיך בעדכון הבא", 0, false);
                    return getRunAttemptCount() < 3 ? Result.retry() : Result.success();
                }
                state("stopped", "העדכון נעצר", 0, false); return Result.success();
            }
            state("error", friendly(e), 0, false);
            return Result.failure();
        } finally {
            NetClient.setBudget(null);
            DownloadEngine current = engine; engine = null; if (current != null) current.abort();
            store.recoverInterrupted(); App.running = false;
            if (!completed && !failed && isStopped()) state("stopped", "Android עצר את העדכון. אפשר להפעיל אותו שוב", 0, false);
            ownsLock = false; App.SYNC_LOCK.unlock();
            if (!manual) { NotificationManager n = ctx.getSystemService(NotificationManager.class); if (n != null) n.cancel(NOTIFICATION_ID); }
        }
    }
    @Override public void onStopped() { if (ownsLock) NetClient.cancelActive(); DownloadEngine current = engine; if (current != null) current.abort(); super.onStopped(); }
    private void state(String phase, String message, int progress, boolean running) {
        try {
            JSONObject s = new JSONObject().put("running", running).put("phase", phase).put("message", message)
                    .put("progress", progress).put("done", done).put("total", total)
                    .put("lastSync", Long.parseLong(store.readState("lastSync", "0")));
            store.state("sync", s.toString());
            if (manual && running) {
                NotificationManager n = ctx.getSystemService(NotificationManager.class);
                if (n != null) { try { n.notify(NOTIFICATION_ID, notification(message, progress)); } catch (SecurityException ignored) {} }
            }
        } catch (Exception ignored) { /* The next snapshot/notification can recover. */ }
    }
    private Notification notification(String message, int progress) {
        PendingIntent open = PendingIntent.getActivity(ctx, 0, new Intent(ctx, MainActivity.class), PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(ctx, App.CHANNEL).setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(ctx.getString(R.string.app_name)).setContentText(message).setContentIntent(open)
                .setOngoing(true).setOnlyAlertOnce(true).setProgress(100, progress, progress == 0)
                .addAction(new Notification.Action.Builder(null, "עצירה", androidx.work.WorkManager.getInstance(ctx).createCancelPendingIntent(getId())).build())
                .setCategory(Notification.CATEGORY_PROGRESS).build();
    }
    private ForegroundInfo foreground(String message, int progress) {
        return android.os.Build.VERSION.SDK_INT >= 29
                ? new ForegroundInfo(NOTIFICATION_ID, notification(message, progress), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                : new ForegroundInfo(NOTIFICATION_ID, notification(message, progress));
    }
    static String friendly(Exception e) {
        if (e instanceof javax.net.ssl.SSLException) return "החיבור המאובטח לא עובד. כדאי לבדוק את הרשת ואת תעודות האבטחה במכשיר";
        if (e instanceof java.net.UnknownHostException) return "אין חיבור למקור. כדאי לבדוק שהאינטרנט עובד";
        if (e instanceof java.net.SocketTimeoutException) return "המקור לא ענה בזמן. אפשר לנסות שוב";
        if (e instanceof SecurityException) return "אין גישה לתיקייה. צריך לבחור אותה שוב בהגדרות";
        String text = e.getMessage();
        if (text != null && text.matches("(?s).*[\\u0590-\\u05ff].*") && text.length() < 400) return text;
        return "הפעולה לא הצליחה. כדאי לבדוק את החיבור לאינטרנט ואת הגישה והמקום הפנוי בתיקיית השמירה";
    }
    private static void validateAudio(File file) throws java.io.IOException {
        android.media.MediaExtractor extractor = new android.media.MediaExtractor();
        try {
            extractor.setDataSource(file.getAbsolutePath());
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                android.media.MediaFormat format = extractor.getTrackFormat(i);
                String mime = format.getString(android.media.MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    extractor.selectTrack(i);
                    if (extractor.readSampleData(java.nio.ByteBuffer.allocate(256 * 1024), 0) > 0) return;
                    extractor.unselectTrack(i);
                }
            }
            throw new java.io.IOException("הקובץ שהתקבל לא מכיל שמע שאפשר לנגן");
        } finally { extractor.release(); }
    }
}
