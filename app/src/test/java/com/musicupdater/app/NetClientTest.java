package com.musicupdater.app;

import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.*;

/** Exercises production transport paths without sockets, certificates, remote services or music. */
public class NetClientTest {
    private static final Map<String, FakeConnection> ROUTES = new ConcurrentHashMap<>();
    private static final List<String> OPENED = new CopyOnWriteArrayList<>();

    @BeforeClass public static void installInMemoryHttpsHandler() {
        // One factory per test-worker JVM. Other transport tests only inspect URL values.
        // Unknown HTTPS routes fail closed instead of falling through to a real network.
        URL.setURLStreamHandlerFactory(protocol -> "https".equals(protocol) ? new URLStreamHandler() {
            @Override protected int getDefaultPort() { return 443; }
            @Override protected URLConnection openConnection(URL url) throws IOException {
                FakeConnection connection = ROUTES.get(url.toExternalForm());
                if (connection == null) throw new IOException("Unregistered in-memory HTTPS test route");
                OPENED.add(url.toExternalForm());
                return connection;
            }
        } : null);
    }

    @Before public void before() {
        NetClient.cancelActive();
        NetClient.setBudget(null);
        ROUTES.clear(); OPENED.clear();
    }

    @After public void after() {
        NetClient.cancelActive();
        NetClient.setBudget(null);
        ROUTES.clear(); OPENED.clear();
    }

    private static String driveHtml(String id,long size) throws Exception {
        org.json.JSONArray item=new org.json.JSONArray();
        item.put(11,"audio/mpeg");
        item.put(25,new org.json.JSONArray().put(org.json.JSONObject.NULL).put(org.json.JSONObject.NULL).put(Long.toString(size)));
        item.put(34,new org.json.JSONArray().put(org.json.JSONObject.NULL).put(org.json.JSONObject.NULL).put(new org.json.JSONArray().put(id)));
        return "<script>window.data={itemJson:"+item.toString()+"};</script>";
    }
    @Test public void newsArchiveUsesExactPublicInventoryWithoutAudioRequest() throws Exception{
        String url="https://archive.org/download/news_fixture/A%2BB.mp3";
        String endpoint="https://archive.org/metadata/news_fixture";
        String json="{\"metadata\":{\"identifier\":\"news_fixture\"},\"files\":["
                +"{\"name\":\"A B.mp3\",\"size\":\"123\",\"length\":\"20\"},"
                +"{\"name\":\"A+B.mp3\",\"size\":\"8164230\",\"length\":\"200.05\"}]}";
        FakeConnection metadata=response(endpoint,json,json.getBytes(StandardCharsets.UTF_8).length);
        metadata.contentType="application/json";
        FakeConnection media=response(url,"must never read",15);
        media.contentType="audio/mpeg";
        RecordingBudget budget=budget(10000);
        NetClient.SizeProbeScope scope=new NetClient.SizeProbeScope();
        try{
            NetClient.HeaderDetails result=NetClient.probeSearchMissingDuration(url,()->false,scope,7000);
            assertEquals(8164230,result.size);assertEquals(200050,result.duration);
            // A second track in the same album must not fetch the inventory again.
            NetClient.HeaderDetails second=NetClient.probeArchivePublishedDetails(
                    url.replace("A%2BB.mp3","A%20B.mp3"),()->false,scope,0);
            assertEquals(123,second.size);assertEquals(20000,second.duration);
            assertEquals(0,NetClient.probeArchivePublishedDetails(
                    url.replace("A%2BB.mp3","missing.mp3"),()->false,scope,0).size);
            assertEquals(List.of(endpoint),OPENED);assertFalse(media.inputOpened);
            assertEquals(json.getBytes(StandardCharsets.UTF_8).length,budget.used);
            assertEquals(0,ArchivePublishedMetadata.parse(ArchivePublishedMetadata.address(url.replace("news_fixture","other")),json).size);
            assertEquals(0,ArchivePublishedMetadata.parse(ArchivePublishedMetadata.address(url.replace("A%2BB.mp3","missing.mp3")),json).size);
            assertNull(ArchivePublishedMetadata.address(url.replace("archive.org","archive.org.invalid")));
        }finally{scope.close();}
    }
    @Test public void newsSourceScanAndOnlineSearchReadPublishedFileDetailsWithOptionalProbesOff() throws Exception {
        String audio="https://archive.org/download/news_runtime_fixture/Track.mp3";
        String endpoint="https://archive.org/metadata/news_runtime_fixture";
        String day=java.time.LocalDate.now().toString();
        String html="<div class='post-outer'><h3 class='post-title'>Runtime fixture</h3>"
                +"<time datetime='"+day+"T10:00:00+02:00'></time><div class='post-body'>"
                +"<p>[audio:<a href='"+audio+"'>Audio</a>]</p></div></div>";
        String json="{\"metadata\":{\"identifier\":\"news_runtime_fixture\"},\"files\":["
                +"{\"name\":\"Track.mp3\",\"size\":\"8164230\",\"length\":\"200.05\"}]}";
        for(boolean search:new boolean[]{false,true}){
            ROUTES.clear();OPENED.clear();
            FakeConnection details=response(endpoint,json,json.getBytes(StandardCharsets.UTF_8).length);
            details.contentType="application/json";
            FakeConnection media=response(audio,"unused",6);media.contentType="audio/mpeg";
            RecordingBudget quota=budget(10000);
            AppSettings settings=new AppSettings();
            settings.sourceNigun=settings.sourceBot=settings.sourceShmil=settings.driveEnabled=false;
            settings.sourceNews=true;settings.lookupSearchSizes=settings.lookupUpdateDetails=false;
            settings.continuousUpdates=false;settings.dateMode="recent";settings.lookbackDays=2;
            String previous=java.time.LocalDate.now().minusDays(10).toString();
            String unrelated="<div class='post-outer'><h3 class='post-title'>Outside requested date</h3>"
                    +"<time datetime='"+previous+"T10:00:00+02:00'></time><div class='post-body'>"
                    +"<a href='https://archive.org/download/old_runtime_fixture/Old.mp3'>Audio</a></div></div>";
            SourceRepository source=new SourceRepository(settings,()->false,(url,headers,limit,stop)->html+unrelated);
            SourceRepository.Result result=search?source.search("Runtime fixture"):source.load();
            // Old pages may enter the catalog; they must not cause file metadata requests.
            Song song=result.songs.stream().filter(row->audio.equals(row.url)).findFirst().orElse(null);
            assertNotNull(song);
            assertEquals("news",song.source);assertEquals(8164230,song.size);
            assertEquals(200050,song.durationMs);
            assertEquals("provider-catalog-metadata",song.fileInfoMethod);
            assertEquals(List.of(endpoint),OPENED);assertFalse(media.inputOpened);
            assertEquals(json.getBytes(StandardCharsets.UTF_8).length,quota.used);
        }
    }
    @Test public void driveMetadataUsesPublicHtmlAndNeverMedia() throws Exception {
        String id="abcdefghij123",media="https://drive.google.com/uc?id="+id;
        String viewer="https://drive.google.com/file/d/"+id+"/view";
        String html=driveHtml(id,1234567);
        FakeConnection view=response(viewer,html,html.getBytes(StandardCharsets.UTF_8).length);
        view.contentType="text/html";
        FakeConnection audio=response(media,"audio never read",16);
        audio.contentType="audio/mpeg";
        RecordingBudget budget=budget(10000);
        NetClient.HeaderDetails details=NetClient.probeAudioDetails(media,()->false);
        assertEquals(1234567,details.size);assertEquals(0,details.duration);
        assertEquals(List.of(viewer),OPENED);
        assertNull(view.header("Range"));assertFalse(audio.inputOpened);
        assertEquals(html.getBytes(StandardCharsets.UTF_8).length,budget.used);
        assertEquals(0,NetClient.publicDrivePreviewSize(html,"another-id"));
        assertEquals(0,NetClient.publicDrivePreviewSize(driveHtml(id,0),id));
        org.json.JSONArray archive=new org.json.JSONArray();
        archive.put(1,"Album.zip");archive.put(11,"application/zip");
        archive.put(25,new org.json.JSONArray().put(org.json.JSONObject.NULL).put(org.json.JSONObject.NULL).put("12345678"));
        archive.put(34,new org.json.JSONArray().put(org.json.JSONObject.NULL).put(org.json.JSONObject.NULL).put(new org.json.JSONArray().put(id)));
        assertEquals(12345678,NetClient.publicDrivePreviewSize("itemJson:"+archive,id));
        archive.put(1,"document.pdf");archive.put(11,"application/pdf");
        assertEquals(0,NetClient.publicDrivePreviewSize("itemJson:"+archive,id));
        archive.put(1,"Folder");archive.put(11,"application/vnd.google-apps.folder");
        assertEquals(0,NetClient.publicDrivePreviewSize("itemJson:"+archive,id));
    }
    @Test public void explicitDurationLookupUsesBoundedDriveAudioRangeAfterViewer() throws Exception{
        String id="durationFixture123",media="https://drive.google.com/uc?id="+id;
        String viewer="https://drive.google.com/file/d/"+id+"/view";
        long length=1000000;
        String html=driveHtml(id,length);
        FakeConnection view=response(viewer,html,html.getBytes(StandardCharsets.UTF_8).length);view.contentType="text/html";
        byte[] prefix=new byte[131072];
        prefix[0]=(byte)0xff;prefix[1]=(byte)0xfb;prefix[2]=(byte)0x90;prefix[3]=0;
        byte[] xing="Xing".getBytes(StandardCharsets.US_ASCII);System.arraycopy(xing,0,prefix,36,4);
        prefix[43]=1;prefix[46]=0x10;prefix[47]=0;
        FakeConnection audio=new FakeConnection(new URL(media),prefix,prefix.length);
        audio.status=206;audio.contentType="audio/mpeg";audio.contentRange="bytes 0-131071/"+length;ROUTES.put(media,audio);
        RecordingBudget budget=budget(200000);
        NetClient.HeaderDetails details=NetClient.probeMissingAudioDetails(media,()->false);
        assertEquals(length,details.size);assertTrue(details.duration>0);
        assertEquals(List.of(viewer,media),OPENED);
        assertEquals("bytes=0-131071",audio.header("Range"));
        assertEquals(prefix.length+html.getBytes(StandardCharsets.UTF_8).length,budget.used);
        assertTrue(audio.disconnected);
    }
    @Test public void redirectedDriveMetadataNeverOpensMediaTarget() throws Exception {
        String id="abcdefghij123",media="https://drive.usercontent.google.com/download?id="+id;
        String viewer="https://drive.google.com/file/d/"+id+"/view";
        FakeConnection first=redirect("https://example.test/redirect-to-drive",media);
        String html=driveHtml(id,99999);
        FakeConnection view=response(viewer,html,html.getBytes(StandardCharsets.UTF_8).length);
        view.contentType="text/html";
        FakeConnection audio=response(media,"never read",10);
        audio.contentType="audio/mpeg";
        budget(10000);
        NetClient.SizeProbeScope scope=new NetClient.SizeProbeScope();
        try {
            assertEquals(99999,NetClient.probeSearchDetails(first.getURL().toString(),()->false,scope,7000).size);
            assertEquals(List.of(first.getURL().toString(),viewer),OPENED);
            assertNull(view.header("Range"));assertFalse(audio.inputOpened);
        }finally{scope.close();}
        OPENED.clear();
        HttpURLConnection normal=NetClient.open(media,Collections.emptyMap());
        normal.disconnect();
        assertEquals(List.of(media),OPENED);
    }
    @Test public void exactAudioLengthUsesOnlyHeadersAndRejectsSliceSizeOrHtml() throws Exception {
        FakeConnection head = response("https://example.test/song.wav", "never read", 987654);
        head.contentType = "audio/wav";
        RecordingBudget budget = budget(100);
        assertEquals(987654, NetClient.probeAudioSize(head.getURL().toString(), () -> false));
        assertEquals("HEAD", head.getRequestMethod());
        assertFalse(head.inputOpened); assertEquals(0, head.body.bytesRead); assertEquals(0, budget.used);
        assertTrue(head.disconnected);
        FakeConnection partial = response("https://example.test/range", "x", 1);
        partial.status = 206; partial.contentType = "application/octet-stream";
        partial.contentRange = "bytes 0-0/12345678";
        assertEquals(12345678, NetClient.audioLength(partial, 206));
        partial.contentRange = "bytes 0-0/*";
        assertEquals(0, NetClient.audioLength(partial, 206));
        partial.contentType = "text/html";
        assertEquals(0, NetClient.audioLength(partial, 200));
        partial.contentType = "audio/mpeg"; partial.contentEncoding = "gzip";
        assertEquals(0, NetClient.audioLength(partial, 200));
    }

    @Test public void knownLengthChargesOnlyReceivedBytesAndNeedsNoEofReservation() throws Exception {
        FakeConnection connection = response("https://example.test/catalog", "abcdefg", 7);
        connection.body.chunkSize = 3;
        RecordingBudget budget = budget(7);

        assertEquals("abcdefg", get(connection, 100));
        assertEquals(7, budget.used);
        assertEquals(List.of(7), budget.requested);
        assertTrue(budget.refunds.isEmpty());
        assertEquals(3, connection.body.readCalls);
        assertEquals(0, connection.body.eofReads);
        assertTrue(connection.body.closed);
        assertTrue(connection.disconnected);
    }

    @Test public void compressedCatalogCountsWireBodyAndAnUnchangedResponseUsesNoBodyBytes() throws Exception {
        String url = "https://example.test/catalog-cached";
        String catalog = "<article data-title=\"שיר עם פרטים\">artist, duration, album</article>".repeat(400);
        java.io.ByteArrayOutputStream compressed = new java.io.ByteArrayOutputStream();
        try (java.util.zip.GZIPOutputStream stream = new java.util.zip.GZIPOutputStream(compressed)) {
            stream.write(catalog.getBytes(StandardCharsets.UTF_8));
        }
        byte[] compressedBytes = compressed.toByteArray();
        java.io.File directory = java.nio.file.Files.createTempDirectory("catalog-cache-test").toFile();
        try {
            CatalogCache cache = new CatalogCache(directory);
            FakeConnection first = new FakeConnection(new URL(url), compressedBytes, compressedBytes.length);
            first.contentEncoding = "gzip"; first.tag = "\"catalog-version-one\"";
            ROUTES.put(url, first);
            RecordingBudget budget = budget(compressedBytes.length);
            class Monitor implements NetClient.CatalogProgress {
                int chunks;
                public boolean getAsBoolean(){return false;}
                public void receivedBytes(){chunks++;}
            }
            Monitor monitor=new Monitor();
            assertEquals(catalog, cache.get(url, Collections.emptyMap(), 100_000, monitor));
            assertTrue(monitor.chunks > 0);
            monitor.chunks=0;
            assertEquals("gzip", first.header("Accept-Encoding"));
            assertEquals(compressedBytes.length, budget.used);

            FakeConnection unchanged = response(url, "unread", 6);
            unchanged.status = 304;
            assertEquals(catalog, cache.get(url, Collections.emptyMap(), 100_000, monitor));
            assertEquals(0, monitor.chunks);
            assertEquals(first.tag, unchanged.header("If-None-Match"));
            assertFalse(unchanged.inputOpened);
            assertEquals(compressedBytes.length, budget.used);
        } finally {
            for (java.io.File file : directory.listFiles()) file.delete();
            directory.delete();
        }
    }

    @Test public void unknownLengthKeepsReservationUntilEofAndRefundsRemainderOnce() throws Exception {
        FakeConnection connection = response("https://example.test/unknown", "catalog", -1);
        RecordingBudget budget = budget(40_000);

        assertEquals("catalog", get(connection, 100));
        assertEquals(7, connection.body.bytesRead);
        assertEquals(7, budget.used);
        assertEquals(List.of(40_000), budget.reserved);
        assertEquals(List.of(39_993), budget.refunds);
        assertEquals(1, connection.body.eofReads);
    }

    @Test public void failedReadRefundsKnownUnusedReservation() throws Exception {
        FakeConnection connection = response("https://example.test/failing", "abcdefghij", -1);
        connection.body.chunkSize = 3;
        connection.body.failAfter = 3;
        RecordingBudget budget = budget(40_000);

        IOException failure = assertThrows(IOException.class, () -> get(connection, 100));
        assertEquals("Synthetic read failure", failure.getMessage());
        assertTrue(DownloadFailurePolicy.isNetwork(failure)); assertFalse(DownloadFailurePolicy.isTechnical(failure));
        assertEquals(3, connection.body.bytesRead);
        assertEquals(3, budget.used);
        assertEquals(List.of(39_997), budget.refunds);
        assertTrue(connection.body.closed);
        assertTrue(connection.disconnected);
    }

    @Test public void unknownLengthCannotReadBeyondRemainingBudget() throws Exception {
        FakeConnection connection = response("https://example.test/large", "x".repeat(30_000), -1);
        RecordingBudget budget = budget(20_000);

        IOException failure = assertThrows(IOException.class, () -> get(connection, 40_000));
        assertTrue(failure.getMessage().contains("המכסה"));
        assertEquals(20_000, connection.body.bytesRead);
        assertEquals(20_000, budget.used);
        assertEquals(List.of(20_000, 0), budget.reserved);
        assertEquals(1, connection.body.readCalls);
        assertTrue(connection.disconnected);
    }

    @Test public void exhaustedBudgetDoesNotReadAnyResponseBody() throws Exception {
        FakeConnection connection = response("https://example.test/no-budget", "payload", -1);
        RecordingBudget budget = budget(0);

        assertThrows(IOException.class, () -> get(connection, 100));
        assertEquals(0, connection.body.bytesRead);
        assertEquals(0, connection.body.readCalls);
        assertEquals(0, budget.used);
    }

    @Test public void emptyKnownLengthResponseDoesNotConsumeBudget() throws Exception {
        FakeConnection connection = response("https://example.test/empty", "", 0);
        RecordingBudget budget = budget(0);

        assertEquals("", get(connection, 100));
        assertTrue(budget.reserved.isEmpty());
        assertEquals(0, connection.body.readCalls);
        assertTrue(connection.disconnected);
    }

    @Test public void truncatedKnownLengthIsRejectedAndOnlyReceivedBytesRemainCharged() throws Exception {
        FakeConnection connection = response("https://example.test/truncated", "abc", 8);
        RecordingBudget budget = budget(100);

        IOException failure = assertThrows(IOException.class, () -> get(connection, 100));
        assertEquals("Incomplete catalog response", failure.getMessage());
        assertTrue(DownloadFailurePolicy.isNetwork(failure)); assertFalse(DownloadFailurePolicy.isTechnical(failure));
        assertEquals(3, budget.used);
        assertEquals(List.of(8), budget.reserved);
        assertEquals(List.of(5), budget.refunds);
        assertEquals(1, connection.body.eofReads);
        assertTrue(connection.disconnected);
    }

    @Test public void declaredResponseAboveParserLimitIsRejectedBeforeReading() throws Exception {
        FakeConnection connection = response("https://example.test/declared-large", "0123456789", 10);
        RecordingBudget budget = budget(100);

        IOException failure = assertThrows(IOException.class, () -> get(connection, 5));
        assertEquals("Response exceeds catalog limit", failure.getMessage());
        assertTrue(DownloadFailurePolicy.isTechnical(failure)); assertEquals("response_size", DownloadFailurePolicy.kind(failure));
        assertFalse(connection.inputOpened);
        assertEquals(0, budget.used);
        assertTrue(connection.disconnected);
    }

    @Test public void unknownLengthAboveParserLimitIsRejectedAndReceivedBytesAreCharged() throws Exception {
        FakeConnection connection = response("https://example.test/stream-large", "0123456789", -1);
        connection.body.chunkSize = 4;
        RecordingBudget budget = budget(100);

        IOException failure = assertThrows(IOException.class, () -> get(connection, 5));
        assertEquals("Response exceeds catalog limit", failure.getMessage());
        assertEquals(6, connection.body.bytesRead);
        assertEquals(6, budget.used);
        assertTrue(connection.body.closed);
    }

    @Test public void httpFailureDoesNotParseOrChargeAnErrorPage() throws Exception {
        FakeConnection connection = response("https://example.test/forbidden", "error page", 10);
        connection.status = 403;
        RecordingBudget budget = budget(100);

        NetClient.HttpFailure failure = assertThrows(NetClient.HttpFailure.class, () -> get(connection, 100));
        assertEquals(403, failure.status);
        assertEquals("HTTP 403", failure.getMessage());
        assertTrue(DownloadFailurePolicy.isTechnical(failure)); assertFalse(DownloadFailurePolicy.isNetwork(failure));
        assertFalse(connection.inputOpened);
        assertEquals(0, budget.used);
        assertTrue(connection.disconnected);
    }

    @Test public void transportWrapperPreservesPartialTimeoutAndCancellationByteAccounting() throws Exception {
        for (InterruptedIOException interrupted : new InterruptedIOException[]{
                new SocketTimeoutException("partial network timeout"), new InterruptedIOException("partial cancellation")}) {
            FakeConnection connection = response("https://example.test/partial-" + interrupted.getClass().getSimpleName(), "x".repeat(100), 100);
            interrupted.bytesTransferred = 19; connection.body.interruptedRead = interrupted;
            RecordingBudget budget = budget(100);
            InterruptedIOException failure = assertThrows(InterruptedIOException.class, () -> get(connection, 100));
            assertSame("The transport boundary must preserve bytesTransferred and exception identity", interrupted, failure);
            assertEquals(19, connection.body.bytesRead); assertEquals(19, budget.used);
            assertEquals(List.of(81), budget.refunds);
            assertEquals(interrupted instanceof SocketTimeoutException, DownloadFailurePolicy.isNetwork(failure));
            assertFalse(DownloadFailurePolicy.isTechnical(failure));
            assertTrue(connection.body.closed); assertTrue(connection.disconnected);
        }
    }

    @Test public void redirectKeepsCredentialsOnSameOriginAndStripsThemOnDifferentOrigin() throws Exception {
        FakeConnection first = redirect("https://example.test/first", "/second");
        FakeConnection second = redirect("https://example.test/second", "https://other.test/file");
        FakeConnection third = response("https://other.test/file", "ok", 2);
        Map<String, String> headers = new HashMap<>();
        headers.put("X-Goog-Api-Key", "synthetic-key");
        headers.put("aUtHoRiZaTiOn", "Bearer synthetic-token");
        headers.put("Cookie", "synthetic-cookie");
        headers.put("X-Goog-Drive-Resource-Keys", "synthetic-id/synthetic-resource");
        headers.put("Range", "bytes=0-");

        assertEquals("ok", NetClient.getText(first.getURL().toString(), headers, 100, () -> false));
        for (FakeConnection connection : List.of(first, second)) {
            assertEquals("synthetic-key", connection.header("x-goog-api-key"));
            assertEquals("Bearer synthetic-token", connection.header("authorization"));
            assertEquals("synthetic-cookie", connection.header("cookie"));
            assertEquals("synthetic-id/synthetic-resource", connection.header("x-goog-drive-resource-keys"));
        }
        assertNull(third.header("X-Goog-Api-Key"));
        assertNull(third.header("Authorization"));
        assertNull(third.header("Cookie"));
        assertNull(third.header("X-Goog-Drive-Resource-Keys"));
        assertEquals("bytes=0-", third.header("Range"));
        assertEquals("synthetic-key", headers.get("X-Goog-Api-Key"));
        assertEquals(3, OPENED.size());
        assertTrue(first.disconnected && second.disconnected && third.disconnected);
    }

    @Test public void equivalentExplicitHttpsPortRetainsCredentials() throws Exception {
        FakeConnection first = redirect("https://example.test/start", "https://example.test:443/final");
        FakeConnection last = response("https://example.test:443/final", "ok", 2);

        assertEquals("ok", NetClient.getText(first.getURL().toString(),
                Map.of("X-Goog-Api-Key", "synthetic-key"), 100, () -> false));
        assertEquals("synthetic-key", last.header("X-Goog-Api-Key"));
    }

    @Test public void redirectDowngradeIsRejectedBeforeOpeningTheTarget() throws Exception {
        FakeConnection first = redirect("https://example.test/secure", "http://example.test/plain");

        IOException failure = assertThrows(IOException.class, () -> get(first, 100));
        assertEquals("Only public HTTPS addresses are supported", failure.getMessage());
        assertEquals(List.of("https://example.test/secure"), OPENED);
        assertTrue(first.disconnected);
    }

    @Test public void redirectChainIsBounded() throws Exception {
        for (int index = 0; index < 10; index++) redirect("https://example.test/hop/" + index, "/hop/" + (index + 1));

        IOException failure = assertThrows(IOException.class, () -> NetClient.getText(
                "https://example.test/hop/0", Collections.emptyMap(), 100, () -> false));
        assertEquals("Too many or invalid redirects", failure.getMessage());
        assertEquals(9, OPENED.size());
        assertFalse(OPENED.contains("https://example.test/hop/9"));
        for (String address : OPENED) assertTrue(ROUTES.get(address).disconnected);
    }

    @Test public void cancellationBetweenRedirectHopsNeverOpensSecondConnection() throws Exception {
        AtomicBoolean cancelled = new AtomicBoolean();
        FakeConnection first = redirect("https://example.test/before-cancel", "/after-cancel");
        first.onHeaders = () -> cancelled.set(true);
        FakeConnection second = response("https://example.test/after-cancel", "not read", 8);

        assertThrows(InterruptedIOException.class, () -> NetClient.getText(first.getURL().toString(),
                Collections.emptyMap(), 100, cancelled::get));
        assertEquals(1, OPENED.size());
        assertTrue(first.disconnected);
        assertFalse(second.inputOpened);
    }

    @Test public void cancellationBetweenBodyReadsDoesNotReserveAnotherBlock() throws Exception {
        AtomicBoolean cancelled = new AtomicBoolean();
        FakeConnection connection = response("https://example.test/cancel-body", "abcdef", -1);
        connection.body.chunkSize = 3;
        connection.body.afterRead = () -> cancelled.set(true);
        RecordingBudget budget = budget(100);

        assertThrows(InterruptedIOException.class, () -> NetClient.getText(connection.getURL().toString(),
                Collections.emptyMap(), 100, cancelled::get));
        assertEquals(3, connection.body.bytesRead);
        assertEquals(3, budget.used);
        assertEquals(1, budget.reserved.size());
        assertTrue(connection.body.closed);
        assertTrue(connection.disconnected);
    }

    @Test public void cancellationBeforeStartDoesNotOpenConnection() throws Exception {
        FakeConnection connection = response("https://example.test/already-cancelled", "unused", 6);

        assertThrows(InterruptedIOException.class, () -> NetClient.getText(connection.getURL().toString(),
                Collections.emptyMap(), 100, () -> true));
        assertTrue(OPENED.isEmpty());
        assertFalse(connection.inputOpened);
    }

    @Test public void cancelActiveAbortsConnectionBlockedWaitingForHeaders() throws Exception {
        FakeConnection connection = response("https://example.test/blocked-headers", "unused", 6);
        connection.headersEntered = new CountDownLatch(1);
        connection.headersReleased = new CountDownLatch(1);
        FutureTask<HttpURLConnection> task = new FutureTask<>(() -> NetClient.open(
                connection.getURL().toString(), Collections.emptyMap(), () -> false));
        Thread thread = new Thread(task, "fake-https-header-wait"); thread.setDaemon(true); thread.start();
        try {
            assertTrue("Request did not enter the bounded header wait", connection.headersEntered.await(2, TimeUnit.SECONDS));
            NetClient.cancelActive();
            ExecutionException failure = assertThrows(ExecutionException.class, () -> task.get(2, TimeUnit.SECONDS));
            assertTrue(failure.getCause() instanceof IOException);
            assertTrue(connection.disconnected);
            assertFalse(connection.inputOpened);
        } finally {
            connection.headersReleased.countDown();
            thread.interrupt(); thread.join(1_000);
        }
        assertFalse("Header request thread leaked after abort", thread.isAlive());
    }

    private static String get(FakeConnection connection, int maxBytes) throws IOException {
        return NetClient.getText(connection.getURL().toString(), Collections.emptyMap(), maxBytes, () -> false);
    }

    private static RecordingBudget budget(int limit) {
        RecordingBudget budget = new RecordingBudget(limit); NetClient.setBudget(budget); return budget;
    }

    private static FakeConnection response(String address, String content, long length) throws Exception {
        FakeConnection connection = new FakeConnection(new URL(address), content, length);
        ROUTES.put(address, connection); return connection;
    }

    private static FakeConnection redirect(String address, String target) throws Exception {
        FakeConnection connection = response(address, "", 0);
        connection.status = 302; connection.location = target; return connection;
    }

    private static final class RecordingBudget implements NetClient.Budget {
        final int limit;
        int used;
        final List<Integer> requested = new ArrayList<>(), reserved = new ArrayList<>(), refunds = new ArrayList<>();
        RecordingBudget(int limit) { this.limit = limit; }
        @Override public int reserve(int request) {
            requested.add(request);
            int amount = Math.min(request, Math.max(0, limit - used));
            used += amount; reserved.add(amount); return amount;
        }
        @Override public void refund(int unused) {
            assertTrue("Cannot refund a negative amount", unused >= 0);
            assertTrue("Refund exceeds the last reservation", unused <= reserved.get(reserved.size() - 1));
            used -= unused; refunds.add(unused);
        }
    }

    private static final class ProbeInput extends InputStream {
        final byte[] data;
        int position, bytesRead, readCalls, eofReads, chunkSize = Integer.MAX_VALUE, failAfter = Integer.MAX_VALUE;
        boolean closed;
        Runnable afterRead;
        InterruptedIOException interruptedRead;
        ProbeInput(byte[] data) { this.data = data; }
        @Override public int read() throws IOException {
            byte[] one = new byte[1]; return read(one, 0, 1) < 0 ? -1 : one[0] & 255;
        }
        @Override public int read(byte[] buffer, int offset, int length) throws IOException {
            readCalls++;
            if (closed) throw new IOException("Closed synthetic body");
            if (interruptedRead != null) {
                int count = Math.min(length, Math.min(data.length - position, Math.max(0, interruptedRead.bytesTransferred)));
                System.arraycopy(data, position, buffer, offset, count); position += count; bytesRead += count;
                throw interruptedRead;
            }
            if (position >= failAfter) throw new IOException("Synthetic read failure");
            if (position == data.length) { eofReads++; return -1; }
            if (length == 0) return 0;
            int count = Math.min(Math.min(length, chunkSize), Math.min(data.length - position, failAfter - position));
            System.arraycopy(data, position, buffer, offset, count);
            position += count; bytesRead += count;
            if (afterRead != null) afterRead.run();
            return count;
        }
        @Override public void close() { closed = true; }
    }

    private static final class FakeConnection extends HttpURLConnection {
        final ProbeInput body;
        final long declaredLength;
        final Map<String, String> sentHeaders = new ConcurrentHashMap<>();
        int status = 200;
        String location, contentType, contentRange, contentEncoding, tag;
        volatile boolean disconnected, inputOpened;
        Runnable onHeaders;
        CountDownLatch headersEntered, headersReleased;
        FakeConnection(URL url, String content, long length) {
            this(url, content.getBytes(StandardCharsets.UTF_8), length);
        }
        FakeConnection(URL url, byte[] content, long length) {
            super(url); body = new ProbeInput(content); declaredLength = length;
        }
        String header(String name) { return sentHeaders.get(name.toLowerCase(Locale.ROOT)); }
        @Override public void setRequestProperty(String name, String value) { sentHeaders.put(name.toLowerCase(Locale.ROOT), value); }
        @Override public int getResponseCode() throws IOException {
            if (onHeaders != null) onHeaders.run();
            if (headersEntered != null) {
                headersEntered.countDown();
                try {
                    if (!headersReleased.await(3, TimeUnit.SECONDS)) throw new IOException("Synthetic header wait timed out");
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt(); throw new InterruptedIOException("Synthetic header wait interrupted");
                }
            }
            if (disconnected) throw new IOException("Synthetic connection aborted");
            return status;
        }
        @Override public String getContentType() { return contentType; }
        @Override public String getHeaderField(String name) {
            return "Location".equalsIgnoreCase(name) ? location
                    : "Content-Range".equalsIgnoreCase(name) ? contentRange
                    : "Content-Encoding".equalsIgnoreCase(name) ? contentEncoding
                    : "ETag".equalsIgnoreCase(name) ? tag : null;
        }
        @Override public long getContentLengthLong() { return declaredLength; }
        @Override public InputStream getInputStream() throws IOException {
            if (disconnected) throw new IOException("Synthetic connection aborted");
            inputOpened = true; return body;
        }
        @Override public void disconnect() {
            disconnected = true;
            if (headersReleased != null) headersReleased.countDown();
        }
        @Override public boolean usingProxy() { return false; }
        @Override public void connect() { connected = true; }
    }
}
