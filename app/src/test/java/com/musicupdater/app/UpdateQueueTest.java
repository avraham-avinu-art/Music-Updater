package com.musicupdater.app;

import org.junit.Test;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import static org.junit.Assert.*;

public final class UpdateQueueTest {
    @Test public void configuredSourcesComeFirstWithNewestSongsInsideEachSource() {
        AppSettings settings = new AppSettings();
        settings.sourceOrder = Arrays.asList("drive", "bot", "news", "nigun");
        UpdateQueue queue = new UpdateQueue(Arrays.asList(song("news", "news", 99), song("drive-old", "drive", 1),
                song("bot", "bot", 10), song("drive-new", "drive", 5), song("nigun", "nigun", 100)), settings);
        assertEquals(Arrays.asList("drive-new", "drive-old", "bot", "news", "nigun"), drain(queue));
    }

    @Test public void freshDiscoveriesLeadOlderWorkOnlyAfterTheCurrentFileWasTaken() {
        Song current = song("current", "nigun", 50), pending = song("pending", "nigun", 40);
        UpdateQueue queue = new UpdateQueue(Arrays.asList(current, pending), new AppSettings());
        assertSame(current, queue.take());
        Song arrival = song("arrival", "drive", 60);
        queue.refresh(Arrays.asList(current, pending, arrival));
        assertEquals(Arrays.asList("arrival", "pending"), drain(queue));
    }

    @Test public void repeatedPollDoesNotRetryFailedOrQuotaDeferredSongsInTheSameRun() {
        Song failed = song("failed", "nigun", 50), quota = song("quota", "news", 40);
        UpdateQueue queue = new UpdateQueue(Arrays.asList(failed, quota), new AppSettings());
        assertEquals("failed", queue.take().id);
        assertEquals("quota", queue.take().id);
        queue.refresh(Arrays.asList(failed, quota));
        assertEquals(0, queue.size()); assertNull(queue.take());
    }

    @Test public void refreshRemovesUnavailableRevisionsWithoutDroppingUnrelatedBacklog() {
        Song obsolete = song("drive-old", "drive", 1), backlog = song("backlog", "news", 2);
        UpdateQueue queue = new UpdateQueue(Arrays.asList(obsolete, backlog), new AppSettings());
        queue.refresh(Arrays.asList(backlog, song("drive-new", "drive", 3)));
        assertEquals(Arrays.asList("drive-new", "backlog"), drain(queue));
    }

    @Test public void sourceOrderIsAppliedWithinFreshArrivalsAndPendingFreshItemsStayFirst() {
        Song older = song("older", "nigun", 50), first = song("first", "news", 60);
        UpdateQueue queue = new UpdateQueue(Collections.singletonList(older), new AppSettings());
        queue.refresh(Arrays.asList(older, first));
        queue.refresh(Arrays.asList(older, first, song("second", "drive", 100), song("third", "bot", 70)));
        assertEquals(Arrays.asList("first", "third", "second", "older"), drain(queue));
    }

    @Test public void duplicatesDoNotCreateExtraDownloadsAndInputSettingsAreNotMutated() {
        AppSettings settings = new AppSettings();
        List<Song> songs = new ArrayList<>(Arrays.asList(song("one", "nigun", 1), song("one", "nigun", 1)));
        UpdateQueue queue = new UpdateQueue(songs, settings);
        settings.sourceOrder.clear();
        assertEquals(Collections.singletonList("one"), drain(queue));
        assertEquals(2, songs.size());
    }

    private static Song song(String id, String source, long date) {
        Song song = new Song(); song.id = id; song.source = source; song.date = date; return song;
    }
    private static List<String> drain(UpdateQueue queue) {
        List<String> ids = new ArrayList<>(); Song song;
        while ((song = queue.take()) != null) ids.add(song.id);
        return ids;
    }
}
