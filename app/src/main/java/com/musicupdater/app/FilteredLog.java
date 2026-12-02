package com.musicupdater.app;

import org.json.JSONArray;
import org.json.JSONObject;

/** A title-rule skip from an ordinary update; retries keep normal duplicate and network checks. */
public final class FilteredLog {
    public static final int MAX_EVENTS = 5000;
    public static final int PAGE_LIMIT = 500;
    public final long id, createdAt;
    public final Song song;
    public final String word, reason, origin, resolution, retryUri, filterKind;
    private final String songJson;

    FilteredLog(long id, Song song, long createdAt, String word, String reason, String origin, String resolution, String retryUri) {
        this(id, song, createdAt, word, reason, origin, resolution, retryUri, "word");
    }
    FilteredLog(long id, Song song, long createdAt, String word, String reason, String origin, String resolution, String retryUri, String filterKind) {
        this.filterKind = filterKind;
        this.id = id; this.songJson = song.toJson().toString(); this.song = snapshotSong(); this.createdAt = createdAt;
        this.word = text(word); this.reason = text(reason); this.origin = text(origin); this.resolution = text(resolution); this.retryUri = text(retryUri);
    }
    public Song snapshotSong() {
        try { return Song.fromJson(new JSONObject(songJson)); }
        catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
    }
    public String retryBlockedReason(AppSettings settings) {
        if ("existing".equals(resolution)) return AppText.failure_log_retry_blocked_reason;
        if (!"blocked".equals(resolution)) return AppText.duplicate_log_retry_blocked_reason;
        return DuplicateLog.sourceBlockedReason(snapshotSong(), settings);
    }
    public JSONObject toJson(AppSettings settings) {
        try {
            JSONObject incoming = DuplicateLog.sanitizedSong(snapshotSong()); String blocked = retryBlockedReason(settings);
            return new JSONObject(incoming.toString()).put("song", incoming).put("eventId", id).put("createdAt", createdAt)
                    .put("word", word).put("filterKind", filterKind).put("reason", reason).put("origin", origin).put("resolution", resolution)
                    .put("retryAvailable", blocked.isEmpty()).put("retryBlockedReason", blocked)
                    .put("updateBlockedByWord", TitleFilter.matchedWord(incoming.optString("title", ""), settings.excludedTitleWords));
        } catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
    }
    private static String text(String value) { return value == null ? "" : value; }

    public static final class Page {
        public final JSONArray rows;
        public final JSONObject info;
        Page(JSONArray rows, String query, int total) {
            this.rows = rows;
            try { info = new JSONObject().put("query", query).put("total", total).put("returned", rows.length())
                    .put("truncated", total > rows.length()).put("limit", PAGE_LIMIT).put("retainedLimit", MAX_EVENTS); }
            catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
        }
    }
}
