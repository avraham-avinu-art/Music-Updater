package com.musicupdater.app;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.BooleanSupplier;

/** HTTPS-only transport. It never sends credential headers to another redirect origin. */
public final class NetClient {
    private NetClient() {}
    public interface Budget { int reserve(int requested); void refund(int unused); }
    private static final ThreadLocal<Budget> BUDGET = new ThreadLocal<>();
    // Each provider worker owns its own tracked connection and budget.
    private static final java.util.concurrent.ConcurrentHashMap<Thread,HttpURLConnection> ACTIVE =
            new java.util.concurrent.ConcurrentHashMap<>();
    public static void setBudget(Budget budget) {
        if (budget == null) { BUDGET.remove(); closeThreadConnection(); }
        else BUDGET.set(budget);
    }
    static Budget currentBudget(){return BUDGET.get();}
    static boolean metadataBudgetAvailable(){return BUDGET.get()!=null;}
    private static void trackConnection(HttpURLConnection connection) { ACTIVE.put(Thread.currentThread(),connection); }
    static void releaseTracked(HttpURLConnection connection) { if(connection!=null) ACTIVE.remove(Thread.currentThread(),connection); }
    private static void closeThreadConnection() {
        HttpURLConnection connection=ACTIVE.remove(Thread.currentThread());
        if(connection!=null)connection.disconnect();
    }
    public static void cancelActive() {
        for(HttpURLConnection connection:ACTIVE.values()) connection.disconnect();
    }

    public static final class HttpFailure extends DownloadFailurePolicy.TechnicalException {
        public final int status;
        final boolean displayMessage;
        public HttpFailure(int status) { this(status, "HTTP " + status, false); }
        public HttpFailure(int status, String message) { this(status, message, true); }
        private HttpFailure(int status, String message, boolean displayMessage) {
            super("http", message);
            this.status = status;
            this.displayMessage = displayMessage;
        }
    }

    public static HttpURLConnection open(String address, Map<String, String> requestHeaders) throws IOException {
        return open(address, requestHeaders, () -> false);
    }
    public static HttpURLConnection open(String address, Map<String, String> requestHeaders, BooleanSupplier cancelled) throws IOException {
        return openInternal(address, requestHeaders, cancelled, true, "GET", false);
    }
    static HttpURLConnection openDetached(String address, Map<String,String> headers, BooleanSupplier cancelled) throws IOException {
        return openInternal(address, headers, cancelled, false, "GET", false);
    }
    private static HttpURLConnection openInternal(String address, Map<String,String> requestHeaders, BooleanSupplier cancelled, boolean tracked, String method, boolean metadataOnly) throws IOException {
        return openInternal(address, requestHeaders, cancelled, tracked, method, metadataOnly, null, Long.MAX_VALUE);
    }
    private static HttpURLConnection openInternal(String address, Map<String,String> requestHeaders, BooleanSupplier cancelled, boolean tracked, String method, boolean metadataOnly, SizeProbeScope scope, long deadline) throws IOException {
        URL url = validatedUrl(address);
        Map<String, String> headers = new HashMap<>(requestHeaders == null ? Collections.emptyMap() : requestHeaders);
        for (int redirect = 0; redirect <= 8; redirect++) {
            if (tracked) UpdatePause.await(cancelled);
            checkCancelled(cancelled);
            if(metadataOnly && driveMediaHost(url))throw new DrivePreviewRequired(url);
            int timeout = metadataOnly ? 8_000 : 15_000;
            if (scope != null) {
                long remaining = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (remaining <= 0 || scope.closed || scope.limitedHosts.contains(url.getHost())) throw new InterruptedIOException("Metadata request unavailable");
                timeout = (int)Math.min(5_000, remaining);
            }
            final HttpURLConnection connection;
            try { connection = (HttpURLConnection) url.openConnection(); }
            catch (IOException failure) { throw networkFailure(failure); }
            if (tracked) trackConnection(connection);
            if (scope != null) scope.track(connection);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestMethod(method);
            connection.setConnectTimeout(timeout);
            connection.setReadTimeout(scope != null ? timeout : metadataOnly ? 8_000 : 30_000);
            connection.setUseCaches(false);
            connection.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) AppleWebKit/537.36 MusicUpdater/1.0");
            connection.setRequestProperty("Accept-Encoding", "identity");
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                if (entry.getKey().contains("\r") || entry.getKey().contains("\n")
                        || entry.getValue().contains("\r") || entry.getValue().contains("\n")) {
                    connection.disconnect(); if(tracked)releaseTracked(connection); if (scope != null) scope.release(connection);
                    throw new DownloadFailurePolicy.TechnicalException("request", "Invalid request header");
                }
                connection.setRequestProperty(entry.getKey(), entry.getValue());
            }
            final int code;
            try { checkCancelled(cancelled); code = responseCode(connection); }
            catch (IOException failure) { connection.disconnect(); if(tracked)releaseTracked(connection); if (scope != null) scope.release(connection); throw failure; }
            if (scope != null && code == 429) scope.limitedHosts.add(url.getHost());
            if (code != 301 && code != 302 && code != 303 && code != 307 && code != 308) return connection;
            String location = connection.getHeaderField("Location");
            connection.disconnect(); if(tracked)releaseTracked(connection); if (scope != null) scope.release(connection);
            if (location == null || redirect == 8) throw new DownloadFailurePolicy.TechnicalException("redirect", "Too many or invalid redirects");
            final URL next;
            try { next = validatedUrl(new URL(url, location).toString()); }
            catch (java.net.MalformedURLException invalid) {
                throw new DownloadFailurePolicy.TechnicalException("redirect", "Too many or invalid redirects", invalid);
            }
            headers = headersAfterRedirect(url, next, headers);
            url = next;
        }
        throw new DownloadFailurePolicy.TechnicalException("redirect", "Too many redirects");
    }

    static boolean driveMediaHost(URL url) {
        String host=url.getHost().toLowerCase(Locale.ROOT);
        return host.equals("drive.google.com")||host.equals("drive.usercontent.google.com")
                ||host.equals("docs.google.com")||host.equals("drive.googleapis.com")
                ||host.equals("googleusercontent.com")||host.endsWith(".googleusercontent.com")
                ||host.equals("googlevideo.com")||host.endsWith(".googlevideo.com")
                ||(host.equals("www.googleapis.com")&&url.getPath().startsWith("/drive/"));
    }
    private static final class DrivePreviewRequired extends IOException {
        final URL url;
        DrivePreviewRequired(URL url){super("Drive file metadata must use public preview");this.url=url;}
    }
    static long publicDrivePreviewSize(String html,String fileId) {
        // Same identity-checked public HTML field as the build-host scanner.
        // Reject unknown layouts, rounded labels and unrelated file identities.
        java.util.regex.Matcher match=java.util.regex.Pattern.compile("\\bitemJson:\\s*(?=\\[)").matcher(html);
        if(!match.find())return 0;
        try {
            Object parsed=new org.json.JSONTokener(html.substring(match.end())).nextValue();
            if(!(parsed instanceof org.json.JSONArray))return 0;
            org.json.JSONArray item=(org.json.JSONArray)parsed;
            org.json.JSONArray ids=item.getJSONArray(34).getJSONArray(2);
            if(ids.length()!=1||!fileId.equals(ids.optString(0)))return 0;
            String mime=item.optString(11),name=item.optString(1);
            // The same public exact byte field is usable for a recognized
            // compressed file, but not for folders, documents or video.
            if(!SourceRepository.isAudio(name,mime)&&!CompressedFile.is(name,mime))return 0;
            org.json.JSONArray detail=item.getJSONArray(25);
            if(detail.length()!=3||!detail.isNull(0)||!detail.isNull(1))return 0;
            String size=detail.optString(2);
            if(!size.matches("[0-9]{1,15}"))return 0;
            long bytes=Long.parseLong(size);
            return bytes>0&&bytes<=64L*1024*1024*1024?bytes:0;
        }catch(Exception invalid){return 0;}
    }
    private static HeaderDetails probeDrivePreview(URL address,BooleanSupplier cancelled,SizeProbeScope scope,long deadline,boolean tracked) throws IOException {
        String id=SourceRepository.driveFileId(address.toString());
        String resource=SourceRepository.queryValue(address.toString(),"resourcekey");
        if(id.isEmpty()||(!resource.isEmpty()&&!resource.matches("[A-Za-z0-9_-]{1,200}")))return new HeaderDetails(0,0);
        String qid=SourceRepository.queryValue(address.toString(),"id");
        if(!qid.isEmpty()&&!id.equals(qid))return new HeaderDetails(0,0);
        // No API key, account cookie, media request, Range, or redirect.
        final int limit=512*1024;
        if(tracked)UpdatePause.await(cancelled);
        checkCancelled(cancelled);
        long ms=java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(deadline-System.nanoTime());
        if(ms<=0||(scope!=null&&(scope.closed||scope.limitedHosts.contains("drive.google.com"))))return new HeaderDetails(0,0);
        URL viewer=validatedUrl("https://drive.google.com/file/d/"+id+"/view"+(resource.isEmpty()?"":"?resourcekey="+resource));
        HttpURLConnection response=(HttpURLConnection)viewer.openConnection();
        if(tracked)trackConnection(response);
        try{
            if(scope!=null)scope.track(response);
            response.setInstanceFollowRedirects(false);
            response.setRequestMethod("GET");
            response.setConnectTimeout((int)Math.min(5000,ms));
            response.setReadTimeout((int)Math.min(5000,ms));
            response.setUseCaches(false);
            response.setRequestProperty("User-Agent","MusicUpdater-CatalogMetadata/1.0");
            response.setRequestProperty("Accept","text/html");
            response.setRequestProperty("Accept-Encoding","identity");
            int code=responseCode(response);
            if(scope!=null&&(code==403||code==429||response.getHeaderField("Retry-After")!=null))scope.limitedHosts.add("drive.google.com");
            if(code!=200||response.getContentType()==null||!response.getContentType().toLowerCase(Locale.ROOT).startsWith("text/html"))return new HeaderDetails(0,0);
            long expected=response.getContentLengthLong();
            if(expected>limit)return new HeaderDetails(0,0);
            try(InputStream input=responseBody(response);
                TransferReader reader=new TransferReader(input,BUDGET.get(),expected,AppText.net_client_check_cancelled);
                ByteArrayOutputStream out=new ByteArrayOutputStream(16384)){
                byte[] buffer=new byte[16384];
                while(out.size()<=limit){
                    checkCancelled(cancelled);
                    long remaining=java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(deadline-System.nanoTime());
                    if(remaining<=0)return new HeaderDetails(0,0);
                    response.setReadTimeout((int)Math.min(5000,Math.max(1,remaining)));
                    int got=reader.read(buffer,0,Math.min(buffer.length,limit+1-out.size()));
                    if(got<0)break;
                    out.write(buffer,0,got);
                }
                if(out.size()>limit||(expected>=0&&reader.received()!=expected))return new HeaderDetails(0,0);
                return new HeaderDetails(publicDrivePreviewSize(new String(out.toByteArray(),StandardCharsets.UTF_8),id),0);
            }
        }finally{
            response.disconnect();if(scope!=null)scope.release(response);
            if(tracked)releaseTracked(response);
        }
    }
    private static long metadataDeadline(){
        return System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(7);
    }

    /** Resolve the exact file length from headers only. Never read the audio body.
     * A 206 response's Content-Length is the requested slice, not the file size.
     * The bounded Range fallback handles hosts that do not implement HEAD.
     */
    static long probeAudioSize(String address, BooleanSupplier cancelled) throws IOException {
        checkCancelled(cancelled);
        HttpURLConnection response = null;
        try {
            response = openInternal(address, Collections.emptyMap(), cancelled, true, "HEAD", true);
            int code = responseCode(response);
            long length = audioLength(response, code);
            if (length > 0) return length;
            // Avoid retrying rate limits, missing files and known non-audio pages.
            if (code == 404 || code == 410 || code == 429 || code >= 500 && code != 501) return 0;
            if (code >= 200 && code < 300 && response.getContentType() != null && !response.getContentType().trim().isEmpty() && !possibleAudio(response.getContentType())) return 0;
        } catch (DrivePreviewRequired drive) {
            return probeDrivePreview(drive.url,cancelled,null,metadataDeadline(),true).size;
        } catch (IOException failure) {
            checkCancelled(cancelled);
        } finally {
            if (response != null) { response.disconnect(); releaseTracked(response); }
        }
        checkCancelled(cancelled);
        response = null;
        try {
            response = openInternal(address, Collections.singletonMap("Range", "bytes=0-0"), cancelled, true, "GET", true);
            return audioLength(response, responseCode(response));
        } catch (DrivePreviewRequired drive) {
            return probeDrivePreview(drive.url,cancelled,null,metadataDeadline(),true).size;
        } finally {
            if (response != null) { response.disconnect(); releaseTracked(response); }
        }
    }
    /** Metadata requests have independent cancellation ownership. They never touch
     * the active catalog/download connection or the shared update pause state. */
    static final class SizeProbeScope {
        final java.util.Map<String,Long> modified=new java.util.concurrent.ConcurrentHashMap<>();
        void observe(String address,HttpURLConnection response){
            if(!BuildConfig.PERSONAL_EDITION && address.startsWith("https://media.shir-bot.ze-kal.top/download/")
                    &&address.equals(response.getURL().toString())&&response.getLastModified()>0)
                modified.put(address,response.getLastModified());
        }
        private final java.util.Set<HttpURLConnection> connections = java.util.concurrent.ConcurrentHashMap.newKeySet();
        private final java.util.Set<String> limitedHosts = java.util.concurrent.ConcurrentHashMap.newKeySet();
        private volatile boolean closed;
        private volatile ArchivePublishedMetadata.Inventory archiveInventory;
        HeaderDetails cachedArchiveDetails(ArchivePublishedMetadata.Address address){
            ArchivePublishedMetadata.Inventory inventory=archiveInventory;
            return inventory==null?null:inventory.details(address);
        }
        void track(HttpURLConnection connection) throws IOException {
            connections.add(connection);
            if (closed) { connections.remove(connection); connection.disconnect(); throw new InterruptedIOException("Size checks cancelled"); }
        }
        void release(HttpURLConnection connection) { connections.remove(connection); }
        boolean limited(String host){return limitedHosts.contains(host);}
        void close() {
            closed = true;
            archiveInventory=null;
            for (HttpURLConnection connection : connections) connection.disconnect();
            connections.clear();
        }
    }
    static long probeSearchSize(String address, BooleanSupplier cancelled, SizeProbeScope scope) throws IOException {
        return probeSearchSize(address,cancelled,scope,7000);
    }
    static long probeSearchSize(String address, BooleanSupplier cancelled, SizeProbeScope scope,long remainingMs) throws IOException {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(Math.min(7000,Math.max(0,remainingMs)));
        if(ArchivePublishedMetadata.address(address)!=null){
            try{HeaderDetails published=probeArchivePublishedDetails(address,cancelled,scope,Math.min(4000,remainingMs));if(published.size>0)return published.size;}
            catch(IOException unavailable){checkCancelled(cancelled);}
        }
        BooleanSupplier stopped = () -> scope.closed || cancelled.getAsBoolean();
        HttpURLConnection response = null;
        boolean rangeFallback = false;
        try {
            response = openInternal(address, Collections.emptyMap(), stopped, false, "HEAD", true, scope, deadline);
            int code = responseCode(response);
            long length = audioLength(response, code);
            if (length > 0) {scope.observe(address,response);return length;}
            // Do not double the cost of timeouts, rate limits, missing files or non-audio responses.
            rangeFallback = code == 405 || code == 501 || (code >= 200 && code < 300
                    && (response.getContentType() == null || response.getContentType().isEmpty() || possibleAudio(response.getContentType())));
        } catch (DrivePreviewRequired drive) {
            return probeDrivePreview(drive.url,stopped,scope,deadline,false).size;
        } finally {
            if (response != null) { response.disconnect(); scope.release(response); }
        }
        checkCancelled(stopped);
        if (!rangeFallback || System.nanoTime() >= deadline) return 0;
        response = null;
        try {
            response = openInternal(address, Collections.singletonMap("Range", "bytes=0-0"), stopped, false, "GET", true, scope, deadline);
            long length=audioLength(response,responseCode(response));
            if(length>0)scope.observe(address,response);
            return length;
        } catch (DrivePreviewRequired drive) {
            return probeDrivePreview(drive.url,stopped,scope,deadline,false).size;
        } finally {
            if (response != null) { response.disconnect(); scope.release(response); }
        }
    }
    /** Public archive file inventory. No media request, redirects or shared
     * download connection. The exact file identity is verified by the parser. */
    static HeaderDetails probeArchivePublishedDetails(String address,BooleanSupplier cancelled,SizeProbeScope scope,long remainingMs) throws IOException {
        HeaderDetails absent=new HeaderDetails(0,0);
        ArchivePublishedMetadata.Address file=ArchivePublishedMetadata.address(address);
        Budget budget=BUDGET.get();
        if(file==null||scope.closed)return absent;
        checkCancelled(cancelled);
        HeaderDetails cached=scope.cachedArchiveDetails(file);
        if(cached!=null)return cached;
        if(budget==null||remainingMs<=0||scope.limitedHosts.contains("archive.org"))return absent;
        final int limit=2*1024*1024;
        long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(Math.min(4000,remainingMs));
        BooleanSupplier stopped=()->scope.closed||cancelled.getAsBoolean();
        checkCancelled(stopped);
        URL endpoint=validatedUrl(file.endpoint);
        HttpURLConnection response=(HttpURLConnection)endpoint.openConnection();
        try{
            scope.track(response);
            response.setInstanceFollowRedirects(false);
            response.setRequestMethod("GET");
            response.setConnectTimeout((int)Math.max(1,Math.min(4000,remainingMs)));
            response.setReadTimeout((int)Math.max(1,Math.min(4000,remainingMs)));
            response.setUseCaches(false);
            response.setRequestProperty("User-Agent","MusicUpdater-CatalogMetadata/1.0");
            response.setRequestProperty("Accept","application/json");
            response.setRequestProperty("Accept-Encoding","identity");
            int code=responseCode(response);
            if(code==429||code==403||response.getHeaderField("Retry-After")!=null)scope.limitedHosts.add("archive.org");
            String type=response.getContentType();
            if(code!=200||type==null||!type.toLowerCase(Locale.ROOT).contains("json"))return absent;
            long expected=response.getContentLengthLong();
            if(expected>limit)return absent;
            try(InputStream in=responseBody(response);
                TransferReader reader=new TransferReader(in,budget,expected,AppText.net_client_check_cancelled);
                ByteArrayOutputStream out=new ByteArrayOutputStream(16384)){
                byte[] buffer=new byte[16384];
                while(out.size()<=limit){
                    checkCancelled(stopped);
                    long left=java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(deadline-System.nanoTime());
                    if(left<=0)return absent;
                    response.setReadTimeout((int)Math.max(1,Math.min(4000,left)));
                    int n=reader.read(buffer,0,Math.min(buffer.length,limit+1-out.size()));
                    if(n<0)break;
                    out.write(buffer,0,n);
                }
                if(out.size()>limit||(expected>=0&&reader.received()!=expected))return absent;
                String body=new String(out.toByteArray(),StandardCharsets.UTF_8);
                ArchivePublishedMetadata.Inventory inventory=ArchivePublishedMetadata.inventory(file,body);
                if(inventory!=null){
                    if(!scope.closed)scope.archiveInventory=inventory;
                    return inventory.details(file);
                }
                return ArchivePublishedMetadata.parse(file,body);
            }
        }finally{response.disconnect();scope.release(response);}
    }
    static final class HeaderDetails {
        final long size,duration;
        HeaderDetails(long size,long duration){this.size=size;this.duration=duration;}
    }
    /** One bounded range request. Never consume a full response from a server
     * ignoring Range. Body bytes count toward the general network quota. */
    static HeaderDetails probeAudioDetails(String address,BooleanSupplier cancelled) throws IOException {
        SizeProbeScope scope=new SizeProbeScope();
        try {
            return probeDetails(address,cancelled,scope,7000,true);
        } finally {scope.close();}
    }
    /** Search workers own a detached connection; never cancel a concurrent download. */
    static HeaderDetails probeSearchDetails(String address,BooleanSupplier cancelled,SizeProbeScope scope,long remainingMs) throws IOException {
        if(BUDGET.get()==null)throw new IllegalStateException("Search metadata body requires a quota budget");
        return probeDetails(address,cancelled,scope,remainingMs,false);
    }
    private static HeaderDetails probeDetails(String address,BooleanSupplier cancelled,SizeProbeScope scope,long remainingMs,boolean tracked) throws IOException {
        return probeDetails(address,cancelled,scope,remainingMs,tracked,false);
    }
    /** Explicit duration lookups may use a bounded public audio range after the
     * metadata-only route. Size-only probes retain their no-media contract. */
    static HeaderDetails probeMissingAudioDetails(String address,BooleanSupplier cancelled) throws IOException {
        SizeProbeScope scope=new SizeProbeScope();
        try{return probeMissingDuration(address,cancelled,scope,12000,true);}
        finally{scope.close();}
    }
    static HeaderDetails probeSearchMissingDuration(String address,BooleanSupplier cancelled,SizeProbeScope scope,long remainingMs) throws IOException {
        return probeMissingDuration(address,cancelled,scope,remainingMs,false);
    }
    private static final class ProbeFlight {
        final java.util.concurrent.CompletableFuture<HeaderDetails> result=new java.util.concurrent.CompletableFuture<>();
        long modified;
    }
    private static final java.util.concurrent.ConcurrentHashMap<String,ProbeFlight> flights=new java.util.concurrent.ConcurrentHashMap<>();
    interface ProbeOperation { HeaderDetails read() throws IOException; }
    static HeaderDetails sharedProbe(String address,BooleanSupplier cancelled,SizeProbeScope scope,long remainingMs,ProbeOperation operation) throws IOException {
        BooleanSupplier stopped=()->scope.closed||cancelled.getAsBoolean();
        checkCancelled(stopped);
        ProbeFlight own=new ProbeFlight(), active=flights.putIfAbsent(address,own);
        if(active==null){
            try{
                HeaderDetails value=operation.read();
                own.modified=scope.modified.getOrDefault(address,0L);
                own.result.complete(value);
                return value;
            }finally{
                flights.remove(address,own);
                if(!own.result.isDone())own.result.cancel(false);
            }
        }
        long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(Math.min(12000,Math.max(0,remainingMs)));
        while(true){
            checkCancelled(stopped);
            long left=deadline-System.nanoTime();
            if(left<=0)throw new java.net.SocketTimeoutException("Metadata deadline");
            try{
                HeaderDetails value=active.result.get(Math.min(left,50000000L),java.util.concurrent.TimeUnit.NANOSECONDS);
                checkCancelled(stopped);
                if(active.modified>0)scope.modified.put(address,active.modified);
                return value;
            }catch(java.util.concurrent.TimeoutException retry){ /* poll this caller's cancellation only */ }
            catch(InterruptedException stoppedThread){Thread.currentThread().interrupt();throw new InterruptedIOException();}
            catch(java.util.concurrent.ExecutionException|java.util.concurrent.CancellationException unavailable){
                checkCancelled(stopped);
                throw new IOException("Shared metadata request interrupted",unavailable);
            }
        }
    }
    private static HeaderDetails probeMissingDuration(String address,BooleanSupplier cancelled,SizeProbeScope scope,long remainingMs,boolean tracked) throws IOException {
        if(BUDGET.get()==null)throw new IllegalStateException("Audio metadata requires a quota budget");
        return sharedProbe(address,cancelled,scope,remainingMs,()->readMissingDuration(address,cancelled,scope,remainingMs,tracked));
    }
    private static HeaderDetails readMissingDuration(String address,BooleanSupplier cancelled,SizeProbeScope scope,long remainingMs,boolean tracked) throws IOException {
        if(BUDGET.get()==null)throw new IllegalStateException("Audio metadata requires a quota budget");
        long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(Math.min(12000,Math.max(0,remainingMs)));
        HeaderDetails published=new HeaderDetails(0,0);
        if(ArchivePublishedMetadata.address(address)!=null){
            try{published=probeArchivePublishedDetails(address,cancelled,scope,Math.min(4000,remainingMs));}
            catch(IOException unavailable){checkCancelled(cancelled);}
            if(published.duration>0||(published.size>0&&CompressedFile.is(address,"")))return published;
        }
        long beforeMedia=java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(deadline-System.nanoTime());
        if(beforeMedia<=0||scope.closed)return published;
        HeaderDetails first;
        try{first=probeDetails(address,cancelled,scope,Math.min(4000,beforeMedia),tracked);}
        catch(IOException unavailable){if(scope.closed||cancelled.getAsBoolean())throw unavailable;first=new HeaderDetails(0,0);}
        if(first.size<=0&&published.size>0)first=published;
        if(first.duration>0||scope.closed||cancelled.getAsBoolean())return first;
        long left=java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(deadline-System.nanoTime());
        if(left<=0)return first;
        HeaderDetails media;
        try{media=probeDetails(address,cancelled,scope,left,tracked,true);}
        catch(IOException unavailable){checkCancelled(cancelled);return first;}
        if(media.size<=0||(first.size>0&&first.size!=media.size))return first;
        if(media.duration>0)return media;
        if(System.nanoTime()>=deadline||cancelled.getAsBoolean())return media;
        long measured=rangePlayerDuration(address,media.size,scope,deadline,cancelled,BUDGET.get());
        return new HeaderDetails(media.size,measured);
    }
    private static HeaderDetails probeDetails(String address,BooleanSupplier cancelled,SizeProbeScope scope,long remainingMs,boolean tracked,boolean directMedia) throws IOException {
        final int limit=directMedia?131072:65536;
        final long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(Math.min(7000,Math.max(0,remainingMs)));
        BooleanSupplier stopped=()->scope.closed||cancelled.getAsBoolean();
        HttpURLConnection response=null;
        try {
            response=openInternal(address,Collections.singletonMap("Range","bytes=0-"+(limit-1)),stopped,tracked,"GET",!directMedia,scope,deadline);
            int code=responseCode(response);
            if(code==405||code==501){
                response.disconnect();scope.release(response);
                if(tracked)releaseTracked(response);
                response=null;
                checkCancelled(stopped);
                response=openInternal(address,Collections.emptyMap(),stopped,tracked,"HEAD",!directMedia,scope,deadline);
                return new HeaderDetails(audioLength(response,responseCode(response)),0);
            }
            long size=audioLength(response,code);
            if(size>0)scope.observe(address,response);
            if(size<=0)return new HeaderDetails(0,0);
            // Some audio hosts ignore Range and return the entire resource.
            // Read only a quota-accounted prefix, then disconnect; never fetch
            // a full file or invent a duration from a size alone.
            int length;
            if(code==200){
                if(size<=limit)return new HeaderDetails(size,0);
                length=limit;
            }else{
            if(code!=206)return new HeaderDetails(size,0);
            String range=response.getHeaderField("Content-Range");
            java.util.regex.Matcher match=java.util.regex.Pattern.compile("(?i)^bytes\\s+0-([0-9]+)/([0-9]+)$").matcher(range==null?"":range.trim());
            if(!match.matches())return new HeaderDetails(size,0);
            long last;
            try{last=Long.parseLong(match.group(1));}catch(NumberFormatException bad){return new HeaderDetails(size,0);}
            if(last<0||last>=limit||last>=size)return new HeaderDetails(size,0);
            length=(int)last+1;
            // Even an unusually small audio file must not be fully fetched
            // just to enrich a search result.
            if(length>=size)return new HeaderDetails(size,0);
            if(response.getContentLengthLong()>=0&&response.getContentLengthLong()!=length)return new HeaderDetails(size,0);
            }
            byte[] prefix=new byte[length];int used=0;
            try(InputStream input=responseBody(response);
                TransferReader reader=new TransferReader(input,BUDGET.get(),length,AppText.net_client_check_cancelled)){
                while(used<length){
                    checkCancelled(stopped);
                    long remaining=java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(deadline-System.nanoTime());
                    if(remaining<=0)break;
                    response.setReadTimeout((int)Math.min(5000,Math.max(1,remaining)));
                    int n=reader.read(prefix,used,length-used);if(n<0)break;used+=n;
                }
            }
            checkCancelled(stopped);
            return new HeaderDetails(size,used==length?AudioHeaderDuration.milliseconds(prefix,size):0);
        } catch (DrivePreviewRequired drive) {
            return probeDrivePreview(drive.url,stopped,scope,deadline,tracked);
        } finally {
            if(response!=null){response.disconnect();scope.release(response);if(tracked)releaseTracked(response);}
        }
    }
    private static long rangePlayerDuration(String address,long length,SizeProbeScope scope,long deadline,BooleanSupplier cancelled,Budget budget){
        if(length<65536||budget==null)return 0;
        android.media.MediaMetadataRetriever player=null;
        try(RangeAudioSource source=new RangeAudioSource(address,length,scope,deadline,cancelled,budget)){
            player=new android.media.MediaMetadataRetriever();player.setDataSource(source);
            String raw=player.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION);
            long duration=raw==null?0:Long.parseLong(raw);
            return !source.failed&&source.received>0&&duration>0&&duration<=86400000L&&!cancelled.getAsBoolean()?duration:0;
        }catch(Exception|LinkageError unavailable){return 0;}
        finally{if(player!=null)try{player.release();}catch(Exception|LinkageError ignored){}}
    }
    /** Native metadata reader backed only by verified, quota-accounted ranges.
     * No cookies, authentication workaround, full-file download or unbounded
     * MediaMetadataRetriever network connection. */
    private static final class RangeAudioSource extends android.media.MediaDataSource{
        private final String address;
        private final long length,deadline,maxBytes;
        private final SizeProbeScope scope;
        private final BooleanSupplier cancelled;
        private final Budget budget;
        private byte[] cache=new byte[0];
        private long cacheStart=-1,received;
        private int requests;
        private boolean failed,closed;
        RangeAudioSource(String address,long length,SizeProbeScope scope,long deadline,BooleanSupplier cancelled,Budget budget){
            this.address=address;this.length=length;this.scope=scope;this.deadline=deadline;this.cancelled=cancelled;this.budget=budget;
            maxBytes=Math.min(512L*1024,length-1);
        }
        private boolean stopped(){return closed||scope.closed||cancelled.getAsBoolean()||System.nanoTime()>=deadline;}
        @Override public long getSize(){return length;}
        @Override public synchronized int readAt(long position,byte[] target,int offset,int size) throws IOException{
            if(size==0)return 0;
            if(position<0||offset<0||size<0||offset>target.length-size)throw new IOException("Invalid metadata read");
            if(position>=length)return -1;
            try{
                if(stopped())throw new InterruptedIOException("Metadata deadline");
                if(cacheStart<0||position<cacheStart||position>=cacheStart+cache.length)fill(position);
                int at=(int)(position-cacheStart),count=Math.min(size,cache.length-at);
                if(count<=0)return -1;
                System.arraycopy(cache,at,target,offset,count);return count;
            }catch(IOException unavailable){failed=true;throw unavailable;}
        }
        private void fill(long position) throws IOException{
            if(requests++>=12||received>=maxBytes||stopped())throw new IOException("Metadata range budget exhausted");
            long start=position,remaining=maxBytes-received;
            int wanted=(int)Math.min(65536,Math.min(length-start,remaining));
            if(wanted<=0)throw new IOException("Metadata range unavailable");
            long end=start+wanted-1;
            HttpURLConnection c=null;
            try{
                c=openInternal(address,Collections.singletonMap("Range","bytes="+start+"-"+end),this::stopped,false,"GET",false,scope,deadline);
                if(responseCode(c)!=206||!possibleAudio(c.getContentType()))throw new IOException("Source does not support audio range");
                String encoding=c.getHeaderField("Content-Encoding");
                if(encoding!=null&&!encoding.isEmpty()&&!"identity".equalsIgnoreCase(encoding))throw new IOException("Encoded range");
                String raw=c.getHeaderField("Content-Range");
                java.util.regex.Matcher m=java.util.regex.Pattern.compile("(?i)^bytes\\s+([0-9]+)-([0-9]+)/([0-9]+)$").matcher(raw==null?"":raw.trim());
                if(!m.matches()||Long.parseLong(m.group(1))!=start||Long.parseLong(m.group(2))!=end||Long.parseLong(m.group(3))!=length
                        ||c.getContentLengthLong()>=0&&c.getContentLengthLong()!=wanted)throw new IOException("Mismatched audio range");
                byte[] bytes=new byte[wanted];int used=0;
                try(InputStream in=responseBody(c);TransferReader reader=new TransferReader(in,budget,wanted,AppText.net_client_check_cancelled)){
                    while(used<wanted){
                        checkCancelled(this::stopped);
                        long left=java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(deadline-System.nanoTime());
                        c.setReadTimeout((int)Math.max(1,Math.min(5000,left)));
                        int n=reader.read(bytes,used,wanted-used);if(n<=0)break;used+=n;received+=n;
                    }
                }
                if(used!=wanted)throw new IOException("Incomplete audio range");
                cacheStart=start;cache=bytes;
            }catch(NumberFormatException malformed){throw new IOException("Invalid range",malformed);}
            finally{if(c!=null){c.disconnect();scope.release(c);}}
        }
        @Override public synchronized void close(){closed=true;cache=new byte[0];}
    }

    private static boolean possibleAudio(String type) {
        if (type == null || type.trim().isEmpty()) return false;
        String mime = type.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
        return mime.startsWith("audio/") || CompressedFile.is("",mime) || mime.equals("application/octet-stream")
                || mime.equals("application/ogg") || mime.equals("application/x-flac");
    }
    static long audioLength(HttpURLConnection connection, int status) {
        if (!possibleAudio(connection.getContentType())) return 0;
        String encoding = connection.getHeaderField("Content-Encoding");
        if (encoding != null && !encoding.trim().isEmpty() && !"identity".equalsIgnoreCase(encoding.trim())) return 0;
        if (status == 200) return Math.max(0, connection.getContentLengthLong());
        if (status != 206) return 0;
        String range = connection.getHeaderField("Content-Range");
        if (range == null) return 0;
        java.util.regex.Matcher match = java.util.regex.Pattern.compile("(?i)^bytes\\s+([0-9]+)-([0-9]+)/([0-9]+)$").matcher(range.trim());
        if (!match.matches()) return 0;
        try {
            long first = Long.parseLong(match.group(1)), last = Long.parseLong(match.group(2)), total = Long.parseLong(match.group(3));
            return first == 0 && last >= first && last < total ? total : 0;
        } catch (NumberFormatException invalid) { return 0; }
    }

    public static String getText(String address, Map<String, String> headers, int maxBytes,
                                 BooleanSupplier cancelled) throws IOException {
        return getCatalog(address, headers, maxBytes, cancelled, false).text;
    }
    static final class CatalogResponse {
        final String text, tag, modified;
        final boolean cacheable;
        CatalogResponse(String text, String tag, String modified, boolean cacheable) {
            this.text = text;
            this.tag = tag == null ? "" : tag;
            this.modified = modified == null ? "" : modified;
            this.cacheable = cacheable;
        }
    }
    interface CatalogReader { void read(java.io.Reader input) throws Exception; }

    // Streaming lists still use the same transfer accounting and cancellation as paged catalogs.
    static void streamCatalog(String url, BooleanSupplier cancelled, CatalogReader consumer) throws Exception {
        checkCancelled(cancelled);
        HttpURLConnection connection = open(url, Collections.emptyMap(), cancelled);
        try {
            int status = responseCode(connection);
            if (status != 200) throw new HttpFailure(status);
            long expected = connection.getContentLengthLong();
            try (TransferReader input = new TransferReader(responseBody(connection), BUDGET.get(), expected,
                    AppText.net_client_check_cancelled);
                 java.io.Reader text = new java.io.InputStreamReader(input, StandardCharsets.UTF_8) {
                     @Override public int read(char[] buffer, int offset, int length) throws IOException {
                         UpdatePause.await(cancelled);
                         checkCancelled(cancelled);
                         return super.read(buffer, offset, length);
                     }
                 }) {
                consumer.read(text);
                checkCancelled(cancelled);
                if (expected >= 0 && input.received() != expected)
                    throw new EOFException("Incomplete catalog response");
            }
        } finally {
            connection.disconnect();
            releaseTracked(connection);
        }
    }

    interface CatalogProgress extends BooleanSupplier {
        void receivedBytes();
    }

    static CatalogResponse getCatalog(String address, Map<String, String> headers, int maxBytes,
                                      BooleanSupplier cancelled, boolean compress) throws IOException {
        if (maxBytes <= 0) throw new IllegalArgumentException("maxBytes must be positive");
        checkCancelled(cancelled);
        Map<String, String> request = new HashMap<>(headers == null ? Collections.emptyMap() : headers);
        if (compress) request.put("Accept-Encoding", "gzip");
        HttpURLConnection connection = open(address, request, cancelled);
        try {
            int status = responseCode(connection);
            if (status == 304 && (request.containsKey("If-None-Match") || request.containsKey("If-Modified-Since")))
                return new CatalogResponse(null, null, null, true);
            if (status < 200 || status >= 300) throw new HttpFailure(status);
            if (connection.getContentLengthLong() > maxBytes) throw new DownloadFailurePolicy.TechnicalException("response_size", "Response exceeds catalog limit");
            long expected = connection.getContentLengthLong();
            String encoding = connection.getHeaderField("Content-Encoding");
            boolean gzip = compress && "gzip".equalsIgnoreCase(encoding);
            try (InputStream input = responseBody(connection);
                 TransferReader reader = new TransferReader(input, BUDGET.get(), expected,
                         AppText.net_client_check_cancelled);
                 InputStream decoded = gzip ? new java.util.zip.GZIPInputStream(
                         new java.io.BufferedInputStream(reader, TransferReader.BLOCK_BYTES), TransferReader.BLOCK_BYTES) : reader;
                 ByteArrayOutputStream output = new ByteArrayOutputStream(Math.min(maxBytes, 32_768))) {
                byte[] buffer = new byte[TransferReader.BLOCK_BYTES];
                int count;
                while (true) {
                    UpdatePause.await(cancelled);
                    checkCancelled(cancelled);
                    // At most one byte beyond the parser limit is needed to
                    // reject an unknown-length oversized response.
                    int requested = (int)Math.min(buffer.length, (long)maxBytes - output.size() + 1);
                    count = decoded.read(buffer, 0, requested);
                    if (count > 0 && cancelled instanceof CatalogProgress)
                        ((CatalogProgress) cancelled).receivedBytes();
                    if (count < 0) break;
                    if (count > maxBytes - output.size()) throw new DownloadFailurePolicy.TechnicalException("response_size", "Response exceeds catalog limit");
                    output.write(buffer, 0, count);
                }
                checkCancelled(cancelled);
                if (expected >= 0 && reader.received() != expected)
                    throw new DownloadFailurePolicy.NetworkException("Incomplete catalog response", new EOFException("Response ended before Content-Length"));
                String control = connection.getHeaderField("Cache-Control");
                String vary = connection.getHeaderField("Vary");
                return new CatalogResponse(output.toString("UTF-8"), connection.getHeaderField("ETag"),
                        connection.getHeaderField("Last-Modified"),
                        (control == null || !control.toLowerCase(Locale.ROOT).contains("no-store"))
                                && (vary == null || !vary.contains("*")));
            }
        } finally { connection.disconnect(); releaseTracked(connection); }
    }

    public static void checkCancelled(BooleanSupplier cancelled) throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted() || (cancelled != null && cancelled.getAsBoolean())) {
            throw new InterruptedIOException("Cancelled");
        }
    }

    static URL validatedUrl(String address) throws IOException {
        final URL url;
        try { url = new URL(address); }
        catch (java.net.MalformedURLException invalid) {
            throw new DownloadFailurePolicy.TechnicalException("invalid_url", "Only public HTTPS addresses are supported", invalid);
        }
        String host = url.getHost().toLowerCase(Locale.ROOT);
        if (!"https".equalsIgnoreCase(url.getProtocol()) || host.isEmpty()
                || url.getUserInfo() != null || (url.getPort() != -1 && url.getPort() != 443)
                || host.equals("localhost") || host.endsWith(".localhost") || host.endsWith(".local")
                || host.equals("[::1]") || host.equals("0.0.0.0") || host.startsWith("127.")) {
            throw new DownloadFailurePolicy.TechnicalException("invalid_url", "Only public HTTPS addresses are supported");
        }
        return url;
    }

    static int responseCode(HttpURLConnection connection) throws IOException {
        try { return connection.getResponseCode(); }
        catch (IOException failure) { throw networkFailure(failure); }
    }

    static InputStream responseBody(HttpURLConnection connection) throws IOException {
        final InputStream input;
        try { input = connection.getInputStream(); }
        catch (IOException failure) { throw networkFailure(failure); }
        return new FilterInputStream(input) {
            @Override public int read() throws IOException {
                try { return in.read(); } catch (IOException failure) { throw networkFailure(failure); }
            }
            @Override public int read(byte[] buffer, int offset, int length) throws IOException {
                try { return in.read(buffer, offset, length); } catch (IOException failure) { throw networkFailure(failure); }
            }
            @Override public void close() throws IOException {
                try { in.close(); } catch (IOException failure) { throw networkFailure(failure); }
            }
        };
    }

    private static IOException networkFailure(IOException failure) {
        // Preserve InterruptedIOException itself (including bytesTransferred)
        // so quota accounting can charge the explicitly reported partial bytes.
        if (failure instanceof InterruptedIOException || DownloadFailurePolicy.isTechnical(failure)
                || DownloadFailurePolicy.isNetwork(failure) || failure instanceof DownloadFailurePolicy.ControlException) return failure;
        return new DownloadFailurePolicy.NetworkException(failure.getMessage(), failure);
    }

    static boolean sameOrigin(URL a, URL b) {
        return a.getProtocol().equalsIgnoreCase(b.getProtocol())
                && a.getHost().equalsIgnoreCase(b.getHost())
                && (a.getPort() == -1 ? a.getDefaultPort() : a.getPort())
                == (b.getPort() == -1 ? b.getDefaultPort() : b.getPort());
    }

    static Map<String, String> headersAfterRedirect(URL previous, URL next, Map<String, String> original) {
        Map<String, String> result = new HashMap<>(original);
        if (!sameOrigin(previous, next)) result.entrySet().removeIf(entry -> isCredentialHeader(entry.getKey()));
        return result;
    }

    private static boolean isCredentialHeader(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.equals("authorization") || lower.equals("cookie") || lower.equals("proxy-authorization")
                || lower.equals("x-goog-api-key") || lower.equals("x-goog-drive-resource-keys");
    }
}
