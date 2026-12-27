package com.musicupdater.app;

import android.content.Context;
import android.content.ContextWrapper;
import android.database.Cursor;
import android.net.Uri;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.nio.file.StandardCopyOption;
import java.util.Collections;
import java.util.UUID;
import static org.junit.Assert.*;

/** Real index/SQLite/codec decisions, isolated from the user's database and music directory. */
@RunWith(AndroidJUnit4.class)
public final class DuplicateDetectorInstrumentedTest {
    private static Context storageContext(StoreTestFixture fixture) {
        return new ContextWrapper(fixture.context) {
            @Override public File getFilesDir() { return new File(fixture.directory, "managed-files"); }
            @Override public File getExternalFilesDir(String type) { return null; }
        };
    }
    private static AppSettings settings(Context context) throws Exception {
        AppSettings settings = new AppSettings(); settings.duplicateMode = "smart"; settings.folderMode = "none";
        settings.treeUri = Uri.fromFile(ManagedMusicDirectory.create(context)).toString(); return settings;
    }
    private static Song song(String title, String artist, long durationMs) {
        Song song = new Song(); song.id = "duplicate-qa:" + UUID.randomUUID(); song.source = "nigun";
        song.title = title; song.artist = artist; song.durationMs = durationMs; song.date = System.currentTimeMillis();
        song.url = "https://music-updater-fixture.test/" + UUID.randomUUID() + ".wav"; return song;
    }
    private static int musicFiles(Context context, AppSettings settings) throws Exception {
        File[] files = ManagedMusicDirectory.requireFile(context, Uri.parse(settings.treeUri), true).listFiles();
        assertNotNull(files); int count = 0; for (File file : files) if (file.isFile()) count++; return count;
    }
    private static void report(String name, JSONObject value) throws Exception {
        Context target = InstrumentationRegistry.getInstrumentation().getTargetContext();
        File evidence = new File(target.getFilesDir(), "native-qa"); assertTrue(evidence.isDirectory() || evidence.mkdirs());
        value.put("status", "PASS").put("sdk", android.os.Build.VERSION.SDK_INT);
        try (FileOutputStream out = new FileOutputStream(new File(evidence, "duplicates-" + name + ".json"))) {
            out.write(value.toString(2).getBytes(StandardCharsets.UTF_8));
        }
    }

    @Test public void personalScanHonorsLevelAndAudioWithoutReusingDisabledTags() throws Exception {
        try(StoreTestFixture fixture=new StoreTestFixture("personal-levels")){
            Store store=fixture.open();
            Context context=storageContext(fixture);
            AppSettings policy=settings(context);
            Storage storage=new Storage(context,store,policy);
            String uri="content://fixture/reference/untitled";
            store.beginReferenceScan();
            store.stageReference("content://fixture/reference",uri,"001.wav",175000,1,
                    new AudioHasher.Hashes(),new AudioMetadata.Value("Morning Waves","Daniel Moran","",160000));
            store.finishReferenceScan("content://fixture/reference",true);
            store.prepareDuplicateLookup(()->false);
            Song incoming=song("Morning Waves","Daniel Moran",160000);
            for(String level:new String[]{"light","normal","strict"}){
                policy.duplicateLevel=level;
                for(boolean audio:new boolean[]{true,false}){
                    policy.duplicateAudio=audio;
                    DuplicateDetector detector=new DuplicateDetector(store,storage,policy,()->false);
                    DuplicateDetector.Match match=detector.beforeDownload(incoming);
                    assertEquals(level+" audio="+audio,audio&&!"light".equals(level),match.found());
                    if(match.found())assertEquals("reference:"+uri,match.uri);
                }
            }
            policy.filterDuplicates=false;
            policy.duplicateAudio=true;
            assertFalse(new DuplicateDetector(store,storage,policy,()->false).beforeDownload(incoming).found());
        }
    }

    @Test public void realIndexEnablesMetadataPreflightRejectsArtistDurationConflictsAndKeepsLegacyModeSafe() throws Exception {
        try (StoreTestFixture fixture = new StoreTestFixture("duplicate-metadata")) {
            Store store = fixture.open(); Context context = storageContext(fixture); AppSettings settings = settings(context);
            Storage storage = new Storage(context, store, settings); String token = UUID.randomUUID().toString();
            File source = AcousticFingerprintInstrumentedTest.wave(fixture.directory, "original.wav", 16,
                    t -> AcousticFingerprintInstrumentedTest.sound(t, 1));
            Song existing = song("Daniel Moran - Morning Waves " + token, "Daniel Moran", 16000);
            store.merge(Collections.singletonList(existing)); AudioHasher.Hashes hash = AudioHasher.hash(source, () -> false);
            String saved = storage.save(source, existing, hash, () -> false);
            assertFalse("Saved metadata must be recovered by the real index", store.metadataCurrent(saved));
            Storage.IndexResult indexed = storage.index(() -> false, ignored -> { });
            assertEquals(1, indexed.checked); assertEquals(0, indexed.failed); assertFalse(indexed.incomplete);
            Store.AudioFile candidate = store.audioFile(saved); assertNotNull(candidate);
            assertEquals(existing.artist, candidate.metadata.artist); assertEquals(existing.title, candidate.metadata.title);
            assertTrue(candidate.metadata.durationMs > 0);
            assertTrue(candidate.name.contains("Daniel Moran"));
            Song incoming = SourceRepository.parseNigun(
                    "<article class='song'><button class='pp' data-pid='metadata-preflight' data-title='Morning, Waves "
                            + token + " (Official Audio)' data-artist='DANIEL MORAN'></button>"
                            + "<a href='/audio/Morning-Waves.mp3'>Audio</a></article>", "https://nigun.pages.dev/").get(0);
            assertEquals("Morning-Waves", incoming.fileName);
            assertEquals("DANIEL MORAN", incoming.artist);
            incoming.durationMs = candidate.metadata.durationMs;
            assertEquals("", store.knownUri(incoming)); assertEquals("", incoming.md5);
            DuplicateDetector detector = new DuplicateDetector(store, storage, settings, () -> false);
            DuplicateDetector.Match matched = detector.beforeDownload(incoming);
            assertTrue(matched.reason, matched.found()); assertEquals("metadata", matched.kind); assertEquals(saved, matched.uri);
            long hits=detector.preflightCacheHits();
            assertEquals(saved,detector.beforeDownload(incoming).uri);
            assertEquals("Unchanged preflight uses the bounded cache",hits+1,detector.preflightCacheHits());
            // Compare equivalent actual metadata preflights on the same
            // indexed library. metadataMatch is the uncached baseline policy;
            // beforeDownload retains physical and epoch validation on hits.
            final int repeats=40;
            for(int i=0;i<5;i++){assertEquals(saved,detector.metadataMatch(incoming,AudioMetadata.empty()).uri);assertEquals(saved,detector.beforeDownload(incoming).uri);}
            long baselineStart=System.nanoTime();
            for(int i=0;i<repeats;i++)assertEquals(saved,detector.metadataMatch(incoming,AudioMetadata.empty()).uri);
            long baselineNs=System.nanoTime()-baselineStart;
            long cachedHits=detector.preflightCacheHits(),candidateStart=System.nanoTime();
            for(int i=0;i<repeats;i++)assertEquals(saved,detector.beforeDownload(incoming).uri);
            long candidateNs=System.nanoTime()-candidateStart;
            assertEquals(repeats,detector.preflightCacheHits()-cachedHits);
            android.util.Log.i("MusicUpdaterQA","DUPLICATE_BENCH repeats="+repeats+" baseline_ns="+baselineNs+" candidate_ns="+candidateNs+" hits="+(detector.preflightCacheHits()-cachedHits)+" identity=PASS");
            Song differentArtist = Song.fromJson(incoming.toJson()); differentArtist.artist = "Another Singer";
            assertFalse(detector.beforeDownload(differentArtist).found());
            Song differentDuration = Song.fromJson(incoming.toJson()); differentDuration.durationMs += 30000;
            assertTrue(detector.beforeDownload(differentDuration).found());
            // Preserve the published 1.0.167 identity policy while caching
            // exactly the same positive and negative decisions.
            long afterDuration=detector.preflightCacheHits();
            assertTrue(detector.beforeDownload(differentDuration).found());
            assertEquals(afterDuration+1,detector.preflightCacheHits());
            long afterConflict=detector.preflightCacheHits();
            assertFalse(detector.beforeDownload(differentArtist).found());
            assertEquals(afterConflict+1,detector.preflightCacheHits());
            assertEquals(1, musicFiles(context, settings));
            assertEquals(hash.fullSha256, AudioHasher.hash(new File(Uri.parse(saved).getPath()), () -> false).fullSha256);

            // The first query has built the session's metadata retrieval index.
            // A later real commit must join it without reconstructing the detector.
            File addedSource = AcousticFingerprintInstrumentedTest.wave(fixture.directory, "later-recording.wav", 16,
                    t -> AcousticFingerprintInstrumentedTest.sound(t, 900));
            Song added = song("Evening Trails " + token, "Miriam Levi", 16000);
            Song addedQuery = song("Evening, Trails " + token + " (Official Audio)", "MIRIAM LEVI", 16000);
            assertFalse("A negative verdict is cached before the library changes",detector.beforeDownload(addedQuery).found());
            assertFalse(detector.beforeDownload(addedQuery).found());
            AudioHasher.Hashes addedHash = AudioHasher.hash(addedSource, () -> false);
            assertNotEquals(hash.fullSha256, addedHash.fullSha256);
            store.merge(Collections.singletonList(added));
            String addedUri = storage.save(addedSource, added, addedHash, () -> false,
                    AudioMetadata.empty().fallback(added), null);
            assertTrue("A completed save invalidates the previously cached negative", detector.beforeDownload(addedQuery).found());
            detector.saved(added, addedUri, null);
            DuplicateDetector.Match addedMatch = detector.beforeDownload(addedQuery);
            assertTrue("saved() must add the new artist/candidate to the existing index", addedMatch.found());
            assertEquals("metadata", addedMatch.kind); assertEquals(addedUri, addedMatch.uri);
            File changed = new File(Uri.parse(addedUri).getPath()); long before = changed.length();
            Files.write(changed.toPath(), new byte[]{17}, StandardOpenOption.APPEND);
            String retainedHistory = store.historicalUri(added); assertTrue(retainedHistory.startsWith("history:"));
            assertEquals("Changed bytes invalidate file evidence, but keep the actual previous delivery",
                    retainedHistory, detector.beforeDownload(addedQuery).uri);
            assertEquals("A later query must use retained history instead of resurrecting the stale physical candidate",
                    retainedHistory, detector.beforeDownload(addedQuery).uri);
            assertNull(store.audioFile(addedUri));
            assertTrue("Invalidating a candidate must preserve its modified file", changed.isFile());
            assertEquals(before + 1, changed.length());
            assertEquals(saved, detector.beforeDownload(incoming).uri);

            // Old content-only preference is retired; loading it must not disable
            // conservative metadata preflight or admit an already saved recording.
            AppSettings migrated = AppSettings.fromPersistedJson(new JSONObject().put("duplicateMode", "content"));
            assertEquals("smart", migrated.duplicateMode);
            settings.duplicateMode = "content";
            DuplicateDetector legacyMode = new DuplicateDetector(store, storage, settings, () -> false);
            DuplicateDetector.Match legacyMatch = legacyMode.beforeDownload(incoming);
            assertTrue(legacyMatch.reason, legacyMatch.found());
            assertEquals("metadata", legacyMatch.kind); assertEquals(saved, legacyMatch.uri);
            assertFalse(legacyMode.beforeDownload(differentArtist).found());
            assertTrue(legacyMode.beforeDownload(differentDuration).found());
            assertEquals(2, musicFiles(context, settings));
            assertEquals(hash.fullSha256, AudioHasher.hash(new File(Uri.parse(saved).getPath()), () -> false).fullSha256);
            report("metadata-index", new JSONObject().put("nativeIndex", true).put("metadataPreflight", true)
                    .put("sourceArtistWithTitleOnlyFilename", true)
                    .put("artistConflictRejected", true).put("durationDifferenceAccepted", true).put("legacyContentModeKeepsMetadataProtection", true)
                    .put("laterCommitIndexed", true).put("changedCandidateRemoved", true).put("staleIndexNotResurrected", true)
                    .put("successfulHistoryRetained", true).put("originalPreserved", true).put("duplicateCopyCreated", false));
        }
    }

    @Test public void wavAndAacSignaturesSurviveDatabaseReopenAndChangedFilesInvalidateCandidates() throws Exception {
        try (StoreTestFixture fixture = new StoreTestFixture("duplicate-acoustic")) {
            Context context = storageContext(fixture); AppSettings settings = settings(context);
            File wav = AcousticFingerprintInstrumentedTest.wave(fixture.directory, "incoming-wav.wav", 36,
                    t -> AcousticFingerprintInstrumentedTest.sound(t, 1));
            File aac = AcousticFingerprintInstrumentedTest.aac(fixture.directory, "incoming-aac.m4a", 36, 64000,
                    t -> AcousticFingerprintInstrumentedTest.sound(t, 1));
            AcousticFingerprint.Result wavSignature = AcousticFingerprint.read(wav, () -> false), aacSignature = AcousticFingerprint.read(aac, () -> false);
            assertTrue(wavSignature.reason, wavSignature.usable); assertTrue(aacSignature.reason, aacSignature.usable);
            File[] sources = {wav, aac}; AcousticFingerprint.Result[] signatures = {wavSignature, aacSignature};
            JSONArray formats = new JSONArray();
            // Persist each real format in turn, reopen SQLite, and compare the
            // other format. Only one copy ever exists in the destination.
            for (int format = 0; format < sources.length; format++) {
                Store store = fixture.open(); Storage storage = new Storage(context, store, settings);
                AcousticFingerprint.Result existingSignature = signatures[format], incomingSignature = signatures[1 - format];
                Song existing = song("Saved Local Recording " + UUID.randomUUID(), "First Performer", existingSignature.durationMs);
                store.merge(Collections.singletonList(existing)); AudioHasher.Hashes hash = AudioHasher.hash(sources[format], () -> false);
                String saved = storage.save(sources[format], existing, hash, () -> false,
                        AudioMetadata.empty().fallback(existing), format == 0 ? null : existingSignature);
                String historyRef = store.historicalUri(existing); assertTrue(historyRef.startsWith("history:"));
                if (format == 0) {
                    assertEquals("", store.historicalFingerprintFor(historyRef));
                    store.recordFingerprint(saved, existingSignature);
                }
                assertEquals(existingSignature.signature, store.fingerprintFor(saved));
                assertEquals("Verified analysis of unchanged bytes enriches the successful history", existingSignature.signature,
                        store.historicalFingerprintFor(historyRef));
                store = fixture.open(); storage = new Storage(context, store, settings);
                assertEquals("Signature must survive real SQLite close/reopen", existingSignature.signature, store.fingerprintFor(saved));
                Storage.IndexResult indexed = storage.index(() -> false, ignored -> { });
                assertEquals(1, indexed.checked); assertEquals(0, indexed.failed);
                Song unrelated = song("Completely Different File Name", "Other Label", incomingSignature.durationMs);
                Song incoming = song(existing.title, "Other Label", incomingSignature.durationMs);
                store.merge(Collections.singletonList(incoming)); assertEquals("", store.knownUri(incoming));
                DuplicateDetector detector = new DuplicateDetector(store, storage, settings, () -> false);
                assertFalse("Metadata must not satisfy this acoustic case", detector.beforeDownload(incoming).found());
                assertTrue("Duration alone must not trigger acoustic decoding", detector.acousticCandidates(unrelated, AudioMetadata.empty()).isEmpty());
                assertFalse(detector.acousticCandidates(incoming, AudioMetadata.empty()).isEmpty());
                DuplicateDetector.Match match = detector.acousticMatch(detector.acousticCandidates(incoming, AudioMetadata.empty()), incomingSignature);
                assertTrue(match.reason, match.found()); assertEquals("acoustic", match.kind); assertEquals(saved, match.uri);
                store.complete(incoming, match.uri, true, match.kind, match.reason);
                assertEquals("duplicate", store.statusForSong(incoming.id)); assertEquals(saved, store.uriForSong(incoming.id));
                try (Cursor row = store.getReadableDatabase().rawQuery("SELECT duplicate_kind FROM songs WHERE id=?", new String[]{incoming.id})) {
                    assertTrue(row.moveToFirst()); assertEquals("acoustic", row.getString(0));
                }
                File original = new File(Uri.parse(saved).getPath()); assertTrue(original.isFile());
                assertEquals(hash.fullSha256, AudioHasher.hash(original, () -> false).fullSha256);
                assertEquals(1, musicFiles(context, settings));
                AcousticSignature.Match scored = AcousticSignature.compare(store.fingerprintFor(saved), incomingSignature.signature);
                formats.put(new JSONObject().put("storedFormat", format == 0 ? "WAV" : "AAC64")
                        .put("matchKind", match.kind).put("similarity", scored.similarity).put("comparedFrames", scored.comparedFrames)
                        .put("persistedAfterReopen", true).put("secondCopyCreated", false));
                long before = original.length(); Files.write(original.toPath(), new byte[]{17}, StandardOpenOption.APPEND);
                DuplicateDetector.Match historical = detector.acousticMatch(detector.acousticCandidates(incoming, AudioMetadata.empty()), incomingSignature);
                assertTrue(historical.found()); assertEquals("acoustic", historical.kind);
                assertEquals("Changed physical bytes do not erase the previously downloaded recording", historyRef, historical.uri);
                assertNull(store.audioFile(saved)); assertEquals("", store.fingerprintFor(saved));
                assertEquals(existingSignature.signature, store.historicalFingerprintFor(historyRef));
                assertTrue("Invalidation must not delete the user's file", original.isFile()); assertEquals(before + 1, original.length());
                assertTrue(original.delete());
                store = fixture.open(); storage = new Storage(context, store, settings);
                DuplicateDetector reopened = new DuplicateDetector(store, storage, settings, () -> false);
                assertEquals("Cross-format history survives physical deletion and SQLite reopening", historyRef,
                        reopened.acousticMatch(reopened.acousticCandidates(incoming, AudioMetadata.empty()), incomingSignature).uri);
            }
            report("persisted-acoustic", new JSONObject().put("formats", formats).put("modifiedCandidateInvalidated", true)
                    .put("invalidationPreservesFile", true).put("crossFormatHistoryAfterDeletion", true).put("isolatedDatabase", true));
        }
    }

    @Test public void replacedTaglessFileCannotInheritThePreviousSavedRecordingIdentity() throws Exception {
        try (StoreTestFixture fixture = new StoreTestFixture("duplicate-replaced-tags")) {
            Store store = fixture.open(); Context context = storageContext(fixture); AppSettings settings = settings(context);
            Storage storage = new Storage(context, store, settings); String token = UUID.randomUUID().toString();
            Song originalSong = song("Morning Waves " + token, "Daniel Moran", 16000);
            File source = AcousticFingerprintInstrumentedTest.wave(fixture.directory, "first.wav", 16,
                    t -> AcousticFingerprintInstrumentedTest.sound(t, 1));
            AudioHasher.Hashes oldHash = AudioHasher.hash(source, () -> false);
            store.merge(Collections.singletonList(originalSong));
            String saved = storage.save(source, originalSong, oldHash, () -> false);
            assertEquals(0, storage.index(() -> false, ignored -> { }).failed);
            assertEquals(originalSong.artist, store.audioFile(saved).metadata.artist);
            assertEquals(saved, store.knownUri(originalSong));
            String historicalRef = store.historicalUri(originalSong); assertTrue(historicalRef.startsWith("history:"));
            DownloadHistory history = store.historyRecord(historicalRef); assertEquals(oldHash.fullSha256, history.fullHash);
            assertEquals(originalSong.artist, history.metadata.artist);
            assertEquals("exact", store.knownDuplicateDecision(originalSong.id, saved).getString("kind"));
            Song priorDuplicate = song(originalSong.title, originalSong.artist, originalSong.durationMs);
            store.merge(Collections.singletonList(priorDuplicate));
            String metadataReason = "לא נשמר עותק נוסף: שם השיר והאמן תואמים לקובץ שכבר קיים";
            store.complete(priorDuplicate, saved, true, "metadata", metadataReason);
            assertEquals("A skip is not a successful app download", 1, store.downloadedAudioHistory().size());
            assertEquals("metadata", store.knownDuplicateDecision(priorDuplicate.id, saved).getString("kind"));
            assertEquals(metadataReason, store.knownDuplicateDecision(priorDuplicate.id, saved).getString("reason"));
            assertEquals("exact", store.knownDuplicateDecision(priorDuplicate.id, saved + "-different").getString("kind"));
            File originalPath = new File(Uri.parse(saved).getPath());
            // Change size while keeping the duration close:
            // duration alone must not hide stale title/artist reuse in this case.
            File replacement = AcousticFingerprintInstrumentedTest.wave(fixture.directory, "replacement.wav", 17,
                    t -> AcousticFingerprintInstrumentedTest.sound(t, 900));
            AudioHasher.Hashes newHash = AudioHasher.hash(replacement, () -> false);
            assertNotEquals(oldHash.fullSha256, newHash.fullSha256);
            assertEquals("WAV has no separate MP3 payload hash", "", oldHash.audioSha256);
            assertEquals("", newHash.audioSha256);
            Files.copy(replacement.toPath(), originalPath.toPath(), StandardCopyOption.REPLACE_EXISTING);
            Storage.IndexResult indexed = storage.index(() -> false, ignored -> { });
            assertEquals(1, indexed.hashed); assertEquals(0, indexed.failed);
            Store.AudioFile changed = store.audioFile(saved); assertNotNull(changed);
            assertTrue(changed.metadata.durationMs >= 16500 && changed.metadata.durationMs <= 17500);
            assertEquals("Tagless replacement must not inherit old artist", "", changed.metadata.artist);
            assertEquals("Tagless replacement must not inherit old title", "", changed.metadata.title);
            assertEquals("Historical catalogue metadata remains on its own remote row", originalSong.artist, store.song(originalSong.id).artist);
            assertEquals("Replacement receives its own local identity", "local", store.savedMetadata(saved).source);
            assertEquals("", store.savedMetadata(saved).artist);
            assertEquals("Replaced bytes must not impersonate the old recording's current file", "", store.knownUri(originalSong));
            assertEquals("Successful app delivery is retained independently", historicalRef, store.historicalUri(originalSong));
            assertEquals(oldHash.fullSha256, store.historyRecord(historicalRef).fullHash);
            assertEquals("A prior metadata skip must lose the replaced-file association", "", store.knownUri(priorDuplicate));
            assertEquals("new", store.statusForSong(originalSong.id)); assertEquals("new", store.statusForSong(priorDuplicate.id));
            assertEquals("", store.uriForSong(originalSong.id)); assertEquals("", store.uriForSong(priorDuplicate.id));
            assertEquals(1, store.candidates(settings, originalSong.id).size());
            Song incomingOriginal = song(originalSong.title + " (Official Audio)", originalSong.artist, originalSong.durationMs);
            assertTrue("Durations deliberately remain close", Math.abs(incomingOriginal.durationMs-changed.metadata.durationMs)<=2500);
            DuplicateDetector detector = new DuplicateDetector(store, storage, settings, () -> false);
            DuplicateDetector.Match historicalMatch = detector.beforeDownload(incomingOriginal);
            assertTrue(historicalMatch.found()); assertEquals("metadata", historicalMatch.kind);
            assertEquals("The old recording matches its download history, never the replacement's stale tags", historicalRef, historicalMatch.uri);
            JSONObject comparison = store.duplicateComparison(incomingOriginal, historicalMatch.uri, historicalMatch.kind, historicalMatch.reason);
            assertEquals("history", comparison.getJSONObject("existing").getString("evidence"));
            assertEquals("", comparison.getJSONObject("existing").getString("displayPath"));
            assertEquals("", store.duplicateUri(oldHash)); assertEquals(saved, store.duplicateUri(newHash));
            assertEquals(historicalRef, store.historicalDuplicateUri(oldHash)); assertEquals("", store.historicalDuplicateUri(newHash));
            assertEquals(1, musicFiles(context, settings)); assertTrue(originalPath.isFile());
            assertEquals(newHash.fullSha256, AudioHasher.hash(originalPath, () -> false).fullSha256);
            assertTagOnlyChangePreservesRemoteIdentity(store, settings, originalPath.getParentFile());
            report("replaced-tagless", new JSONObject().put("sameUriReindexed", true).put("historicalMetadataNotReused", true)
                    .put("durationGuardDidNotMaskFailure", true).put("oldContentHashInvalidated", true).put("replacementPreserved", true)
                    .put("staleCurrentBindingsDetached", true).put("successfulHistoryPreserved", true)
                    .put("priorDecisionKindPreserved", true).put("tagOnlyIdentityPreserved", true));
        }
    }

    private static void assertTagOnlyChangePreservesRemoteIdentity(Store store, AppSettings settings, File directory) throws Exception {
        // Real hashing over generated MPEG frame bytes: no fabricated digest values.
        byte[] frames = new byte[417 * 4]; java.util.Arrays.fill(frames, (byte)0x35);
        for (int offset = 0; offset < frames.length; offset += 417) {
            frames[offset] = (byte)0xff; frames[offset + 1] = (byte)0xfb;
            frames[offset + 2] = (byte)0x90; frames[offset + 3] = 0;
        }
        File tagged = new File(directory, "tag-only-" + UUID.randomUUID() + ".mp3");
        Files.write(tagged.toPath(), frames);
        AudioHasher.Hashes first = AudioHasher.hash(tagged, () -> false);
        String uri = Uri.fromFile(tagged).toString(); Song song = song("Tag preservation", "Generated Fixture", 0);
        store.merge(Collections.singletonList(song));
        store.recordFile(uri, settings.treeUri, tagged.getName(), first.size, tagged.lastModified(), first);
        store.complete(song, uri, false);
        String historyRef = store.historicalUri(song);
        byte[] id3 = new byte[128]; id3[0] = 'T'; id3[1] = 'A'; id3[2] = 'G'; id3[3] = 'Q';
        Files.write(tagged.toPath(), id3, StandardOpenOption.APPEND);
        AudioHasher.Hashes retagged = AudioHasher.hash(tagged, () -> false);
        assertNotEquals(first.fullSha256, retagged.fullSha256); assertFalse(first.audioSha256.isEmpty());
        assertEquals(first.audioSha256, retagged.audioSha256);
        store.recordFile(uri, settings.treeUri, tagged.getName(), retagged.size, tagged.lastModified(), retagged);
        store.recordExisting(uri, tagged.getName(), retagged);
        assertEquals(uri, store.knownUri(song)); assertEquals("downloaded", store.statusForSong(song.id));
        assertEquals(historyRef, store.historicalUri(song)); assertEquals(first.fullSha256, store.historyRecord(historyRef).fullHash);
        assertEquals(historyRef, store.historicalDuplicateUri(retagged));
        assertEquals(retagged.fullSha256, AudioHasher.hash(tagged, () -> false).fullSha256);
    }
    @Test public void indexedHebrewRecordingMatchesAlternateSingerSpellingBeforeDownload() throws Exception {
        try(StoreTestFixture fixture=new StoreTestFixture("duplicate-hebrew")){
            Store store=fixture.open();
            Context context=storageContext(fixture);
            AppSettings settings=settings(context);
            Storage storage=new Storage(context,store,settings);
            File audio=AcousticFingerprintInstrumentedTest.wave(fixture.directory,"hebrew.wav",16,
                    t->AcousticFingerprintInstrumentedTest.sound(t,1));
            Song existing=song("ארשת","דודי קאליש & שלום לעממער",16000);
            store.merge(Collections.singletonList(existing));
            String saved=storage.save(audio,existing,AudioHasher.hash(audio,()->false),()->false);
            Storage.IndexResult indexed=storage.index(()->false,ignored->{});
            assertEquals(0,indexed.failed);
            DuplicateDetector detector=new DuplicateDetector(store,storage,settings,()->false);
            Song incoming=song("ארשת","דודי קאליש & שלום למר & מקהלת ידידים",16081);
            DuplicateDetector.Match match=detector.beforeDownload(incoming);
            assertTrue(match.reason,match.found());
            assertEquals(saved,match.uri);
            assertEquals("metadata",match.kind);
            assertTrue(detector.beforeDownload(song("ארשת - ווקאלי",incoming.artist,16081)).found());
            Song other=song("ארשת - ווקאלי",incoming.artist,48000);
            other.date=existing.date-90L*86400000;
            assertFalse(detector.beforeDownload(other).found());
        }
    }
}
