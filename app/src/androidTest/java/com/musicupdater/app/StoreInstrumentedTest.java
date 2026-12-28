package com.musicupdater.app;

import android.content.Context;
import android.content.ContextWrapper;
import android.database.Cursor;
import android.database.DatabaseErrorHandler;
import android.database.sqlite.SQLiteDatabase;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Exercises real Android SQLite, transactions and durable state. Each test owns a uniquely
 * named cache directory and a private Store instance. It never opens the production database,
 * modifies user preferences or invokes a network source. Any generated audio fixture
 * stays inside that test's owned cache directory and is removed during cleanup.
 */
@RunWith(AndroidJUnit4.class)
public final class StoreInstrumentedTest {
    private Store store;
    private IsolatedDatabaseContext context;
    private File directory;

    @Before public void createIsolatedStore() throws Exception {
        Context target = InstrumentationRegistry.getInstrumentation().getTargetContext();
        directory = new File(target.getCacheDir(), "store-instrumentation-" + UUID.randomUUID());
        assertTrue("Could not create isolated database directory", directory.mkdirs());
        context = new IsolatedDatabaseContext(target, directory);
        store = newStore(context);
        store.getWritableDatabase();
    }

    @After public void removeIsolatedStore() {
        if (store != null) store.close();
        if (context != null) context.deleteDatabase("music-updater.db");
        if (directory != null) {
            File[] remnants = directory.listFiles();
            if (remnants != null) for (File file : remnants) file.delete();
            directory.delete();
        }
    }

    @Test public void monthlyReservationsShareDailyHistoryAndResetAtChosenGregorianDay() {
        java.time.LocalDate day = java.time.LocalDate.of(2024, 3, 9);
        assertEquals(java.time.LocalDate.of(2024, 3, 11),
                AppSettings.quotaCycleStart(day.plusDays(2), 11));
        Store.Reservation first = store.reserve(800, 500, 750, day, 11);
        assertEquals(500, first.amount);
        assertEquals(250, store.reserve(400, 500, 750, day.plusDays(1), 11).amount);
        assertEquals(0, store.reserve(50, Long.MAX_VALUE, 750, day.plusDays(1), 11).amount);
        store.refund(first, 100);
        assertEquals(100, store.reserve(400, Long.MAX_VALUE, 750, day.plusDays(1), 11).amount);
        assertEquals(750, store.reserve(900, Long.MAX_VALUE, 750, day.plusDays(2), 11).amount);
        assertEquals(0, store.reserve(50, 500, 750, day.plusDays(2), 11).amount);
    }

    @Test public void trafficBreakdownPreservesLegacyUsageRefundsAndTransferOutcomes() throws Exception {
        AppSettings settings = new AppSettings();
        assertEquals(25, store.reserve(25, Long.MAX_VALUE).amount);
        Store.Reservation scan = store.reserve(600, settings, NetworkUsage.SCAN, "");
        store.refund(scan, 100);
        store.reserve(200, settings, NetworkUsage.TRANSFER, "saved");
        Song saved = new Song(); saved.id = "traffic:saved"; saved.title = "Test audio"; saved.size = 200;
        store.merge(Collections.singletonList(saved));
        store.completeSaved(saved, "content://fixture/saved", "saved");
        store.reserve(90, settings, NetworkUsage.TRANSFER, "failed");
        store.finishNetworkTransfer("failed", NetworkUsage.FAILED);
        store.reserve(120, settings, NetworkUsage.TRANSFER, "loss");
        store.finishNetworkTransfer("", NetworkUsage.INTERRUPTED);
        for (String period : new String[]{"today", "cycle"}) {
            JSONObject report = store.networkUsage(settings).getJSONObject(period);
            JSONObject categories = report.getJSONObject("breakdown");
            assertEquals(935, report.getLong("total"));
            assertEquals(500, categories.getLong(NetworkUsage.SCAN));
            assertEquals(200, categories.getLong(NetworkUsage.SAVED));
            assertEquals(90, categories.getLong(NetworkUsage.FAILED));
            assertEquals(120, categories.getLong(NetworkUsage.INTERRUPTED));
            assertEquals(25, categories.getLong(NetworkUsage.UNCLASSIFIED));
            assertFalse(categories.has(NetworkUsage.TRANSFER));
        }
    }

    @Test public void reservesStrictLimitAndRefundsOnlyUnusedBytes() {
        Store.Reservation first = store.reserve(700, 1000);
        assertEquals(700, first.amount);
        store.refund(first, 200);
        assertEquals(500L, store.todayBytes());

        Store.Reservation second = store.reserve(800, 1000);
        assertEquals(500, second.amount);
        assertEquals(1000L, store.todayBytes());
        assertEquals(0, store.reserve(1, 1000).amount);

        // Invalid refund values must not create additional download allowance.
        store.refund(second, second.amount + 1);
        store.refund(second, -1);
        assertEquals(1000L, store.todayBytes());
        store.refund(second, 50);
        assertEquals(950L, store.todayBytes());
        assertEquals(50, store.reserve(100, 1000).amount);
        assertEquals(1000L, store.todayBytes());
        assertEquals(0, store.reserve(1, 900).amount);
    }

    @Test public void unfinishedReservationSurvivesDatabaseReopen() throws Exception {
        assertEquals(65536, store.reserve(65536, 100000).amount);
        // No refund simulates interruption between reserving and consuming a block.
        store.close();
        store = newStore(context);
        assertEquals(65536L, store.todayBytes());
        assertEquals(34464, store.reserve(100000, 100000).amount);
        assertEquals(100000L, store.todayBytes());
    }

    @Test public void usageAndRefundsStayOnTheirOriginalCalendarDay() {
        String yesterday = LocalDate.now().minusDays(1).toString();
        store.getWritableDatabase().execSQL("INSERT INTO usage(day,bytes) VALUES(?,?)", new Object[]{yesterday, 400});
        assertEquals(0L, store.todayBytes());
        Store.Reservation today = store.reserve(100, 1000);
        assertEquals(LocalDate.now().toString(), today.day);

        // Model a read begun before midnight whose unused reservation is refunded afterwards.
        store.refund(new Store.Reservation(yesterday, 100), 50);
        assertEquals(100L, store.todayBytes());
        try (Cursor cursor = store.getReadableDatabase().rawQuery("SELECT bytes FROM usage WHERE day=?", new String[]{yesterday})) {
            assertTrue(cursor.moveToFirst());
            assertEquals(350L, cursor.getLong(0));
        }
    }

    @Test public void competingThreadsCannotOverbookDailyQuota() throws Exception {
        final int workers = 8;
        final long limit = 20000;
        ExecutorService executor = Executors.newFixedThreadPool(workers);
        CountDownLatch ready = new CountDownLatch(workers), start = new CountDownLatch(1);
        List<Future<Long>> results = new ArrayList<>();
        try {
            for (int worker = 0; worker < workers; worker++) results.add(executor.submit(() -> {
                ready.countDown();
                if (!start.await(30, TimeUnit.SECONDS)) throw new IllegalStateException("Concurrent start timed out");
                long allocated = 0;
                for (int attempt = 0; attempt < 40; attempt++) {
                    Store.Reservation reservation = store.reserve(97, limit);
                    assertTrue(reservation.amount >= 0 && reservation.amount <= 97);
                    allocated += reservation.amount;
                }
                return allocated;
            }));
            assertTrue("Workers did not become ready", ready.await(30, TimeUnit.SECONDS));
            start.countDown();
            long total = 0;
            for (Future<Long> result : results) total += result.get(90, TimeUnit.SECONDS);
            assertEquals(limit, total);
            assertEquals(limit, store.todayBytes());
            assertEquals(0, store.reserve(65536, limit).amount);
        } finally {
            start.countDown();
            executor.shutdownNow();
            assertTrue("Test worker threads did not terminate", executor.awaitTermination(30, TimeUnit.SECONDS));
        }
    }

    @Test public void replacingPublicDriveContentDoesNotMatchOlderRevision() {
        Song original = driveSong("g:file:old", "modified-old", "");
        store.merge(Collections.singletonList(original));
        store.complete(original, "content://test/original", false);

        Song replacement = driveSong("g:file:new", "modified-new", "");
        assertEquals("", store.knownUri(replacement));
        Song sameRevisionDifferentTitle = driveSong("another-catalog-id", "modified-old", "");
        sameRevisionDifferentTitle.title = "Renamed copy";
        assertEquals("content://test/original", store.knownUri(sameRevisionDifferentTitle));
    }

    @Test public void driveChecksumChangeIsANewContentIdentity() {
        Song original = driveSong("g:file:checksum-a", "same-time", repeated('a', 32));
        store.merge(Collections.singletonList(original));
        store.complete(original, "content://test/checksum-a", false);

        Song changed = driveSong("g:file:checksum-b", "same-time", repeated('b', 32));
        assertEquals("", store.knownUri(changed));
        Song unchanged = driveSong("g:file:alias", "later-time", repeated('a', 32));
        assertEquals("content://test/checksum-a", store.knownUri(unchanged));
    }

    @Test public void disabledDuplicatesOnlyRememberAutomaticDeliveriesBySourceId() throws Exception {
        AppSettings settings=onlySource("drive");
        settings.filterDuplicates=false;
        settings.validate();
        Song first=song("first","drive",0),second=song("second","drive",0);
        first.md5=second.md5=repeated('a',32);
        store.merge(Arrays.asList(first,second));
        store.complete(first,"content://test/first",false);
        assertEquals(setOf("first","second"),ids(store.candidates(settings,"",false)));
        assertEquals(Collections.singleton("second"),ids(store.candidates(settings,"",true)));
        store.status(first.id,"new","");
        assertEquals(Collections.singleton("second"),ids(store.candidates(settings,"",true)));
    }

    @Test public void successfulDriveRefreshRemovesOldCandidatesButPreservesHistory() throws Exception {
        AppSettings settings = onlySource("drive");
        Song retained = song("retained", "drive", 0), removed = song("removed", "drive", 0);
        Song delivered = song("delivered", "drive", 0), fresh = song("fresh", "drive", 0);
        store.merge(Arrays.asList(retained, removed, delivered));
        store.complete(delivered, "content://test/delivered", false);

        store.mergeCatalog(Arrays.asList(retained, fresh), sourceState("drive", "ok"));
        assertEquals(setOf("retained", "fresh"), ids(store.candidates(settings, "")));
        assertEquals(setOf("retained", "fresh"), jsonIds(store.songList(false, settings)));
        assertEquals(Collections.singleton("delivered"), jsonIds(store.songList(true, settings)));
        assertTrue(store.candidates(settings, "removed").isEmpty());
        assertEquals("content://test/delivered", store.knownUri(delivered));
    }

    @Test public void failedRefreshKeepsPreviouslyAvailableCatalogAndFolderChangeInvalidatesIt() throws Exception {
        AppSettings settings = onlySource("drive");
        Song cached = song("cached-drive", "drive", 0);
        Song unrelated = song("unrelated-site", "nigun", 0);
        store.merge(Arrays.asList(cached, unrelated));
        store.mergeCatalog(Collections.emptyList(), sourceState("drive", "error"));
        assertEquals(Collections.singleton("cached-drive"), ids(store.candidates(settings, "")));

        store.invalidateDriveCatalog();
        assertTrue(store.candidates(settings, "").isEmpty());
        settings.sourceNigun = true;
        assertEquals(Collections.singleton("unrelated-site"), ids(store.candidates(settings, "")));
    }

    @Test public void sourceFilteringOccursBeforeTheCatalogRowLimit() throws Exception {
        List<Song> songs = new ArrayList<>();
        long now = System.currentTimeMillis();
        for (int n = 0; n < 1510; n++) songs.add(song("disabled-" + n, "drive", now + n));
        songs.add(song("visible-older-song", "nigun", now - TimeUnit.DAYS.toMillis(1)));
        store.merge(songs);

        JSONArray visible = store.songList(false, onlySource("nigun"));
        assertEquals(1, visible.length());
        assertEquals("visible-older-song", visible.getJSONObject(0).getString("id"));
    }

    @Test public void publicationMidnightSurvivesBothUpdatePrefilters(){
        java.util.TimeZone previous=java.util.TimeZone.getDefault();
        try{
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("America/Los_Angeles"));
            long time=CoreRules.startOfDay("2026-12-24",ZoneId.of("Asia/Jerusalem"));
            Song valid=song("n:today","nigun",time),next=song("n:tomorrow","nigun",time+86400000L);
            valid.dateKind=next.dateKind="publication";
            AppSettings config=new AppSettings();config.dateMode="range";config.continuousUpdates=false;
            config.dateFrom=config.dateTo="2026-12-24";config.sourceNigun=true;
            store.merge(Arrays.asList(valid,next));
            List<Song> candidates=store.candidates(config,"");
            assertEquals(1,candidates.size());assertEquals(valid.id,candidates.get(0).id);
            assertEquals(1,store.songList(false,config).length());
        }finally{java.util.TimeZone.setDefault(previous);}
    }
    @Test public void quickLightRequiresMatchingFilenameAndExactNonzeroBytes(){
        String root="content://test/quick",path=root+"/item";
        store.beginReferenceScan();
        store.stageReference(root,path,"One.mp3",4200,100,new AudioHasher.Hashes(),AudioMetadata.empty());
        store.finishReferenceScan(root,true);
        assertEquals("reference:"+path,store.referenceNameSize("One.mp3",4200));
        assertEquals("",store.referenceNameSize("One.mp3",4201));
        assertEquals("",store.referenceNameSize("One.wav",4200));
        assertEquals("",store.referenceNameSize("Two.mp3",4200));
        assertEquals("",store.referenceNameSize("One.mp3",0));
    }

    @Test public void stoppedReferenceBatchKeepsTailAndPriorAudioEvidence(){
        String tree="content://test/batch",first=tree+"/0";
        store.beginReferenceScan();
        store.stageReference(tree,first,"0.mp3",4000,1234,hashes('a','b','c'),AudioMetadata.empty());
        store.stageReference(tree,tree+"/old","old.mp3",4000,1234,hashes('d','e','f'),AudioMetadata.empty());
        store.finishReferenceScan(tree,true);
        store.beginReferenceScan();
        Store.ReferenceBatch batch=store.new ReferenceBatch(tree);
        assertTrue(batch.reuseAudio(first,"0.mp3",4000,1234));
        for(int i=1;i<131;i++){
            batch.quick(tree+"/"+i,i+".mp3",4000,1234);
            batch.flushIfFull();
        }
        batch.flush();
        store.finishReferenceScan(tree,false,131);
        assertEquals(132,android.database.DatabaseUtils.longForQuery(store.getReadableDatabase(),
                "SELECT count(*) FROM reference_files WHERE tree_uri=?",new String[]{tree}));
        assertEquals("reference:"+first,store.referenceDuplicateUri(hashes('a','b','c'),true));
        assertFalse(batch.reuseAudio(tree+"/130","130.mp3",4000,1234));
    }

    @Test public void fastReferenceScanCannotStandInForAudioVerification() {
        String tree="content://test/music",uri=tree+"/track";
        store.beginReferenceScan();
        store.stageReference(tree,uri,"track.wav",4000,1234,new AudioHasher.Hashes(),AudioMetadata.empty());
        store.finishReferenceScan(tree,true);
        store.beginReferenceScan();
        try {
            assertTrue(store.stageUnchangedReference(uri,tree,"track.wav",4000,1234,false));
            assertFalse(store.stageUnchangedReference(uri,tree,"track.wav",4000,1234,true));
            assertFalse(store.stageUnchangedReference(uri,tree,"track.wav",5000,1234,false));
        } finally { store.discardReferenceStage(); }
    }

    @Test public void referenceResetClearsIndependentScanStatusAndEvidenceButKeepsLibrary() throws Exception {
        String a="content://test/folderA",b="content://test/folderB",fileA="content://test/refA",fileB="content://test/refB";
        AudioHasher.Hashes ha=hashes('a','b','c'),hb=hashes('d','e','f'),local=hashes('1','2','3');
        store.state("sync",new JSONObject().put("phase","done").put("message","actual update").toString());
        String home=store.readState("sync","");
        store.recordFile("content://test/local","content://test/localTree","local.wav",local.size,1234,local);
        store.recordExisting("content://test/local","local.wav",local);
        store.state("referenceTreeUri",a);store.state("referenceTreeName","A");
        store.beginReferenceScan();store.stageReference(a,fileA,"A.wav",ha.size,1234,ha,AudioMetadata.empty());store.finishReferenceScan(a,true);
        store.state("referenceTreeUri",b);store.state("referenceTreeName","B");
        store.beginReferenceScan();store.stageReference(b,fileB,"B.wav",hb.size,1234,hb,AudioMetadata.empty());store.finishReferenceScan(b,true);
        store.state("referenceLastCount","1");store.state("referenceLastResult","one folder result");store.state("referenceLastScan","1234");
        SyncSession.writeIndexState(store,"referenceIndex","done","one folder result",false);
        SyncSession.writeIndexState(store,"index","indexing","library only",true);
        JSONObject status=store.referenceStatus();
        assertEquals(2,status.optLong("count"));assertEquals("1",status.optString("lastCount"));assertEquals(2,status.getJSONArray("folders").length());
        assertEquals("reference:"+fileA,store.referenceMd5Uri(ha.md5));assertEquals("reference:"+fileB,store.referenceMd5Uri(hb.md5));
        store.beginReferenceScan();store.stageReference(b,"content://test/cancelled","cancelled.wav",ha.size,1234,ha,AudioMetadata.empty());store.discardReferenceStage();
        assertEquals(2,store.referenceCount());assertEquals(home,store.readState("sync",""));
        store.clearReferenceIndex();
        assertEquals(0,store.referenceCount());assertEquals("",store.referenceMd5Uri(ha.md5));assertEquals("",store.referenceMd5Uri(hb.md5));
        status=store.referenceStatus();assertEquals("",status.optString("lastResult"));assertEquals("",status.optString("lastCount"));assertEquals("",status.optString("lastScan"));assertEquals(0,status.getJSONArray("folders").length());assertFalse(status.getJSONObject("scan").has("phase"));
        assertEquals(b,store.readState("referenceTreeUri",""));assertEquals("content://test/local",store.md5DuplicateUri(local.md5));assertEquals(1,store.visibleLibrarySavedCount());assertEquals(home,store.readState("sync",""));
        assertTrue(new JSONObject(store.readState("libraryIndexSync","{}")).optBoolean("running"));
        store.clearLibraryListing();assertEquals("{}",store.readState("libraryIndexSync","{}"));assertEquals(home,store.readState("sync",""));
    }

    @Test public void libraryScanDistinguishesMissingTagsHiddenAndReplacedFiles() {
        String uri="content://test/scan-state";
        AudioHasher.Hashes original=hashes('a','b','c');
        store.recordFile(uri,"content://test/tree","Original.mp3",original.size,1234,original);
        assertEquals(Store.LibraryIndex.CHANGED,store.libraryIndex(uri,original.size,1234));
        store.recordExisting(uri,"Original.mp3",original);
        assertEquals(Store.LibraryIndex.TAGS_NEEDED,store.libraryIndex(uri,original.size,1234));
        store.recordMetadata(uri,AudioMetadata.empty());
        assertEquals(Store.LibraryIndex.CURRENT,store.libraryIndex(uri,original.size,1234));
        store.clearLibraryListing();
        assertEquals(Store.LibraryIndex.HIDDEN,store.libraryIndex(uri,original.size,1234));
        assertEquals(0,store.visibleLibrarySavedCount());
        store.revealLibraryFile(uri);
        assertEquals(Store.LibraryIndex.CURRENT,store.libraryIndex(uri,original.size,1234));
        assertEquals(Store.LibraryIndex.CHANGED,store.libraryIndex(uri,original.size+1,1234));
        assertEquals(Store.LibraryIndex.CHANGED,store.libraryIndex(uri,original.size,1235));
        assertEquals(Store.LibraryIndex.CHANGED,store.libraryIndex(uri,original.size,0));
    }

    @Test public void indexedExistingFileAppearsInHistoryAndMatchesRenamedAudio() throws Exception {
        String uri = "content://test/existing";
        AudioHasher.Hashes original = hashes('a', 'b', 'c');
        store.recordFile(uri, "content://test/tree", "Original.mp3", original.size, 1234, original);
        store.recordExisting(uri, "Original.mp3", original);
        assertEquals(1L, store.count("existing"));
        assertTrue(store.indexedUnchanged(uri, original.size, 1234));
        assertFalse(store.indexedUnchanged(uri, original.size + 1, 1234));
        assertFalse(store.indexedUnchanged(uri, original.size, 0));

        AudioHasher.Hashes retagged = hashes('d', 'b', 'e');
        assertEquals(uri, store.duplicateUri(retagged));
        assertEquals(uri, store.md5DuplicateUri(original.md5));
        JSONArray history = store.songList(true, onlySource("nigun"));
        assertEquals(1, history.length());
        assertEquals("existing", history.getJSONObject(0).getString("status"));
        assertEquals("local", history.getJSONObject(0).getString("source"));
        assertEquals(uri, history.getJSONObject(0).getString("localUri"));
        assertTrue(store.candidates(onlySource("nigun"), "").isEmpty());
    }

    @Test public void staleIndexedFileRemovalDoesNotEraseDeliveredIdentityHistory() {
        String uri = "content://test/removed";
        AudioHasher.Hashes hashes = hashes('a', 'b', 'c');
        store.recordFile(uri, "content://test/tree", "Existing.mp3", hashes.size, 1234, hashes);
        store.recordExisting(uri, "Existing.mp3", hashes);
        Song delivered = song("delivered", "nigun", 0);
        store.merge(Collections.singletonList(delivered));
        store.complete(delivered, uri, false);

        store.forgetUnavailableFile(uri);
        assertEquals("", store.md5DuplicateUri(hashes.md5));
        assertEquals("", store.duplicateUri(hashes));
        assertEquals(0L, store.count("existing"));
        assertEquals(uri, store.knownUri(delivered));
    }

    @Test public void interruptedRecoveryPreservesCompletedFilesAndRealErrors() {
        Song downloading = song("downloading", "nigun", 0), queued = song("queued", "nigun", 0);
        Song saved = song("saved", "nigun", 0), failed = song("failed", "nigun", 0);
        store.merge(Arrays.asList(downloading, queued, saved, failed));
        store.status(downloading.id, "downloading", "");
        store.status(queued.id, "queued", "");
        store.complete(saved, "content://test/saved", false);
        store.status(failed.id, "error", "A real error");
        store.recoverInterrupted();
        assertEquals("new", store.statusForSong(downloading.id));
        assertEquals("new", store.statusForSong(queued.id));
        assertEquals("downloaded", store.statusForSong(saved.id));
        assertEquals("content://test/saved", store.uriForSong(saved.id));
        assertEquals("error", store.statusForSong(failed.id));
    }

    @Test public void candidatesRespectInclusiveDatesUnknownDatesAndExplicitSelection() {
        AppSettings settings = onlySource("nigun");
        settings.dateMode = "range"; settings.dateFrom = "2026-11-10"; settings.dateTo = "2026-11-20";
        settings.includeUndated = false;
        long first = CoreRules.startOfDay(settings.dateFrom, ZoneId.systemDefault());
        long last = CoreRules.endOfDay(settings.dateTo, ZoneId.systemDefault());
        store.merge(Arrays.asList(song("first", "nigun", first), song("last", "nigun", last),
                song("before", "nigun", first - 1), song("after", "nigun", last + 1), song("unknown", "nigun", 0)));
        assertEquals(setOf("first", "last"), ids(store.candidates(settings, "")));
        settings.includeUndated = true;
        assertEquals(setOf("first", "last", "unknown"), ids(store.candidates(settings, "")));
        assertEquals(Collections.singleton("before"), ids(store.candidates(settings, "before")));
        settings.sourceNigun = false;
        assertTrue(store.candidates(settings, "before").isEmpty());
    }

    @Test public void chosenDateRangeFiltersRowsBeforeTheSnapshotLimit() throws Exception {
        AppSettings settings = onlySource("nigun");
        settings.dateMode = "range"; settings.dateFrom = "2020-01-01"; settings.dateTo = "2020-01-31";
        settings.includeUndated = false;
        List<Song> rows = new ArrayList<>();
        long newer = CoreRules.startOfDay("2026-11-01", ZoneId.systemDefault());
        for (int i = 0; i < 1510; i++) rows.add(song("newer-excluded-" + i, "nigun", newer + i));
        rows.add(song("requested-old-month", "nigun", CoreRules.startOfDay("2020-01-15", ZoneId.systemDefault())));
        store.merge(rows);

        Store.SongPage page = store.songPage(false, settings, "");
        assertEquals(1, page.rows.length());
        assertEquals("requested-old-month", page.rows.getJSONObject(0).getString("id"));
        assertEquals("new", page.rows.getJSONObject(0).getString("status"));
        assertEquals(1, page.info.getInt("total"));
        assertEquals(1, page.info.getInt("returned"));
        assertEquals(1511, page.info.getInt("totalAvailable"));
        assertEquals(1510, page.info.getInt("outsideRangeCount"));
        assertFalse(page.info.getBoolean("truncated"));
    }

    @Test public void newEligibleSongsAreNotHiddenBehindPreviouslySavedRows() throws Exception {
        AppSettings settings = onlySource("nigun");
        long now = System.currentTimeMillis();
        List<Song> rows = new ArrayList<>();
        for (int i = 0; i < 1510; i++) rows.add(song("saved-catalog-" + i, "nigun", now + i));
        rows.add(song("unsaved-older-song", "nigun", now - TimeUnit.DAYS.toMillis(7)));
        store.merge(rows);
        // Fixture setup only: no real files or delivered identities are involved.
        store.getWritableDatabase().execSQL("UPDATE songs SET status='downloaded' WHERE id LIKE 'saved-catalog-%'");

        Store.SongPage page = store.songPage(false, settings, "");
        assertEquals("unsaved-older-song", page.rows.getJSONObject(0).getString("id"));
        assertEquals("", page.rows.getJSONObject(0).getString("downloadBlockedReason"));
        assertEquals(1, page.rows.length());
        assertEquals(1, page.info.getInt("total"));
        assertEquals(1, page.info.getInt("matchingCount"));
        assertEquals(1, page.info.getInt("eligibleCount"));
    }

    @Test public void detectedDuplicateImmediatelyLeavesUpdateRowsQueueAndTotals() throws Exception {
        AppSettings settings = onlySource("nigun");
        long now = System.currentTimeMillis();
        Song pending = song("pending-new", "nigun", now);
        Song duplicate = song("matched-duplicate", "nigun", now);
        pending.size = 2000; duplicate.size = 9000;
        store.merge(Arrays.asList(pending, duplicate));
        // Prime the cached catalog and totals before the duplicate decision.
        assertEquals(2, store.catalogSummary(settings).getInt("eligibleCount"));
        assertEquals(11000, store.catalogSummary(settings).getLong("eligibleBytes"));
        assertEquals(2, store.songPage(false, settings, "", "new").rows.length());
        store.complete(duplicate, "file:///fixture/already-saved.mp3", true, "metadata", "Matched recording");
        assertEquals(Collections.singleton(pending.id), ids(store.candidates(settings, "")));
        for (String filter : new String[]{"new", "all"}) {
            Store.SongPage page = store.songPage(false, settings, "", filter);
            assertEquals(Collections.singleton(pending.id), jsonIds(page.rows));
            assertEquals(1, page.info.getInt("total"));
            assertEquals(1, page.info.getInt("matchingCount"));
            assertEquals(1, page.info.getInt("eligibleCount"));
            assertEquals(2000, page.info.getLong("eligibleBytes"));
        }
        assertEquals(0, store.songPage(false, settings, duplicate.title, "new").rows.length());
        assertTrue(store.selectedCandidates(settings, Collections.singletonList(duplicate.id)).isEmpty());
        assertEquals("duplicate", store.statusForSong(duplicate.id));
    }

    @Test public void fullCatalogSearchFindsOlderRowsAndCountsMatchesBeforeTheLimit() throws Exception {
        AppSettings settings = onlySource("nigun"); settings.lookbackDays = 500;
        List<Song> rows = new ArrayList<>();
        long now = System.currentTimeMillis();
        for (int i = 0; i < 1510; i++) rows.add(song("search-noise-" + i, "nigun", now + i));
        Song older = song("older-search-result", "nigun", now - TimeUnit.DAYS.toMillis(400));
        older.title = "Unique recording"; older.artist = "אַבְג"; older.album = "Special Album";
        rows.add(older); store.merge(rows);
        assertFalse(jsonIds(store.songList(false, settings)).contains(older.id));

        Store.SongPage artist = store.songPage(false, settings, "  אבג  ");
        assertEquals("  אבג  ", artist.info.getString("query"));
        assertEquals(1, artist.info.getInt("total"));
        assertEquals(older.id, artist.rows.getJSONObject(0).getString("id"));
        assertEquals("new", artist.rows.getJSONObject(0).getString("status"));
        assertFalse(artist.info.getBoolean("truncated"));
        assertEquals(older.id, store.songPage(false, settings, "special album").rows.getJSONObject(0).getString("id"));

        Store.SongPage broad = store.songPage(false, settings, "fixture search-noise");
        assertEquals(1510, broad.info.getInt("total"));
        assertEquals(1500, broad.rows.length());
        assertTrue(broad.info.getBoolean("truncated"));
    }

    @Test public void fullHistorySearchIncludesOlderEntriesFromDisabledSources() throws Exception {
        AppSettings settings = onlySource("nigun");
        long now = System.currentTimeMillis();
        List<Song> rows = new ArrayList<>();
        for (int i = 0; i < 1510; i++) rows.add(song("history-noise-" + i, "nigun", now + i));
        Song older = song("history-needle", "drive", now - TimeUnit.DAYS.toMillis(400));
        older.title = "Archived needle";
        rows.add(older); store.merge(rows);
        store.getWritableDatabase().execSQL("UPDATE songs SET status='downloaded',downloaded_at=? WHERE id LIKE 'history-noise-%'", new Object[]{now + 1000000});
        store.complete(older, "content://test/history-needle", false);

        assertFalse(jsonIds(store.songList(true, settings)).contains(older.id));
        Store.SongPage result = store.songPage(true, settings, "archived needle");
        assertEquals(1, result.info.getInt("total"));
        assertEquals(older.id, result.rows.getJSONObject(0).getString("id"));
        assertEquals("content://test/history-needle", result.rows.getJSONObject(0).getString("localUri"));
    }

    @Test public void selectedDownloadsAndHistoryExplainUnavailableRows() throws Exception {
        AppSettings settings = onlySource("drive");
        Song cached = song("cached-reason", "drive", 0);
        cached.resourceKey = "must-not-reach-the-ui";
        store.merge(Collections.singletonList(cached));
        assertEquals("", store.selectedDownloadBlockedReason(cached.id, settings));
        settings.driveEnabled = false;
        assertTrue(store.selectedDownloadBlockedReason(cached.id, settings).contains("כבוי"));
        settings.driveEnabled = true;
        store.status(cached.id, "error", "Fixture error");
        store.invalidateDriveCatalog();
        assertTrue(store.selectedDownloadBlockedReason(cached.id, settings).contains("קטלוג הפעיל"));
        assertEquals("A failed candidate has no saved file to show", 0, store.songList(true, settings).length());

        store.merge(Collections.singletonList(cached));
        store.status(cached.id, "downloading", "");
        assertTrue(store.selectedDownloadBlockedReason(cached.id, settings).contains("בתהליך הורדה"));
        store.recoverInterrupted();
        assertEquals("", store.selectedDownloadBlockedReason(cached.id, settings));
        store.complete(cached, "content://test/saved-reason", false);
        JSONObject historical = store.songList(true, settings).getJSONObject(0);
        assertTrue(historical.getString("downloadBlockedReason").contains("כשמור"));
        assertFalse(historical.has("url"));
        assertFalse(historical.has("resourceKey"));
        assertTrue(store.selectedDownloadBlockedReason(cached.id, settings).contains("כשמור"));
        assertTrue(store.selectedDownloadBlockedReason("missing-row", settings).contains("לא נמצא"));
    }

    @Test public void repeatedSearchNeverReusesStaleCatalogOrActionState() throws Exception {
        AppSettings settings = onlySource("drive");
        Song value = song("cache-refresh", "drive", 0); value.title = "Search target";
        store.merge(Collections.singletonList(value));
        assertEquals("", store.songPage(false, settings, "search target").rows.getJSONObject(0).getString("downloadBlockedReason"));
        store.status(value.id, "downloading", "");
        assertTrue(store.songPage(false, settings, "search target").rows.getJSONObject(0).getString("downloadBlockedReason").contains("בתהליך הורדה"));
        store.recoverInterrupted();
        assertEquals("", store.songPage(false, settings, "search target").rows.getJSONObject(0).getString("downloadBlockedReason"));

        value.title = "Renamed result";
        store.merge(Collections.singletonList(value));
        assertEquals(0, store.songPage(false, settings, "search target").info.getInt("total"));
        assertEquals(1, store.songPage(false, settings, "renamed result").info.getInt("total"));
        store.invalidateDriveCatalog();
        assertEquals(0, store.songPage(false, settings, "renamed result").rows.length());
        store.merge(Collections.singletonList(value));
        assertEquals(1, store.songPage(false, settings, "renamed result").rows.length());
        settings.driveEnabled = false;
        assertEquals(0, store.songPage(false, settings, "renamed result").rows.length());
    }

    @Test public void clearingLibraryOnlyHidesHistoryAndNewResultsOrVerifiedFilesCanReappear() throws Exception {
        AppSettings settings = onlySource("nigun");
        File audio = AcousticFingerprintInstrumentedTest.wave(directory, "library-kept.wav", 1,
                t -> AcousticFingerprintInstrumentedTest.sound(t, 1));
        byte[] original = Files.readAllBytes(audio.toPath());
        AudioHasher.Hashes hash = AudioHasher.hash(audio, () -> false);
        String uri = audio.toURI().toString(), localId = "local:" + hash.fullSha256;
        store.recordFile(uri, directory.toURI().toString(), audio.getName(), hash.size, audio.lastModified(), hash);
        store.recordExisting(uri, audio.getName(), hash);
        store.recordMetadata(uri, new AudioMetadata.Value("Kept recording", "Fixture artist", "Fixture album", 1000));
        Song saved = song("listing-saved", "nigun", 0), other = song("listing-other", "nigun", 0);
        Song duplicate = song("listing-duplicate", "nigun", 0), failed = song("listing-failed", "nigun", 0);
        Song fresh = song("listing-fresh", "nigun", 0);
        List<Song> catalog = Arrays.asList(saved, other, duplicate, failed, fresh);
        store.merge(catalog);
        store.complete(saved, uri, false);
        store.complete(other, "content://test/unrelated-saved", false);
        store.complete(duplicate, uri, true, "exact", "Existing content fixture");
        store.status(failed.id, "error", "Earlier failure");
        store.reserve(4096, 10000);
        store.state("lastSync", "1234567");
        store.pending("content://test/listing-pending", fresh.id, "content://test/tree", 100);
        assertEquals(setOf(localId, saved.id, other.id), jsonIds(store.songList(true, settings)));
        assertEquals(3L, store.visibleLibrarySavedCount());
        String catalogBefore = store.songPage(false, settings, "").rows.toString();
        String catalogInfoBefore = store.songPage(false, settings, "").info.toString();
        Set<String> candidatesBefore = ids(store.candidates(settings, ""));
        assertEquals(setOf(failed.id, fresh.id), candidatesBefore);
        assertEquals(1, store.songPage(true, settings, "listing-saved").rows.length());
        Map<String, String> preserved = new LinkedHashMap<>();
        for (String sql : new String[]{
                "SELECT id,source,json,published,status,local_uri,error,updated,downloaded_at,duplicate_of,duplicate_kind,duplicate_reason,catalog_active FROM songs ORDER BY id",
                "SELECT * FROM identities ORDER BY identity", "SELECT * FROM files ORDER BY uri",
                "SELECT * FROM usage ORDER BY day", "SELECT * FROM state ORDER BY key", "SELECT * FROM pending ORDER BY uri"})
            preserved.put(sql, rows(sql));

        store.clearLibraryListing();
        assertEquals(0, store.songPage(true, settings, "").rows.length());
        assertEquals(0, store.songPage(true, settings, "listing-saved").info.getInt("total"));
        assertEquals(0L, store.visibleLibrarySavedCount());
        assertEquals(catalogBefore, store.songPage(false, settings, "").rows.toString());
        assertEquals(catalogInfoBefore, store.songPage(false, settings, "").info.toString());
        assertEquals(candidatesBefore, ids(store.candidates(settings, "")));
        for (Map.Entry<String, String> entry : preserved.entrySet()) assertEquals(entry.getKey(), entry.getValue(), rows(entry.getKey()));
        assertArrayEquals(original, Files.readAllBytes(audio.toPath()));
        assertEquals(uri, store.knownUri(saved)); assertEquals(uri, store.knownUri(duplicate));
        assertEquals(uri, store.duplicateUri(hash)); assertEquals(uri, store.md5DuplicateUri(hash.md5));
        assertEquals(4096L, store.todayBytes());

        store.close(); store = newStore(context);
        assertEquals("Visibility reset must survive a real SQLite reopen", 0, store.songList(true, settings).length());
        // Refreshing the same source or re-observing an existing local row is not a restore request.
        store.merge(catalog); store.recordExisting(uri, audio.getName(), hash);
        assertEquals(0, store.songList(true, settings).length());
        assertEquals("downloaded", store.statusForSong(saved.id));
        assertEquals("duplicate", store.statusForSong(duplicate.id));
        store.revealLibraryFile("content://test/not-indexed");
        assertEquals(0, store.songList(true, settings).length());

        store.status(failed.id, "error", "A new result after clearing");
        assertTrue(jsonIds(store.songList(true, settings)).isEmpty());
        assertEquals(0L, store.visibleLibrarySavedCount());
        store.clearLibraryListing();
        store.status(failed.id, "downloading", "");
        assertEquals(0, store.songList(true, settings).length());
        store.complete(failed, uri, false);
        assertEquals(Collections.singleton(failed.id), jsonIds(store.songList(true, settings)));
        store.complete(fresh, uri, false);
        assertEquals(setOf(failed.id, fresh.id), jsonIds(store.songList(true, settings)));
        assertEquals(2L, store.visibleLibrarySavedCount());

        // The index has verified this URI. Only its saved/local rows are restored;
        // hidden duplicates and another URI do not become visible as a side effect.
        store.revealLibraryFile(uri);
        assertEquals(setOf(localId, saved.id, failed.id, fresh.id), jsonIds(store.songList(true, settings)));
        assertEquals(4L, store.visibleLibrarySavedCount());
        assertEquals("content://test/unrelated-saved", store.knownUri(other));
        assertEquals(uri, store.knownUri(duplicate));
        assertEquals(4096L, store.todayBytes());
        assertEquals("1234567", store.readState("lastSync", ""));
        assertArrayEquals(original, Files.readAllBytes(audio.toPath()));
    }

    private String rows(String sql) {
        JSONArray values = new JSONArray();
        try (Cursor cursor = store.getReadableDatabase().rawQuery(sql, null)) {
            while (cursor.moveToNext()) {
                JSONArray row = new JSONArray();
                for (int column = 0; column < cursor.getColumnCount(); column++)
                    row.put(cursor.isNull(column) ? JSONObject.NULL : cursor.getString(column));
                values.put(row);
            }
        }
        return values.toString();
    }

    private static Store newStore(Context context) throws Exception {
        Constructor<Store> constructor = Store.class.getDeclaredConstructor(Context.class);
        constructor.setAccessible(true);
        return constructor.newInstance(context);
    }

    private static AppSettings onlySource(String source) {
        AppSettings settings = new AppSettings();
        settings.sourceNigun = source.equals("nigun"); settings.sourceNews = source.equals("news");
        settings.sourceBot = source.equals("bot"); settings.driveEnabled = source.equals("drive");
        if(settings.driveEnabled)settings.driveSources=Collections.singletonList(new DriveSource("https://drive.google.com/drive/folders/qa-fixture-folder-123","Fixture",true));
        settings.sourceShmil = source.equals("shmil");
        // These source/catalog fixtures intentionally include old and undated songs.
        // Keep the production new-only default intact; date-policy tests override this mode.
        settings.dateMode = "recent"; settings.lookbackDays = 30;
        settings.includeUndated = true;
        return settings;
    }

    private static Song song(String id, String source, long date) {
        Song song = new Song(); song.id = id; song.source = source; song.title = "Fixture " + id;
        song.date = date; song.url = "https://example.org/audio/" + id + ".mp3";
        return song;
    }

    private static Song driveSong(String id, String revision, String md5) {
        Song song = song(id, "drive", 0); song.driveId = "public-drive-fixture-id";
        song.revision = revision; song.md5 = md5;
        return song;
    }

    private static JSONArray sourceState(String source, String status) throws Exception {
        return new JSONArray().put(new JSONObject().put("id", source).put("status", status));
    }

    private static Set<String> ids(List<Song> songs) {
        Set<String> ids = new HashSet<>(); for (Song song : songs) ids.add(song.id); return ids;
    }

    private static Set<String> jsonIds(JSONArray songs) throws Exception {
        Set<String> ids = new HashSet<>();
        for (int n = 0; n < songs.length(); n++) ids.add(songs.getJSONObject(n).getString("id"));
        return ids;
    }

    private static Set<String> setOf(String... values) { return new HashSet<>(Arrays.asList(values)); }

    private static String repeated(char character, int size) {
        char[] chars = new char[size]; Arrays.fill(chars, character); return new String(chars);
    }

    private static AudioHasher.Hashes hashes(char full, char audio, char md5) {
        AudioHasher.Hashes hashes = new AudioHasher.Hashes();
        hashes.fullSha256 = repeated(full, 64); hashes.audioSha256 = repeated(audio, 64); hashes.md5 = repeated(md5, 32);
        hashes.size = 12345; hashes.mime = "audio/mpeg"; hashes.extension = ".mp3";
        return hashes;
    }

    private static final class IsolatedDatabaseContext extends ContextWrapper {
        private final File directory;
        IsolatedDatabaseContext(Context base, File directory) { super(base); this.directory = directory; }
        @Override public File getDatabasePath(String name) { return new File(directory, name); }
        @Override public SQLiteDatabase openOrCreateDatabase(String name, int mode, SQLiteDatabase.CursorFactory factory) {
            return SQLiteDatabase.openDatabase(getDatabasePath(name).getPath(), factory, SQLiteDatabase.CREATE_IF_NECESSARY);
        }
        @Override public SQLiteDatabase openOrCreateDatabase(String name, int mode, SQLiteDatabase.CursorFactory factory, DatabaseErrorHandler handler) {
            return SQLiteDatabase.openDatabase(getDatabasePath(name).getPath(), factory, SQLiteDatabase.CREATE_IF_NECESSARY, handler);
        }
        @Override public boolean deleteDatabase(String name) { return SQLiteDatabase.deleteDatabase(getDatabasePath(name)); }
    }
}
