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

    /** The restricted option allows unmetered Wi-Fi or Ethernet, including desktop runtimes. */
    public static boolean networkAllowed(boolean restricted, boolean internet, boolean unmetered,
                                         boolean wifi, boolean ethernet) {
        return internet && (!restricted || (unmetered && (wifi || ethernet)));
    }

    public static boolean inWindow(LocalTime now, String start, String end) {
        LocalTime a = LocalTime.parse(start), b = LocalTime.parse(end);
        if (a.equals(b)) return true;
        return a.isBefore(b) ? !now.isBefore(a) && now.isBefore(b)
                : !now.isBefore(a) || now.isBefore(b);
    }

    public static boolean inDateRange(long date, long earliest, long latest, boolean includeUnknown) {
        return date <= 0 ? includeUnknown : date >= earliest && date <= latest;
    }

    /** A monthly archive overlaps the requested range; unknown Bot rows never widen it. */
    public static boolean inDateRange(Song song, long earliest, long latest, boolean includeUnknown) {
        if (song == null || earliest > latest) return false;
        // Drive creation and modification are separate events, never a continuous interval.
        if ("drive".equals(song.source) && song.driveModifiedDate > 0
                && inDateRange(song.driveModifiedDate, earliest, latest, false)) return true;
        if (song.date <= 0) return includeUnknown && !"bot".equals(song.source);
        return song.date <= latest && Math.max(song.date, song.dateEnd) >= earliest;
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
        // Windows treats these names as devices even when a file extension is appended.
        if (windowsDeviceName(n)) n = "_" + n;
        // Leave room for a content-identity suffix and extension on 255-byte filesystems.
        while (n.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 170)
            n = n.substring(0, n.offsetByCodePoints(n.length(), -1));
        return n;
    }

    static boolean windowsDeviceName(String value) {
        return value != null && value.matches("(?i)^(?:CON|PRN|AUX|NUL|COM[1-9¹²³]|LPT[1-9¹²³])(?:\\..*)?$");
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
        return DateTimeFormatter.ofPattern("MM-uuuu", Locale.ROOT)
                .format(java.time.Instant.ofEpochMilli(timestamp).atZone(zone));
    }

    public static long remaining(long limit, long used) { return Math.max(0L, limit - Math.max(0L, used)); }
}
