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
        ResumeCheckpoint.prune(new File(context.getCacheDir(),"download-resume"));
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
    static final class SerialFallback extends DownloadFailurePolicy.ControlException {
        SerialFallback(){super("Parallel transfer size could not be confirmed");}
    }
    File download(Song song, Progress progress, boolean enforceSize, String transfer, File destinationDirectory) throws Exception {
        return download(song,progress,enforceSize,transfer,destinationDirectory,null,0);
    }
    File download(Song song, Progress progress, boolean enforceSize, String transfer, File destinationDirectory,
                  java.util.function.LongConsumer admitted,long parallelExpected) throws Exception {
        check(true);
        if (enforceSize && settings.sizeBlocked(song)) throw new SizeBlockedException(Math.max(song.catalogSize(), song.sizeLowerBound), song.size > 0);
        String transferSource=DriveAccess.source(ctx,song);
        String address=DriveAccess.privateSource(transferSource)?DriveAccess.media(song.driveId):SourceRepository.publicTransfer(song,cancelled);
        boolean direct=destinationDirectory!=null;
        File dir = direct?destinationDirectory:new File(ctx.getCacheDir(), "staging");
        if (!dir.isDirectory() && (direct||(!dir.mkdirs()&&!dir.isDirectory()))) throw new UserMessage.Io(AppText.download_engine_check_2);
        File file = File.createTempFile(direct?".mu-":"download-", ".part", dir); boolean completed = false;
        String pendingUri=direct?Uri.fromFile(file).toString():"";
        long pauseSerial = UpdatePause.serial();
        ResumeCheckpoint checkpoint=new ResumeCheckpoint(new File(ctx.getCacheDir(),"download-resume"),
                new org.json.JSONArray().put(song.source).put(song.id).put(song.url).put(song.driveId)
                        .put(song.resourceKey).put(song.revision).put(song.md5).put(song.observedMd5).put(address).toString()+SiteAccount.profile(ctx,song.source)+(DriveAccess.privateSource(transferSource)?SourceRepository.shortHash(transferSource+DriveAccess.account(ctx,transferSource)):""));
        ResumePolicy.Validator validator=null;
        java.security.MessageDigest prefixDigest=null;
        long received=0,written=0;
        try {
            if(direct)store.pending(pendingUri,song.id,settings.treeUri,Math.max(0,song.size));
            ResumeCheckpoint.Record prior=checkpoint.inspect();
            if(prior!=null){
                if(dir.getUsableSpace()<prior.count+32L*1024*1024)prior=null;
                else try{
                    prefixDigest=ResumePolicy.digest();
                    checkpoint.restore(prior,file,prefixDigest,cancelled);
                    received=written=prior.count;
                }catch(IOException invalid){
                    // Never append to an unverified or corrupted prefix.
                    check(true);checkpoint.discard();prior=null;prefixDigest=null;
                    received=written=0;
                }
            }
            java.util.Map<String,String> headers=new java.util.HashMap<>(DriveAccess.headers(ctx,transferSource,address,song.resourceKey));
            if(prior!=null){
                headers.put("Range","bytes="+prior.count+"-");
                headers.put("If-Range",prior.validator.tag);
            }
            HttpURLConnection connection=NetClient.open(address,headers,cancelled);active=connection;
            int code=NetClient.responseCode(connection);
            boolean resumed=prior!=null&&prior.validator.accepts(prior.count,code,connection.getURL().toExternalForm(),
                    connection.getHeaderField("ETag"),connection.getHeaderField("Content-Encoding"),
                    connection.getHeaderField("Content-Range"),connection.getContentLengthLong());
            if(!resumed){
                received=written=0;prefixDigest=null;
                if(prior!=null&&(code==200||code==206||code==416))checkpoint.discard();
                // 200 is a complete new representation. Invalid partial/416
                // gets exactly one ordinary GET, never a blind append.
                if(prior!=null&&(code==206||code==416)){
                    connection.disconnect();NetClient.releaseTracked(connection);active=null;
                    connection=NetClient.open(address,DriveAccess.headers(ctx,transferSource,address,song.resourceKey),cancelled);active=connection;
                    code=NetClient.responseCode(connection);
                }
                if(code==206||connection.getHeaderField("Content-Range")!=null&&code>=200&&code<300)
                    throw new UserMessage.Technical("incomplete_response",AppText.download_engine_quota_exception);
            }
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
            if (NetClient.driveMediaHost(connection.getURL()) && type != null && type.toLowerCase(Locale.ROOT).contains("text/html")) {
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
            if(type!=null && type.toLowerCase(Locale.ROOT).matches("(?:text/.*|application/(?:xhtml|xml|problem).*|image/.*)"))
                throw new UserMessage.Technical("media_type",AppText.download_engine_check_7);
            long length=connection.getContentLengthLong();
            if(length==0)throw new UserMessage.Technical("empty_audio",AppText.download_engine_quota_exception_2);
            long expected=resumed?prior.validator.total:length>0?length:song.size;
            if(parallelExpected>0&&(length<=0||expected!=parallelExpected))throw new SerialFallback();
            if(enforceSize&&expected>settings.maxFileBytes())throw new SizeBlockedException(expected,length>0||song.size>0);
            final long saveLimit=store.remainingDownloadBytes(settings,java.time.LocalDate.now());
            // The existing prefix consumed general quota in its original
            // attempt. Count only new network bytes, but enforce the entire
            // file against the successful-download quota and size policy.
            if(expected>saveLimit||(resumed?length:expected)>store.remainingGeneralBytes(settings))
                throw new QuotaException(AppText.download_engine_check_8);
            final long maximum=ResumePolicy.MAX_FILE;
            if(expected>maximum)throw new UserMessage.Technical("file_size",AppText.download_engine_check_9);
            long free=dir.getUsableSpace();
            if(free<(expected>0?expected-received:16*1024*1024L)+32*1024*1024L)
                throw new UserMessage.Io(AppText.download_engine_check_10);
            validator=resumed?prior.validator:ResumePolicy.fromFull(code,connection.getURL().toExternalForm(),
                    connection.getHeaderField("ETag"),connection.getHeaderField("Content-Encoding"),length);
            if(!resumed&&validator!=null)prefixDigest=ResumePolicy.digest();
            long initial=received,lastProgress=0,lastCheckpointAttempt=received;
            check(true); // Headers may have taken time: recheck before the first body byte.
            // The first request is accepted before its successor starts.
            if(admitted!=null&&length>0)admitted.accept(expected);
            try (InputStream in = NetClient.responseBody(connection);
                 TransferReader reader = new TransferReader(in, transferBudget, length,
                         AppText.download_engine_check_11, 262144);
                 FileOutputStream raw = new FileOutputStream(file,resumed);
                 java.io.BufferedOutputStream out = bufferedStage(raw)) {
                byte[] buffer = new byte[TransferReader.BLOCK_BYTES];
                while (true) {
                    check(false);
                    int request = (int)Math.min(buffer.length, maximum - received + 1);
                    if (enforceSize && settings.maxFileMb > 0) request = (int)Math.min(request, settings.maxFileBytes() - received + 1);
                    if (saveLimit != Long.MAX_VALUE) request = (int)Math.min(request, saveLimit - received + 1);
                    int n = reader.read(buffer, request);
                    if (n < 0) break;
                    if(received==0 && n>0 && errorDocument(buffer,n))
                        throw new UserMessage.Technical("media_type",AppText.download_engine_check_7);
                    received += n;
                    if (received > saveLimit) throw new QuotaException(AppText.download_engine_check_12);
                    if (enforceSize && received > settings.maxFileBytes()) throw new SizeBlockedException(received, length > 0);
                    if (received > maximum) throw new UserMessage.Technical("file_size", AppText.download_engine_check_13);
                    out.write(buffer, 0, n);
                    written+=n;
                    if(prefixDigest!=null){
                        if(written<=ResumeCheckpoint.MAX_PREFIX)prefixDigest.update(buffer,0,n);else prefixDigest=null;
                    }
                    // Preserve a private verified prefix even if the process is
                    // killed without running a catch/finally block. Only
                    // eligible strong-validator transfers pay for snapshots.
                    if(prefixDigest!=null&&validator!=null&&ResumeCheckpoint.progressDue(written,lastCheckpointAttempt,validator.total)){
                        lastCheckpointAttempt=written;
                        // A checkpoint reads the staging file through another descriptor.
                        // A staging write error must fail the transfer, not just the snapshot.
                        out.flush();
                        try{checkpoint.saveProgress(file,validator,written,prefixDigest);}
                        catch(IOException unavailable){android.util.Log.w("MusicUpdater","Durable progress checkpoint unavailable",unavailable);}
                    }
                    if (SystemClock.elapsedRealtime() - lastProgress > 1000) {
                        progress.update(received, expected); lastProgress = SystemClock.elapsedRealtime();
                        if (dir.getUsableSpace() < 16 * 1024 * 1024L) throw new UserMessage.Io(AppText.download_engine_check_14);
                    }
                }
                out.flush();
                raw.getFD().sync();
            } catch (TransferReader.QuotaExceededException exhausted) {
                throw new QuotaException(exhausted.getMessage());
            }
            if (length >= 0 && length != received-initial || resumed&&received!=expected)
                throw new DownloadFailurePolicy.NetworkException(AppText.download_engine_quota_exception, new java.io.EOFException("Response ended before Content-Length"));
            if (received == 0) throw new UserMessage.Technical("empty_audio", AppText.download_engine_quota_exception_2);
            if (song.size > 0 && NetClient.driveMediaHost(connection.getURL()) && song.source.equals("drive") && song.size != received)
                throw new UserMessage.Technical("changed_source", AppText.download_engine_quota_exception_3);
            checkpoint.discard();
            progress.update(received, expected); completed = true; return file;
        } catch (InterruptedException interrupted) {
            preserveResume(checkpoint,file,validator,written,prefixDigest);
            throw interrupted;
        } catch (java.io.IOException interruptedTransfer) {
            if(DownloadFailurePolicy.isNetwork(interruptedTransfer)||interruptedTransfer instanceof java.io.InterruptedIOException
                    ||interruptedTransfer instanceof ConditionsException||interruptedTransfer instanceof QuotaException
                    ||interruptedTransfer instanceof WindowException||interruptedTransfer instanceof PausedTransferException
                    ||cancelled.getAsBoolean())
                preserveResume(checkpoint,file,validator,written,prefixDigest);
            if (!(interruptedTransfer instanceof DownloadFailurePolicy.ControlException) && pauseSerial != UpdatePause.serial() && !cancelled.getAsBoolean())
                throw new PausedTransferException();
            throw interruptedTransfer;
        } finally { HttpURLConnection connection = active; active = null; if (connection != null) {connection.disconnect();NetClient.releaseTracked(connection);} if (!completed) discardStagedFile(store,file); }
    }
    static java.io.BufferedOutputStream bufferedStage(FileOutputStream file) {
        return new java.io.BufferedOutputStream(file,TransferReader.BLOCK_BYTES);
    }
    static boolean errorDocument(byte[] bytes,int count){
        String start=new String(bytes,0,Math.min(count,256),java.nio.charset.StandardCharsets.UTF_8)
                .replace("\uFEFF","").trim().toLowerCase(Locale.ROOT);
        return start.startsWith("<")||start.startsWith("{")||start.startsWith("[{")
                ||start.startsWith("access denied")||start.startsWith("quota exceeded");
    }
    private static void preserveResume(ResumeCheckpoint checkpoint,File file,ResumePolicy.Validator validator,long written,
                                       java.security.MessageDigest digest){
        if(validator==null||digest==null)return;
        try{checkpoint.save(file,validator,written,digest.digest());}
        catch(IOException unavailable){android.util.Log.w("MusicUpdater","Verified resume checkpoint unavailable",unavailable);}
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
