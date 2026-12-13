package com.musicupdater.app;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import org.junit.Test;
import org.junit.runner.RunWith;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import static org.junit.Assert.*;

/** Selected-only retrieval uses a real isolated SQLite database; no file or network operation is performed. */
@RunWith(AndroidJUnit4.class)
public final class StoreSelectionInstrumentedTest {
    private static AppSettings settings() {
        AppSettings settings = new AppSettings();
        settings.sourceNigun = true; settings.sourceNews = false; settings.sourceBot = false; settings.driveEnabled = false;
        settings.dateMode = "range"; settings.dateFrom = "2026-11-10"; settings.dateTo = "2026-11-20";
        settings.includeUndated = false;
        return settings;
    }
    private static Song song(String id, long date) {
        Song song = new Song(); song.id = id; song.source = "nigun"; song.title = "Selection fixture " + id;
        song.url = "https://example.org/selection/" + id + ".wav"; song.date = date; return song;
    }
    private static List<String> ids(List<Song> songs) {
        List<String> ids = new ArrayList<>(); for (Song song : songs) ids.add(song.id); return ids;
    }

    @Test public void largeSelectionKeepsRequestOrderAcrossSqlChunksAndNeverAddsCatalogRows() throws Exception {
        try (StoreTestFixture fixture = new StoreTestFixture("selected-large")) {
            Store store = fixture.open(); AppSettings settings = settings();
            long oldDate = CoreRules.startOfDay("2020-01-01", ZoneId.systemDefault());
            List<Song> selected = new ArrayList<>();
            for (int index = 0; index < 1105; index++) selected.add(song("chosen-" + index, oldDate));
            Song outsideSelection = song("not-chosen", CoreRules.startOfDay("2026-11-15", ZoneId.systemDefault()));
            List<Song> catalog = new ArrayList<>(selected); catalog.add(outsideSelection); store.merge(catalog);
            List<String> expected = ids(selected); Collections.reverse(expected);
            List<String> requested = new ArrayList<>(expected);
            requested.add(expected.get(0)); requested.add(expected.get(650));

            assertEquals("Explicit selection overrides dates but not the requested ID set", expected,
                    ids(store.selectedCandidates(settings, requested)));
            assertEquals(Collections.singletonList(outsideSelection.id), ids(store.candidates(settings, "")));
            for (Song song : selected) assertEquals("new", store.statusForSong(song.id));

            Song downloaded = store.song(expected.get(0)), duplicate = store.song(expected.get(505));
            Song existing = store.song(expected.get(1104));
            store.complete(downloaded, "content://selection/downloaded", false);
            store.complete(duplicate, "content://selection/duplicate", true);
            // A fixture row with the third completed state exercises the same SQL predicate.
            store.status(existing.id, "existing", "");
            List<String> completed = Arrays.asList(downloaded.id, duplicate.id, existing.id);
            assertEquals(completed, store.completedSelectionIds(requested));
            List<String> remaining = new ArrayList<>(expected); remaining.removeAll(completed);
            assertEquals(remaining, ids(store.selectedCandidates(settings, requested)));
            store.clearLibraryListing();
            assertEquals("A cleared library does not make completed selections eligible again", completed,
                    store.completedSelectionIds(requested));
            assertEquals(remaining, ids(store.selectedCandidates(settings, requested)));
            assertTrue(store.completedSelectionIds(Collections.emptyList()).isEmpty());
            assertEquals("new", store.statusForSong(outsideSelection.id));
        }
    }

    @Test public void unavailableIdsAreExcludedAndMalformedOrEmptyListsCannotBecomeGeneralSync() throws Exception {
        try (StoreTestFixture fixture = new StoreTestFixture("selected-eligibility")) {
            Store store = fixture.open(); AppSettings settings = settings();
            long date = CoreRules.startOfDay("2026-11-15", ZoneId.systemDefault());
            Song valid = song("valid", date), unselected = song("unselected", date);
            Song disabled = song("disabled", date); disabled.source = "news";
            Song stale = song("stale", date), downloaded = song("downloaded", date);
            Song duplicate = song("duplicate", date), existing = song("existing", date);
            Song queued = song("queued", date), downloading = song("downloading", date);
            Song invalidUrl = song("invalid-url", date); invalidUrl.url = "http://example.org/not-https.wav";
            store.merge(Arrays.asList(valid, unselected, disabled, stale, downloaded, duplicate, existing, queued, downloading, invalidUrl));
            store.getWritableDatabase().execSQL("UPDATE songs SET catalog_active=0 WHERE id=?", new Object[]{stale.id});
            store.complete(downloaded, "content://selection/downloaded", false);
            store.complete(duplicate, "content://selection/duplicate", true);
            store.status(existing.id, "existing", "");
            store.status(queued.id, "queued", ""); store.status(downloading.id, "downloading", "");
            List<String> unavailable = Arrays.asList("missing", disabled.id, stale.id, downloaded.id, duplicate.id,
                    existing.id, queued.id, downloading.id, invalidUrl.id);
            List<String> mixed = new ArrayList<>(unavailable); mixed.add(3, valid.id); mixed.add(valid.id);
            List<String> before = ids(store.candidates(settings, ""));

            assertEquals(Collections.singletonList(valid.id), ids(store.selectedCandidates(settings, mixed)));
            assertTrue("An unavailable selection must never fall back to the catalog", store.selectedCandidates(settings, unavailable).isEmpty());
            assertTrue(store.selectedCandidates(settings, Collections.singletonList("missing")).isEmpty());
            assertEquals(Arrays.asList(downloaded.id, duplicate.id, existing.id), store.completedSelectionIds(unavailable));
            assertTrue(store.completedSelectionIds(Collections.emptyList()).isEmpty());
            assertThrows(IllegalArgumentException.class, () -> store.selectedCandidates(settings, Collections.emptyList()));
            assertThrows(IllegalArgumentException.class, () -> store.selectedCandidates(settings, null));
            assertThrows(IllegalArgumentException.class, () -> store.selectedCandidates(settings, Arrays.asList(valid.id, " ")));

            assertEquals("Retrieval must not process or reset any row", before, ids(store.candidates(settings, "")));
            assertEquals("new", store.statusForSong(valid.id)); assertEquals("new", store.statusForSong(unselected.id));
            assertEquals("queued", store.statusForSong(queued.id)); assertEquals("downloading", store.statusForSong(downloading.id));
            assertEquals("downloaded", store.statusForSong(downloaded.id));
            assertEquals("", store.uriForSong(valid.id)); assertEquals("", store.uriForSong(unselected.id));
            assertEquals(0L, store.todayBytes());
        }
    }

    @Test public void repeatedArtistCreditsAreNotDuplicatedInDisplay() throws Exception {
        org.json.JSONObject item=new org.json.JSONObject().put("artist","Fixture Artist").put("title","Fixture Artist - Fixture Song - Fixture Artist");
        assertEquals("Fixture Artist - Fixture Song",NativeUi.originalResultTitle(item));
        item.put("title","Fixture Song");
        assertEquals("Fixture Artist - Fixture Song",NativeUi.originalResultTitle(item));
        item.put("title","Fixture Song - Fixture Artist");
        assertEquals("Fixture Song - Fixture Artist",NativeUi.originalResultTitle(item));
    }

    @Test public void retainedSearchRemainsActionableWhenSourceIsDisabled() throws Exception {
        try(StoreTestFixture fixture=new StoreTestFixture("retained-disabled")){
            Store store=fixture.open();AppSettings settings=settings();
            Song song=song("retained-result",CoreRules.startOfDay("2026-11-15",ZoneId.systemDefault()));
            store.merge(Collections.singletonList(song));String query="retained fixture";
            store.beginSearch(query);
            org.json.JSONArray statuses=new org.json.JSONArray().put(new org.json.JSONObject().put("id","nigun").put("status","ok"));
            store.mergeSearchResults(query,Collections.singletonList(song),statuses);
            settings.sourceNigun=false;
            assertEquals(Collections.singletonList(song.id),ids(store.searchReviewCandidates(settings,Collections.singletonList(song.id))));
            assertEquals(Collections.singletonList(song.id),store.nativeAllSearchIds(settings,query,null));
            assertTrue(store.nativeSearchPage(settings,0,"relevance").rows.getJSONObject(0).getBoolean("selectionEligible"));
            assertTrue(store.selectedCandidates(settings,Collections.singletonList(song.id)).isEmpty());
            assertTrue(Store.retainedSearchSource(settings,"nigun",""));
            assertFalse(Store.retainedSearchSource(settings,"drive","removed-root"));
        }
    }

    @Test public void playerDurationPersistsWithoutContentLength() throws Exception {
        try(StoreTestFixture fixture=new StoreTestFixture("player-duration")){
            Store store=fixture.open();
            Song item=song("player-duration",CoreRules.startOfDay("2026-11-15",ZoneId.systemDefault()));
            item.revision="one";item.size=0;item.durationMs=0;
            store.merge(Collections.singletonList(item));String query="player duration fixture";
            store.beginSearch(query);
            store.appendSearchResults(query,Collections.singletonList(item),null,"");
            long now=System.currentTimeMillis();
            store.applySearchDetails(query,item,0,90000,now,()->true);
            assertEquals(0L,store.previewSong(item.id,query).durationMs);
            store.applySearchPlayerDetails(query,item,0,90000,now+1,()->true);
            store.recordPlayerDetails(item,0,90000,now+1);
            Song result=store.previewSong(item.id,query);
            assertEquals(90000L,result.durationMs);assertEquals(0L,result.size);
            assertEquals("inline-media-player",result.fileEvidence.getJSONArray("durationMs").getString(1));
            assertEquals(90000L,store.song(item.id).durationMs);
            Song stale=Song.fromJson(item.toJson());stale.revision="old";
            assertFalse(store.applySearchPlayerDetails(query,stale,1234,180000,now+2,()->true));
            store.recordPlayerDetails(stale,1234,180000,now+2);
            assertEquals(90000L,store.song(item.id).durationMs);
            assertEquals(0L,store.song(item.id).size);
            store.applySearchPlayerDetails(query,item,1234,90000,now+3,()->true);
            store.recordPlayerDetails(item,1234,90000,now+3);
            assertEquals(1234L,store.previewSong(item.id,query).size);
            assertEquals(90000L,store.previewSong(item.id,query).durationMs);
        }
    }

    @Test public void preciseDateSurvivesCompleteLiveMetadata() throws Exception {
        try(StoreTestFixture fixture=new StoreTestFixture("retained-date")){
            Store store=fixture.open();
            long exact=CoreRules.startOfDay("2026-11-15",ZoneId.systemDefault());
            Song saved=song("precise",exact);saved.source="bot";saved.dateKind="publication";saved.size=2000000;saved.durationMs=90000;
            String query="precise date fixture";
            store.beginSearch(query);
            store.appendSearchResults(query,Collections.singletonList(saved),null,"");
            Song live=Song.fromJson(saved.toJson());live.date=CoreRules.startOfDay("2026-11-01",ZoneId.systemDefault());live.dateEnd=CoreRules.startOfDay("2026-11-30",ZoneId.systemDefault());live.dateKind="archive-month";
            store.appendSearchResults(query,Collections.singletonList(live),null,"");
            Song retained=store.previewSong(saved.id,query);
            assertNotNull(retained);assertEquals(exact,retained.date);assertEquals("publication",retained.dateKind);
        }
    }

    @Test public void fullSearchSelectionIsIndependentOfTheVisiblePage() throws Exception {
        try (StoreTestFixture fixture = new StoreTestFixture("search-all")) {
            Store store=fixture.open(); AppSettings settings=settings();
            settings.duplicateMode="content";
            long date=CoreRules.startOfDay("2026-11-15",ZoneId.systemDefault());
            List<Song> all=new ArrayList<>();
            for(int i=0;i<85;i++)all.add(song("result-"+i,date));
            Song unrelated=song("outside-result",date);
            store.merge(Collections.singletonList(unrelated));
            String query="Selection fixture";
            store.beginSearch(query);
            org.json.JSONArray statuses=new org.json.JSONArray().put(new org.json.JSONObject().put("id","nigun").put("status","ok"));
            store.mergeSearchResults(query,all,statuses);
            List<String> ids=store.nativeAllSearchIds(settings,query,new org.json.JSONArray());
            assertEquals(85,ids.size());
            assertTrue(ids.contains("result-84"));
            assertFalse(ids.contains(unrelated.id));
            assertTrue(store.nativeAllSearchIds(settings,"Other search",null).isEmpty());
            assertEquals("new",store.statusForSong(unrelated.id));
        }
    }
}
