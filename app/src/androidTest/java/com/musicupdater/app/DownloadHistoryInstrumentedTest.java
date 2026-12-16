package com.musicupdater.app;

import android.content.Context;
import android.content.ContextWrapper;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.Collections;
import java.util.UUID;
import static org.junit.Assert.*;

/** Genuine generated files and isolated SQLite: delivery history is not a current-file inventory. */
@RunWith(AndroidJUnit4.class)
public final class DownloadHistoryInstrumentedTest {
    private static Context storageContext(StoreTestFixture fixture) {
        return new ContextWrapper(fixture.context) {
            @Override public File getFilesDir() { return new File(fixture.directory, "managed-files"); }
            @Override public File getExternalFilesDir(String type) { return null; }
        };
    }
    private static Song song(String title) {
        Song song = new Song(); song.id = "history-qa:" + UUID.randomUUID(); song.source = "nigun";
        song.title = title; song.artist = "Generated Fixture Artist"; song.album = "Generated Fixture Album";
        song.url = "https://music-updater-fixture.test/" + UUID.randomUUID() + ".wav";
        song.date = System.currentTimeMillis(); song.mime = "audio/wav"; song.durationMs = 16000;
        return song;
    }
    private static File wave(File directory, String name, int seed) throws Exception {
        return AcousticFingerprintInstrumentedTest.wave(directory, name, 16,
                t -> AcousticFingerprintInstrumentedTest.sound(t, seed));
    }

    @Test public void monthlyCountUsesLocalHebrewMidnightAndOnlySuccessfulSaves() throws Exception {
        try (StoreTestFixture fixture = new StoreTestFixture("hebrew-month-count")) {
            Store store = fixture.open();
            java.time.ZoneId zone = java.time.ZoneId.of("Asia/Jerusalem");
            // 1 Adar II 5784 begins on the local calendar date 2024-03-11.
            long first = java.time.LocalDate.of(2024, 3, 11).atStartOfDay(zone).toInstant().toEpochMilli();
            long now = first + 86400000L;
            Song before = song("Previous month"), atStart = song("At midnight"), today = song("Today");
            Song skipped = song("Duplicate"), failed = song("Failed"), future = song("Future");
            store.merge(Arrays.asList(before, atStart, today, skipped, failed, future));
            Song[] saved = {before, atStart, today, future};
            long[] timestamps = {first - 1, first, now, now + 1};
            for (int i = 0; i < saved.length; i++) {
                store.complete(saved[i], "content://test/" + i, false);
                store.getWritableDatabase().execSQL("UPDATE download_history SET downloaded_at=? WHERE song_id=?",
                        new Object[]{timestamps[i], saved[i].id});
            }
            store.complete(skipped, "content://test/1", true);
            store.status(failed.id, "error", "Failed");
            store.clearLibraryListing();
            assertEquals(2, store.downloadedThisMonth(now, zone));
            assertEquals(1, store.downloadedThisMonth(first, zone));
        }
    }

    @Test public void successfulDeliverySurvivesMoveDeletionLibraryResetAndReopenButLocalFilesAndSkipsNeverCreateIt() throws Exception {
        try (StoreTestFixture fixture = new StoreTestFixture("download-history")) {
            Store store = fixture.open(); Context context = storageContext(fixture);
            AppSettings settings = new AppSettings(); settings.folderMode = "none"; settings.driveAlbums = true;
            File root = ManagedMusicDirectory.create(context); settings.treeUri = Uri.fromFile(root).toString();
            Storage storage = new Storage(context, store, settings);
            Song original = song("Original history " + UUID.randomUUID());
            File source = wave(fixture.directory, "source.wav", 1);
            AudioHasher.Hashes hashes = AudioHasher.hash(source, () -> false); original.size = hashes.size;
            store.merge(Collections.singletonList(original));
            String uri = storage.save(source, original, hashes, () -> false, AudioMetadata.empty().fallback(original), null);
            String ref = store.historicalUri(original); assertTrue(ref.startsWith("history:"));
            DownloadHistory historical = store.historyRecord(ref); assertFalse(historical.legacy);
            String snapshot = historical.snapshotSong().toJson().toString();
            assertEquals(original.title, historical.metadata.title); assertEquals(hashes.fullSha256, historical.fullHash);
            assertEquals(uri, historical.originalUri); assertTrue(historical.downloadedAt > 0);
            historical.snapshotSong().title = "Mutation of a returned copy";
            assertEquals(snapshot, historical.snapshotSong().toJson().toString());

            File foreignSource = wave(fixture.directory, "foreign-source.wav", 700);
            File foreign = new File(root, "external-" + UUID.randomUUID() + ".wav");
            Files.copy(foreignSource.toPath(), foreign.toPath());
            assertEquals(0, storage.index(() -> false, ignored -> { }).failed);
            Song skipped = song("Skipped only " + UUID.randomUUID()); store.merge(Collections.singletonList(skipped));
            store.complete(skipped, uri, true, "exact", "Existing generated bytes");
            assertEquals("Neither indexing nor a duplicate decision is a new successful download", 1, store.downloadedAudioHistory().size());
            assertEquals(hashes.size, store.downloadTodayBytes());
            assertEquals(hashes.size, store.downloadMonthBytes(settings));
            long generalBefore = store.todayBytes();
            Store.Reservation attempt = store.reserveDownload(12345, settings);
            assertEquals(12345, attempt.amount);
            store.refund(attempt, 345);
            assertEquals(generalBefore + 12000, store.todayBytes());
            assertEquals("Unsuccessful or partial transfer bytes never spend download quota", hashes.size, store.downloadTodayBytes());
            assertEquals(hashes.size, store.downloadMonthBytes(settings));
            assertEquals("", store.historicalUri(skipped));

            original.title = "Later catalogue title"; original.artist = "Later catalogue artist";
            store.merge(Collections.singletonList(original));
            store.clearLibraryListing(); assertEquals(0, store.songPage(true, settings, "").rows.length());
            assertEquals(snapshot, store.historyRecord(ref).snapshotSong().toJson().toString());
            File saved = ManagedMusicDirectory.requireFile(context, Uri.parse(uri), false);
            // A Nigun album now gets its own folder even without month folders.
            File albumDirectory = saved.getParentFile();
            assertEquals(root.getCanonicalFile(), albumDirectory.getCanonicalFile().getParentFile());
            assertEquals(AlbumGrouping.identify(original, historical.metadata).name, albumDirectory.getName());
            File moved = new File(root, "moved-" + UUID.randomUUID() + ".wav"); Files.move(saved.toPath(), moved.toPath());
            assertEquals(0, storage.index(() -> false, ignored -> { }, true).failed);
            org.json.JSONArray available = store.songPage(true, settings, "").rows;
            for (int i = 0; i < available.length(); i++)
                assertNotEquals(uri, available.getJSONObject(i).getString("localUri"));
            assertEquals(ref, store.historicalDuplicateUri(hashes)); assertEquals(1, store.downloadedAudioHistory().size());
            assertTrue(moved.delete()); assertTrue(foreign.delete());
            assertEquals(0, albumDirectory.listFiles().length);
            assertTrue(albumDirectory.delete());
            store.forgetUnavailableFile(Uri.fromFile(moved).toString()); store.forgetUnavailableFile(Uri.fromFile(foreign).toString());
            store.clearLibraryListing();

            store = fixture.open(); storage = new Storage(context, store, settings);
            assertEquals(0, root.listFiles().length); assertEquals(ref, store.historicalUri(original));
            assertEquals("Deletion and clearing the library cannot refund a successful save", hashes.size, store.downloadTodayBytes());
            Song sameUrl = song("Different provider title"); sameUrl.url = historical.snapshotSong().url;
            assertEquals("A fresh provider ID retains exact source identity", ref, store.historicalUri(sameUrl));
            Song sameMd5 = song("Different source route"); sameMd5.md5 = hashes.md5.toUpperCase(java.util.Locale.ROOT);
            assertEquals(ref, store.historicalUri(sameMd5));
            assertEquals(ref, store.historicalDuplicateUri(hashes));
            assertEquals(snapshot, store.historyRecord(ref).snapshotSong().toJson().toString());
            JSONObject comparison = store.duplicateComparison(sameUrl, ref, "exact", "Previously downloaded");
            JSONObject details = comparison.getJSONObject("existing");
            assertEquals("history", details.getString("evidence")); assertEquals(historical.downloadedAt, details.getLong("downloadedAt"));
            assertEquals(historical.metadata.title, details.getString("title")); assertEquals("", details.getString("displayPath"));
            assertFalse(comparison.toString().contains(historical.originalUri)); assertFalse(comparison.toString().contains(historical.snapshotSong().url));
            long eventId = store.recordDuplicate(sameUrl, ref, "exact", "Previously downloaded", "auto");
            assertEquals("history", store.duplicateEvent(eventId).toJson(settings).getJSONObject("existing").getString("evidence"));
            store.complete(skipped, ref, true, "exact", "Previously downloaded");
            assertEquals(1, store.downloadedAudioHistory().size());

            // Explicit override is a real second delivery; the first snapshot stays immutable.
            Song override = historical.snapshotSong();
            String again = storage.save(source, override, hashes, () -> false, AudioMetadata.empty().fallback(override), null);
            assertTrue(ManagedMusicDirectory.requireFile(context, Uri.parse(again), false).isFile());
            assertEquals(2, store.downloadedAudioHistory().size());
            assertEquals(snapshot, store.historyRecord(ref).snapshotSong().toJson().toString());
            assertEquals(hashes.fullSha256, store.historyRecord(ref).fullHash);
        }
    }

    @Test public void additiveVersionTwoBackfillNeverAttributesUnprovenReplacementBytesToOldDelivery() throws Exception {
        try (StoreTestFixture fixture = new StoreTestFixture("download-history-backfill")) {
            Store store = fixture.open(); String tree = Uri.fromFile(fixture.directory).toString();
            File originalFile = wave(fixture.directory, "legacy-original.wav", 1);
            File verifiedFile = wave(fixture.directory, "legacy-checksum.wav", 700);
            AudioHasher.Hashes originalHash = AudioHasher.hash(originalFile, () -> false), verifiedHash = AudioHasher.hash(verifiedFile, () -> false);
            Song old = song("Legacy original title"), verified = song("Legacy checksummed title"), skipped = song("Legacy duplicate only");
            old.size = originalHash.size; verified.size = verifiedHash.size;
            verified.source = "drive"; verified.driveId = "legacy-checksummed-file"; verified.md5 = verifiedHash.md5;
            String originalUri = Uri.fromFile(originalFile).toString(), verifiedUri = Uri.fromFile(verifiedFile).toString();
            store.merge(Arrays.asList(old, verified, skipped));
            store.recordFile(originalUri, tree, originalFile.getName(), originalHash.size, originalFile.lastModified(), originalHash);
            store.recordMetadata(originalUri, AudioMetadata.empty().fallback(old)); store.complete(old, originalUri, false);
            store.recordFile(verifiedUri, tree, verifiedFile.getName(), verifiedHash.size, verifiedFile.lastModified(), verifiedHash);
            store.recordMetadata(verifiedUri, AudioMetadata.empty().fallback(verified)); store.complete(verified, verifiedUri, false);
            store.complete(skipped, originalUri, true, "metadata", "Legacy skip");
            File local = wave(fixture.directory, "legacy-local.wav", 2000); AudioHasher.Hashes localHash = AudioHasher.hash(local, () -> false);
            store.recordExisting(Uri.fromFile(local).toString(), local.getName(), localHash);

            // Reproduce the missing additive history table from an older preview,
            // with a files row already re-indexed after an external replacement.
            // The fixture retains the current schema version and exercises onOpen repair.
            File replacement = wave(fixture.directory, "replacement.wav", 900);
            AudioHasher.Hashes replacementHash = AudioHasher.hash(replacement, () -> false);
            assertNotEquals(originalHash.fullSha256, replacementHash.fullSha256);
            Files.copy(replacement.toPath(), originalFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
            SQLiteDatabase preview = store.getWritableDatabase();
            preview.execSQL("UPDATE files SET full_hash=?,audio_hash=?,md5=?,size=?,metadata_json=? WHERE uri=?",
                    new Object[]{replacementHash.fullSha256, replacementHash.audioSha256, replacementHash.md5, replacementHash.size,
                            new AudioMetadata.Value("Replacement title", "Replacement artist", "", 16000).toJson().toString(), originalUri});
            preview.execSQL("DROP TABLE download_history");

            int schemaVersion = preview.getVersion();
            store = fixture.open(); assertEquals(schemaVersion, store.getReadableDatabase().getVersion());
            assertEquals("Only the two proven successful app saves are backfilled", 2, store.downloadedAudioHistory().size());
            String oldRef = store.historicalUri(old), verifiedRef = store.historicalUri(verified);
            DownloadHistory migrated = store.historyRecord(oldRef); assertTrue(migrated.legacy);
            assertEquals(old.title, migrated.metadata.title); assertEquals(old.artist, migrated.metadata.artist);
            assertEquals("A mutable replacement hash is not historical proof", "", migrated.fullHash);
            assertEquals("", migrated.audioHash); assertEquals("", store.historicalFingerprintFor(oldRef));
            assertEquals("", store.historicalDuplicateUri(replacementHash));
            assertEquals(originalUri, store.duplicateUri(replacementHash));
            assertEquals("", store.historicalUri(skipped));
            DownloadHistory checksummed = store.historyRecord(verifiedRef); assertTrue(checksummed.legacy);
            assertEquals("The independently saved source MD5 proves the available file belongs to this delivery", verifiedHash.fullSha256, checksummed.fullHash);
            assertEquals(verifiedRef, store.historicalDuplicateUri(verifiedHash));
            store = fixture.open();
            assertEquals(2, store.downloadedAudioHistory().size()); assertEquals(oldRef, store.historicalUri(old));
            assertEquals(verifiedRef, store.historicalUri(verified));
            assertEquals(replacementHash.fullSha256, AudioHasher.hash(originalFile, () -> false).fullSha256);
        }
    }
}
