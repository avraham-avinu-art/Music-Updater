package com.musicupdater.app;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.ArrayList;
import static org.junit.Assert.*;

/** Real isolated SQLite: historical decisions, retry eligibility and search acknowledgement ownership. */
@RunWith(AndroidJUnit4.class)
public final class StoreJournalInstrumentedTest {
    @Test public void journalsPreserveSnapshotsAndBoundHistoryWhileRetriesAndSearchCompletionsStayExplicit() throws Exception {
        try (StoreTestFixture fixture = new StoreTestFixture("journal-contract")) {
            Store store = fixture.open();
            AppSettings settings = new AppSettings(); settings.sourceNigun = true;
            settings.sourceNews = false; settings.sourceBot = false; settings.driveEnabled = false;
            settings.dateMode = "recent"; settings.lookbackDays = 1; settings.includeUndated = false;
            Song incoming = song("incoming", "Morning Light", "nigun");
            Song unrelated = song("unrelated", "Unrelated Backlog", "nigun");
            store.merge(Arrays.asList(incoming, unrelated));
            String uri = "content://fixture.documents/tree/private/document/existing-audio";
            AudioHasher.Hashes hashes = new AudioHasher.Hashes(); hashes.fullSha256 = "original-full";
            hashes.audioSha256 = "original-payload"; hashes.md5 = "original-md5";
            store.recordFile(uri, "content://fixture.documents/tree/private", "Existing Original.wav", 2048, 1234, hashes);
            store.recordMetadata(uri, new AudioMetadata.Value("Original Morning Light", "Existing Artist", "Original Album", 10000));
            long bytesBefore = store.todayBytes(); int eligibleBefore = store.candidates(settings, "").size();
            long eventId = store.recordDuplicate(incoming, uri, "metadata", "Matched artist and title", "auto");
            assertEquals("Recording a journal entry alone must not mutate the song", "new", store.statusForSong(incoming.id));
            assertEquals("new", store.statusForSong(unrelated.id)); assertEquals(bytesBefore, store.todayBytes());
            assertEquals(eligibleBefore, store.candidates(settings, "").size());
            incoming.title = "Catalog title changed later"; incoming.url = "https://example.org/changed.wav";
            store.merge(Collections.singletonList(incoming));
            DuplicateLog event = store.duplicateEvent(eventId);
            assertEquals("Morning Light", event.snapshotSong().title);
            event.song.title = "Caller mutation";
            assertEquals("Morning Light", event.snapshotSong().title);
            assertEquals("", event.retryBlockedReason(settings));
            JSONObject row = store.duplicateLogPage(settings, "Existing Artist").rows.getJSONObject(0);
            assertEquals(eventId, row.getLong("eventId")); assertEquals("auto", row.getString("origin"));
            assertEquals("Original Morning Light", row.getJSONObject("existing").getString("title"));
            assertEquals("Existing Original.wav", row.getJSONObject("existing").getString("name"));
            assertEquals("", row.getJSONObject("existing").getString("displayPath"));
            assertSanitized(row); assertFalse(row.toString().contains(uri));
            settings.sourceNigun = false;
            assertFalse(store.duplicateEvent(eventId).retryBlockedReason(settings).isEmpty());
            assertFalse(store.duplicateLogPage(settings, "").rows.getJSONObject(0).getBoolean("retryAvailable"));
            settings.sourceNigun = true;
            store.markDuplicateRetryDownloaded(eventId, "content://fixture.documents/document/forced-copy");
            assertEquals("downloaded", store.duplicateEvent(eventId).resolution);
            assertFalse(store.duplicateEvent(eventId).retryBlockedReason(settings).isEmpty());
            assertEquals("The historical row remains present after retry", 1, store.duplicateLogPage(settings, "").info.getInt("total"));
            assertEquals("The resolution API must not alter catalog state", "new", store.statusForSong(incoming.id));

            Song failed = song("failed", "Technical Failure", "nigun");
            store.merge(Collections.singletonList(failed));
            assertEquals(1, store.recordTechnicalFailure(failed, "HTTP 503", "http", "sync"));
            assertEquals(0, store.failureLogPage(settings, "").info.getInt("total"));
            assertEquals(2, store.recordTechnicalFailure(failed, "HTTP 503", "http", "sync"));
            assertEquals(0, store.failureLogPage(settings, "").info.getInt("total"));
            assertEquals(3, store.recordTechnicalFailure(failed, "HTTP 503", "http", "sync"));
            long failureId = store.failureLogPage(settings, "").rows.getJSONObject(0).getLong("eventId");
            assertEquals(4, store.recordTechnicalFailure(failed, "Invalid content", "media_type", "sync"));
            assertEquals(1, store.failureLogPage(settings, "").info.getInt("total"));
            assertEquals(failureId, store.failureLogPage(settings, "").rows.getJSONObject(0).getLong("eventId"));
            assertEquals(4, store.failureEvent(failureId).attempts);
            assertFalse(ids(store.candidates(settings, "")).contains(failed.id));
            assertEquals(Collections.singletonList(failed.id), ids(store.selectedCandidates(settings, Collections.singletonList(failed.id))));
            store.merge(Collections.singletonList(failed));
            assertEquals("Source refresh cannot erase the bounded-failure state", 4, store.technicalFailures(failed.id));
            store = fixture.open();
            assertEquals(4, store.technicalFailures(failed.id)); assertEquals("downloaded", store.duplicateEvent(eventId).resolution);
            assertSanitized(store.failureLogPage(settings, "").rows.getJSONObject(0));
            assertEquals("new", store.statusForSong(unrelated.id));
            store.complete(failed, uri, false);
            assertEquals(0, store.technicalFailures(failed.id));
            assertEquals("downloaded", store.failureEvent(failureId).resolution);
            assertFalse(store.failureEvent(failureId).retryBlockedReason(settings).isEmpty());

            Song queued = song("queued", "Queued", "nigun"), disabled = song("disabled", "Disabled", "news");
            Song invalid = song("invalid", "Invalid", "nigun"); invalid.url = "http://example.org/not-https.wav";
            Song fresh = song("fresh-search", "Fresh Search", "nigun");
            store.merge(Arrays.asList(queued, disabled, invalid, fresh)); store.status(queued.id, "queued", "");
            store.complete(incoming, uri, true, "metadata", "Matched");
            String query = "Morning fixtures"; store.beginSearch(query);
            store.mergeSearchResults(query, Arrays.asList(incoming, failed, queued, disabled, invalid, fresh), new JSONArray());
            List<String> requested = Arrays.asList(incoming.id, failed.id, queued.id, disabled.id, invalid.id, fresh.id);
            // Automatic/update selection obeys source switches; a deliberate
            // choice from retained search results does not. Keep both contracts
            // explicit, while still rejecting queued and invalid URL entries.
            assertFalse(ids(store.candidates(settings, "")).contains(disabled.id));
            assertTrue(store.selectedCandidates(settings, Collections.singletonList(disabled.id)).isEmpty());
            assertEquals(Arrays.asList(incoming.id, failed.id, disabled.id, fresh.id), ids(store.searchReviewCandidates(settings, requested)));
            assertEquals(Arrays.asList(disabled.id, fresh.id), ids(store.selectedSearchCandidates(settings, requested)));
            assertEquals("Existing saved status alone cannot acknowledge a new choice", 0, store.searchCompletionEvents().length());
            assertEquals(0, store.markSearchHandled(unrelated.id));
            long firstSequence = store.markSearchHandled(incoming.id);
            assertTrue(firstSequence > 0); assertEquals(incoming.id, store.searchCompletionEvents().getJSONObject(0).getString("id"));
            store = fixture.open(); assertEquals(firstSequence, store.searchCompletionEvents().getJSONObject(0).getLong("sequence"));
            store.beginSearch("Another batch"); store.mergeSearchResults("Another batch", Collections.singletonList(fresh), new JSONArray());
            assertEquals(0, store.searchCompletionEvents().length());
            long nextSequence = store.markSearchHandled(fresh.id); assertTrue(nextSequence > firstSequence);
            assertEquals(Collections.singletonList(fresh.id), jsonIds(store.searchCompletionEvents()));

            // Word exclusions are update decisions, not a global ban on a deliberate retry/search.
            settings.excludedTitleWords = new ArrayList<>(Collections.singletonList("blockedword"));
            Song blocked = song("word-blocked", "A blockedword recording", "nigun");
            Song outside = song("word-old", "An old blockedword recording", "nigun"); outside.date = 1;
            Song off = song("word-disabled", "A blockedword off-source", "news");
            Song saved = song("word-saved", "A blockedword saved recording", "nigun");
            store.merge(Arrays.asList(blocked, outside, off, saved)); store.complete(saved, uri, false);
            assertEquals(1, store.recordFilteredSkips(settings, "sync"));
            assertEquals("Repeated automatic/manual scans must not duplicate an unresolved word decision", 0,
                    store.recordFilteredSkips(settings, "auto"));
            JSONObject filtered = store.filteredLogPage(settings, "").rows.getJSONObject(0);
            long filteredId = filtered.getLong("eventId"); assertEquals(blocked.id, filtered.getString("id"));
            assertEquals("blockedword", filtered.getString("word")); assertEquals("sync", filtered.getString("origin"));
            assertSanitized(filtered); assertTrue(filtered.getBoolean("retryAvailable"));
            assertFalse(ids(store.candidates(settings, "")).contains(blocked.id));
            assertEquals(Collections.singletonList(blocked.id), ids(store.selectedCandidates(settings, Collections.singletonList(blocked.id))));
            store.beginSearch("blockedword"); store.mergeSearchResults("blockedword", Collections.singletonList(blocked), new JSONArray());
            assertEquals(1, store.searchReviewCandidates(settings, Collections.singletonList(blocked.id)).size());
            assertFalse(store.searchPage(settings).rows.getJSONObject(0).getString("updateBlockedByWord").isEmpty());
            store.markFilteredRetryExisting(filteredId, uri);
            assertEquals("existing", store.filteredEvent(filteredId).resolution);
            assertFalse(store.filteredEvent(filteredId).retryBlockedReason(settings).isEmpty());
            assertEquals(1, store.filteredLogPage(settings, "").info.getInt("total"));

            // Retention is exercised inside one fixture-owned transaction, avoiding 5,001 emulator fsyncs.
            SQLiteDatabase db = store.getWritableDatabase(); db.beginTransaction(); long newest = 0;
            try {
                for (int i = 0; i <= DuplicateLog.MAX_EVENTS; i++)
                    newest = store.recordDuplicate(unrelated, uri, "exact", "Retained fixture " + i, "sync");
                db.setTransactionSuccessful();
            } finally { db.endTransaction(); }
            DuplicateLog.Page retained = store.duplicateLogPage(settings, "");
            assertEquals(DuplicateLog.MAX_EVENTS, retained.info.getInt("total"));
            assertEquals(DuplicateLog.PAGE_LIMIT, retained.rows.length()); assertTrue(retained.info.getBoolean("truncated"));
            assertEquals(newest, retained.rows.getJSONObject(0).getLong("eventId")); assertNull(store.duplicateEvent(eventId));
            assertEquals("new", store.statusForSong(unrelated.id)); assertEquals(bytesBefore, store.todayBytes());
            try (Cursor files = db.rawQuery("SELECT full_hash FROM files WHERE uri=?", new String[]{uri})) {
                assertTrue(files.moveToFirst()); assertEquals("original-full", files.getString(0));
            }
        }
    }
    private static Song song(String id, String title, String source) {
        Song value = new Song(); value.id = "journal:" + id; value.title = title; value.artist = "Incoming Artist";
        value.source = source; value.date = System.currentTimeMillis(); value.mime = "audio/wav";
        value.url = "https://example.org/" + id + ".wav"; value.resourceKey = "private-fixture-key"; return value;
    }
    private static List<String> ids(List<Song> songs) { List<String> result = new ArrayList<>(); for (Song song : songs) result.add(song.id); return result; }
    private static List<String> jsonIds(JSONArray rows) throws Exception { List<String> result = new ArrayList<>(); for(int i=0;i<rows.length();i++)result.add(rows.getJSONObject(i).getString("id"));return result; }
    private static void assertSanitized(JSONObject row) throws Exception {
        assertFalse(row.has("url")); assertFalse(row.has("resourceKey"));
        assertFalse(row.getJSONObject("song").has("url")); assertFalse(row.getJSONObject("song").has("resourceKey"));
        assertFalse(row.toString().contains("private-fixture-key"));
    }
}
