package com.musicupdater.app;

import java.net.URI;
import java.text.Normalizer;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/** Pure policy functions shared by scheduling, downloads, and unit tests. */
public final class CoreRules {
    private CoreRules() {}

    public static boolean inWindow(LocalTime now, String start, String end) {
        LocalTime a = LocalTime.parse(start), b = LocalTime.parse(end);
        if (a.equals(b)) return true;
        return a.isBefore(b) ? !now.isBefore(a) && now.isBefore(b)
                : !now.isBefore(a) || now.isBefore(b);
    }

    public static boolean inDateRange(long date, long earliest, long latest, boolean includeUnknown) {
        return date <= 0 ? includeUnknown : date >= earliest && date <= latest;
    }

    public static long startOfDay(String date, ZoneId zone) {
        return LocalDate.parse(date).atStartOfDay(zone).toInstant().toEpochMilli();
    }

    public static long endOfDay(String date, ZoneId zone) {
        return LocalDate.parse(date).plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() - 1;
    }

    public static String normalizedName(String value) {
        String n = Normalizer.normalize(value == null ? "" : value, Normalizer.Form.NFKD);
        return n.replaceAll("\\p{M}", "").toLowerCase(Locale.ROOT)
                .replaceAll("[^\\p{L}\\p{N}]", "");
    }

    public static String safeName(String value) {
        String n = Normalizer.normalize(value == null ? "" : value, Normalizer.Form.NFC)
                .replaceAll("[\\p{Cntrl}\\p{Cf}\\\\/:*?\"<>|]", " ")
                .replaceAll("\\s+", " ").replaceAll("^[. ]+|[. ]+$", "");
        if (n.isEmpty()) n = "Music";
        // Leave room for a content-identity suffix and extension on 255-byte filesystems.
        while (n.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 170)
            n = n.substring(0, n.offsetByCodePoints(n.length(), -1));
        return n;
    }

    public static String canonicalUrl(String value) {
        try {
            URI uri = new URI(value).normalize();
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null) return "";
            String host = uri.getHost().toLowerCase(Locale.ROOT);
            // Keep queries: query values can identify different audio files.
            if (uri.getUserInfo() != null) return "";
            String port = uri.getPort() == -1 || uri.getPort() == 443 ? "" : ":" + uri.getPort();
            return "https://" + host + port + (uri.getRawPath() == null ? "" : uri.getRawPath())
                    + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
        } catch (Exception ignored) { return ""; }
    }

    public static String gregorianMonth(long timestamp, ZoneId zone) {
        return DateTimeFormatter.ofPattern("uuuu-MM", Locale.ROOT)
                .format(java.time.Instant.ofEpochMilli(timestamp).atZone(zone));
    }

    public static long remaining(long limit, long used) { return Math.max(0L, limit - Math.max(0L, used)); }
}
