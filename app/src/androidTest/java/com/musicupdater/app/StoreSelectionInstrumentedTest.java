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

    @Test public void botSameNameNearDurationKeepsAlternateAndDifferentPerformance() throws Exception {
        try(StoreTestFixture fixture=new StoreTestFixture("bot-recording")){
            Store store=fixture.open();AppSettings settings=settings();
            settings.sourceNigun=false;settings.sourceBot=true;settings.duplicateMode="smart";
            long date=CoreRules.startOfDay("2026-11-15",ZoneId.systemDefault());
            Song a=song("bot-a",date),b=song("bot-b",date),c=song("bot-c",date);
            for(Song item:Arrays.asList(a,b,c)){item.source="bot";item.title="אב";item.artist="גד";}
            a.durationMs=180000;b.durationMs=180800;c.durationMs=250000;
            String query="בדיקה";
            store.beginSearch(query);
            store.mergeSearchResults(query,Arrays.asList(a,b,c),new org.json.JSONArray());
            List<String> result=store.nativeAllSearchIds(settings,query,null);
            assertEquals(2,result.size());
            assertTrue(result.contains("bot-c"));
            assertTrue(result.contains("bot-a")^result.contains("bot-b"));
            String representative=result.contains("bot-a")?"bot-a":"bot-b";
            assertEquals(1,store.nativeSearchAlternatives(settings,query,representative,0).rows.length());
        }
    }
}
