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
    private volatile String failureReason="";
    String failureReason(){return failureReason;}
    static String describeFailure(Exception e){
        if(e instanceof UserMessage)return e.getMessage();
        if(e instanceof NetClient.HttpFailure)return AppText.format(AppText.preview_http_error,((NetClient.HttpFailure)e).status);
        if(e instanceof java.net.UnknownHostException)return AppText.preview_dns_error;
        if(e instanceof java.net.SocketTimeoutException)return AppText.preview_timeout;
        if(e instanceof javax.net.ssl.SSLException)return AppText.preview_tls_error;
        if(e instanceof java.net.ConnectException)return AppText.preview_connect_error;
        if(e instanceof SecurityException)return AppText.preview_permission;
        if(e instanceof TransferReader.QuotaExceededException)return e.getMessage();
        if(e instanceof java.io.FileNotFoundException)return AppText.preview_missing_file;
        return AppText.format(AppText.preview_read_error,e.getClass().getSimpleName());
    }
    private IOException remember(IOException e){if(!closed)failureReason=describeFailure(e);return e;}
    private TransferReader reader; private InputStream input;
    private volatile long expected = -1;
    private long buffered;
    private ResumePolicy.Validator validator;
    private volatile HttpURLConnection seekConnection;
    private TransferReader seekReader;
    private InputStream seekInput;
    private long seekStart,seekEnd;
    long knownSize(){return Math.max(0,expected);}
    private boolean ended, opened;
    private final byte[] scratch = new byte[TransferReader.BLOCK_BYTES];

    private final String sourceId,resourceKey;
    QuotaPreviewSource(Context context, String url) throws IOException {this(context,url,"","");}
    QuotaPreviewSource(Context context, String url,String sourceId,String resourceKey) throws IOException {
        this.resourceKey=resourceKey;
        this.sourceId=sourceId;
        this.context = context.getApplicationContext(); this.url = NetClient.validatedUrl(url).toString();
        temp = File.createTempFile("preview-", ".audio", context.getCacheDir()); cache = new RandomAccessFile(temp, "rw");
    }
    private void open() throws IOException {
        if (closed) throw new IOException("Preview closed");
        if (opened) return;
        AppSettings settings = AppSettings.load(context);
        settings.manualNetwork=true;
        String blocked = UpdateConditions.blockedReason(context, settings, false);
        if (!blocked.isEmpty()) throw new UserMessage.Io(blocked);
        connection = NetClient.openDetached(url, DriveAccess.headers(context,sourceId,url,resourceKey), () -> closed);
        if (closed) { connection.disconnect(); throw new IOException("Preview closed"); }
        int code = NetClient.responseCode(connection);
        if (code < 200 || code >= 300) throw new UserMessage.Io(code==403?AppText.preview_forbidden:code==404||code==410?AppText.format(AppText.preview_not_found,code):code==429?AppText.preview_rate_limit:AppText.format(AppText.preview_http_error,code));
        String type = connection.getContentType();
        if (type != null && (type.toLowerCase(Locale.ROOT).contains("text/html") || type.toLowerCase(Locale.ROOT).contains("json") || type.toLowerCase(Locale.ROOT).startsWith("video/")))
            throw new UserMessage.Io(AppText.quota_preview_source_ioexception);
        expected = connection.getContentLengthLong();
        if (expected > MAX) throw new UserMessage.Io(AppText.quota_preview_source_ioexception_2);
        validator=ResumePolicy.fromFull(code,connection.getURL().toExternalForm(),connection.getHeaderField("ETag"),
                connection.getContentEncoding(),expected);
        input = NetClient.responseBody(connection);
        reader = metered(input,expected);
        opened = true;
    }
    private TransferReader metered(InputStream stream,long length){
        Store store = Store.get(context);
        return new TransferReader(stream, new NetClient.Budget() {
            Store.Reservation reservation;
            public int reserve(int count) {
                reservation = store.reserve(count, AppSettings.load(context), NetworkUsage.PREVIEW, "");
                return reservation.amount;
            }
            public void refund(int count) { store.refund(reservation, count); }
        }, length, AppText.quota_preview_source_refund);
    }
    private void endSeek(){
        if(seekReader!=null)seekReader.close();
        if(seekInput!=null)try{seekInput.close();}catch(IOException ignored){}
        if(seekConnection!=null)seekConnection.disconnect();
        seekReader=null;seekInput=null;seekConnection=null;
    }
    // A sparse cache window never advances the verified contiguous prefix.
    private boolean seek(long position,long target) throws IOException {
        if(validator==null || position<=buffered+TransferReader.BLOCK_BYTES)return false;
        if(seekReader==null || position<seekStart || position>seekEnd+TransferReader.BLOCK_BYTES){
            endSeek();
            java.util.Map<String,String> headers=new java.util.HashMap<>(DriveAccess.headers(context,sourceId,url,resourceKey));
            headers.put("Range","bytes="+position+"-");
            headers.put("If-Range",validator.tag);
            try{
                HttpURLConnection c=NetClient.openDetached(url,headers,()->closed);
                seekConnection=c;
                if(closed || !validator.accepts(position,NetClient.responseCode(c),c.getURL().toExternalForm(),
                        c.getHeaderField("ETag"),c.getContentEncoding(),c.getHeaderField("Content-Range"),c.getContentLengthLong())){
                    endSeek();validator=null;return false;
                }
                seekInput=NetClient.responseBody(c);
                seekReader=metered(seekInput,expected-position);
                seekStart=seekEnd=position;
            }catch(IOException unavailable){endSeek();validator=null;return false;}
        }
        while(seekEnd<target && !closed){
            int count=seekReader.read(scratch,(int)Math.min(scratch.length,target-seekEnd));
            if(count<0)throw new EOFException("Truncated preview range");
            cache.seek(seekEnd);cache.write(scratch,0,count);seekEnd+=count;
        }
        if(closed)throw new IOException("Preview closed");
        return true;
    }
    @Override public synchronized long getSize() throws IOException { try{open();return expected;}catch(IOException e){throw remember(e);} }
    @Override public synchronized int readAt(long position, byte[] buffer, int offset, int size) throws IOException {
        try{return readAtInternal(position,buffer,offset,size);}catch(IOException e){throw remember(e);}
    }
    private int readAtInternal(long position, byte[] buffer, int offset, int size) throws IOException {
        if (position < 0 || size < 0 || offset < 0 || offset > buffer.length - size) throw new IOException("Invalid audio read");
        if (size == 0) return 0;
        open();
        if (position > MAX) return -1;
        long target = Math.min(MAX, position + (long)size);
        if(expected>=0){
            if(position>=expected)return -1;
            target=Math.min(target,expected);
            if(seek(position,target)){
                cache.seek(position);cache.readFully(buffer,offset,(int)(target-position));
                return (int)(target-position);
            }
        }
        while (buffered < target && !ended && !closed) {
            int n = reader.read(scratch, (int)Math.min(scratch.length, target - buffered));
            if (n < 0) { ended = true; if(expected<0)expected=buffered; break; }
            cache.seek(buffered); cache.write(scratch, 0, n); buffered += n;
        }
        if (closed) throw new IOException("Preview closed");
        if (position >= buffered) return -1;
        int n = (int)Math.min(size, buffered - position);
        cache.seek(position); cache.readFully(buffer, offset, n); return n;
    }
    void abort() { closed = true; HttpURLConnection active = connection; if (active != null) active.disconnect(); active=seekConnection;if(active!=null)active.disconnect(); }
    @Override public void close() {
        abort();
        synchronized (this) {
            endSeek();
            if (reader != null) { reader.close(); reader = null; }
            if (input != null) { try { input.close(); } catch (IOException ignored) {} input = null; }
            try { cache.close(); } catch (IOException ignored) {}
            temp.delete();
        }
    }
}
