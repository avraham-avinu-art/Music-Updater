package com.musicupdater.app;

import org.json.JSONArray;
import org.json.JSONObject;

/** A bounded journal entry created only after repeated technical failures. */
public final class FailureLog {
    public static final int MAX_ATTEMPTS = 3;
    public static final int MAX_EVENTS = 5000;
    public static final int PAGE_LIMIT = 500;
    public final long id, createdAt;
    public final int attempts;
    public final Song song;
    public final String reason, kind, origin, resolution, retryUri;
    private final String songJson;

    FailureLog(long id, Song song, long createdAt, int attempts, String reason, String kind,
               String origin, String resolution, String retryUri) {
        this.id = id; this.songJson = song.toJson().toString(); this.song = snapshotSong();
        this.createdAt = createdAt; this.attempts = attempts; this.reason = text(reason); this.kind = text(kind);
        this.origin = text(origin); this.resolution = text(resolution); this.retryUri = text(retryUri);
    }
    public Song snapshotSong() {
        try { return Song.fromJson(new JSONObject(songJson)); }
        catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
    }
    public String retryBlockedReason(AppSettings settings) {
        if ("existing".equals(resolution)) return AppText.failure_log_retry_blocked_reason;
        if (!"failed".equals(resolution)) return AppText.duplicate_log_retry_blocked_reason;
        return DuplicateLog.sourceBlockedReason(snapshotSong(), settings);
    }
    public JSONObject toJson(AppSettings settings) {
        try {
            JSONObject incoming = DuplicateLog.sanitizedSong(snapshotSong());
            String blocked = retryBlockedReason(settings);
            return new JSONObject(incoming.toString()).put("song", incoming).put("eventId", id).put("createdAt", createdAt)
                    .put("attempts", attempts).put("maxAttempts", MAX_ATTEMPTS).put("reason", reason).put("kind", kind)
                    .put("origin", origin).put("resolution", resolution).put("retryAvailable", blocked.isEmpty())
                    .put("updateBlockedByWord", TitleFilter.matchedWord(incoming.optString("title", ""), settings.excludedTitleWords))
                    .put("retryBlockedReason", blocked);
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
