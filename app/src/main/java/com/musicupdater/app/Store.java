package com.musicupdater.app;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import org.json.JSONArray;
import org.json.JSONObject;
import java.time.LocalDate;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Durable catalog, successful-file identities and conservative byte reservations. */
public final class Store extends SQLiteOpenHelper {
    private static Store instance;
    private static final int SONG_PAGE_LIMIT = 1500;
    private long songRevision;
    private PageCache catalogPage, historyPage;
    private static final class PageCache {
        final String key; final long revision; final SongPage page;
        PageCache(String key, long revision, SongPage page) { this.key = key; this.revision = revision; this.page = page; }
    }
    /** At most one sanitized page per screen is retained between snapshot polls. */
    public static final class SongPage {
        public final JSONArray rows;
        public final JSONObject info;
        SongPage(JSONArray rows, String query, int total) {
            this.rows = rows;
            try {
                info = new JSONObject().put("query", query).put("total", total).put("returned", rows.length())
                        .put("truncated", total > rows.length()).put("limit", SONG_PAGE_LIMIT);
            } catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
        }
    }
    private void songsChanged() { songRevision++; catalogPage = null; historyPage = null; }
    public static synchronized Store get(Context ctx) {
        if (instance == null) instance = new Store(ctx.getApplicationContext());
        return instance;
    }
    private Store(Context ctx) { super(ctx, "music-updater.db", null, 1); setWriteAheadLoggingEnabled(true); }
    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE songs(id TEXT PRIMARY KEY, source TEXT NOT NULL, json TEXT NOT NULL, published INTEGER NOT NULL DEFAULT 0, status TEXT NOT NULL DEFAULT 'new', local_uri TEXT NOT NULL DEFAULT '', error TEXT NOT NULL DEFAULT '', updated INTEGER NOT NULL, downloaded_at INTEGER NOT NULL DEFAULT 0, duplicate_of TEXT NOT NULL DEFAULT '', catalog_active INTEGER NOT NULL DEFAULT 1)");
        db.execSQL("CREATE INDEX songs_status ON songs(status, published)");
        db.execSQL("CREATE TABLE identities(identity TEXT PRIMARY KEY, song_id TEXT NOT NULL, uri TEXT NOT NULL)");
        db.execSQL("CREATE TABLE files(uri TEXT PRIMARY KEY, tree_uri TEXT NOT NULL, name TEXT NOT NULL, size INTEGER NOT NULL, modified INTEGER NOT NULL, full_hash TEXT NOT NULL, audio_hash TEXT NOT NULL, md5 TEXT NOT NULL)");
        db.execSQL("CREATE INDEX files_full ON files(full_hash)"); db.execSQL("CREATE INDEX files_audio ON files(audio_hash)"); db.execSQL("CREATE INDEX files_md5 ON files(md5)");
        db.execSQL("CREATE TABLE usage(day TEXT PRIMARY KEY, bytes INTEGER NOT NULL DEFAULT 0)");
        db.execSQL("CREATE TABLE state(key TEXT PRIMARY KEY, value TEXT NOT NULL)");
        db.execSQL("CREATE TABLE pending(uri TEXT PRIMARY KEY, song_id TEXT NOT NULL, tree_uri TEXT NOT NULL, expected_size INTEGER NOT NULL)");
    }
    @Override public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) { throw new IllegalStateException("Explicit migration required"); }

    public synchronized void merge(List<Song> songs) {
        SQLiteDatabase db = getWritableDatabase(); db.beginTransaction();
        try {
            for (Song song : songs) {
                ContentValues v = new ContentValues(); v.put("source", song.source); v.put("json", song.toJson().toString());
                v.put("published", song.date); v.put("updated", System.currentTimeMillis()); v.put("catalog_active", 1);
                if (db.update("songs", v, "id=?", new String[]{song.id}) == 0) {
                    v.put("id", song.id); db.insertOrThrow("songs", null, v);
                }
            }
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
        songsChanged();
    }
    public synchronized void mergeCatalog(List<Song> songs, JSONArray sourceStates) {
        SQLiteDatabase db = getWritableDatabase(); db.beginTransaction();
        try {
            for (int i = 0; i < sourceStates.length(); i++) {
                JSONObject source = sourceStates.optJSONObject(i);
                if (source != null && (source.optString("status").equals("ok") || source.optString("status").equals("partial")))
                    db.execSQL("UPDATE songs SET catalog_active=0 WHERE source=?", new Object[]{source.optString("id")});
            }
            merge(songs); db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
    }
    public synchronized void invalidateDriveCatalog() { getWritableDatabase().execSQL("UPDATE songs SET catalog_active=0 WHERE source='drive'"); songsChanged(); }
    public synchronized Song song(String id) {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT json FROM songs WHERE id=?", new String[]{id})) {
            return c.moveToFirst() ? Song.fromJson(new JSONObject(c.getString(0))) : null;
        } catch (Exception e) { return null; }
    }
    public synchronized String uriForSong(String id) {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT local_uri FROM songs WHERE id=?", new String[]{id})) { return c.moveToFirst() ? c.getString(0) : ""; }
    }
    public synchronized String statusForSong(String id) {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT status FROM songs WHERE id=?", new String[]{id})) { return c.moveToFirst() ? c.getString(0) : "new"; }
    }
    public synchronized List<Song> candidates(AppSettings settings, String requestedId) {
        List<Song> list = new ArrayList<>();
        String where = requestedId.isEmpty() ? "catalog_active=1 AND status NOT IN ('downloaded','duplicate','existing')" : "id=? AND catalog_active=1 AND status NOT IN ('downloaded','duplicate','existing')";
        try (Cursor c = getReadableDatabase().query("songs", new String[]{"json"}, where,
                requestedId.isEmpty() ? null : new String[]{requestedId}, null, null, "published DESC, updated DESC")) {
            while (c.moveToNext()) {
                try {
                    Song s = Song.fromJson(new JSONObject(c.getString(0)));
                    if (settings.sourceEnabled(s.source) && (requestedId.length() > 0 || CoreRules.inDateRange(s.date, settings.earliestDate(), settings.latestDate(), settings.includeUndated))) list.add(s);
                } catch (Exception ignored) { /* A malformed legacy row is isolated. */ }
            }
        }
        return list;
    }
    public synchronized JSONArray songList(boolean history, AppSettings settings) {
        return songPage(history, settings, "").rows;
    }

    /** Search the complete matching catalog before applying the bridge response bound. */
    public synchronized SongPage songPage(boolean history, AppSettings settings, String query) {
        String originalQuery = query == null ? "" : query;
        String search = normalizeSearch(originalQuery);
        long earliest = settings.earliestDate(), latest = settings.latestDate();
        List<String> enabled = new ArrayList<>();
        for (String source : new String[]{"nigun","news","bot","drive"}) if (settings.sourceEnabled(source)) enabled.add(source);
        String key = originalQuery + "\u0000" + enabled + "|" + earliest + "|" + latest + "|" + settings.includeUndated;
        PageCache cached = history ? historyPage : catalogPage;
        if (cached != null && cached.revision == songRevision && cached.key.equals(key)) return cached.page;

        JSONArray rows = new JSONArray();
        String where = history ? "status IN ('downloaded','duplicate','existing','error')" : enabled.isEmpty() ? "0" : "catalog_active=1 AND source IN (" + String.join(",", java.util.Collections.nCopies(enabled.size(), "?")) + ")";
        String[] args = history || enabled.isEmpty() ? null : enabled.toArray(new String[0]);
        // These numeric bounds come from validated settings, never interpolated search text.
        String inRange = "((published>0 AND published>=" + earliest + " AND published<=" + latest + ")"
                + (settings.includeUndated ? " OR published<=0" : "") + ")";
        String order = history ? "downloaded_at DESC, updated DESC, id ASC"
                : "CASE WHEN status NOT IN ('downloaded','duplicate','existing') AND " + inRange
                + " THEN 0 WHEN status IN ('downloaded','duplicate','existing') THEN 1 ELSE 2 END, published DESC, updated DESC, id ASC";
        int total = 0;
        if (search.isEmpty()) {
            try (Cursor count = getReadableDatabase().rawQuery("SELECT COUNT(*) FROM songs WHERE " + where, args)) {
                if (count.moveToFirst()) total = count.getInt(0);
            }
        }
        try (Cursor c = getReadableDatabase().query("songs",
                new String[]{"id","json","status","local_uri","error","downloaded_at","source","catalog_active"},
                where, args, null, null, order, search.isEmpty() ? Integer.toString(SONG_PAGE_LIMIT) : null)) {
            while (c.moveToNext()) {
                try {
                    JSONObject j = new JSONObject(c.getString(1));
                    if (!search.isEmpty()) {
                        String searchable = j.optString("title", "") + " " + j.optString("artist", "") + " " + j.optString("album", "");
                        if (!normalizeSearch(searchable).contains(search)) continue;
                        total++;
                        if (rows.length() >= SONG_PAGE_LIMIT) continue;
                    }
                    String status = c.getString(2);
                    String reason = blockedReason(c.getString(6), status, c.getInt(7) != 0, j.optString("url", ""), settings);
                    if (!history && (status.equals("new") || status.equals("error") || status.equals("deferred_quota"))
                            && !CoreRules.inDateRange(j.optLong("date"), earliest, latest, settings.includeUndated)) status = "excluded";
                    // Never expose download URLs or Google keys to the display layer.
                    j.remove("url"); j.remove("resourceKey");
                    j.put("status", status).put("localUri", c.getString(3)).put("error", c.getString(4))
                            .put("downloadedAt", c.getLong(5)).put("downloadBlockedReason", reason);
                    rows.put(j);
                } catch (Exception ignored) { }
            }
        }
        SongPage page = new SongPage(rows, originalQuery, total);
        PageCache entry = new PageCache(key, songRevision, page);
        if (history) historyPage = entry; else catalogPage = entry;
        return page;
    }

    /** Explicit selection may override dates, but never a disabled/stale/completed item. */
    public synchronized String selectedDownloadBlockedReason(String id, AppSettings settings) {
        try (Cursor c = getReadableDatabase().query("songs", new String[]{"source","status","catalog_active","json"},
                "id=?", new String[]{id}, null, null, null)) {
            if (!c.moveToFirst()) return "השיר כבר לא נמצא ברשימה. צריך לרענן את המקורות";
            JSONObject item = new JSONObject(c.getString(3));
            return blockedReason(c.getString(0), c.getString(1), c.getInt(2) != 0, item.optString("url", ""), settings);
        } catch (org.json.JSONException malformed) {
            return "פרטי השיר לא תקינים. צריך לרענן את המקורות";
        }
    }

    private static String blockedReason(String source, String status, boolean active, String url, AppSettings settings) {
        if (status.equals("downloaded") || status.equals("duplicate") || status.equals("existing"))
            return "השיר כבר מסומן כשמור. אפשר לפתוח אותו מהספרייה";
        if (!settings.sourceEnabled(source)) return "המקור של השיר כבוי. צריך להפעיל אותו במסך המקורות";
        if (!active) return "השיר לא מופיע בקטלוג הפעיל. צריך לרענן את המקורות לפני הורדה";
        if (status.equals("downloading") || status.equals("queued")) return "השיר כבר נמצא בתהליך הורדה";
        if (CoreRules.canonicalUrl(url).isEmpty()) return "הקישור לשיר לא תקין. צריך לרענן את המקורות";
        return "";
    }

    static String normalizeSearch(String value) {
        return Normalizer.normalize(value == null ? "" : value, Normalizer.Form.NFKD)
                .replaceAll("[\\u0591-\\u05c7]", "").toLowerCase(Locale.getDefault())
                .replaceAll("^[\\s\\p{Z}\\uFEFF]+|[\\s\\p{Z}\\uFEFF]+$", "");
    }

    public synchronized void status(String id, String status, String error) {
        ContentValues v = new ContentValues(); v.put("status", status); v.put("error", error == null ? "" : error); v.put("updated", System.currentTimeMillis());
        if (getWritableDatabase().update("songs", v, "id=?", new String[]{id}) > 0) songsChanged();
    }
    public synchronized void recoverInterrupted() {
        getWritableDatabase().execSQL("UPDATE songs SET status='new',error='' WHERE status IN ('downloading','queued')");
        songsChanged();
    }
    public synchronized void clearErrors() { getWritableDatabase().execSQL("UPDATE songs SET status='new',error='' WHERE status='error'"); songsChanged(); }

    private static String remoteIdentity(Song s) {
        if (!s.driveId.isEmpty()) {
            String revision = !s.md5.isEmpty() ? s.md5 : s.revision;
            return "drive:" + s.driveId + (revision.isEmpty() ? "" : ":" + revision);
        }
        return "url:" + CoreRules.canonicalUrl(s.url);
    }
    public synchronized String knownUri(Song s) {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT uri FROM identities WHERE identity=? OR identity=? LIMIT 1",
                new String[]{"id:" + s.id, remoteIdentity(s)})) { return c.moveToFirst() ? c.getString(0) : ""; }
    }
    public synchronized String md5DuplicateUri(String md5) { return hashUri("md5", md5); }
    private String hashUri(String column, String hash) {
        if (hash == null || hash.isEmpty()) return "";
        try (Cursor c = getReadableDatabase().rawQuery("SELECT uri FROM files WHERE " + column + "=? LIMIT 1", new String[]{hash})) { return c.moveToFirst() ? c.getString(0) : ""; }
    }
    public synchronized String duplicateUri(AudioHasher.Hashes hashes) {
        String full = hashUri("full_hash", hashes.fullSha256);
        return !full.isEmpty() ? full : hashUri("audio_hash", hashes.audioSha256);
    }
    public synchronized void forgetUnavailableFile(String uri) {
        getWritableDatabase().delete("files", "uri=?", new String[]{uri});
        if (getWritableDatabase().delete("songs", "source='local' AND local_uri=?", new String[]{uri}) > 0) songsChanged();
        // Keep delivered identities: a user-deleted song must not return on every automatic update.
    }
    public synchronized boolean indexedUnchanged(String uri, long size, long modified) {
        if (modified <= 0) return false;
        try (Cursor c = getReadableDatabase().rawQuery("SELECT 1 FROM files WHERE uri=? AND size=? AND modified=?", new String[]{uri, Long.toString(size), Long.toString(modified)})) { return c.moveToFirst(); }
    }
    public synchronized void recordFile(String uri, String tree, String name, long size, long modified, AudioHasher.Hashes hashes) {
        ContentValues v = new ContentValues(); v.put("uri", uri); v.put("tree_uri", tree); v.put("name", name); v.put("size", size); v.put("modified", modified);
        v.put("full_hash", hashes.fullSha256); v.put("audio_hash", hashes.audioSha256); v.put("md5", hashes.md5);
        getWritableDatabase().insertWithOnConflict("files", null, v, SQLiteDatabase.CONFLICT_REPLACE);
    }
    public synchronized void recordExisting(String uri, String name, AudioHasher.Hashes hashes) {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT 1 FROM songs WHERE local_uri=? LIMIT 1", new String[]{uri})) { if (c.moveToFirst()) return; }
        Song song = new Song(); song.id = "local:" + hashes.fullSha256; song.source = "local";
        song.title = name; song.mime = hashes.mime.isEmpty() ? "audio/*" : hashes.mime; song.size = hashes.size;
        merge(java.util.Collections.singletonList(song));
        ContentValues v = new ContentValues(); v.put("status", "existing"); v.put("local_uri", uri); v.put("downloaded_at", System.currentTimeMillis());
        getWritableDatabase().update("songs", v, "id=?", new String[]{song.id});
    }
    public synchronized void complete(Song song, String uri, boolean duplicate) {
        SQLiteDatabase db = getWritableDatabase(); db.beginTransaction();
        try {
            ContentValues v = new ContentValues(); v.put("status", duplicate ? "duplicate" : "downloaded"); v.put("local_uri", uri); v.put("error", ""); v.put("downloaded_at", System.currentTimeMillis());
            v.put("json", song.toJson().toString());
            db.update("songs", v, "id=?", new String[]{song.id});
            for (String identity : new String[]{"id:" + song.id, remoteIdentity(song)}) {
                ContentValues i = new ContentValues(); i.put("identity", identity); i.put("song_id", song.id); i.put("uri", uri);
                db.insertWithOnConflict("identities", null, i, SQLiteDatabase.CONFLICT_REPLACE);
            }
            db.delete("pending", "song_id=?", new String[]{song.id}); db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
        songsChanged();
    }
    public synchronized void pending(String uri, String id, String tree, long size) {
        ContentValues v = new ContentValues(); v.put("uri", uri); v.put("song_id", id); v.put("tree_uri", tree); v.put("expected_size", size);
        getWritableDatabase().insertOrThrow("pending", null, v);
    }
    public synchronized JSONArray pendingFiles() {
        JSONArray out = new JSONArray();
        try (Cursor c = getReadableDatabase().rawQuery("SELECT uri,song_id,tree_uri,expected_size FROM pending", null)) {
            while (c.moveToNext()) { try { out.put(new JSONObject().put("uri", c.getString(0)).put("songId", c.getString(1)).put("treeUri", c.getString(2)).put("size", c.getLong(3))); } catch (Exception ignored) {} }
        }
        return out;
    }
    public synchronized void removePending(String uri) { getWritableDatabase().delete("pending", "uri=?", new String[]{uri}); }
    public synchronized long count(String status) {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT COUNT(*) FROM songs WHERE status=?", new String[]{status})) { c.moveToFirst(); return c.getLong(0); }
    }
    public synchronized long todayBytes() { return usage(LocalDate.now().toString()); }
    private long usage(String day) {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT bytes FROM usage WHERE day=?", new String[]{day})) { return c.moveToFirst() ? c.getLong(0) : 0L; }
    }
    public static final class Reservation {
        public final String day; public final int amount;
        Reservation(String day, int amount) { this.day = day; this.amount = amount; }
    }
    /** Reserve before reading. A killed process may overcount one block but never undercounts it. */
    public synchronized Reservation reserve(int requested, long limit) {
        SQLiteDatabase db = getWritableDatabase(); db.beginTransaction();
        try {
            String day = LocalDate.now().toString(); int n = (int)Math.min(requested, CoreRules.remaining(limit, usage(day)));
            db.execSQL("INSERT OR IGNORE INTO usage(day,bytes) VALUES(?,0)", new Object[]{day});
            if (n > 0) db.execSQL("UPDATE usage SET bytes=bytes+? WHERE day=?", new Object[]{n,day});
            db.setTransactionSuccessful(); return new Reservation(day, n);
        } finally { db.endTransaction(); }
    }
    public synchronized void refund(Reservation r, int unused) {
        if (unused > 0 && unused <= r.amount) getWritableDatabase().execSQL("UPDATE usage SET bytes=MAX(0,bytes-?) WHERE day=?", new Object[]{unused, r.day});
    }
    public synchronized void state(String key, String value) {
        ContentValues v = new ContentValues(); v.put("key", key); v.put("value", value);
        getWritableDatabase().insertWithOnConflict("state", null, v, SQLiteDatabase.CONFLICT_REPLACE);
    }
    public synchronized String readState(String key, String fallback) {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT value FROM state WHERE key=?", new String[]{key})) { return c.moveToFirst() ? c.getString(0) : fallback; }
    }
}
