package com.musicupdater.app;

import android.content.Context;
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
    public static final class ConditionsException extends IOException { public ConditionsException(String message) { super(message); } }
    public static final class QuotaException extends IOException { public QuotaException(String message) { super(message); } }
    public static final class WindowException extends IOException { public WindowException() { super("שעות העדכון הסתיימו. ההורדה תמשיך בזמן העדכון הבא"); } }
    private final Context ctx; private final Store store; private final AppSettings settings;
    private final BooleanSupplier cancelled; private final boolean scheduled;
    private volatile HttpURLConnection active;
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
    private void check() throws Exception {
        if (cancelled.getAsBoolean()) throw new InterruptedException("ההורדה נעצרה");
        if (scheduled && !CoreRules.inWindow(LocalTime.now(), settings.windowStart, settings.windowEnd)) throw new WindowException();
        String blocked = UpdateConditions.blockedReason(ctx, settings, false);
        if (!blocked.isEmpty()) throw new ConditionsException(blocked);
    }
    public File download(Song song, Progress progress) throws Exception {
        check(); File dir = new File(ctx.getCacheDir(), "staging");
        if (!dir.exists() && !dir.mkdirs()) throw new IOException("אי אפשר ליצור קובץ זמני במכשיר");
        File file = File.createTempFile("download-", ".part", dir); boolean completed = false;
        try {
            HttpURLConnection connection = NetClient.open(song.url, Collections.emptyMap(), cancelled); active = connection;
            int code = connection.getResponseCode();
            if (code < 200 || code >= 300) {
                if (code == 401 || code == 403) throw new IOException("המקור לא מאפשר להוריד את הקובץ. כדאי לבדוק שהקישור פתוח להורדה");
                if (code == 429) throw new IOException("המקור מגביל כרגע את ההורדות. ננסה שוב בעדכון הבא");
                throw new IOException("המקור החזיר שגיאה " + code);
            }
            String type = connection.getContentType();
            if (type != null && (type.toLowerCase(Locale.ROOT).contains("text/html") || type.toLowerCase(Locale.ROOT).contains("json")))
                throw new IOException("הקישור פתח עמוד כניסה או הודעה במקום קובץ שמע");
            long length = connection.getContentLengthLong();
            long expected = length > 0 ? length : song.size;
            if (expected > CoreRules.remaining(settings.limitBytes(), store.todayBytes())) throw new QuotaException("לא נשאר מספיק נפח במכסה היומית להורדת הקובץ");
            final long maximum = 1024L * 1024 * 1024;
            if (expected > maximum) throw new IOException("הקובץ גדול מ־1 GB. אפשר להוריד קובצי שמע קטנים יותר");
            long free = dir.getUsableSpace();
            if (free < (expected > 0 ? expected : 16 * 1024 * 1024L) + 32 * 1024 * 1024L) throw new IOException("אין מספיק מקום פנוי להורדה. צריך לפנות מקום במכשיר");
            long received = 0, lastProgress = 0;
            try (InputStream in = connection.getInputStream(); FileOutputStream out = new FileOutputStream(file)) {
                byte[] buffer = new byte[65536];
                while (true) {
                    check();
                    int request = buffer.length;
                    if (length >= 0) {
                        if (received == length) break;
                        request = (int)Math.min(request, length - received);
                    }
                    Store.Reservation reservation = store.reserve(request, settings.limitBytes());
                    if (reservation.amount == 0) throw new QuotaException("המכסה היומית נגמרה. אפשר להמשיך מחר או להגדיל אותה בהגדרות");
                    int n = in.read(buffer, 0, reservation.amount);
                    if (n < 0) { store.refund(reservation, reservation.amount); break; }
                    store.refund(reservation, reservation.amount - n);
                    received += n;
                    if (received > maximum) throw new IOException("הקובץ גדול מדי להורדה");
                    out.write(buffer, 0, n);
                    if (System.currentTimeMillis() - lastProgress > 650) {
                        progress.update(received, expected); lastProgress = System.currentTimeMillis();
                        if (dir.getUsableSpace() < 16 * 1024 * 1024L) throw new IOException("המקום הפנוי במכשיר עומד להיגמר");
                    }
                }
                out.getFD().sync();
            }
            if (received == 0 || (length >= 0 && length != received)) throw new IOException("החיבור נקטע והקובץ לא ירד עד הסוף");
            if (song.size > 0 && song.source.equals("drive") && song.size != received) throw new IOException("הקובץ ב־Drive השתנה בזמן ההורדה. צריך לרענן את הרשימה ולנסות שוב");
            progress.update(received, expected); completed = true; return file;
        } finally { HttpURLConnection connection = active; active = null; if (connection != null) connection.disconnect(); if (!completed) file.delete(); }
    }
}
