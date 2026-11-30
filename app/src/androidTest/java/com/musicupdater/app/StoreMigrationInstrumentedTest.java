package com.musicupdater.app;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import java.io.File;
import java.nio.file.Files;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import static org.junit.Assert.*;

/** Upgrades a real version-1 database; every file and preference belongs to this test fixture. */
@RunWith(AndroidJUnit4.class)
public final class StoreMigrationInstrumentedTest {
    private StoreTestFixture fixture;

    @Before public void setup() throws Exception { fixture = new StoreTestFixture("store-migration"); }
    @After public void cleanup() { if (fixture != null) fixture.close(); }

    @Test public void versionOneUpgradePreservesFilesIdentitiesQuotaSettingsAndPendingWork() throws Exception {
        byte[] originalBytes = mpegFrames();
        File audio = new File(fixture.directory, "legacy.mp3");
        Files.write(audio.toPath(), originalBytes);
        AudioHasher.Hashes hashes = AudioHasher.hash(audio, () -> false);
        String uri = audio.toURI().toString(), tree = fixture.directory.toURI().toString();
        File partial = new File(fixture.directory, ".mu-legacy.part");
        byte[] partialBytes = new byte[]{1, 2, 3, 4, 5};
        Files.write(partial.toPath(), partialBytes);
        long published = 1795000000000L, downloadedAt = published + 1234;
        Song delivered = song("legacy-saved", published);
        delivered.title = "Legacy saved title"; delivered.artist = "Fixture artist"; delivered.size = originalBytes.length;
        Song duplicate = song("legacy-drive-duplicate", published);
        duplicate.source = "drive"; duplicate.driveId = "legacy-drive-id"; duplicate.md5 = hashes.md5;
        Song existing = song("local:" + hashes.fullSha256, 0); existing.source = "local"; existing.url = "";
        Song queued = song("legacy-pending", published);
        String day = LocalDate.now().toString();
        String previousDay = LocalDate.now().minusDays(1).toString();
        long todayBytes = 987654L;
        String legacySettings = new JSONObject().put("autoEnabled", true).put("wifiOnly", false)
                .put("chargingOnly", true).put("sourceNigun", false).put("sourceNews", true).put("sourceBot", false)
                .put("driveEnabled", true).put("driveRecursive", true).put("includeUndated", true)
                .put("windowStart", "23:15").put("windowEnd", "04:45").put("dateMode", "range")
                .put("dateFrom", "2026-10-01").put("dateTo", "2026-11-20").put("folderMode", "hebrew")
                .put("theme", "light").put("dailyLimitMb", 123).put("lookbackDays", 45)
                .put("treeUri", tree).put("treeName", "Legacy music folder")
                .put("driveFolderUrl", "https://drive.google.com/drive/folders/legacy-folder").toString();
        assertTrue(fixture.context.getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
                .putString("json", legacySettings).putString("driveKey", "").commit());
        Map<String, String> originalTables = new LinkedHashMap<>();
        try (SQLiteDatabase old = SQLiteDatabase.openOrCreateDatabase(fixture.context.getDatabasePath("music-updater.db"), null)) {
            createVersionOne(old);
            insertLegacySong(old, delivered, "downloaded", uri, "", downloadedAt, "", 1);
            insertLegacySong(old, duplicate, "duplicate", uri, "", downloadedAt + 1, uri, 0);
            insertLegacySong(old, existing, "existing", uri, "", downloadedAt + 2, "", 1);
            insertLegacySong(old, queued, "queued", "", "interrupted fixture", 0, "", 1);
            insertIdentity(old, "id:" + delivered.id, delivered.id, uri);
            insertIdentity(old, "url:" + delivered.url, delivered.id, uri);
            insertIdentity(old, "id:" + duplicate.id, duplicate.id, uri);
            insertIdentity(old, "drive:" + duplicate.driveId + ":" + duplicate.md5, duplicate.id, uri);
            old.execSQL("INSERT INTO files(uri,tree_uri,name,size,modified,full_hash,audio_hash,md5) VALUES(?,?,?,?,?,?,?,?)",
                    new Object[]{uri, tree, audio.getName(), originalBytes.length, published, hashes.fullSha256, hashes.audioSha256, hashes.md5});
            old.execSQL("INSERT INTO usage(day,bytes) VALUES(?,?),(?,?)", new Object[]{day, todayBytes, previousDay, 43210L});
            old.execSQL("INSERT INTO state(key,value) VALUES(?,?),(?,?),(?,?)",
                    new Object[]{"sync", "{\"running\":false,\"phase\":\"complete\"}", "lastSync", Long.toString(downloadedAt),
                            "sources", "[{\"id\":\"nigun\",\"status\":\"ok\",\"count\":42}]"});
            old.execSQL("INSERT INTO pending(uri,song_id,tree_uri,expected_size) VALUES(?,?,?,?)",
                    new Object[]{partial.toURI().toString(), queued.id, tree, 123456L});
            assertEquals(1, old.getVersion());
            for (String query : LEGACY_READS) originalTables.put(query, rows(old, query));
        }

        Store upgraded = fixture.open();
        assertEquals(2, upgraded.getReadableDatabase().getVersion());
        for (Map.Entry<String, String> table : originalTables.entrySet()) {
            assertEquals("Migration changed legacy data: " + table.getKey(), table.getValue(), rows(upgraded.getReadableDatabase(), table.getKey()));
        }
        assertArrayEquals(originalBytes, Files.readAllBytes(audio.toPath()));
        assertArrayEquals(partialBytes, Files.readAllBytes(partial.toPath()));
        assertEquals(uri, upgraded.knownUri(delivered));
        assertEquals(uri, upgraded.knownUri(duplicate));
        Song sameUrlNewId = song("new-provider-id", published); sameUrlNewId.url = delivered.url;
        assertEquals(uri, upgraded.knownUri(sameUrlNewId));
        assertEquals(uri, upgraded.duplicateUri(hashes));
        assertEquals(uri, upgraded.md5DuplicateUri(hashes.md5));
        assertTrue(upgraded.indexedUnchanged(uri, originalBytes.length, published));
        assertEquals(todayBytes, upgraded.todayBytes());
        assertEquals(Long.toString(downloadedAt), upgraded.readState("lastSync", "missing"));
        assertEquals(1, upgraded.pendingFiles().length());
        assertEquals(partial.toURI().toString(), upgraded.pendingFiles().getJSONObject(0).getString("uri"));
        assertEquals("downloaded", upgraded.statusForSong(delivered.id));
        assertEquals("duplicate", upgraded.statusForSong(duplicate.id));
        assertEquals("existing", upgraded.statusForSong(existing.id));
        assertEquals("queued", upgraded.statusForSong(queued.id));
        assertEmptyAnalysis(upgraded, uri);
        assertEquals("Only an actual app download is migrated into durable delivery history", 1, upgraded.downloadedAudioHistory().size());
        String historicalRef = upgraded.historicalUri(delivered); assertTrue(historicalRef.startsWith("history:"));
        DownloadHistory history = upgraded.historyRecord(historicalRef);
        assertTrue(history.legacy); assertEquals(downloadedAt, history.downloadedAt);
        assertEquals(delivered.toJson().toString(), history.snapshotSong().toJson().toString());
        assertEquals(delivered.title, history.metadata.title); assertEquals(delivered.artist, history.metadata.artist);
        assertEquals("Unproven legacy file bytes must not be invented as original delivery evidence", "", history.fullHash);
        assertEquals(historicalRef, upgraded.historicalUri(sameUrlNewId));
        assertEquals("Local indexing and a prior skip are not successful downloads", "", upgraded.historicalUri(duplicate));

        AppSettings settings = AppSettings.load(fixture.context);
        JSONObject expectedSettings = new JSONObject(legacySettings), actualSettings = settings.toJson();
        java.util.Iterator<String> keys = expectedSettings.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            assertEquals("Setting changed during migration: " + key, expectedSettings.get(key), actualSettings.get(key));
        }
        assertEquals("smart", settings.duplicateMode);
        assertEquals(legacySettings, fixture.context.getSharedPreferences("settings", Context.MODE_PRIVATE).getString("json", ""));
        assertEquals("A version-one upgrade must not hide the old library", 3,
                upgraded.songPage(true, settings, "").info.getInt("total"));
        assertEquals(2L, upgraded.visibleLibrarySavedCount());

        // Opening the migrated database again must not reset either retained identities or quota.
        Store reopened = fixture.open();
        assertEquals(2, reopened.getReadableDatabase().getVersion());
        assertEquals(todayBytes, reopened.todayBytes());
        assertEquals(uri, reopened.knownUri(duplicate));
        assertEquals(uri, reopened.duplicateUri(hashes));
        assertEquals(historicalRef, reopened.historicalUri(delivered));
        assertEquals(1, reopened.downloadedAudioHistory().size());
        assertEmptyAnalysis(reopened, uri);
        for (Map.Entry<String, String> table : originalTables.entrySet())
            assertEquals(table.getValue(), rows(reopened.getReadableDatabase(), table.getKey()));
    }

    @Test public void reconsideringMetadataDecisionsRetainsExactAcousticAndCompletedIdentities() throws Exception {
        Store store = fixture.open();
        File audio = new File(fixture.directory, "retained.mp3");
        byte[] bytes = mpegFrames(); Files.write(audio.toPath(), bytes);
        AudioHasher.Hashes hashes = AudioHasher.hash(audio, () -> false);
        String uri = audio.toURI().toString();
        Song completed = song("completed", System.currentTimeMillis());
        Song metadata = song("metadata-decision", completed.date);
        Song exact = song("exact-decision", completed.date);
        Song acoustic = song("acoustic-decision", completed.date);
        store.merge(Arrays.asList(completed, metadata, exact, acoustic));
        store.recordFile(uri, fixture.directory.toURI().toString(), audio.getName(), bytes.length, 1234L, hashes);
        store.recordMetadata(uri, new AudioMetadata.Value("Retained title", "Retained artist", "Retained album", 180000));
        store.getWritableDatabase().execSQL("UPDATE files SET acoustic_signature=?,acoustic_version=? WHERE uri=?",
                new Object[]{"persisted-analysis-fixture", AcousticFingerprint.ANALYSIS_VERSION, uri});
        store.complete(completed, uri, false);
        store.complete(metadata, uri, true, "metadata", "Strong metadata fixture");
        store.complete(exact, uri, true, "exact", "Exact content fixture");
        store.complete(acoustic, uri, true, "acoustic", "Acoustic content fixture");
        String keptRows = rows(store.getReadableDatabase(), "SELECT * FROM songs WHERE id<>? ORDER BY id", metadata.id);
        String keptIdentities = rows(store.getReadableDatabase(), "SELECT * FROM identities WHERE song_id<>? ORDER BY identity", metadata.id);
        String keptFiles = rows(store.getReadableDatabase(), "SELECT * FROM files ORDER BY uri");
        assertEquals(8, scalar(store.getReadableDatabase(), "SELECT COUNT(*) FROM identities"));
        assertEquals(uri, store.knownUri(metadata));

        store.reconsiderMetadataDuplicates();
        assertEquals("new", store.statusForSong(metadata.id));
        assertEquals("", store.uriForSong(metadata.id));
        assertEquals("", store.knownUri(metadata));
        assertEquals(0, scalar(store.getReadableDatabase(), "SELECT COUNT(*) FROM identities WHERE song_id=?", metadata.id));
        try (Cursor reset = store.getReadableDatabase().rawQuery(
                "SELECT error,downloaded_at,duplicate_of,duplicate_kind,duplicate_reason FROM songs WHERE id=?", new String[]{metadata.id})) {
            assertTrue(reset.moveToFirst());
            assertEquals("", reset.getString(0)); assertEquals(0, reset.getLong(1));
            assertEquals("", reset.getString(2)); assertEquals("", reset.getString(3)); assertEquals("", reset.getString(4));
        }
        assertEquals(metadata.toJson().toString(), store.song(metadata.id).toJson().toString());
        assertEquals(keptRows, rows(store.getReadableDatabase(), "SELECT * FROM songs WHERE id<>? ORDER BY id", metadata.id));
        assertEquals(keptIdentities, rows(store.getReadableDatabase(), "SELECT * FROM identities ORDER BY identity"));
        assertEquals(6, scalar(store.getReadableDatabase(), "SELECT COUNT(*) FROM identities"));
        assertEquals(keptFiles, rows(store.getReadableDatabase(), "SELECT * FROM files ORDER BY uri"));
        for (Song kept : Arrays.asList(completed, exact, acoustic)) assertEquals(uri, store.knownUri(kept));
        assertEquals(uri, store.duplicateUri(hashes));
        assertArrayEquals(bytes, Files.readAllBytes(audio.toPath()));
        AppSettings settings = new AppSettings(); settings.duplicateMode = "content";
        assertEquals(1, store.candidates(settings, "").size());
        assertEquals(metadata.id, store.candidates(settings, "").get(0).id);
        store.reconsiderMetadataDuplicates();
        assertEquals(keptIdentities, rows(store.getReadableDatabase(), "SELECT * FROM identities ORDER BY identity"));
        assertEquals(keptRows, rows(store.getReadableDatabase(), "SELECT * FROM songs WHERE id<>? ORDER BY id", metadata.id));
    }

    private static void assertEmptyAnalysis(Store store, String uri) {
        try (Cursor file = store.getReadableDatabase().rawQuery(
                "SELECT metadata_json,duration_ms,metadata_version,acoustic_signature,acoustic_version FROM files WHERE uri=?", new String[]{uri})) {
            assertTrue(file.moveToFirst()); assertEquals("{}", file.getString(0));
            assertEquals(0, file.getLong(1)); assertEquals(0, file.getInt(2));
            assertEquals("", file.getString(3)); assertEquals(0, file.getInt(4));
        }
        assertEquals(0, scalar(store.getReadableDatabase(), "SELECT COUNT(*) FROM songs WHERE duplicate_kind<>'' OR duplicate_reason<>''"));
        assertEquals("The new visibility column defaults to visible on every migrated row", 0,
                scalar(store.getReadableDatabase(), "SELECT COUNT(*) FROM songs WHERE library_visible<>1"));
        assertFalse(store.metadataCurrent(uri)); assertEquals("", store.fingerprintFor(uri));
        Store.AudioFile file = store.audioFile(uri);
        assertNotNull(file); assertEquals("", file.metadata.title); assertEquals("", file.metadata.artist);
        assertEquals(0, file.metadata.durationMs); assertEquals(0, file.acousticVersion);
    }

    private static Song song(String id, long date) {
        Song song = new Song(); song.id = id; song.source = "nigun"; song.title = id;
        song.date = date; song.url = "https://example.org/audio/" + id + ".mp3"; return song;
    }
    private static void insertLegacySong(SQLiteDatabase db, Song song, String status, String uri, String error,
                                         long downloadedAt, String duplicateOf, int active) throws Exception {
        JSONObject json = song.toJson(); json.remove("durationMs");
        db.execSQL("INSERT INTO songs(id,source,json,published,status,local_uri,error,updated,downloaded_at,duplicate_of,catalog_active) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                new Object[]{song.id, song.source, json.toString(), song.date, status, uri, error, 1795000000000L, downloadedAt, duplicateOf, active});
    }
    private static void insertIdentity(SQLiteDatabase db, String identity, String songId, String uri) {
        db.execSQL("INSERT INTO identities(identity,song_id,uri) VALUES(?,?,?)", new Object[]{identity, songId, uri});
    }
    private static long scalar(SQLiteDatabase db, String sql, String... args) {
        try (Cursor cursor = db.rawQuery(sql, args)) { assertTrue(cursor.moveToFirst()); return cursor.getLong(0); }
    }
    private static String rows(SQLiteDatabase db, String sql, String... args) {
        JSONArray result = new JSONArray();
        try (Cursor cursor = db.rawQuery(sql, args)) {
            while (cursor.moveToNext()) {
                JSONArray row = new JSONArray();
                for (int i = 0; i < cursor.getColumnCount(); i++) row.put(cursor.isNull(i) ? JSONObject.NULL : cursor.getString(i));
                result.put(row);
            }
        }
        return result.toString();
    }
    private static byte[] mpegFrames() {
        // Synthetic MPEG-1 Layer III frame structure only; no recorded or copyrighted music.
        byte[] bytes = new byte[417 * 5]; Arrays.fill(bytes, (byte)0x35);
        for (int offset = 0; offset < bytes.length; offset += 417) {
            bytes[offset] = (byte)0xff; bytes[offset + 1] = (byte)0xfb;
            bytes[offset + 2] = (byte)0x90; bytes[offset + 3] = 0;
        }
        return bytes;
    }

    private static final String[] LEGACY_READS = {
            "SELECT id,source,json,published,status,local_uri,error,updated,downloaded_at,duplicate_of,catalog_active FROM songs ORDER BY id",
            "SELECT identity,song_id,uri FROM identities ORDER BY identity",
            "SELECT uri,tree_uri,name,size,modified,full_hash,audio_hash,md5 FROM files ORDER BY uri",
            "SELECT day,bytes FROM usage ORDER BY day", "SELECT key,value FROM state ORDER BY key",
            "SELECT uri,song_id,tree_uri,expected_size FROM pending ORDER BY uri"
    };
    private static void createVersionOne(SQLiteDatabase db) {
        // Pinned schema from Store.onCreate in v1.0.3 (3a8a9ab), not current onCreate followed by setVersion(1).
        db.execSQL("CREATE TABLE songs(id TEXT PRIMARY KEY, source TEXT NOT NULL, json TEXT NOT NULL, published INTEGER NOT NULL DEFAULT 0, status TEXT NOT NULL DEFAULT 'new', local_uri TEXT NOT NULL DEFAULT '', error TEXT NOT NULL DEFAULT '', updated INTEGER NOT NULL, downloaded_at INTEGER NOT NULL DEFAULT 0, duplicate_of TEXT NOT NULL DEFAULT '', catalog_active INTEGER NOT NULL DEFAULT 1)");
        db.execSQL("CREATE INDEX songs_status ON songs(status,published)");
        db.execSQL("CREATE TABLE identities(identity TEXT PRIMARY KEY,song_id TEXT NOT NULL,uri TEXT NOT NULL)");
        db.execSQL("CREATE TABLE files(uri TEXT PRIMARY KEY,tree_uri TEXT NOT NULL,name TEXT NOT NULL,size INTEGER NOT NULL,modified INTEGER NOT NULL,full_hash TEXT NOT NULL,audio_hash TEXT NOT NULL,md5 TEXT NOT NULL)");
        db.execSQL("CREATE INDEX files_full ON files(full_hash)"); db.execSQL("CREATE INDEX files_audio ON files(audio_hash)"); db.execSQL("CREATE INDEX files_md5 ON files(md5)");
        db.execSQL("CREATE TABLE usage(day TEXT PRIMARY KEY,bytes INTEGER NOT NULL DEFAULT 0)");
        db.execSQL("CREATE TABLE state(key TEXT PRIMARY KEY,value TEXT NOT NULL)");
        db.execSQL("CREATE TABLE pending(uri TEXT PRIMARY KEY,song_id TEXT NOT NULL,tree_uri TEXT NOT NULL,expected_size INTEGER NOT NULL)");
        db.setVersion(1);
    }
}
