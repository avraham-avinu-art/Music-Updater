package com.musicupdater.app;

import org.json.JSONObject;

/** An immutable successful-delivery snapshot, independent of present-day file availability. */
public final class DownloadHistory {
    public final long id, downloadedAt, size, durationMs;
    public final String ref, originalUri, name, fullHash, audioHash, md5;
    public final AudioMetadata.Value metadata;
    public final int acousticVersion;
    public final boolean legacy;
    private final String songJson;

    DownloadHistory(long id, String songJson, String originalUri, String name, long downloadedAt,
                    String metadataJson, String fullHash, String audioHash, String md5,
                    long size, long durationMs, int acousticVersion, boolean legacy) {
        this.id = id; this.ref = reference(id); this.songJson = songJson;
        this.originalUri = originalUri; this.name = name; this.downloadedAt = downloadedAt;
        this.metadata = AudioMetadata.fromJson(metadataJson).duration(durationMs);
        this.fullHash = fullHash; this.audioHash = audioHash; this.md5 = md5;
        this.size = size; this.durationMs = durationMs; this.acousticVersion = acousticVersion; this.legacy = legacy;
    }

    public Song snapshotSong() {
        try { return Song.fromJson(new JSONObject(songJson)); }
        catch (org.json.JSONException malformed) { throw new IllegalStateException("Invalid retained download snapshot", malformed); }
    }

    static String reference(long id) { return id > 0 ? "history:" + id : ""; }
    static long identifier(String ref) {
        if (ref == null || !ref.startsWith("history:") || ref.length() > 27) return 0;
        String value = ref.substring(8);
        if (value.isEmpty() || value.charAt(0) == '0') return 0;
        for (int i = 0; i < value.length(); i++) if (value.charAt(i) < '0' || value.charAt(i) > '9') return 0;
        try { long id = Long.parseLong(value); return id > 0 ? id : 0; }
        catch (NumberFormatException invalid) { return 0; }
    }
}
