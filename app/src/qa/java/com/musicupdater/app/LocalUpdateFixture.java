package com.musicupdater.app;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManagerFactory;

/**
 * QA-only real HTTPS server behind a localhost CONNECT proxy. The process routes
 * only the exact catalog and synthetic audio host here. Standard certificate and
 * hostname validation remain enabled. No third-party traffic is permitted.
 */
public final class LocalUpdateFixture implements AutoCloseable {
    public static final String CATALOG_HOST = "nigun.pages.dev";
    public static final String AUDIO_HOST = "music-updater-fixture.test";
    public final String pid = "manual-qa-" + UUID.randomUUID();
    public final String songId = "n:" + pid;
    public final String title = "Synthetic-" + pid;
    public final String artist = "Fixture Ensemble";
    public final String dateSongId = "n:" + pid + "-date-only";
    public final String dateTitle = "DateOnly-" + UUID.randomUUID();
    public final String filteredSongId = "n:" + pid + "-filtered-only";
    public final String filteredTitle = "Filtered-" + pid;
    public final byte[] wave = waveBytes(440);
    public final String sha256 = hexDigest(wave);
    public final byte[] alternateWave = waveBytes(660);
    public final String alternateSha256 = hexDigest(alternateWave);
    public final byte[] dateWave = waveBytes(880);
    public final String dateSha256 = hexDigest(dateWave);
    public volatile byte[] catalog;
    public volatile byte[] catalogApi;
    public final AtomicInteger catalogRequests = new AtomicInteger();
    public final AtomicInteger publicPageMetadataRequests = new AtomicInteger();
    /** Set up two separate provider items before releasing the HTTPS catalog. */
    public void addDuplicateSearchResult() throws Exception {
        org.jsoup.nodes.Document doc=org.jsoup.Jsoup.parse(new String(catalog,StandardCharsets.UTF_8));
        org.jsoup.nodes.Element copy=doc.selectFirst("article.song").clone();
        copy.selectFirst("button").attr("data-pid",pid+"-copy").attr("data-title","03. "+title+" (סינגל חדש)");
        copy.selectFirst("a").attr("href","https://"+AUDIO_HOST+"/alternate.wav");
        doc.body().appendChild(copy);
        String html=doc.outerHtml();
        catalog=html.getBytes(StandardCharsets.UTF_8);
        catalogApi=new org.json.JSONObject().put("count",doc.select("article.song").size())
                .put("html",html).put("done",true).toString().getBytes(StandardCharsets.UTF_8);
    }
    public volatile boolean publishDurationOnlyOnPublicPage;
    public final AtomicInteger audioRequests = new AtomicInteger();
    public final AtomicInteger audioMetadataRequests = new AtomicInteger();
    public final AtomicInteger activeMetadataRequests = new AtomicInteger();
    public final AtomicInteger audioStartedDuringMetadata = new AtomicInteger();
    public final AtomicInteger alternateAudioRequests = new AtomicInteger();
    public final AtomicInteger dateAudioRequests = new AtomicInteger();
    public final AtomicLong audioBytesWritten = new AtomicLong();
    public final AtomicLong catalogBytesWritten = new AtomicLong();
    public final List<String> audioRequestPaths = new CopyOnWriteArrayList<>();
    public final List<String> failures = new CopyOnWriteArrayList<>();
    public volatile int catalogStatus = 200;
    /** Fixed fixture routes only: deterministic HTTP failure or transport truncation. */
    public volatile int toneStatus = 200;
    public volatile boolean truncateTone;
    public volatile long bodyDelayMs;
    public final AtomicInteger activeAudioBodies=new AtomicInteger(),peakAudioBodies=new AtomicInteger();
    public volatile boolean resumeTone, changedRangeTag;
    public final AtomicInteger resumedRequests=new AtomicInteger();
    public final AtomicLong resumedOffset=new AtomicLong();
    private static final String TONE_TAG="\"fixture-tone-v1\"", CHANGED_TONE_TAG="\"fixture-tone-v2\"";
    private final CountDownLatch catalogGate = new CountDownLatch(1);
    private final CountDownLatch audioGate = new CountDownLatch(1);
    private final CountDownLatch metadataGate = new CountDownLatch(1);
    public volatile boolean holdMetadata;
    private final ServerSocket listener;
    private final SSLContext serverTls;
    private final ProxySelector previousProxy;
    private final SSLSocketFactory previousTls;
    private final HostnameVerifier previousHostnameVerifier;
    private final Set<Socket> sockets = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private final ExecutorService threads = Executors.newCachedThreadPool(r -> {
        Thread thread = new Thread(r, "local-update-fixture"); thread.setDaemon(true); return thread;
    });
    private volatile boolean closed, expectedDisconnect;

    public LocalUpdateFixture(InputStream caInput, InputStream certificateInput,
                              InputStream keyInput, String publicationDate) throws Exception {
        this(caInput, certificateInput, keyInput, publicationDate, false);
    }

    public LocalUpdateFixture(InputStream caInput, InputStream certificateInput,
                              InputStream keyInput, String publicationDate, boolean includeDateSearchSong) throws Exception {
        this(caInput, certificateInput, keyInput, publicationDate, includeDateSearchSong, false);
    }

    public LocalUpdateFixture(InputStream caInput, InputStream certificateInput,
                              InputStream keyInput, String publicationDate, boolean includeDateSearchSong,
                              boolean includeFilteredSong) throws Exception {
        CertificateFactory certificates = CertificateFactory.getInstance("X.509");
        Certificate ca = certificates.generateCertificate(caInput);
        Certificate certificate = certificates.generateCertificate(certificateInput);
        String keyText = new String(readAll(keyInput), StandardCharsets.US_ASCII)
                .replace("-----BEGIN PRIVATE KEY-----", "").replace("-----END PRIVATE KEY-----", "")
                .replaceAll("\\s", "");
        PrivateKey key = KeyFactory.getInstance("RSA").generatePrivate(
                new PKCS8EncodedKeySpec(Base64.getDecoder().decode(keyText)));
        KeyStore identity = KeyStore.getInstance(KeyStore.getDefaultType()); identity.load(null, null);
        identity.setKeyEntry("fixture", key, "public-test-fixture".toCharArray(), new Certificate[]{certificate, ca});
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(identity, "public-test-fixture".toCharArray());
        serverTls = SSLContext.getInstance("TLS"); serverTls.init(keys.getKeyManagers(), null, null);
        KeyStore trust = KeyStore.getInstance(KeyStore.getDefaultType()); trust.load(null, null);
        trust.setCertificateEntry("fixture-ca", ca);
        TrustManagerFactory trusted = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()); trusted.init(trust);
        SSLContext clientTls = SSLContext.getInstance("TLS"); clientTls.init(null, trusted.getTrustManagers(), null);
        String dateCard = includeDateSearchSong ? "<article class=\"song\" data-artist=\"" + artist + "\" data-date=\"" + publicationDate
                + "\"><button class=\"pp\" data-pid=\"" + pid + "-date-only\" data-title=\"" + dateTitle
                + "\"></button><a href=\"https://" + AUDIO_HOST + "/date-only.wav\">generated date-search audio</a>"
                + "<span class=\"d-greg\">" + publicationDate + "</span></article>" : "";
        String filteredCard = includeFilteredSong ? "<article class=\"song\" data-artist=\"" + artist + "\" data-date=\"" + publicationDate
                + "\"><button class=\"pp\" data-pid=\"" + pid + "-filtered-only\" data-title=\"" + filteredTitle
                + "\"></button><a href=\"https://" + AUDIO_HOST + "/alternate.wav\">generated excluded-title audio</a>"
                + "<span class=\"d-greg\">" + publicationDate + "</span></article>" : "";
        catalog = ("<!doctype html><html><body><article class=\"song\" data-artist=\"" + artist + "\" data-date=\"" + publicationDate
                + "\"><button class=\"pp\" data-pid=\"" + pid + "\" data-title=\"" + title
                + "\"></button><a href=\"https://" + AUDIO_HOST + "/tone.wav\">generated audio</a>"
                + "<span class=\"d-greg\">" + publicationDate + "</span></article>" + dateCard + filteredCard + "</body></html>")
                .getBytes(StandardCharsets.UTF_8);
        // Mirror the production JSON contract, including its explicit terminal
        // page flag. The fixture is deliberately smaller than one page.
        catalogApi=new org.json.JSONObject().put("count",org.jsoup.Jsoup.parse(new String(catalog,StandardCharsets.UTF_8)).select("article.song").size())
                .put("html",new String(catalog,StandardCharsets.UTF_8)).put("done",true).toString().getBytes(StandardCharsets.UTF_8);
        listener = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
        previousProxy = ProxySelector.getDefault();
        previousTls = HttpsURLConnection.getDefaultSSLSocketFactory();
        previousHostnameVerifier = HttpsURLConnection.getDefaultHostnameVerifier();
        InetSocketAddress proxy = new InetSocketAddress("127.0.0.1", listener.getLocalPort());
        ProxySelector.setDefault(new ProxySelector() {
            @Override public List<Proxy> select(URI uri) {
                if (!"https".equalsIgnoreCase(uri.getScheme()) || !allowedHost(uri.getHost())
                        || (uri.getPort() != -1 && uri.getPort() != 443))
                    throw new IllegalArgumentException("Network route is outside the isolated update fixture");
                return Collections.singletonList(new Proxy(Proxy.Type.HTTP, proxy));
            }
            @Override public void connectFailed(URI uri, SocketAddress address, IOException error) {
                failures.add("Proxy connection failed: " + error.getClass().getSimpleName());
            }
        });
        HttpsURLConnection.setDefaultSSLSocketFactory(clientTls.getSocketFactory());
        threads.execute(this::accept);
    }

    private static boolean allowedHost(String host) { return CATALOG_HOST.equals(host) || AUDIO_HOST.equals(host); }
    public void releaseCatalog() { catalogGate.countDown(); }
    public void releaseAudio() { audioGate.countDown(); }
    public void releaseMetadata() { metadataGate.countDown(); }
    public void expectCancelledConnection() { expectedDisconnect = true; }
    public boolean hostnameValidationUnchanged() { return HttpsURLConnection.getDefaultHostnameVerifier() == previousHostnameVerifier; }

    private void accept() {
        while (!closed) {
            try {
                Socket socket = listener.accept(); socket.setSoTimeout(20_000); sockets.add(socket);
                threads.execute(() -> serve(socket));
            } catch (IOException error) { if (!closed) failures.add("Accept: " + error); }
        }
    }

    private void serve(Socket raw) {
        try (Socket connection = raw) {
            String[] connect = headers(connection.getInputStream()).split("\\r\\n", 2)[0].split(" ");
            if (connect.length != 3 || !"CONNECT".equals(connect[0]) || !connect[1].endsWith(":443"))
                throw new IOException("Expected one HTTPS CONNECT request");
            String host = connect[1].substring(0, connect[1].length() - 4);
            if (!allowedHost(host)) throw new IOException("Unknown fixture host");
            connection.getOutputStream().write("HTTP/1.1 200 Connection Established\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            connection.getOutputStream().flush();
            try (SSLSocket tls = (SSLSocket) serverTls.getSocketFactory().createSocket(connection, host, 443, true)) {
                tls.setUseClientMode(false); tls.setSoTimeout(20_000); tls.startHandshake();
                String rawHeaders = headers(tls.getInputStream());
                String request = rawHeaders.split("\\r\\n", 2)[0];
                boolean metadataRange = request.startsWith("GET ") && java.util.regex.Pattern.compile("(?im)^Range:\\s*bytes=0-65535\\s*$").matcher(rawHeaders).find();
                OutputStream output = tls.getOutputStream();
                if (CATALOG_HOST.equals(host) && (request.startsWith("GET /api/songs?") || "GET / HTTP/1.1".equals(request))) {
                    boolean api=request.startsWith("GET /api/songs?");
                    boolean terminal=api&&!request.contains("offset=0&");
                    if(!terminal){
                        if(api)catalogRequests.incrementAndGet();else publicPageMetadataRequests.incrementAndGet();
                        await(catalogGate);
                    }
                    if (catalogStatus == 200) {
                        if(api){
                            if(terminal)throw new IOException("Requested a page after the fixture's terminal result");
                            respond(output,200,"application/json; charset=utf-8",catalogApi,false);
                            catalogBytesWritten.addAndGet(catalogApi.length);
                        } else {
                            byte[] page=catalog;
                            if(publishDurationOnlyOnPublicPage){
                                String html=new String(catalog,StandardCharsets.UTF_8);
                                String metadata="<span data-size-bytes='"+wave.length+"'>⏱ 0:10</span>";
                                page=html.replaceFirst("</article>",java.util.regex.Matcher.quoteReplacement(metadata+"</article>")).getBytes(StandardCharsets.UTF_8);
                            }
                            respond(output,200,"text/html; charset=utf-8",page,false);
                            catalogBytesWritten.addAndGet(page.length);
                        }
                    }
                    else respond(output, catalogStatus, "text/plain", "Synthetic source failure".getBytes(StandardCharsets.US_ASCII), false);
                } else if (AUDIO_HOST.equals(host) && (request.startsWith("HEAD ") || metadataRange)) {
                    String path = request.split(" ",3)[1];
                    byte[] audio = "/tone.wav".equals(path) ? wave
                            : "/alternate.wav".equals(path) ? alternateWave
                            : "/date-only.wav".equals(path) ? dateWave : null;
                    if (audio == null) throw new IOException("Unknown fixture metadata path");
                    activeMetadataRequests.incrementAndGet();
                    audioMetadataRequests.incrementAndGet();
                    try {
                        if (holdMetadata) await(metadataGate);
                        if (metadataRange) {
                            // The resolver reads only a bounded prefix, not a
                            // complete audio transfer. Count it separately.
                            int length=Math.min(65536,audio.length-1);
                            if(length<=0)throw new IOException("Fixture audio too short for prefix");
                            output.write(("HTTP/1.1 206 Partial Content\r\nContent-Type: audio/wav\r\nContent-Length: "+length
                                    +"\r\nContent-Range: bytes 0-"+(length-1)+"/"+audio.length+"\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                            output.write(audio,0,length);
                        } else output.write(("HTTP/1.1 200 OK\r\nContent-Type: audio/wav\r\nContent-Length: " + audio.length
                                + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                        output.flush();
                    } finally {activeMetadataRequests.decrementAndGet();}
                } else if (AUDIO_HOST.equals(host) && "GET /tone.wav HTTP/1.1".equals(request)) {
                    audioRequestPaths.add("/tone.wav");
                    if(activeMetadataRequests.get()>0)audioStartedDuringMetadata.incrementAndGet();
                    audioRequests.incrementAndGet();
                    if (toneStatus != 200) respond(output, toneStatus, "text/plain", "Synthetic audio failure".getBytes(StandardCharsets.US_ASCII), false);
                    else if (truncateTone) {
                        output.write(("HTTP/1.1 200 OK\r\nContent-Type: audio/wav\r\nContent-Length: " + wave.length
                                + (resumeTone?"\r\nETag: "+TONE_TAG:"")
                                + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                        output.write(wave, 0, 32768); output.flush(); audioBytesWritten.addAndGet(32768);
                    } else if(resumeTone){
                        java.util.regex.Matcher range=java.util.regex.Pattern.compile("(?im)^Range:\\s*bytes=([0-9]+)-\\s*$").matcher(rawHeaders);
                        byte[] body=changedRangeTag?alternateWave:wave;
                        String tag=changedRangeTag?CHANGED_TONE_TAG:TONE_TAG;
                        if(range.find()){
                            int offset=Integer.parseInt(range.group(1));
                            if(offset<=0||offset>=body.length||!rawHeaders.toLowerCase(java.util.Locale.ROOT).contains(("If-Range: "+TONE_TAG).toLowerCase(java.util.Locale.ROOT)))
                                throw new IOException("Unverified fixture resume request");
                            resumedRequests.incrementAndGet();resumedOffset.set(offset);
                            output.write(("HTTP/1.1 206 Partial Content\r\nContent-Type: audio/wav\r\nETag: "+tag
                                    +"\r\nContent-Range: bytes "+offset+"-"+(body.length-1)+"/"+body.length
                                    +"\r\nContent-Length: "+(body.length-offset)+"\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                            output.write(body,offset,body.length-offset);output.flush();audioBytesWritten.addAndGet(body.length-offset);
                        }else{
                            output.write(("HTTP/1.1 200 OK\r\nContent-Type: audio/wav\r\nETag: "+tag
                                    +"\r\nContent-Length: "+body.length+"\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                            output.write(body);output.flush();audioBytesWritten.addAndGet(body.length);
                        }
                    } else respond(output, 200, "audio/wav", wave, true);
                } else if (AUDIO_HOST.equals(host) && "GET /alternate.wav HTTP/1.1".equals(request)) {
                    audioRequestPaths.add("/alternate.wav");
                    audioRequests.incrementAndGet(); alternateAudioRequests.incrementAndGet();
                    respond(output, 200, "audio/wav", alternateWave, true);
                } else if (AUDIO_HOST.equals(host) && "GET /date-only.wav HTTP/1.1".equals(request)) {
                    audioRequestPaths.add("/date-only.wav");
                    audioRequests.incrementAndGet(); dateAudioRequests.incrementAndGet();
                    respond(output, 200, "audio/wav", dateWave, true);
                } else throw new IOException("Unknown fixture path or method");
            }
        } catch (Exception error) {
            if (!closed && !expectedDisconnect) failures.add(error.getClass().getSimpleName() + ": " + error.getMessage());
        } finally { sockets.remove(raw); }
    }

    private void respond(OutputStream output, int code, String type, byte[] body, boolean audio) throws Exception {
        String header = "HTTP/1.1 " + code + (code == 200 ? " OK" : " Synthetic failure") + "\r\n"
                + "Content-Type: " + type + "\r\nContent-Length: " + body.length + "\r\nConnection: close\r\n\r\n";
        output.write(header.getBytes(StandardCharsets.US_ASCII));
        if (!audio) { output.write(body); output.flush(); return; }
        int active=activeAudioBodies.incrementAndGet();
        peakAudioBodies.accumulateAndGet(active,Math::max);
        try{
            int first = Math.min(32_768, body.length);
            output.write(body, 0, first); output.flush(); audioBytesWritten.addAndGet(first);
            await(audioGate);
            if(bodyDelayMs>0)Thread.sleep(bodyDelayMs);
            output.write(body, first, body.length - first); output.flush(); audioBytesWritten.addAndGet(body.length - first);
        }finally{activeAudioBodies.decrementAndGet();}
    }

    private static void await(CountDownLatch gate) throws Exception {
        if (!gate.await(35, TimeUnit.SECONDS)) throw new IOException("Fixture response gate timed out");
    }
    private static String headers(InputStream input) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        int marker = 0;
        while (bytes.size() < 16_384) {
            int value = input.read(); if (value < 0) throw new IOException("Incomplete request headers");
            bytes.write(value);
            marker = (marker << 8) | value;
            if (marker == 0x0d0a0d0a) return new String(bytes.toByteArray(), StandardCharsets.US_ASCII);
        }
        throw new IOException("Fixture request headers exceed limit");
    }
    private static byte[] readAll(InputStream input) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(); byte[] buffer = new byte[4096]; int count;
        while ((count = input.read(buffer)) >= 0) { if (count > 0) out.write(buffer, 0, count); }
        return out.toByteArray();
    }
    private static byte[] waveBytes(int frequency) {
        int samples = 80_000, bytes = samples * 2;
        ByteBuffer wave = ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN);
        wave.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36 + bytes).put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII));
        wave.putInt(16).putShort((short) 1).putShort((short) 1).putInt(8000).putInt(16000).putShort((short) 2).putShort((short) 16);
        wave.put("data".getBytes(StandardCharsets.US_ASCII)).putInt(bytes);
        for (int sample = 0; sample < samples; sample++) wave.putShort((short) (2000 * Math.sin(sample * 2 * Math.PI * frequency / 8000)));
        return wave.array();
    }
    private static String hexDigest(byte[] bytes) {
        try {
            StringBuilder text = new StringBuilder();
            for (byte b : MessageDigest.getInstance("SHA-256").digest(bytes)) text.append(String.format(java.util.Locale.ROOT, "%02x", b & 255));
            return text.toString();
        } catch (Exception impossible) { throw new IllegalStateException(impossible); }
    }
    @Override public void close() throws Exception {
        closed = true; releaseCatalog(); releaseAudio(); releaseMetadata();
        try {
            listener.close();
            for (Socket socket : sockets) try { socket.close(); } catch (IOException ignored) { }
        } finally {
            threads.shutdownNow();
            try { threads.awaitTermination(3, TimeUnit.SECONDS); }
            finally {
                HttpsURLConnection.setDefaultSSLSocketFactory(previousTls);
                ProxySelector.setDefault(previousProxy);
            }
        }
    }
}
