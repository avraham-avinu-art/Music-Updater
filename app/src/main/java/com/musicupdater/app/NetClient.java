package com.musicupdater.app;

import java.io.ByteArrayOutputStream;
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

    public static final class HttpFailure extends IOException {
        public final int status;
        public HttpFailure(int status) { super("HTTP " + status); this.status = status; }
    }

    public static HttpURLConnection open(String address, Map<String, String> requestHeaders) throws IOException {
        return open(address, requestHeaders, () -> false);
    }
    public static HttpURLConnection open(String address, Map<String, String> requestHeaders, BooleanSupplier cancelled) throws IOException {
        URL url = validatedUrl(address);
        Map<String, String> headers = new HashMap<>(requestHeaders == null ? Collections.emptyMap() : requestHeaders);
        for (int redirect = 0; redirect <= 8; redirect++) {
            checkCancelled(cancelled);
            HttpURLConnection connection = (HttpURLConnection) url.openConnection();
            currentConnection = connection;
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
                    throw new IOException("Invalid request header");
                }
                connection.setRequestProperty(entry.getKey(), entry.getValue());
            }
            final int code;
            try { code = connection.getResponseCode(); }
            catch (IOException failure) { connection.disconnect(); throw failure; }
            if (code != 301 && code != 302 && code != 303 && code != 307 && code != 308) return connection;
            String location = connection.getHeaderField("Location");
            connection.disconnect();
            if (location == null || redirect == 8) throw new IOException("Too many or invalid redirects");
            URL next = validatedUrl(new URL(url, location).toString());
            headers = headersAfterRedirect(url, next, headers);
            url = next;
        }
        throw new IOException("Too many redirects");
    }

    public static String getText(String address, Map<String, String> headers, int maxBytes,
                                 BooleanSupplier cancelled) throws IOException {
        if (maxBytes <= 0) throw new IllegalArgumentException("maxBytes must be positive");
        checkCancelled(cancelled);
        HttpURLConnection connection = open(address, headers, cancelled);
        try {
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) throw new HttpFailure(status);
            if (connection.getContentLengthLong() > maxBytes) throw new IOException("Response exceeds catalog limit");
            try (InputStream input = connection.getInputStream();
                 ByteArrayOutputStream output = new ByteArrayOutputStream(Math.min(maxBytes, 32_768))) {
                byte[] buffer = new byte[16_384];
                int count; Budget budget = BUDGET.get(); long expected = connection.getContentLengthLong();
                while (true) {
                    checkCancelled(cancelled);
                    if (expected >= 0 && output.size() == expected) break;
                    int requested = (int)Math.min(buffer.length, expected >= 0 ? expected - output.size() : buffer.length);
                    int reserved = budget == null ? requested : budget.reserve(requested);
                    if (reserved <= 0) throw new IOException("המכסה היומית נוצלה בזמן קריאת רשימת העדכונים");
                    count = input.read(buffer, 0, reserved);
                    if (budget != null) budget.refund(count < 0 ? reserved : reserved - count);
                    if (count < 0) break;
                    if (count > maxBytes - output.size()) throw new IOException("Response exceeds catalog limit");
                    output.write(buffer, 0, count);
                }
                checkCancelled(cancelled);
                if (expected >= 0 && output.size() != expected) throw new IOException("Incomplete catalog response");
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
        URL url = new URL(address);
        String host = url.getHost().toLowerCase(Locale.ROOT);
        if (!"https".equalsIgnoreCase(url.getProtocol()) || host.isEmpty()
                || url.getUserInfo() != null || (url.getPort() != -1 && url.getPort() != 443)
                || host.equals("localhost") || host.endsWith(".localhost") || host.endsWith(".local")
                || host.equals("[::1]") || host.equals("0.0.0.0") || host.startsWith("127.")) {
            throw new IOException("Only public HTTPS addresses are supported");
        }
        return url;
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
