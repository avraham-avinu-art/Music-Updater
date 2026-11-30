package com.musicupdater.app;

import android.content.Context;
import org.json.JSONObject;
import java.io.File;
import java.time.LocalTime;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** One update pipeline shared by immediate foreground actions and scheduled work. */
public final class SyncSession {
    public enum Outcome { SUCCESS, RETRY, FAILURE }
    public interface Progress { void update(String message, int progress); }
    private final Context ctx;
    private final Store store;
    private final String mode, songId;
    private final BooleanSupplier externalCancelled;
    private final Progress observer;
    private final long generation;
    private final Object lifecycle = new Object();
    private long deadline, nextConditionsCheck;
    private volatile DownloadEngine engine;
    private volatile boolean ownsLock, aborted;
    private volatile String conditionReason = "";
    private AppSettings settings;
    private int done, total;

    public SyncSession(Context context, String mode, String songId,
                       BooleanSupplier externalCancelled, Progress observer) {
        ctx = context.getApplicationContext(); store = Store.get(ctx);
        this.mode = mode == null ? "auto" : mode;
        this.songId = songId == null ? "" : songId;
        this.externalCancelled = externalCancelled;
        this.observer = observer;
        generation = App.CANCEL_GENERATION.get();
    }
    private boolean cancelled() {
        if (aborted || externalCancelled.getAsBoolean() || Thread.currentThread().isInterrupted()
                || generation != App.CANCEL_GENERATION.get() || System.currentTimeMillis() > deadline) return true;
        // Catalog fetches, file hashing and indexing use the same cancellation
        // boundary. A changed user condition stops them with its actual reason.
        long now = android.os.SystemClock.elapsedRealtime();
        if (settings != null && now >= nextConditionsCheck) {
            nextConditionsCheck = now + 750;
            conditionReason = UpdateConditions.blockedReason(ctx, settings, "index".equals(mode));
        }
        return !conditionReason.isEmpty();
    }
    private void check() throws InterruptedException {
        if (cancelled()) throw new InterruptedException("העדכון נעצר");
    }
    public void abort() {
        synchronized (lifecycle) {
            aborted = true;
            // Keep the ownership check atomic with releasing SYNC_LOCK. An old
            // service's late cleanup must never cancel a newer HTTPS session.
            if (ownsLock) NetClient.cancelActive();
            DownloadEngine active = engine;
            if (active != null) active.abort();
        }
    }
    public Outcome run() {
        boolean scheduled = "auto".equals(mode);
        synchronized (App.SETTINGS_LOCK) {
            // A late task from a stopped service must not take the lock or
            // overwrite state belonging to a newly accepted request.
            if (aborted || externalCancelled.getAsBoolean() || Thread.currentThread().isInterrupted()
                    || generation != App.CANCEL_GENERATION.get()) return Outcome.SUCCESS;
            settings = AppSettings.load(ctx);
            if (scheduled && (!settings.autoEnabled || !CoreRules.inWindow(LocalTime.now(), settings.windowStart, settings.windowEnd))) return Outcome.SUCCESS;
            // A reserved manual request has priority until its service acquires
            // the session lock; it must not silently lose a dispatch race.
            if (scheduled && ManualUpdateService.isRequested()) return Outcome.RETRY;
            if (!App.SYNC_LOCK.tryLock()) return Outcome.RETRY;
            ownsLock = true;
            deadline = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(8);
            App.running = true;
        }
        boolean quota = false, failed = false, completed = false;
        int added = 0, duplicates = 0, errors = 0, sourceErrors = 0;
        try {
            store.state("lastAttempt", Long.toString(System.currentTimeMillis()));
            state("starting", "מתחיל את העדכון", 0, true);
            check();
            store.recoverInterrupted();
            DownloadEngine.cleanInterrupted(ctx);
            Storage storage = new Storage(ctx, store, settings); storage.cleanPending();
            if (mode.equals("index")) {
                state("indexing", "בודק אילו שירים כבר נמצאים בתיקייה", 0, true);
                Storage.IndexResult result = storage.index(this::cancelled, message -> state("indexing", message, 0, true));
                state("done", "הסריקה הסתיימה. נמצאו " + result.checked + " קובצי שמע" + (result.failed > 0 ? ". " + result.failed + " קבצים לא נפתחו לבדיקה" : "") + (result.incomplete ? ". יש עוד תיקיות שלא נסרקו. אפשר לבחור תיקייה קטנה יותר" : ""), 100, false);
                completed = true; return Outcome.SUCCESS;
            }
            if (store.todayBytes() >= settings.limitBytes()) {
                state("quota", "המכסה היומית נגמרה. אפשר להמשיך מחר או להגדיל אותה בהגדרות", 0, false);
                completed = true; return Outcome.SUCCESS;
            }
            NetClient.setBudget(new NetClient.Budget() {
                private Store.Reservation reservation;
                @Override public int reserve(int requested) { reservation = store.reserve(requested, settings.limitBytes()); return reservation.amount; }
                @Override public void refund(int unused) { store.refund(reservation, unused); }
            });
            // A selected song already has a known catalog identity and URL.
            // Its download must not wait for unrelated catalog providers.
            if (!"download".equals(mode)) {
                state("catalog", "בודק מה חדש במקורות שבחרת", 0, true);
                SourceRepository.Result catalog = new SourceRepository(ctx, settings, this::cancelled).load();
                synchronized (store) {
                    // A previous folder's response must not reactivate its rows
                    // after settings changed and invalidated that catalog.
                    check();
                    store.mergeCatalog(catalog.songs, catalog.statuses);
                    store.state("sources", catalog.statuses.toString());
                }
                int usable = 0, enabled = 0;
                for (int i = 0; i < catalog.statuses.length(); i++) {
                    String status = catalog.statuses.getJSONObject(i).optString("status");
                    if (!"disabled".equals(status)) enabled++;
                    if ("ok".equals(status) || "partial".equals(status)) usable++;
                    if ("error".equals(status) || "partial".equals(status)) sourceErrors++;
                }
                if (store.todayBytes() >= settings.limitBytes()) {
                    state("quota", "המכסה היומית נגמרה בזמן בדיקת המקורות. השירים שכבר נמצאו נשמרו ברשימה", 0, false);
                    completed = true; return Outcome.SUCCESS;
                }
                if (enabled == 0) throw new java.io.IOException("צריך לבחור לפחות מקור אחד במסך המקורות");
                if (usable == 0) throw new java.io.IOException("לא הצלחנו לקרוא את המקורות שבחרת. פירוט השגיאות מופיע במסך המקורות");
                store.state("lastRefresh", Long.toString(System.currentTimeMillis()));
                if ("refresh".equals(mode)) {
                    state(sourceErrors > 0 ? "partial" : "done", "הרשימה עודכנה: " + catalog.songs.size() + " שירים"
                            + (sourceErrors > 0 ? ". חלק מהמקורות לא נבדקו במלואם. פרטים במסך המקורות" : ""), 100, false);
                    completed = true; return Outcome.SUCCESS;
                }
            }
            storage.root();
            state("indexing", "בודק את התיקייה כדי למנוע הורדות כפולות", 0, true);
            Storage.IndexResult index = storage.index(this::cancelled, message -> state("indexing", message, 0, true));
            check();
            if (index.incomplete) throw new java.io.IOException("יש יותר מדי קבצים בתיקייה לסריקה אחת. כדאי לבחור תיקייה קטנה יותר");
            if (index.failed > 0) store.state("indexWarning", "לא היה אפשר לבדוק " + index.failed + " קבצים קיימים");
            else store.state("indexWarning", "");
            String requestedId = songId;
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
                } catch (DownloadEngine.ConditionsException e) {
                    store.status(song.id, "new", ""); throw e;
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
            if (sourceErrors > 0) summary += ". חלק מהמקורות לא נבדקו במלואם. פרטים במסך המקורות";
            state(quota ? "quota" : errors > 0 || sourceErrors > 0 ? "partial" : "done", summary, 100, false);
            completed = true; return Outcome.SUCCESS;
        } catch (DownloadEngine.ConditionsException e) {
            state("waiting", e.getMessage(), 0, false); completed = true; return Outcome.RETRY;
        } catch (DownloadEngine.WindowException e) {
            state("waiting", e.getMessage(), 0, false); completed = true; return Outcome.SUCCESS;
        } catch (InterruptedException e) {
            if (!conditionReason.isEmpty()) {
                state("waiting", conditionReason, 0, false); completed = true; return Outcome.RETRY;
            }
            if (System.currentTimeMillis() > deadline && generation == App.CANCEL_GENERATION.get() && !externalCancelled.getAsBoolean()) {
                state("waiting", scheduled ? "העדכון ימשיך בפעם הבאה" : "העדכון נעצר אחרי כמה דקות. אפשר ללחוץ על עדכון עכשיו כדי להמשיך", 0, false);
                return Outcome.RETRY;
            }
            state("stopped", "העדכון נעצר. שירים שכבר נשמרו נשארו בתיקייה", 0, false); return Outcome.SUCCESS;
        } catch (Exception e) {
            failed = true;
            if (cancelled()) {
                if (!conditionReason.isEmpty()) {
                    state("waiting", conditionReason, 0, false); completed = true; return Outcome.RETRY;
                }
                if (System.currentTimeMillis() > deadline && generation == App.CANCEL_GENERATION.get() && !externalCancelled.getAsBoolean()) {
                    state("waiting", scheduled ? "הבדיקה תמשיך בעדכון הבא" : "הבדיקה נעצרה אחרי כמה דקות. אפשר ללחוץ על עדכון עכשיו כדי להמשיך", 0, false);
                    return Outcome.RETRY;
                }
                state("stopped", "העדכון נעצר", 0, false); return Outcome.SUCCESS;
            }
            state("error", friendly(e), 0, false);
            return Outcome.FAILURE;
        } finally {
            try {
                NetClient.setBudget(null);
                DownloadEngine current = engine; engine = null; if (current != null) current.abort();
                store.recoverInterrupted();
                if (!completed && !failed && externalCancelled.getAsBoolean()) state("stopped", "העדכון נעצר. אפשר להפעיל אותו שוב", 0, false);
            } finally {
                synchronized (lifecycle) {
                    App.running = false; ownsLock = false; App.SYNC_LOCK.unlock();
                }
            }
        }
    }
    private void state(String phase, String message, int progress, boolean running) {
        writeState(ctx, phase, message, progress, running, done, total);
        if (running && observer != null) {
            try { observer.update(message, progress); }
            catch (RuntimeException notificationUnavailable) {
                android.util.Log.w("MusicUpdater", "Progress notification unavailable", notificationUnavailable);
            }
        }
    }
    static void writeState(Context context, String phase, String message, int progress,
                           boolean running, int done, int total) {
        Store store = Store.get(context);
        try {
            JSONObject value = new JSONObject().put("running", running).put("phase", phase)
                    .put("message", message).put("progress", progress).put("done", done).put("total", total)
                    .put("lastSync", Long.parseLong(store.readState("lastSync", "0")))
                    .put("lastAttempt", Long.parseLong(store.readState("lastAttempt", "0")));
            store.state("sync", value.toString());
        } catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
    }
    public static void startupError(Context context, String message) {
        writeState(context, "error", message, 0, false, 0, 0);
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
