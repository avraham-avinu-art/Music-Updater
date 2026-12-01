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
    private static volatile HttpURLConnection currentConnection;
    public static void setBudget(Budget budget) { if (budget == null) BUDGET.remove(); else BUDGET.set(budget); }
    public static void cancelActive() { HttpURLConnection connection = currentConnection; if (connection != null) connection.disconnect(); }

    public static final class HttpFailure extends DownloadFailurePolicy.TechnicalException {
        public final int status;
        public HttpFailure(int status) { this(status, "HTTP " + status); }
        public HttpFailure(int status, String message) { super("http", message); this.status = status; }
    }

    public static HttpURLConnection open(String address, Map<String, String> requestHeaders) throws IOException {
        return open(address, requestHeaders, () -> false);
    }
    public static HttpURLConnection open(String address, Map<String, String> requestHeaders, BooleanSupplier cancelled) throws IOException {
        return openInternal(address, requestHeaders, cancelled, true);
    }
    static HttpURLConnection openDetached(String address, Map<String,String> headers, BooleanSupplier cancelled) throws IOException {
        return openInternal(address, headers, cancelled, false);
    }
    private static HttpURLConnection openInternal(String address, Map<String,String> requestHeaders, BooleanSupplier cancelled, boolean tracked) throws IOException {
        URL url = validatedUrl(address);
        Map<String, String> headers = new HashMap<>(requestHeaders == null ? Collections.emptyMap() : requestHeaders);
        for (int redirect = 0; redirect <= 8; redirect++) {
            if (tracked) UpdatePause.await(cancelled);
            checkCancelled(cancelled);
            final HttpURLConnection connection;
            try { connection = (HttpURLConnection) url.openConnection(); }
            catch (IOException failure) { throw networkFailure(failure); }
            if (tracked) currentConnection = connection;
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(15_000);
            connection.setReadTimeout(30_000);
            connection.setUseCaches(false);
            connection.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) AppleWebKit/537.36 MusicUpdater/1.0");
            connection.setRequestProperty("Accept-Encoding", "identity");
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                if (entry.getKey().contains("\r") || entry.getKey().contains("\n")
                        || entry.getValue().contains("\r") || entry.getValue().contains("\n")) {
                    connection.disconnect();
                    throw new DownloadFailurePolicy.TechnicalException("request", "Invalid request header");
                }
                connection.setRequestProperty(entry.getKey(), entry.getValue());
            }
            final int code;
            try { code = responseCode(connection); }
            catch (IOException failure) { connection.disconnect(); throw failure; }
            if (code != 301 && code != 302 && code != 303 && code != 307 && code != 308) return connection;
            String location = connection.getHeaderField("Location");
            connection.disconnect();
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

    public static String getText(String address, Map<String, String> headers, int maxBytes,
                                 BooleanSupplier cancelled) throws IOException {
        if (maxBytes <= 0) throw new IllegalArgumentException("maxBytes must be positive");
        checkCancelled(cancelled);
        HttpURLConnection connection = open(address, headers, cancelled);
        try {
            int status = responseCode(connection);
            if (status < 200 || status >= 300) throw new HttpFailure(status);
            if (connection.getContentLengthLong() > maxBytes) throw new DownloadFailurePolicy.TechnicalException("response_size", "Response exceeds catalog limit");
            long expected = connection.getContentLengthLong();
            try (InputStream input = responseBody(connection);
                 TransferReader reader = new TransferReader(input, BUDGET.get(), expected,
                         "המכסה שנבחרה נוצלה בזמן טעינת רשימת השירים");
                 ByteArrayOutputStream output = new ByteArrayOutputStream(Math.min(maxBytes, 32_768))) {
                byte[] buffer = new byte[TransferReader.BLOCK_BYTES];
                int count;
                while (true) {
                    UpdatePause.await(cancelled);
                    checkCancelled(cancelled);
                    // At most one byte beyond the parser limit is needed to
                    // reject an unknown-length oversized response.
                    int requested = (int)Math.min(buffer.length, (long)maxBytes - output.size() + 1);
                    count = reader.read(buffer, requested);
                    if (count < 0) break;
                    if (count > maxBytes - output.size()) throw new DownloadFailurePolicy.TechnicalException("response_size", "Response exceeds catalog limit");
                    output.write(buffer, 0, count);
                }
                checkCancelled(cancelled);
                if (expected >= 0 && output.size() != expected)
                    throw new DownloadFailurePolicy.NetworkException("Incomplete catalog response", new EOFException("Response ended before Content-Length"));
                return new String(output.toByteArray(), StandardCharsets.UTF_8);
            }
        } finally { connection.disconnect(); if (currentConnection == connection) currentConnection = null; }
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
