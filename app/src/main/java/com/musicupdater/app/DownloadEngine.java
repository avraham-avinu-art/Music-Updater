package com.musicupdater.app;

import android.content.Context;
import android.net.Uri;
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
    public static final class WindowException extends DownloadFailurePolicy.ControlException { public WindowException() { super(AppText.download_engine_download_engine); } }
    private final Context ctx; private final Store store; private final AppSettings settings;
    static final class PausedTransferException extends DownloadFailurePolicy.ControlException {
        PausedTransferException() { super(AppText.download_engine_paused_transfer_exception); }
    }
    static final class SizeBlockedException extends DownloadFailurePolicy.ControlException {
        final long size; final boolean exact;
        SizeBlockedException(long size, boolean exact) { super(AppText.download_engine_size_blocked_exception); this.size = size; this.exact = exact; }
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
        if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean()) throw new InterruptedException(AppText.download_engine_check);
        if (scheduled && !settings.automaticAllowed(java.time.LocalDateTime.now())) throw new WindowException();
        long now = SystemClock.elapsedRealtime();
        if (forceEnvironment || lastEnvironmentCheck < 0 || now - lastEnvironmentCheck >= 750) {
            String blocked = UpdateConditions.blockedReason(ctx, settings, false);
            if (!blocked.isEmpty()) throw new ConditionsException(blocked);
            lastEnvironmentCheck = now;
        }
    }
    public File download(Song song, Progress progress) throws Exception { return download(song, progress, true, ""); }
    File download(Song song, Progress progress, boolean enforceSize, String transfer) throws Exception {
        return download(song,progress,enforceSize,transfer,null);
    }
    File download(Song song, Progress progress, boolean enforceSize, String transfer, File destinationDirectory) throws Exception {
        check(true);
        if (enforceSize && settings.sizeBlocked(song)) throw new SizeBlockedException(Math.max(song.catalogSize(), song.sizeLowerBound), song.size > 0);
        boolean direct=destinationDirectory!=null;
        File dir = direct?destinationDirectory:new File(ctx.getCacheDir(), "staging");
        if (!dir.exists() && (direct||!dir.mkdirs())) throw new UserMessage.Io(AppText.download_engine_check_2);
        File file = File.createTempFile(direct?".mu-":"download-", ".part", dir); boolean completed = false;
        String pendingUri=direct?Uri.fromFile(file).toString():"";
        long pauseSerial = UpdatePause.serial();
        try {
            if(direct)store.pending(pendingUri,song.id,settings.treeUri,Math.max(0,song.size));
            HttpURLConnection connection = NetClient.open(SourceRepository.transferAddress(song), Collections.emptyMap(), cancelled); active = connection;
            int code = NetClient.responseCode(connection);
            if (code < 200 || code >= 300) {
                if (code == 401 || code == 403) throw new NetClient.HttpFailure(code, AppText.download_engine_check_3);
                if (code == 429) throw new NetClient.HttpFailure(code, AppText.download_engine_check_4);
                throw new NetClient.HttpFailure(code, AppText.format(AppText.download_http_failure, code));
            }
            NetClient.Budget transferBudget = new NetClient.Budget() {
                private Store.Reservation reservation;
                @Override public int reserve(int requested) {
                    reservation = transfer.isEmpty() ? store.reserveDownload(requested, settings)
                            : store.reserve(requested, settings, NetworkUsage.TRANSFER, transfer);
                    return reservation.amount;
                }
                @Override public void refund(int unused) { store.refund(reservation, unused); }
            };
            String type = connection.getContentType();
            if (type != null && type.trim().toLowerCase(Locale.ROOT).startsWith("video/"))
                throw new UserMessage.Technical("media_type", AppText.download_engine_check_6);
            if (!song.driveId.isEmpty() && type != null && type.toLowerCase(Locale.ROOT).contains("text/html")) {
                try (TransferReader body = new TransferReader(NetClient.responseBody(connection), transferBudget,
                        connection.getContentLengthLong(), AppText.download_engine_check_11, 4096)) {
                    byte[] prefix = new byte[8192];
                    int size = 0;
                    while (size < prefix.length) {
                        int read = body.read(prefix, size, prefix.length - size);
                        if (read < 0) break;
                        size += read;
                    }
                    String page = new String(prefix, 0, size, java.nio.charset.StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
                    if (page.contains("quota exceeded") || page.contains("too many users have viewed or downloaded"))
                        throw new UserMessage.Technical("drive_quota", AppText.drive_quota_later);
                }
            }
            if (type != null && (type.toLowerCase(Locale.ROOT).contains("text/html") || type.toLowerCase(Locale.ROOT).contains("json")))
                throw new UserMessage.Technical("media_type", AppText.download_engine_check_7);
            long length = connection.getContentLengthLong();
            long expected = length > 0 ? length : song.size;
            if (enforceSize && expected > settings.maxFileBytes()) throw new SizeBlockedException(expected, length > 0 || song.size > 0);
            if (expected > store.remainingBytes(settings)) throw new QuotaException(AppText.download_engine_check_8);
            final long maximum = 1024L * 1024 * 1024;
            if (expected > maximum) throw new UserMessage.Technical("file_size", AppText.download_engine_check_9);
            long free = dir.getUsableSpace();
            if (free < (expected > 0 ? expected : 16 * 1024 * 1024L) + 32 * 1024 * 1024L) throw new UserMessage.Io(AppText.download_engine_check_10);
            final long saveLimit = store.remainingDownloadBytes(settings, java.time.LocalDate.now());
            long received = 0, lastProgress = 0;
            check(true); // Headers may have taken time: recheck before the first body byte.
            try (InputStream in = NetClient.responseBody(connection);
                 TransferReader reader = new TransferReader(in, transferBudget, length,
                         AppText.download_engine_check_11, 262144);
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
                    if (received > saveLimit) throw new QuotaException(AppText.download_engine_check_12);
                    if (enforceSize && received > settings.maxFileBytes()) throw new SizeBlockedException(received, length > 0);
                    if (received > maximum) throw new UserMessage.Technical("file_size", AppText.download_engine_check_13);
                    out.write(buffer, 0, n);
                    if (SystemClock.elapsedRealtime() - lastProgress > 1000) {
                        progress.update(received, expected); lastProgress = SystemClock.elapsedRealtime();
                        if (dir.getUsableSpace() < 16 * 1024 * 1024L) throw new UserMessage.Io(AppText.download_engine_check_14);
                    }
                }
                out.getFD().sync();
            } catch (TransferReader.QuotaExceededException exhausted) {
                throw new QuotaException(exhausted.getMessage());
            }
            if (length >= 0 && length != received)
                throw new DownloadFailurePolicy.NetworkException(AppText.download_engine_quota_exception, new java.io.EOFException("Response ended before Content-Length"));
            if (received == 0) throw new UserMessage.Technical("empty_audio", AppText.download_engine_quota_exception_2);
            if (song.size > 0 && song.source.equals("drive") && song.size != received)
                throw new UserMessage.Technical("changed_source", AppText.download_engine_quota_exception_3);
            progress.update(received, expected); completed = true; return file;
        } catch (java.io.IOException interruptedTransfer) {
            if (!(interruptedTransfer instanceof DownloadFailurePolicy.ControlException) && pauseSerial != UpdatePause.serial() && !cancelled.getAsBoolean())
                throw new PausedTransferException();
            throw interruptedTransfer;
        } finally { HttpURLConnection connection = active; active = null; if (connection != null) {connection.disconnect();NetClient.releaseTracked(connection);} if (!completed) discardStagedFile(store,file); }
    }
    // A failed or duplicate transfer must not leave a partial audio file in the
    // user directory. Retain the durable pending entry if deletion fails.
    static void discardStagedFile(Store store,File file) {
        if(file==null)return;
        try {
            if((!file.exists()||file.delete())&&file.getName().startsWith(".mu-"))
                store.removePending(Uri.fromFile(file).toString());
        }catch(RuntimeException failure){android.util.Log.w("MusicUpdater","Staging cleanup deferred",failure);}
    }
}
