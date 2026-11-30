package com.musicupdater.app;

import org.json.JSONArray;
import org.json.JSONObject;
import java.net.URI;

/** A historical duplicate decision. Remote download details stay in the native snapshot only. */
public final class DuplicateLog {
    public static final int MAX_EVENTS = 5000;
    public static final int PAGE_LIMIT = 500;
    public final long id, createdAt;
    public final Song song;
    public final String existingUri, existingName, existingMetadataJson, kind, reason, origin, resolution, retryUri;
    private final String songJson;

    DuplicateLog(long id, Song song, String existingUri, String existingName, String existingMetadataJson,
                 String kind, String reason, long createdAt, String origin, String resolution, String retryUri) {
        this.id = id; this.songJson = song.toJson().toString(); this.song = snapshotSong();
        this.existingUri = text(existingUri); this.existingName = text(existingName);
        this.existingMetadataJson = text(existingMetadataJson); this.kind = text(kind); this.reason = text(reason);
        this.createdAt = createdAt; this.origin = text(origin); this.resolution = text(resolution); this.retryUri = text(retryUri);
    }

    public Song snapshotSong() {
        try { return Song.fromJson(new JSONObject(songJson)); }
        catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
    }

    /** Explicit retry ignores ordinary catalog/date/completion state, but never disabled sources or bad links. */
    public String retryBlockedReason(AppSettings settings) {
        if (!"skipped".equals(resolution)) return "השיר כבר הורד בעקבות הרשומה הזאת";
        return sourceBlockedReason(snapshotSong(), settings);
    }

    static String sourceBlockedReason(Song song, AppSettings settings) {
        if (!settings.sourceEnabled(song.source)) return "המקור של השיר כבוי. צריך להפעיל אותו במסך המקורות";
        if ("drive".equals(song.source)) {
            boolean enabled = false;
            for (DriveSource root : settings.effectiveDriveSources())
                if (root.enabled && (song.driveSourceId.isEmpty() || root.id.equals(song.driveSourceId))) { enabled = true; break; }
            if (!enabled) return "תיקיית Drive של השיר כבויה או הוסרה. צריך להפעיל אותה לפני הורדה";
        }
        try { NetClient.validatedUrl(song.url); }
        catch (Exception invalid) { return "הקישור לשיר לא תקין. צריך לחפש אותו שוב"; }
        return "";
    }

    public JSONObject toJson(AppSettings settings) {
        try {
            JSONObject incoming = sanitizedSong(snapshotSong());
            String blocked = retryBlockedReason(settings);
            JSONObject row = new JSONObject(incoming.toString());
            return row.put("song", incoming).put("eventId", id).put("createdAt", createdAt)
                    .put("existing", existingDetails()).put("kind", kind).put("reason", reason)
                    .put("origin", origin).put("resolution", resolution).put("retryAvailable", blocked.isEmpty())
                    .put("updateBlockedByWord", TitleFilter.matchedWord(incoming.optString("title", ""), settings.excludedTitleWords))
                    .put("retryBlockedReason", blocked);
        } catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
    }

    public JSONObject comparison() {
        String explanation = reason.startsWith("לא נשמר עותק נוסף: ")
                ? reason.substring("לא נשמר עותק נוסף: ".length()) : reason;
        try { return new JSONObject().put("song", sanitizedSong(snapshotSong())).put("existing", existingDetails())
                .put("kind", kind).put("reason", explanation); }
        catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
    }

    private JSONObject existingDetails() {
        AudioMetadata.Value metadata = AudioMetadata.fromJson(existingMetadataJson);
        String name = existingName.isEmpty() ? fileName(existingUri) : existingName;
        JSONObject recorded;
        try { recorded = new JSONObject(existingMetadataJson.isEmpty() ? "{}" : existingMetadataJson); }
        catch (org.json.JSONException invalid) { recorded = new JSONObject(); }
        try {
            boolean historical = "history".equals(recorded.optString("evidence"));
            JSONObject details = new JSONObject().put("name", name).put("title", metadata.title.isEmpty() ? name : metadata.title)
                    .put("artist", metadata.artist).put("album", metadata.album)
                    .put("displayPath", historical ? "" : displayPath(existingUri));
            if (historical) details.put("evidence", "history").put("downloadedAt", recorded.optLong("downloadedAt"));
            return details;
        }
        catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
    }

    static JSONObject sanitizedSong(Song song) {
        JSONObject value = song.toJson(); value.remove("url"); value.remove("resourceKey"); return value;
    }

    static String displayPath(String value) {
        try { URI uri = new URI(value); return "file".equalsIgnoreCase(uri.getScheme()) ? text(uri.getPath()) : ""; }
        catch (Exception malformed) { return ""; }
    }
    static String fileName(String value) {
        try {
            String path = text(new URI(value).getPath()); int last = path.lastIndexOf('/');
            return last < 0 ? path : path.substring(last + 1);
        } catch (Exception malformed) { return ""; }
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
