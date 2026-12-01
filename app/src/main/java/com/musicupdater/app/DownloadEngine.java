package com.musicupdater.app;

import android.content.Context;
import android.os.SystemClock;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.time.LocalTime;
import java.util.Collections;
import java.util.Locale;
import java.util.function.BooleanSupplier;

public final class DownloadEngine {
    public interface Progress { void update(long received, long total); }
    public static final class ConditionsException extends DownloadFailurePolicy.ControlException { public ConditionsException(String message) { super(message); } }
    public static final class QuotaException extends DownloadFailurePolicy.ControlException { public QuotaException(String message) { super(message); } }
    public static final class WindowException extends DownloadFailurePolicy.ControlException { public WindowException() { super("שעות העדכון הסתיימו. ההורדה תמשיך בזמן העדכון הבא"); } }
    private final Context ctx; private final Store store; private final AppSettings settings;
    static final class PausedTransferException extends DownloadFailurePolicy.ControlException {
        PausedTransferException() { super("ההורדה הושהתה"); }
    }
    static final class SizeBlockedException extends DownloadFailurePolicy.ControlException {
        final long size; final boolean exact;
        SizeBlockedException(long size, boolean exact) { super("גודל הקובץ חורג ממגבלת הסינון"); this.size = size; this.exact = exact; }
    }
    private final BooleanSupplier cancelled; private final boolean scheduled;
    private volatile HttpURLConnection active;
    private long lastEnvironmentCheck = -1;
    public DownloadEngine(Context ctx, Store store, AppSettings settings, BooleanSupplier cancelled, boolean scheduled) {
        this.ctx = ctx; this.store = store; this.settings = settings; this.cancelled = cancelled; this.scheduled = scheduled;
    }
    public void abort() { HttpURLConnection c = active; if (c != null) c.disconnect(); }
    /** Called only while SYNC_LOCK is held, before a new transfer can exist. */
    static void cleanInterrupted(Context context) {
        File directory = new File(context.getCacheDir(), "staging");
        File[] files = directory.listFiles();
        if (files == null) return;
        for (File file : files) {
            String name = file.getName();
            if (file.isFile() && name.startsWith("download-") && name.endsWith(".part") && !file.delete())
                android.util.Log.w("MusicUpdater", "Could not remove an interrupted temporary download");
        }
    }
    private void check(boolean forceEnvironment) throws Exception {
        UpdatePause.await(cancelled);
        if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean()) throw new InterruptedException("ההורדה נעצרה");
        if (scheduled && !settings.automaticAllowed(java.time.LocalDateTime.now())) throw new WindowException();
        long now = SystemClock.elapsedRealtime();
        if (forceEnvironment || lastEnvironmentCheck < 0 || now - lastEnvironmentCheck >= 750) {
            String blocked = UpdateConditions.blockedReason(ctx, settings, false);
            if (!blocked.isEmpty()) throw new ConditionsException(blocked);
            lastEnvironmentCheck = now;
        }
    }
    public File download(Song song, Progress progress) throws Exception { return download(song, progress, true); }
    public File download(Song song, Progress progress, boolean enforceSize) throws Exception {
        check(true);
        if (enforceSize && settings.sizeBlocked(song)) throw new SizeBlockedException(Math.max(song.size, song.sizeLowerBound), song.size > 0); File dir = new File(ctx.getCacheDir(), "staging");
        if (!dir.exists() && !dir.mkdirs()) throw new IOException("אי אפשר ליצור קובץ זמני במכשיר");
        File file = File.createTempFile("download-", ".part", dir); boolean completed = false;
        long pauseSerial = UpdatePause.serial();
        try {
            HttpURLConnection connection = NetClient.open(song.url, Collections.emptyMap(), cancelled); active = connection;
            int code = NetClient.responseCode(connection);
            if (code < 200 || code >= 300) {
                if (code == 401 || code == 403) throw new NetClient.HttpFailure(code, "המקור לא מאפשר להוריד את הקובץ. כדאי לבדוק שהקישור פתוח להורדה");
                if (code == 429) throw new NetClient.HttpFailure(code, "המקור מגביל כרגע את ההורדות. ננסה שוב בעדכון הבא");
                throw new NetClient.HttpFailure(code, "המקור החזיר שגיאה " + code);
            }
            String type = connection.getContentType();
            if (type != null && type.trim().toLowerCase(Locale.ROOT).startsWith("video/"))
                throw new DownloadFailurePolicy.TechnicalException("media_type", "הקישור מחזיר וידאו. האפליקציה מורידה קובצי שמע בלבד");
            if (type != null && (type.toLowerCase(Locale.ROOT).contains("text/html") || type.toLowerCase(Locale.ROOT).contains("json")))
                throw new DownloadFailurePolicy.TechnicalException("media_type", "הקישור פתח עמוד כניסה או הודעה במקום קובץ שמע");
            long length = connection.getContentLengthLong();
            long expected = length > 0 ? length : song.size;
            if (enforceSize && expected > settings.maxFileBytes()) throw new SizeBlockedException(expected, length > 0 || song.size > 0);
            if (expected > store.remainingBytes(settings)) throw new QuotaException("לא נשאר מספיק נפח במכסת העדכון להורדת הקובץ");
            final long maximum = 1024L * 1024 * 1024;
            if (expected > maximum) throw new DownloadFailurePolicy.TechnicalException("file_size", "הקובץ גדול מ־1 GB. אפשר להוריד קובצי שמע קטנים יותר");
            long free = dir.getUsableSpace();
            if (free < (expected > 0 ? expected : 16 * 1024 * 1024L) + 32 * 1024 * 1024L) throw new IOException("אין מספיק מקום פנוי להורדה. צריך לפנות מקום במכשיר");
            final long saveLimit = store.remainingDownloadBytes(settings, java.time.LocalDate.now());
            long received = 0, lastProgress = 0;
            check(true); // Headers may have taken time: recheck before the first body byte.
            NetClient.Budget transferBudget = new NetClient.Budget() {
                private Store.Reservation reservation;
                @Override public int reserve(int requested) { reservation = store.reserveDownload(requested, settings); return reservation.amount; }
                @Override public void refund(int unused) { store.refund(reservation, unused); }
            };
            try (InputStream in = NetClient.responseBody(connection);
                 TransferReader reader = new TransferReader(in, transferBudget, length,
                         "מכסת השימוש הכללית נוצלה. אפשר להמתין לחידושה", 262144);
                 FileOutputStream out = new FileOutputStream(file)) {
                byte[] buffer = new byte[TransferReader.BLOCK_BYTES];
                while (true) {
                    check(false);
                    int request = (int)Math.min(buffer.length, maximum - received + 1);
                    if (enforceSize && settings.maxFileMb > 0) request = (int)Math.min(request, settings.maxFileBytes() - received + 1);
                    if (saveLimit != Long.MAX_VALUE) request = (int)Math.min(request, saveLimit - received + 1);
                    int n = reader.read(buffer, request);
                    if (n < 0) break;
                    received += n;
                    if (received > saveLimit) throw new QuotaException("לא נשאר מספיק נפח במכסת ההורדות לשמירת הקובץ");
                    if (enforceSize && received > settings.maxFileBytes()) throw new SizeBlockedException(received, length > 0);
                    if (received > maximum) throw new DownloadFailurePolicy.TechnicalException("file_size", "הקובץ גדול מדי להורדה");
                    out.write(buffer, 0, n);
                    if (SystemClock.elapsedRealtime() - lastProgress > 1000) {
                        progress.update(received, expected); lastProgress = SystemClock.elapsedRealtime();
                        if (dir.getUsableSpace() < 16 * 1024 * 1024L) throw new IOException("המקום הפנוי במכשיר עומד להיגמר");
                    }
                }
                out.getFD().sync();
            } catch (TransferReader.QuotaExceededException exhausted) {
                throw new QuotaException(exhausted.getMessage());
            }
            if (length >= 0 && length != received)
                throw new DownloadFailurePolicy.NetworkException("החיבור נקטע והקובץ לא ירד עד הסוף", new java.io.EOFException("Response ended before Content-Length"));
            if (received == 0) throw new DownloadFailurePolicy.TechnicalException("empty_audio", "המקור החזיר קובץ ריק בלי שמע");
            if (song.size > 0 && song.source.equals("drive") && song.size != received)
                throw new DownloadFailurePolicy.TechnicalException("changed_source", "הקובץ ב־Drive השתנה בזמן ההורדה. צריך לרענן את הרשימה ולנסות שוב");
            progress.update(received, expected); completed = true; return file;
        } catch (java.io.IOException interruptedTransfer) {
            if (!(interruptedTransfer instanceof DownloadFailurePolicy.ControlException) && pauseSerial != UpdatePause.serial() && !cancelled.getAsBoolean())
                throw new PausedTransferException();
            throw interruptedTransfer;
        } finally { HttpURLConnection connection = active; active = null; if (connection != null) connection.disconnect(); if (!completed) file.delete(); }
    }
}
