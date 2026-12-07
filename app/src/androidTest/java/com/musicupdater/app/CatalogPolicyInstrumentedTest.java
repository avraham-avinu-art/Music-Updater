package com.musicupdater.app;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import static org.junit.Assert.*;

/** Real SQLite policy tests: settings changes must affect rows, totals and the queue together. */
@RunWith(AndroidJUnit4.class)
public final class CatalogPolicyInstrumentedTest {
    private StoreTestFixture fixture;
    private Store store;
    private LocalDate today;

    @Before public void setup() throws Exception {
        fixture = new StoreTestFixture("catalog-policy");
        store = fixture.open();
        today = LocalDate.now();
    }
    @After public void cleanup() { if (fixture != null) fixture.close(); }

    @Test public void preparedListSurvivesAgeAndDisplayChangesButNotPolicyChange() throws Exception {
        AppSettings settings=onlySource("nigun");
        settings.dateMode="hebrewMonth";
        long now=System.currentTimeMillis();
        store.state("preparedCatalogKey",SyncSession.preparationKey(store,settings));
        store.state("preparedCatalogAt",Long.toString(now-3600000L));
        assertTrue(SyncSession.hasPreparedCatalog(store,settings));
        assertFalse(SyncSession.preparedCatalogIsFresh(store,settings,now));
        store.state("preparedCatalogAt",Long.toString(now));
        assertFalse("Prepared locally is not a verified live refresh",SyncSession.preparedCatalogIsFresh(store,settings,now));
        store.state("preparedCatalogLiveAt",Long.toString(now));
        assertTrue("Matching successful live refresh is fresh",SyncSession.preparedCatalogIsFresh(store,settings,now));
        settings.theme="light";
        assertTrue(SyncSession.hasPreparedCatalog(store,settings));
        settings.sourceNews=true;
        assertFalse(SyncSession.hasPreparedCatalog(store,settings));
    }
    @Test public void liveMetadataMustMatchSameUrlAndRevision() throws Exception {
        Song s=song("live-metadata","nigun",System.currentTimeMillis());
        s.revision="a";store.merge(java.util.Collections.singletonList(s));
        store.recordProbedDetails(s,12345,9000,System.currentTimeMillis());
        Song saved=store.song(s.id);assertEquals(12345,saved.size);assertEquals(9000,saved.durationMs);
        Song changed=song(s.id,"nigun",s.date);changed.revision="b";
        store.merge(java.util.Collections.singletonList(changed));
        store.recordProbedDetails(s,12345,9000,System.currentTimeMillis());
        assertEquals(0,store.song(s.id).durationMs);
        assertEquals(0,store.song(s.id).size);
    }
    @Test public void shmilUploadDatesUseTheSameSavedRangeCountsAndQueueAsOtherSources() throws Exception {
        AppSettings settings = onlySource("shmil");
        settings.dateMode = "range"; settings.dateFrom = "2026-11-22"; settings.dateTo = "2026-11-22";
        Song upload = song("shmil-upload", "shmil", settings.earliestDate());
        upload.dateKind = "source-upload"; upload.dateEnd = settings.latestDate();
        store.merge(Arrays.asList(upload, song("shmil-old", "shmil", settings.earliestDate() - 1),
                song("other-provider", "nigun", settings.earliestDate())));
        Store.SongPage page = store.songPage(false, settings, "", "all");
        assertEquals(set(upload.id), ids(page.rows));
        assertEquals(set(upload.id), candidateIds(settings));
        assertEquals(1, page.info.getInt("matchingCount"));
        assertEquals(1, page.info.getInt("eligibleCount"));
        assertEquals(2, page.info.getInt("totalAvailable"));
        assertEquals("source-upload", page.rows.getJSONObject(0).getString("dateKind"));
        assertEquals(upload.dateEnd, page.rows.getJSONObject(0).getLong("dateEnd"));
        store.complete(upload, "content://fixture/shmil-saved", false);
        assertTrue(candidateIds(settings).isEmpty());
        assertEquals(0, store.catalogSummary(settings).getInt("eligibleCount"));
        assertEquals(0, store.catalogSummary(settings).getInt("matchingCount"));
        assertEquals(set(upload.id), ids(store.songPage(true, settings, "").rows));
        settings.sourceShmil = false;
        assertEquals(0, store.songPage(false, settings, "", "all").rows.length());
        assertEquals(0, store.catalogSummary(settings).getInt("matchingCount"));
        assertTrue(candidateIds(settings).isEmpty());
    }

    @Test public void recentRangeNeverImportsUnknownBotHistoryEvenWithUnknownOptIn() throws Exception {
        List<Song> songs = new ArrayList<>();
        for (int i = 0; i < 2676; i++) songs.add(song("unknown-" + i, "bot", 0));
        songs.add(song("today", "bot", day(0)));
        songs.add(song("week", "bot", day(-7)));
        songs.add(song("day25", "bot", day(-25)));
        songs.add(song("day40", "bot", day(-40)));
        songs.add(song("future", "bot", day(1)));
        store.merge(songs);
        AppSettings settings = onlySource("bot");
        assertFalse("Unknown dates are excluded by default", settings.includeUndated);
        settings.lookbackDays = 30;

        Store.SongPage month = store.songPage(false, settings, "", "all");
        assertEquals(set("today", "week", "day25"), ids(month.rows));
        assertEquals(set("today", "week", "day25"), candidateIds(settings));
        assertEquals(3, month.info.getInt("total"));
        assertEquals(3, month.info.getInt("matchingCount"));
        assertEquals(3, month.info.getInt("eligibleCount"));
        assertEquals(2681, month.info.getInt("totalAvailable"));
        assertEquals(2676, month.info.getInt("undatedCount"));
        assertEquals(0, month.info.getInt("includedUndatedCount"));
        assertFalse(month.info.getBoolean("truncated"));

        settings.lookbackDays = 1;
        Store.SongPage oneDay = store.songPage(false, settings, "", "all");
        assertEquals(set("today"), ids(oneDay.rows));
        assertEquals(set("today"), candidateIds(settings));
        assertEquals(1, oneDay.info.getInt("total"));
        assertEquals(1, oneDay.info.getInt("matchingCount"));
        assertEquals(2680, oneDay.info.getInt("outsideRangeCount"));
        assertEquals(settings.earliestDate(), oneDay.info.getLong("rangeStart"));
        assertEquals(settings.latestDate(), oneDay.info.getLong("rangeEnd"));

        settings.includeUndated = true;
        Store.SongPage includingUnknown = store.songPage(false, settings, "", "all");
        assertEquals(1, includingUnknown.info.getInt("total"));
        assertEquals(1, includingUnknown.info.getInt("matchingCount"));
        assertEquals(0, includingUnknown.info.getInt("includedUndatedCount"));
        assertEquals(2676, includingUnknown.info.getInt("undatedCount"));
        assertTrue(includingUnknown.info.getBoolean("includeUndated"));
        assertEquals(1, includingUnknown.rows.length());
        assertFalse(includingUnknown.info.getBoolean("truncated"));
        Set<String> queue = candidateIds(settings);
        assertEquals(1, queue.size());
        assertTrue(queue.contains("today"));
        assertFalse(queue.contains("unknown-0"));
        assertFalse(queue.contains("unknown-2675"));
        assertFalse(queue.contains("week"));
        assertFalse(queue.contains("future"));
        List<Song> manuallySelected = store.selectedCandidates(settings, java.util.Collections.singletonList("unknown-0"));
        assertEquals("An explicit manual choice still works", 1, manuallySelected.size());
        assertEquals("unknown-0", manuallySelected.get(0).id);

        settings.includeUndated = false;
        assertEquals(set("today"), ids(store.songPage(false, settings, "", "all").rows));
        assertEquals(1, store.catalogSummary(settings).getInt("matchingCount"));
    }

    @Test public void candidatePrefilterPreservesIntervalsUnknownOptInAndExplicitSelection() throws Exception {
        AppSettings settings=onlySource("nigun");
        settings.continuousUpdates=false;
        settings.dateMode="range";settings.dateFrom=today.minusDays(2).toString();settings.dateTo=today.toString();
        Song overlap=song("overlapping-interval","nigun",day(-4));overlap.dateEnd=day(-1);
        Song unknown=song("unknown-nigun","nigun",0);
        Song old=song("outside-range","nigun",day(-5));
        Song disabled=song("disabled-news","news",day(-1));
        Song recent=song("recent-nigun","nigun",day(0));
        store.merge(Arrays.asList(overlap,unknown,old,disabled,recent));
        assertEquals(set(overlap.id,recent.id),candidateIds(settings));
        settings.includeUndated=true;
        assertEquals(set(overlap.id,recent.id,unknown.id),candidateIds(settings));
        assertEquals(1,store.candidates(settings,old.id).size());
        assertTrue(store.candidates(settings,disabled.id).isEmpty());
        settings.sourceNigun=false;
        assertTrue(candidateIds(settings).isEmpty());
    }

    @Test public void explicitRangeIncludesItsFinalMillisecondAndExcludesDisabledSources() throws Exception {
        AppSettings settings = onlySource("nigun");
        settings.dateMode = "range"; settings.dateFrom = "2026-11-10"; settings.dateTo = "2026-11-20";
        long first = settings.earliestDate(), last = settings.latestDate();
        store.merge(Arrays.asList(song("first", "nigun", first), song("last", "nigun", last),
                song("before", "nigun", first - 1), song("after", "nigun", last + 1),
                song("unknown", "nigun", 0), song("other-source", "news", first)));
        Store.SongPage range = store.songPage(false, settings, "", "all");
        assertEquals(set("first", "last"), ids(range.rows));
        assertEquals(set("first", "last"), candidateIds(settings));
        assertEquals(2, range.info.getInt("total"));
        assertEquals(5, range.info.getInt("totalAvailable"));
        assertEquals(1, range.info.getInt("undatedCount"));
        settings.includeUndated = true;
        assertEquals(set("first", "last", "unknown"), ids(store.songPage(false, settings, "", "all").rows));

        settings.sourceNigun = false; settings.sourceNews = true;
        assertEquals(set("other-source"), ids(store.songPage(false, settings, "", "all").rows));
        assertEquals(set("other-source"), candidateIds(settings));
        assertEquals(1, store.catalogSummary(settings).getInt("totalAvailable"));
        settings.sourceNews = false;
        assertEquals(0, store.songPage(false, settings, "", "all").rows.length());
        assertTrue(candidateIds(settings).isEmpty());
        assertEquals(0, store.catalogSummary(settings).getInt("matchingCount"));
    }

    @Test public void statusChipsFilterBeforeThe1500RowCapAndCountsFollowCompletion() throws Exception {
        AppSettings settings = onlySource("nigun");
        List<Song> songs = new ArrayList<>();
        for (int i = 0; i < 1505; i++) songs.add(song("new-" + i, "nigun", day(0)));
        Song saved = song("saved-beyond-cap", "nigun", day(0));
        Song duplicate = song("duplicate", "nigun", day(0));
        songs.add(saved); songs.add(duplicate); store.merge(songs);
        store.complete(saved, "content://fixture/saved", false);
        store.complete(duplicate, "content://fixture/saved", true);
        Store.SongPage all = store.songPage(false, settings, "", "all");
        assertEquals(1500, all.rows.length());
        assertEquals(1505, all.info.getInt("total"));
        assertEquals(1505, all.info.getInt("matchingCount"));
        assertEquals(1505, all.info.getJSONObject("byStatus").getInt("all"));
        assertFalse(ids(all.rows).contains(saved.id));
        assertEquals(1505, all.info.getJSONObject("byStatus").getInt("new"));
        assertEquals(0, all.info.getJSONObject("byStatus").getInt("downloaded"));

        Store.SongPage completed = store.songPage(false, settings, "", "downloaded");
        assertTrue(ids(completed.rows).isEmpty());
        assertEquals(0, completed.info.getInt("total"));
        assertEquals(set(saved.id), ids(store.songPage(true, settings, "").rows));
        assertEquals("downloaded", completed.info.getString("filter"));
        assertFalse(completed.info.getBoolean("truncated"));
        Store.SongPage fresh = store.songPage(false, settings, "", "new");
        assertEquals(1500, fresh.rows.length());
        assertEquals(1505, fresh.info.getInt("total"));
        assertTrue(fresh.info.getBoolean("truncated"));
        assertFalse(ids(fresh.rows).contains(duplicate.id));

        store.complete(songs.get(0), "content://fixture/second-saved", false);
        assertEquals(1504, store.songPage(false, settings, "", "new").info.getInt("total"));
        assertEquals(0, store.songPage(false, settings, "", "downloaded").info.getInt("total"));
        assertEquals(set(saved.id, songs.get(0).id), ids(store.songPage(true, settings, "").rows));
        assertEquals(1504, store.catalogSummary(settings).getInt("eligibleCount"));
    }

    @Test public void searchCountsStayInsideTheChosenRangeAndStatusChip() throws Exception {
        AppSettings settings = onlySource("nigun");
        List<Song> songs = new ArrayList<>();
        for (int i = 0; i < 1601; i++) songs.add(song("needle-old-" + i, "nigun", day(-40)));
        Song current = song("needle-current", "nigun", day(0));
        Song saved = song("needle-saved", "nigun", day(-7));
        songs.add(current); songs.add(saved); songs.add(song("other-title", "nigun", day(0)));
        songs.add(song("needle-unknown", "nigun", 0));
        songs.add(song("needle-disabled", "news", day(0)));
        store.merge(songs); store.complete(saved, "content://fixture/needle", false);
        Store.SongPage result = store.songPage(false, settings, "needle", "all");
        assertEquals(set(current.id), ids(result.rows));
        assertEquals(1, result.info.getInt("total"));
        assertEquals(2, result.info.getInt("matchingCount"));
        assertEquals(1, result.info.getJSONObject("byStatus").getInt("all"));
        assertEquals(1, result.info.getJSONObject("byStatus").getInt("new"));
        assertEquals(0, result.info.getJSONObject("byStatus").getInt("downloaded"));
        assertEquals(set(current.id), ids(store.songPage(false, settings, "needle", "new").rows));
        assertTrue(ids(store.songPage(false, settings, "needle", "downloaded").rows).isEmpty());
        assertEquals(set(saved.id), ids(store.songPage(true, settings, "needle").rows));
        settings.lookbackDays = 1;
        assertEquals(1, store.songPage(false, settings, "needle", "all").info.getInt("total"));
        settings.includeUndated = true;
        assertEquals(set(current.id, "needle-unknown"), ids(store.songPage(false, settings, "needle", "all").rows));
    }

    @Test public void sourceCountsUseCurrentSettingsInsteadOfThePreviousFetchCount() throws Exception {
        AppSettings settings = onlySource("bot");
        Song current = song("today", "bot", day(0));
        store.merge(Arrays.asList(current, song("week", "bot", day(-7)), song("day25", "bot", day(-25)),
                song("unknown-a", "bot", 0), song("unknown-b", "bot", 0)));
        JSONArray recorded = new JSONArray().put(new JSONObject().put("id", "bot").put("status", "ok").put("count", 2676));
        store.state("sources", recorded.toString());
        JSONObject month = source(store.sourceStates(settings), "bot");
        assertEquals(3, month.getInt("matchingCount"));
        assertEquals(5, month.getInt("totalAvailable"));
        assertEquals(2, month.getInt("undatedCount"));
        assertEquals(2676, month.getInt("count"));
        settings.lookbackDays = 1;
        JSONObject oneDay = source(store.sourceStates(settings), "bot");
        assertEquals(1, oneDay.getInt("matchingCount"));
        assertEquals(1, oneDay.getInt("eligibleCount"));
        assertEquals(0, oneDay.getInt("includedUndatedCount"));
        settings.includeUndated = true;
        JSONObject unknownOptIn = source(store.sourceStates(settings), "bot");
        assertEquals("Legacy undated Bot rows never widen the selected range", 1, unknownOptIn.getInt("matchingCount"));
        assertEquals(1, unknownOptIn.getInt("eligibleCount"));
        assertEquals(2, unknownOptIn.getInt("undatedCount"));
        assertEquals(0, unknownOptIn.getInt("includedUndatedCount"));
        assertEquals(set(current.id), ids(store.songPage(false, settings, "", "all").rows));
        assertEquals(set(current.id), candidateIds(settings));
        store.complete(current, "content://fixture/current", false);
        JSONObject afterDownload = source(store.sourceStates(settings), "bot");
        assertEquals(0, afterDownload.getInt("matchingCount"));
        assertEquals(set(current.id), ids(store.songPage(true, settings, "").rows));
        assertEquals(0, afterDownload.getInt("eligibleCount"));
        assertEquals(0, afterDownload.getInt("includedUndatedCount"));
        assertTrue(candidateIds(settings).isEmpty());
    }

    @Test public void eachDriveFolderRecountsCurrentDatesUnknownsAndCompletedRowsIndependently() throws Exception {
        DriveSource first = new DriveSource("folderNumber001", "First fixture", true);
        DriveSource second = new DriveSource("folderNumber002", "Second fixture", true);
        AppSettings settings = onlySource("drive");
        settings.driveSources = new ArrayList<>(Arrays.asList(first, second));
        Song firstToday = driveSong("first-today", first, day(0));
        Song firstSaved = driveSong("first-saved", first, day(0));
        Song firstDuplicate = driveSong("first-duplicate", first, day(-7));
        Song secondDuplicate = driveSong("second-duplicate", second, day(0));
        Song secondUnknownSaved = driveSong("second-unknown-saved", second, 0);
        Song unrelated = song("different-provider", "nigun", day(0));
        unrelated.driveSourceId = first.id; // Source attribution alone must not turn a non-Drive row into a Drive row.
        store.merge(Arrays.asList(firstToday, firstSaved, firstDuplicate,
                driveSong("first-week", first, day(-7)), driveSong("first-old", first, day(-40)),
                driveSong("first-unknown", first, 0),
                driveSong("second-today", second, day(0)), driveSong("second-week", second, day(-7)),
                secondDuplicate, driveSong("second-unknown", second, 0), secondUnknownSaved,
                driveSong("second-future", second, day(1)), driveSong("second-day25", second, day(-25)), unrelated));
        store.complete(firstSaved, "content://fixture/first-saved", false);
        store.complete(firstDuplicate, "content://fixture/first-saved", true);
        store.complete(secondDuplicate, "content://fixture/second-saved", true);
        store.complete(secondUnknownSaved, "content://fixture/second-saved", false);
        // Deliberately reverse the saved provider order and use obsolete fetch counts.
        // Enrichment must join the exact folder id and preserve those raw fetch totals.
        JSONArray folders = new JSONArray()
                .put(new JSONObject().put("id", second.id).put("label", second.name).put("status", "partial").put("count", 700))
                .put(new JSONObject().put("id", first.id).put("label", first.name).put("status", "ok").put("count", 600));
        store.state("sources", new JSONArray().put(new JSONObject().put("id", "drive").put("status", "partial")
                .put("count", 1300).put("folders", folders)).toString());

        settings.lookbackDays = 30;
        JSONObject month = source(store.sourceStates(settings), "drive");
        assertCounts(source(month.getJSONArray("folders"), first.id), 4, 2, 2, 1, 0);
        assertCounts(source(month.getJSONArray("folders"), second.id), 5, 3, 3, 1, 0);
        assertEquals(600, source(month.getJSONArray("folders"), first.id).getInt("count"));
        assertEquals(700, source(month.getJSONArray("folders"), second.id).getInt("count"));
        assertEquals(1300, month.getInt("count"));
        assertCounts(month, 9, 5, 5, 2, 0);
        JSONObject initialSummary = store.catalogSummary(settings).getJSONObject("byDriveSource");
        assertEquals(2, initialSummary.length());
        assertEquals(4, initialSummary.getJSONObject(first.id).getInt("totalAvailable"));
        assertEquals(5, initialSummary.getJSONObject(second.id).getInt("totalAvailable"));
        assertEquals(set(firstSaved.id, secondUnknownSaved.id), ids(store.songPage(true, settings, "").rows));

        settings.lookbackDays = 1;
        JSONObject oneDay = source(store.sourceStates(settings), "drive");
        assertCounts(source(oneDay.getJSONArray("folders"), first.id), 4, 1, 1, 1, 0);
        assertCounts(source(oneDay.getJSONArray("folders"), second.id), 5, 1, 1, 1, 0);
        assertCounts(oneDay, 9, 2, 2, 2, 0);

        settings.includeUndated = true;
        JSONObject withUnknown = source(store.sourceStates(settings), "drive");
        assertCounts(source(withUnknown.getJSONArray("folders"), first.id), 4, 2, 2, 1, 1);
        assertCounts(source(withUnknown.getJSONArray("folders"), second.id), 5, 2, 2, 1, 1);
        assertCounts(withUnknown, 9, 4, 4, 2, 2);
        assertEquals(set("first-today", "first-unknown", "second-today", "second-unknown"), candidateIds(settings));

        store.complete(firstToday, "content://fixture/first-saved", true);
        JSONObject completed = source(store.sourceStates(settings), "drive");
        assertCounts(source(completed.getJSONArray("folders"), first.id), 3, 1, 1, 1, 1);
        assertCounts(source(completed.getJSONArray("folders"), second.id), 5, 2, 2, 1, 1);
        assertCounts(completed, 8, 3, 3, 2, 2);
        assertEquals(set("first-unknown", "second-today", "second-unknown"), candidateIds(settings));

        settings.lookbackDays = 30; settings.includeUndated = false;
        JSONObject restoredMonth = source(store.sourceStates(settings), "drive");
        assertCounts(source(restoredMonth.getJSONArray("folders"), first.id), 3, 1, 1, 1, 0);
        assertCounts(source(restoredMonth.getJSONArray("folders"), second.id), 5, 3, 3, 1, 0);
        assertCounts(restoredMonth, 8, 4, 4, 2, 0);
    }

    @Test public void disabledAndRemovedDriveFoldersNeverEnterPreparedQueueOrHome() throws Exception {
        DriveSource first=new DriveSource("folderNumber001","First",true);
        DriveSource second=new DriveSource("folderNumber002","Second",true);
        AppSettings settings=onlySource("drive");
        settings.driveSources=new ArrayList<>(Arrays.asList(first,second));
        Song a=driveSong("enabled-folder-song",first,day(0));
        Song b=driveSong("disabled-folder-song",second,day(0));
        store.merge(Arrays.asList(a,b));
        assertEquals(set(a.id,b.id),candidateIds(settings));
        assertEquals(2,store.nativeSongPage(false,settings,"",0).info.getInt("total"));
        settings.driveSources.set(1,new DriveSource(second.url,second.name,false));
        assertEquals(set(a.id),candidateIds(settings));
        assertTrue(store.candidates(settings,b.id).isEmpty());
        assertEquals(set(a.id),ids(store.nativeSongPage(false,settings,"",0).rows));
        assertEquals(1,store.catalogSummary(settings).getInt("eligibleCount"));
        assertFalse(store.selectedDownloadBlockedReason(b.id,settings).isEmpty());
        assertEquals(1,store.selectedCandidates(settings,Arrays.asList(a.id,b.id)).size());
        // Retain the disabled folder's historical count and do not delete its rows.
        assertEquals(1,store.catalogSummary(settings).getJSONObject("byDriveSource").getJSONObject(second.id).getInt("totalAvailable"));
        settings.driveSources.remove(1);
        assertEquals(set(a.id),candidateIds(settings));
        assertNotNull(store.song(b.id));
        settings.driveSources.add(second);
        assertEquals(set(a.id,b.id),candidateIds(settings));
        assertEquals(2,store.nativeSongPage(false,settings,"",0).info.getInt("total"));
    }

    @Test public void incrementalPollPreservesBacklogRetiresRevisedDriveFilesAndKeepsTheOriginalDatePolicy() throws Exception {
        DriveSource drive = new DriveSource("folderNumber001", "Incremental fixture", true);
        AppSettings settings = onlySource("nigun"); settings.driveEnabled = true;
        settings.driveSources = new ArrayList<>(Arrays.asList(drive));
        settings.dateMode = "range"; settings.dateFrom = "2026-11-10"; settings.dateTo = "2026-11-20";
        settings.includeUndated = false;
        long first = settings.earliestDate(), last = settings.latestDate();
        Song backlog = song("retained-backlog", "nigun", first);
        Song oldRevision = driveSong("drive-old-version", drive, first + 1000);
        oldRevision.driveId = "same-audio-drive-id"; oldRevision.revision = "old";
        Song unrelated = driveSong("other-drive-backlog", drive, first + 2000);
        unrelated.driveId = "another-audio-drive-id";
        store.merge(Arrays.asList(backlog, oldRevision, unrelated));
        assertEquals(3, store.catalogSummary(settings).getInt("eligibleCount")); // Prime the revision cache.

        Song replacement = driveSong("drive-new-version", drive, last - 1);
        replacement.driveId = oldRevision.driveId; replacement.revision = "new";
        Song latestValid = song("new-valid", "nigun", last);
        Song before = song("new-before-original-range", "nigun", first - 1);
        Song after = song("new-after-original-range", "nigun", last + 1);
        Song unknown = song("new-without-date", "nigun", 0);
        store.mergeIncremental(Arrays.asList(replacement, latestValid, before, after, unknown));

        Set<String> expected = set(backlog.id, unrelated.id, replacement.id, latestValid.id);
        assertEquals("A short newest-items poll must retain unfinished older rows", expected, candidateIds(settings));
        Store.SongPage page = store.songPage(false, settings, "", "all");
        assertEquals(expected, ids(page.rows));
        assertEquals(4, page.info.getInt("total"));
        assertEquals(4, page.info.getInt("matchingCount"));
        assertEquals(4, page.info.getInt("eligibleCount"));
        assertEquals(7, page.info.getInt("totalAvailable"));
        assertEquals(3, page.info.getInt("outsideRangeCount"));
        assertEquals(first, page.info.getLong("rangeStart"));
        assertEquals(last, page.info.getLong("rangeEnd"));
        assertEquals(4, store.catalogSummary(settings).getInt("eligibleCount"));
        assertTrue("Only the superseded Drive version is retired",
                store.selectedCandidates(settings, Arrays.asList(oldRevision.id)).isEmpty());
        assertEquals("Retirement must preserve the historical row", oldRevision.revision, store.song(oldRevision.id).revision);
        assertEquals("new", store.statusForSong(backlog.id));
        assertEquals("new", store.statusForSong(oldRevision.id));
        assertNotNull(store.song(before.id)); assertNotNull(store.song(after.id)); assertNotNull(store.song(unknown.id));

        settings.excludedTitleWords = new ArrayList<>(Arrays.asList("new-valid"));
        Set<String> afterWords = set(backlog.id, unrelated.id, replacement.id);
        assertEquals(afterWords, candidateIds(settings));
        Store.SongPage wordPage = store.songPage(false, settings, "", "all");
        assertEquals(afterWords, ids(wordPage.rows));
        assertEquals(3, wordPage.info.getInt("matchingCount")); assertEquals(3, wordPage.info.getInt("eligibleCount"));
        assertEquals(1, wordPage.info.getInt("wordFilteredCount"));
        assertEquals(7, wordPage.info.getInt("totalAvailable")); assertEquals(3, wordPage.info.getInt("outsideRangeCount"));
        assertEquals(7, wordPage.info.getInt("matchingCount") + wordPage.info.getInt("wordFilteredCount") + wordPage.info.getInt("outsideRangeCount"));
        assertEquals(3, store.catalogSummary(settings).getInt("eligibleCount"));
        assertEquals("Explicit selection can override a title word without changing the update filter", latestValid.id,
                store.selectedCandidates(settings, Arrays.asList(latestValid.id)).get(0).id);
        store.beginSearch("new-valid"); store.mergeSearchResults("new-valid", Arrays.asList(latestValid), new JSONArray());
        Store.SongPage search = store.searchPage(settings);
        assertEquals(1, search.info.getInt("total")); assertEquals(latestValid.id, search.rows.getJSONObject(0).getString("id"));
        assertFalse(search.rows.getJSONObject(0).getString("updateBlockedByWord").isEmpty());
        assertEquals(1, store.searchReviewCandidates(settings, Arrays.asList(latestValid.id)).size());
        assertEquals(afterWords, candidateIds(settings));
    }

    private static Song driveSong(String id, DriveSource source, long date) {
        Song song = song(id, "drive", date); song.driveSourceId = source.id; song.driveSourceName = source.name; return song;
    }
    private static void assertCounts(JSONObject counts, int total, int matching, int eligible, int undated, int included) throws Exception {
        assertEquals(total, counts.getInt("totalAvailable"));
        assertEquals(matching, counts.getInt("matchingCount"));
        assertEquals(eligible, counts.getInt("eligibleCount"));
        assertEquals(undated, counts.getInt("undatedCount"));
        assertEquals(included, counts.getInt("includedUndatedCount"));
        assertEquals(total - matching, counts.getInt("outsideRangeCount"));
    }

    private long day(int offset) { return today.plusDays(offset).atTime(12, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(); }
    private static AppSettings onlySource(String source) {
        AppSettings settings = new AppSettings();
        settings.sourceNigun = "nigun".equals(source); settings.sourceNews = "news".equals(source);
        settings.sourceBot = "bot".equals(source); settings.driveEnabled = "drive".equals(source);
        settings.sourceShmil = "shmil".equals(source);
        // The range/count fixtures exercise explicit rolling-date selection, not the
        // current production default (new arrivals only). Explicit range tests override this.
        settings.dateMode = "recent"; settings.lookbackDays = 30;
        return settings;
    }
    private static Song song(String id, String source, long date) {
        Song song = new Song(); song.id = id; song.source = source; song.title = id;
        song.date = date; song.url = "https://example.org/audio/" + id + ".mp3"; return song;
    }
    private Set<String> candidateIds(AppSettings settings) {
        Set<String> ids = new HashSet<>();
        for (Song song : store.candidates(settings, "")) ids.add(song.id);
        return ids;
    }
    private static Set<String> ids(JSONArray rows) throws Exception {
        Set<String> result = new HashSet<>();
        for (int i = 0; i < rows.length(); i++) result.add(rows.getJSONObject(i).getString("id"));
        return result;
    }
    private static Set<String> set(String... values) { return new HashSet<>(Arrays.asList(values)); }
    private static JSONObject source(JSONArray states, String id) throws Exception {
        for (int i = 0; i < states.length(); i++) if (id.equals(states.getJSONObject(i).optString("id"))) return states.getJSONObject(i);
        throw new AssertionError("Missing source state: " + id);
    }
}
