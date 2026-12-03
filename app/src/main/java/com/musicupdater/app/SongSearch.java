package com.musicupdater.app;

import org.json.JSONObject;
import java.text.Normalizer;
import java.time.LocalDate;
import java.util.Locale;

/** Independent name/artist or date-range search. Input is never used as a file or directory name. */
public final class SongSearch {
    public static final int MAX_QUERY_CHARS = 256;
    private static final String DATE_PREFIX = "\u001edates:";
    private SongSearch() {}

    /** Date searches are selected by an explicit payload mode, never guessed from a typed name. */
    public static String parseRequest(JSONObject payload) {
        if (payload == null) throw new UserMessage.Input(AppText.song_search_parse_request);
        String mode = payload.optString("mode", "name");
        if ("name".equals(mode)) return validateQuery(payload.optString("query", ""));
        if (!"dates".equals(mode)) throw new UserMessage.Input(AppText.song_search_parse_request_2);
        return validateRequestKey(DATE_PREFIX + payload.optString("dateFrom", "") + ":" + payload.optString("dateTo", ""));
    }

    public static String validateRequestKey(String value) {
        if (value != null && value.startsWith(DATE_PREFIX)) {
            String dates = value.substring(DATE_PREFIX.length());
            if (!dates.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}:[0-9]{4}-[0-9]{2}-[0-9]{2}"))
                throw new UserMessage.Input(AppText.song_search_illegal_argument_exception);
            try {
                LocalDate from = LocalDate.parse(dates.substring(0, 10)), to = LocalDate.parse(dates.substring(11));
                if (from.isAfter(to)) throw new IllegalArgumentException();
            } catch (RuntimeException invalid) {
                throw new UserMessage.Input(AppText.app_settings_illegal_argument_exception_13);
            }
            return value;
        }
        return validateQuery(value);
    }

    public static boolean isDateRequest(String value) { return value != null && value.startsWith(DATE_PREFIX); }
    public static String dateFrom(String value) {
        String key = validateRequestKey(value); return isDateRequest(key) ? key.substring(DATE_PREFIX.length(), DATE_PREFIX.length() + 10) : "";
    }
    public static String dateTo(String value) {
        String key = validateRequestKey(value); return isDateRequest(key) ? key.substring(DATE_PREFIX.length() + 11) : "";
    }
    public static String displayQuery(String value) { return isDateRequest(value) ? "" : value == null ? "" : value; }

    public static String validateQuery(String value) {
        if (value == null) throw new UserMessage.Input(AppText.song_search_validate_query);
        // Check before trim: the internal date prefix must never become a normal query.
        for (int i = 0; i < value.length(); i++)
            if (Character.isISOControl(value.charAt(i)))
                throw new UserMessage.Input(AppText.song_search_illegal_argument_exception_2);
        String query = value.trim();
        if (query.isEmpty() || query.length() > MAX_QUERY_CHARS)
            throw new UserMessage.Input(AppText.song_search_illegal_argument_exception_3);
        if (normalize(query).isEmpty())
            throw new UserMessage.Input(AppText.song_search_validate_query);
        return query;
    }

    static String normalize(String value) {
        return Normalizer.normalize(value == null ? "" : value, Normalizer.Form.NFKD)
                .replaceAll("\\p{M}+", "").toLowerCase(Locale.ROOT)
                .replaceAll("[^\\p{L}\\p{N}]+", " ").trim();
    }

    static final class Query {
        private final String[] tokens;
        Query(String query) { tokens = normalize(validateQuery(query)).split(" +"); }
        boolean matches(String title, String artist) { return matchesWords(normalize(title+" "+artist)); }
        boolean matches(Song song) { return matchesWords(CatalogAnalysis.words(song)); }
        private boolean matchesWords(String text) {
            for (String token : tokens) if (!text.contains(token)) return false;
            return true;
        }
    }
}
