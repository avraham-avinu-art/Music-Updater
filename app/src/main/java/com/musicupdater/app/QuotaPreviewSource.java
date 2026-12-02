package com.musicupdater.app;

import android.content.Context;
import android.media.MediaDataSource;
import java.io.*;
import java.net.HttpURLConnection;
import java.util.Collections;
import java.util.Locale;

/** Lazy seekable playback over HTTPS. The cache is private and removed on close. */
final class QuotaPreviewSource extends MediaDataSource {
    private static final long MAX = 1024L * 1024 * 1024;
    private final Context context; private final String url;
    private final File temp; private final RandomAccessFile cache;
    private volatile HttpURLConnection connection;
    private volatile boolean closed;
    private TransferReader reader; private InputStream input;
    private long expected = -1, buffered;
    private boolean ended, opened;
    private final byte[] scratch = new byte[TransferReader.BLOCK_BYTES];

    QuotaPreviewSource(Context context, String url) throws IOException {
        this.context = context.getApplicationContext(); this.url = NetClient.validatedUrl(url).toString();
        temp = File.createTempFile("preview-", ".audio", context.getCacheDir()); cache = new RandomAccessFile(temp, "rw");
    }
    private void open() throws IOException {
        if (closed) throw new IOException("Preview closed");
        if (opened) return;
        AppSettings settings = AppSettings.load(context);
        String blocked = UpdateConditions.blockedReason(context, settings, false);
        if (!blocked.isEmpty()) throw new IOException(blocked);
        connection = NetClient.openDetached(url, Collections.emptyMap(), () -> closed);
        if (closed) { connection.disconnect(); throw new IOException("Preview closed"); }
        int code = NetClient.responseCode(connection);
        if (code < 200 || code >= 300) throw new UserMessage.Io(AppText.quota_preview_source_open);
        String type = connection.getContentType();
        if (type != null && (type.toLowerCase(Locale.ROOT).contains("text/html") || type.toLowerCase(Locale.ROOT).contains("json") || type.toLowerCase(Locale.ROOT).startsWith("video/")))
            throw new UserMessage.Io(AppText.quota_preview_source_ioexception);
        expected = connection.getContentLengthLong();
        if (expected > MAX) throw new UserMessage.Io(AppText.quota_preview_source_ioexception_2);
        Store store = Store.get(context);
        input = NetClient.responseBody(connection);
        reader = new TransferReader(input, new NetClient.Budget() {
            Store.Reservation reservation;
            public int reserve(int count) {
                reservation = store.reserve(count, AppSettings.load(context), NetworkUsage.PREVIEW, "");
                return reservation.amount;
            }
            public void refund(int count) { store.refund(reservation, count); }
        }, expected, AppText.quota_preview_source_refund);
        opened = true;
    }
    @Override public synchronized long getSize() throws IOException { open(); return expected; }
    @Override public synchronized int readAt(long position, byte[] buffer, int offset, int size) throws IOException {
        if (position < 0 || size < 0 || offset < 0 || offset > buffer.length - size) throw new IOException("Invalid audio read");
        if (size == 0) return 0;
        open();
        if (position > MAX) return -1;
        long target = Math.min(MAX, position + (long)size);
        while (buffered < target && !ended && !closed) {
            int n = reader.read(scratch, (int)Math.min(scratch.length, target - buffered));
            if (n < 0) { ended = true; break; }
            cache.seek(buffered); cache.write(scratch, 0, n); buffered += n;
        }
        if (closed) throw new IOException("Preview closed");
        if (position >= buffered) return -1;
        int n = (int)Math.min(size, buffered - position);
        cache.seek(position); cache.readFully(buffer, offset, n); return n;
    }
    void abort() { closed = true; HttpURLConnection active = connection; if (active != null) active.disconnect(); }
    @Override public void close() {
        abort();
        synchronized (this) {
            if (reader != null) { reader.close(); reader = null; }
            if (input != null) { try { input.close(); } catch (IOException ignored) {} input = null; }
            try { cache.close(); } catch (IOException ignored) {}
            temp.delete();
        }
    }
}
