package com.musicupdater.app;

import android.database.Cursor;
import android.database.sqlite.SQLiteException;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import static org.junit.Assert.*;

/** Real SQLite acceptance, observation history and backlog checks for monthly Bot discovery. */
@RunWith(AndroidJUnit4.class)
public final class BotSnapshotInstrumentedTest {
    private StoreTestFixture fixture;
    private Store store;
    private BotArchive.Month month, older;
    private long observed;

    @Before public void setup() throws Exception {
        fixture = new StoreTestFixture("bot-snapshots"); store = fixture.open();
        month = month(2, "כסלו תשפז"); older = month(1, "חשון תשפז");
        observed = System.currentTimeMillis() - 10000;
    }
    @After public void cleanup() { if (fixture != null) fixture.close(); }

    @Test public void completeConsecutiveDaysDateOnlyNewArchiveArrivals() throws Exception {
        ZoneId israel = ZoneId.of("Asia/Jerusalem");
        long first = CoreRules.startOfDay("2026-12-07", israel);
        long second = CoreRules.startOfDay("2026-12-08", israel);
        long afterGap = CoreRules.startOfDay("2026-12-10", israel);
        Song baseline = song("baseline", "baseline", month);
        Song novel = song("novel", "novel", month);
        Song uncertain = song("uncertain", "uncertain", month);
        store.mergeCatalog(Collections.singletonList(baseline), state("ok"), snapshots(month, first + 3600000, baseline));
        store.mergeCatalog(Arrays.asList(baseline, novel), state("ok"), snapshots(month, second + 3600000, baseline, novel));
        assertEquals("archive-month", store.song(baseline.id).dateKind);
        assertEquals(Song.ARCHIVE_ARRIVAL, store.song(novel.id).dateKind);
        assertEquals(second, store.song(novel.id).date);
        store.mergeCatalog(Arrays.asList(baseline, novel, uncertain), state("ok"),
                snapshots(month, afterGap + 3600000, baseline, novel, uncertain));
        assertEquals(second, store.song(novel.id).date);
        assertEquals("archive-month", store.song(uncertain.id).dateKind);
    }

    @Test public void streamedBatchKeepsFirstSeenAndOnlyConfirmedArrivalDates() throws Exception {
        ZoneId zone=ZoneId.of("Asia/Jerusalem");
        long first=CoreRules.startOfDay("2026-12-07",zone);
        long second=CoreRules.startOfDay("2026-12-08",zone);
        Song old=song("old","old",month),added=song("added","added",month);
        store.mergeCatalog(Collections.singletonList(old),state("ok"),snapshots(month,first+1000,old));
        store.mergeCatalog(Arrays.asList(old,added),state("ok"),snapshots(month,second+1000,old,added));
        Song unknown=song("missing","missing",month);
        unknown.firstSeenAt=12;unknown.observedNew=true;
        String query="fixture";
        store.beginSearch(query);
        store.appendSearchResults(query,Arrays.asList(song("alias","added",month),
                song("initial","old",month),unknown),null,"");
        Song hit=store.searchSizeCandidate(query,"s:alias");
        assertEquals(second,hit.date);
        assertEquals(second+1000,hit.firstSeenAt);
        assertEquals(Song.ARCHIVE_ARRIVAL,hit.dateKind);
        assertTrue(hit.observedNew);
        Song initial=store.searchSizeCandidate(query,"s:initial");
        assertEquals(first+1000,initial.firstSeenAt);
        assertEquals("archive-month",initial.dateKind);
        assertFalse(initial.observedNew);
        Song missing=store.searchSizeCandidate(query,unknown.id);
        assertEquals(0,missing.firstSeenAt);
        assertFalse(missing.observedNew);
    }

    @Test public void baselineNewIdentityAliasesAndReappearanceSurviveReopenWithoutFakePublicationDates() throws Exception {
        Song initial = song("initial", "first", month);
        store.mergeCatalog(Collections.singletonList(initial), state("ok"), snapshots(month, observed, initial));
        Song baseline = store.song(initial.id);
        assertEquals(observed, baseline.firstSeenAt); assertFalse(baseline.observedNew);
        assertEquals(month.start, baseline.date); assertEquals(month.end, baseline.dateEnd);
        assertEquals("archive-month", baseline.dateKind);
        store.complete(baseline, "content://fixture/already-saved", false);

        store = fixture.open();
        Song renamed = song("renamed", "first", month), addition = song("addition", "second", month);
        store.mergeCatalog(Arrays.asList(renamed, addition), state("ok"), snapshots(month, observed + 1000, renamed, addition));
        assertEquals(observed, store.song(renamed.id).firstSeenAt); assertFalse(store.song(renamed.id).observedNew);
        assertEquals(observed + 1000, store.song(addition.id).firstSeenAt); assertTrue(store.song(addition.id).observedNew);
        assertEquals("downloaded", store.statusForSong(initial.id));
        assertEquals("content://fixture/already-saved", store.uriForSong(initial.id));
        assertEquals("content://fixture/already-saved", store.knownUri(renamed));
        assertFalse("An obsolete alias is not a second active catalog row", active(initial.id));
        assertEquals(2, scalar("SELECT COUNT(*) FROM source_seen"));
        assertEquals(2, scalar("SELECT COUNT(*) FROM source_snapshot_items"));

        store.mergeIncremental(Collections.singletonList(renamed), snapshots(month, observed + 2000, renamed));
        assertFalse(active(addition.id));
        store = fixture.open();
        Song returned = song("returned-alias", "second", month);
        store.mergeIncremental(Arrays.asList(returned, renamed), snapshots(month, observed + 3000, returned, renamed));
        assertEquals(observed + 1000, store.song(returned.id).firstSeenAt);
        assertEquals("Reappearance never moves the archive to today's date", month.start, store.song(returned.id).date);
        assertEquals(2, scalar("SELECT COUNT(*) FROM source_seen"));
        assertEquals(2, scalar("SELECT COUNT(*) FROM source_snapshot_items"));

        // An explicit name-search choice may have no date metadata. Its completion
        // still retains the verified monthly date and the original saved identity.
        Song manual = Song.fromJson(renamed.toJson()); manual.date = 0; manual.dateEnd = 0;
        manual.dateKind = "unknown"; manual.archiveMonthId = ""; manual.archiveMonthLabel = "";
        store.complete(manual, "content://fixture/already-saved", true);
        assertEquals(month.start, store.song(renamed.id).date); assertEquals(month.end, store.song(renamed.id).dateEnd);
        assertEquals(month.label, store.song(renamed.id).archiveMonthLabel);
        assertEquals("downloaded", store.statusForSong(initial.id));
    }

    @Test public void partialFailureAndSearchCannotAdvanceABaselineOrConsumePendingWork() throws Exception {
        Song partial = song("partial", "partial", month), searched = song("searched", "searched", month);
        store.mergeCatalog(Collections.singletonList(partial), state("partial"), Collections.emptyList());
        assertEquals(0, scalar("SELECT COUNT(*) FROM source_snapshots"));
        assertEquals(0, scalar("SELECT COUNT(*) FROM source_seen"));
        store.beginSearch("fixture");
        store.mergeSearchResults("fixture", Collections.singletonList(searched), state("ok"));
        assertEquals(0, scalar("SELECT COUNT(*) FROM source_snapshots"));
        assertEquals(0, scalar("SELECT COUNT(*) FROM source_seen"));

        store.mergeCatalog(Arrays.asList(partial, searched), state("ok"), snapshots(month, observed, partial, searched));
        assertFalse(store.song(partial.id).observedNew); assertFalse(store.song(searched.id).observedNew);
        store.status(partial.id, "deferred_quota", "fixture quota");
        store.mergeCatalog(Collections.emptyList(), state("error"), Collections.emptyList());
        store.mergeIncremental(Collections.emptyList(), Collections.emptyList());
        store = fixture.open();
        assertEquals(observed, scalar("SELECT refreshed_at FROM source_snapshots"));
        assertEquals(2, scalar("SELECT COUNT(*) FROM source_snapshot_items"));
        assertEquals("deferred_quota", store.statusForSong(partial.id));
        assertEquals(ids(partial, searched), candidateIds(settings(month.start, month.end)));
    }

    @Test public void scopedRefreshPreservesBacklogAndAllDateViewsUseMonthOverlap() throws Exception {
        Song pending = song("pending", "pending", month), previous = song("previous", "previous", older);
        Song saved = song("saved", "saved", older);
        List<BotArchive.Snapshot> initial = new ArrayList<>(snapshots(month, observed, pending));
        initial.addAll(snapshots(older, observed, previous, saved));
        store.mergeCatalog(Arrays.asList(pending, previous, saved), state("ok"), initial);
        store.status(pending.id, "deferred_quota", "fixture quota");
        store.complete(store.song(saved.id), "content://fixture/saved", false);
        Song arrival = song("arrival", "arrival", month);
        store.mergeCatalog(Arrays.asList(pending, arrival), state("ok"), snapshots(month, observed + 1000, pending, arrival));
        assertTrue(active(previous.id)); assertTrue(active(saved.id));
        assertEquals("deferred_quota", store.statusForSong(pending.id));
        assertEquals("downloaded", store.statusForSong(saved.id));
        AppSettings all = settings(older.start, month.end);
        assertEquals(ids(pending, previous, arrival), candidateIds(all));
        assertEquals(3, store.catalogSummary(all).getInt("matchingCount"));
        assertEquals(3, store.songPage(false, all, "").info.getInt("total"));
        assertEquals(1, store.songPage(true, all, "").info.getInt("total"));
        assertEquals(saved.id, store.songPage(true, all, "").rows.getJSONObject(0).getString("id"));
        assertEquals(3, store.catalogSummary(all).getInt("eligibleCount"));

        // A day in the middle of the month overlaps its interval even though
        // its first day is outside the selected day. SQL, JSON and queue agree.
        long inside = month.start + 8 * 86400000L;
        AppSettings day = settings(inside, inside); day.includeUndated = true;
        Song unknown = new Song(); unknown.id = "s:legacy-unknown"; unknown.source = "bot";
        unknown.title = "Blocked old unknown"; unknown.url = "https://example.org/unknown.mp3";
        store.merge(Collections.singletonList(unknown));
        // A partial month without a complete observation record needs explicit consent.
        // Verify the real queue and cached catalogue/count views before and after a decision.
        assertTrue(BotRangePolicy.requiresChoice(store, day));
        assertTrue(candidateIds(day).isEmpty());
        assertEquals(0, store.songPage(false, day, "").info.getInt("total"));
        assertEquals(0, store.catalogSummary(day).getInt("matchingCount"));
        store.state(BotRangePolicy.key(day), BotRangePolicy.EXCLUDE);
        assertTrue(candidateIds(day).isEmpty());
        assertEquals(0, store.songPage(false, day, "").info.getInt("total"));
        store.state(BotRangePolicy.key(day), BotRangePolicy.INCLUDE);
        assertFalse(BotRangePolicy.requiresChoice(store, day));
        assertEquals(ids(pending, arrival), candidateIds(day));
        assertEquals(2, store.songPage(false, day, "").info.getInt("total"));
        assertEquals(2, store.catalogSummary(day).getInt("matchingCount"));
        assertEquals(0, store.catalogSummary(day).getInt("includedUndatedCount"));
        day.excludedTitleWords = Collections.singletonList("Blocked");
        assertEquals(0, store.recordFilteredSkips(day, "sync"));
        assertEquals(2, store.catalogSummary(day).getInt("matchingCount"));
        assertEquals(0, store.catalogSummary(day).getInt("wordFilteredCount"));
        assertTrue(candidateIds(settings(month.end + 86400000L, month.end + 86400000L)).isEmpty());
    }

    @Test public void rejectedMergeRollsBackMembershipObservationsAndRowsTogether() throws Exception {
        Song first = song("first", "first", month), rejected = song("explode", "second", month);
        store.mergeCatalog(Collections.singletonList(first), state("ok"), snapshots(month, observed, first));
        store.getWritableDatabase().execSQL("CREATE TRIGGER reject_fixture BEFORE INSERT ON songs WHEN NEW.id='s:explode' BEGIN SELECT RAISE(ABORT,'fixture rejection'); END");
        try {
            store.mergeCatalog(Arrays.asList(first, rejected), state("ok"), snapshots(month, observed + 1000, first, rejected));
            fail("The fixture write must reject the entire accepted merge");
        } catch (SQLiteException expected) { /* Real SQLite transaction rollback. */ }
        assertEquals(observed, scalar("SELECT refreshed_at FROM source_snapshots"));
        assertEquals(1, scalar("SELECT COUNT(*) FROM source_snapshot_items"));
        assertEquals(1, scalar("SELECT COUNT(*) FROM source_seen"));
        assertNull(store.song(rejected.id));
        store.getWritableDatabase().execSQL("DROP TRIGGER reject_fixture");
        store.mergeCatalog(Arrays.asList(first, rejected), state("ok"), snapshots(month, observed + 1000, first, rejected));
        assertTrue(store.song(rejected.id).observedNew);
        assertEquals(observed + 1000, store.song(rejected.id).firstSeenAt);
        assertEquals(2, scalar("SELECT COUNT(*) FROM source_snapshot_items"));
        assertTrue(active(rejected.id));
    }

    @Test public void removingOneMonthRetainsOtherMembershipAndPrecisionAcrossManualAliases() throws Exception {
        Song old = song("shared", "shared", older);
        store.mergeCatalog(Collections.singletonList(old), state("ok"), snapshots(older, observed, old));
        Song latest = song("shared", "shared", month);
        store.mergeCatalog(Collections.singletonList(latest), state("ok"), snapshots(month, observed + 1000, latest));
        assertEquals(month.id, store.song(old.id).archiveMonthId);
        assertEquals(2, scalar("SELECT COUNT(*) FROM source_snapshot_items"));
        store.mergeCatalog(Collections.emptyList(), state("ok"), snapshots(month, observed + 2000));
        assertTrue("The file remains in the other complete monthly catalog", active(old.id));
        Song retained = store.song(old.id);
        assertEquals(older.id, retained.archiveMonthId); assertEquals(older.label, retained.archiveMonthLabel);
        assertEquals(older.start, retained.date); assertEquals(older.end, retained.dateEnd);
        assertEquals(ids(old), candidateIds(settings(older.start, older.end)));

        Song alias = Song.fromJson(old.toJson()); alias.id = "s:manual-renamed";
        alias.date = 0; alias.dateEnd = 0; alias.dateKind = "unknown"; alias.archiveMonthId = ""; alias.archiveMonthLabel = "";
        store.beginSearch("fixture"); store.mergeSearchResults("fixture", Collections.singletonList(alias), state("ok"));
        store.complete(alias, "content://fixture/manual-alias", false);
        assertEquals(older.id, store.song(alias.id).archiveMonthId);
        assertEquals(older.start, store.song(alias.id).date); assertEquals(older.end, store.song(alias.id).dateEnd);
        assertEquals(observed, store.song(alias.id).firstSeenAt);
        assertFalse(store.song(alias.id).observedNew);
        store.mergeCatalog(Collections.emptyList(), state("ok"), snapshots(older, observed + 3000));
        assertFalse(active(old.id));
        assertEquals("downloaded", store.statusForSong(alias.id));
        assertEquals("content://fixture/manual-alias", store.knownUri(old));
        assertEquals(1, scalar("SELECT COUNT(*) FROM source_seen"));
        assertEquals(0, scalar("SELECT COUNT(*) FROM source_snapshot_items"));
    }

    private BotArchive.Month month(int index, String label) {
        long[] range = BotArchive.monthBounds(5787, index, ZoneId.systemDefault());
        return new BotArchive.Month("5787-" + String.format(java.util.Locale.ROOT, "%02d", index + 1), label,
                "https://shir-bot.ze-kal.top/archive/fixture/", 5787, index, range[0], range[1]);
    }
    private static Song song(String id, String identity, BotArchive.Month month) {
        Song song = new Song(); song.id = "s:" + id; song.source = "bot"; song.driveId = "fixtureDriveFile_" + identity;
        song.title = "Fixture " + id; song.artist = "Fixture artist";
        song.url = "https://drive.google.com/uc?export=download&id=" + song.driveId;
        song.date = month.start; song.dateEnd = month.end; song.dateKind = "archive-month";
        song.archiveMonthId = month.id; song.archiveMonthLabel = month.label;
        return song;
    }
    private static JSONArray state(String status) throws Exception { return new JSONArray().put(new JSONObject().put("id", "bot").put("status", status)); }
    private static List<BotArchive.Snapshot> snapshots(BotArchive.Month month, long observedAt, Song... songs) {
        List<String> identities = new ArrayList<>(); for (Song song : songs) identities.add(song.driveId);
        return Collections.singletonList(new BotArchive.Snapshot(month, identities, observedAt));
    }
    private static AppSettings settings(long first, long last) {
        AppSettings settings = new AppSettings(); settings.sourceNigun = false; settings.sourceNews = false;
        settings.sourceBot = true; settings.sourceShmil = false; settings.driveEnabled = false; settings.dateMode = "range";
        settings.dateFrom = Instant.ofEpochMilli(first).atZone(ZoneId.systemDefault()).toLocalDate().toString();
        settings.dateTo = Instant.ofEpochMilli(last).atZone(ZoneId.systemDefault()).toLocalDate().toString();
        return settings;
    }
    private Set<String> candidateIds(AppSettings settings) {
        Set<String> ids = new HashSet<>(); for (Song song : store.candidates(settings, "")) ids.add(song.id); return ids;
    }
    private static Set<String> ids(Song... songs) { Set<String> ids = new HashSet<>(); for (Song song : songs) ids.add(song.id); return ids; }
    private long scalar(String sql) { try (Cursor value = store.getReadableDatabase().rawQuery(sql, null)) { assertTrue(value.moveToFirst()); return value.getLong(0); } }
    private boolean active(String id) {
        try (Cursor value = store.getReadableDatabase().rawQuery("SELECT catalog_active FROM songs WHERE id=?", new String[]{id})) {
            return value.moveToFirst() && value.getInt(0) != 0;
        }
    }
}
