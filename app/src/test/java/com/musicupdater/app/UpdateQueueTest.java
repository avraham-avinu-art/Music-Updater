package com.musicupdater.app;

import org.junit.Test;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import static org.junit.Assert.*;

public final class UpdateQueueTest {
    @Test public void albumTrackSurvivesMatchingSingleOnlyForCompleteRelease() throws Exception{
        AppSettings settings=new AppSettings();
        settings.driveAlbums=settings.completeAlbums=true;
        Song a=song("first","news",2), b=song("second","news",1), c=song("third","news",1);
        a.md5=b.md5="0123456789abcdef0123456789abcdef";
        a.title=b.title="Same Recording";
        a.observedMd5=b.observedMd5=a.md5;
        a.size=b.size=123456; a.durationMs=b.durationMs=60000;
        a.fileName=b.fileName="same.mp3";
        a.fileEvidence=b.fileEvidence=new org.json.JSONObject().put("sha256",new org.json.JSONArray().put(a.md5+a.md5).put(a.size).put(a.md5));
        assertNotNull(SourceFallback.mirrorKey(a));
        assertEquals(SourceFallback.mirrorKey(a),SourceFallback.mirrorKey(b));
        a.releaseId=c.releaseId="release";
        a.releaseTitle=c.releaseTitle="Album";
        a.releaseTracks=c.releaseTracks=2;
        assertEquals(1,new UpdateQueue(Arrays.asList(a,b),settings).size());
        assertEquals(3,new UpdateQueue(Arrays.asList(a,b,c),settings).size());
    }

    @Test public void disabledFilteringRetainsIdenticalFilesFromDistinctSources() throws Exception {
        AppSettings settings=new AppSettings();
        Song a=song("first","news",2), b=song("second","nigun",1);
        a.md5=b.md5="0123456789abcdef0123456789abcdef";
        a.title=b.title="Same Recording";
        assertEquals(1,UpdateQueue.alternativeIds(Arrays.asList(a,b),settings).size());
        settings.apply(new org.json.JSONObject().put("filterDuplicates",false));
        settings.validate();
        AppSettings restored=new AppSettings();
        restored.apply(settings.toJson());
        restored.validate();
        assertFalse(restored.filterDuplicates);
        assertEquals("off",restored.duplicateMode);
        assertTrue(UpdateQueue.alternativeIds(Arrays.asList(a,b),restored).isEmpty());
        assertEquals(2,new UpdateQueue(Arrays.asList(a,b,a),restored).size());
    }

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
        Song botArrival = song("third", "bot", 70); botArrival.observedNew = true; botArrival.firstSeenAt = 200;
        queue.refresh(Arrays.asList(older, first, song("second", "drive", 100), botArrival));
        assertEquals(Arrays.asList("first", "third", "second", "older"), drain(queue));
    }

    @Test public void initialBotMonthBacklogIsNotPromotedAsANewPublication() {
        Song waiting = song("waiting", "nigun", 100);
        UpdateQueue queue = new UpdateQueue(Collections.singletonList(waiting), new AppSettings());
        Song baseline = song("baseline", "bot", 50); baseline.firstSeenAt = 500;
        Song first = song("first-observed", "bot", 50); first.firstSeenAt = 600; first.observedNew = true;
        Song later = song("later-observed", "bot", 50); later.firstSeenAt = 700; later.observedNew = true;
        queue.refresh(Arrays.asList(waiting, baseline, first, later));
        assertEquals(Arrays.asList("later-observed", "first-observed", "waiting", "baseline"), drain(queue));
    }

    @Test public void renamedBotIdentityDoesNotBecomeANewArrivalOrSecondAttempt() {
        Song original = song("original", "bot", 50); original.driveId = "stableDriveFile";
        original.firstSeenAt = 100; original.observedNew = true;
        UpdateQueue queue = new UpdateQueue(Collections.singletonList(original), new AppSettings());
        assertSame(original, queue.take());
        Song renamed = song("renamed", "bot", 50); renamed.driveId = original.driveId;
        renamed.firstSeenAt = original.firstSeenAt; renamed.observedNew = true;
        queue.refresh(Arrays.asList(original, renamed));
        assertNull(queue.take());
    }

    @Test public void duplicatesDoNotCreateExtraDownloadsAndInputSettingsAreNotMutated() {
        AppSettings settings = new AppSettings();
        List<Song> songs = new ArrayList<>(Arrays.asList(song("one", "nigun", 1), song("one", "nigun", 1)));
        UpdateQueue queue = new UpdateQueue(songs, settings);
        settings.sourceOrder.clear();
        assertEquals(Collections.singletonList("one"), drain(queue));
        assertEquals(2, songs.size());
    }

    @Test public void largeAlternativesGoBehindAllOtherSongsAndRemainAvailableAfterFailure() {
        AppSettings settings = new AppSettings(); settings.deferFileMb = 1; settings.preferSmaller = true;
        Song preferred = song("first", "nigun", 4), alternative = song("alternate", "news", 3);
        preferred.md5 = alternative.md5 = "same-file"; preferred.size = 2048; alternative.size = 2 * 1048576L;
        Song exactLimit = song("threshold", "nigun", 2); exactLimit.size = 1048576;
        Song unknown = song("unknown", "nigun", 1), bounded = song("bound", "nigun", 0);
        bounded.sizeLowerBound = 1048577;
        List<Song> current = Arrays.asList(preferred, alternative, exactLimit, unknown, bounded);
        UpdateQueue queue = new UpdateQueue(current, settings);
        assertSame(preferred, queue.take());
        queue.refresh(current);
        assertEquals(Arrays.asList("threshold", "unknown", "bound", "alternate"), drain(queue));
        settings.deferFileMb = 0;
        assertEquals(Arrays.asList("first", "alternate", "threshold", "unknown", "bound"),
                drain(new UpdateQueue(current, settings)));
    }

    private static Song song(String id, String source, long date) {
        Song song = new Song(); song.id = id; song.source = source; song.date = date; return song;
    }
    private static List<String> drain(UpdateQueue queue) {
        List<String> ids = new ArrayList<>(); Song song;
        while ((song = queue.take()) != null) ids.add(song.id);
        return ids;
    }

    @org.junit.Test public void oneSourceOmittingLiveWithMatchingTimeDiffersFromExplicitRemix(){
        Song original=new Song(),live=new Song(),remix=new Song();
        int n=0;
        for(Song song:java.util.Arrays.asList(original,live,remix)){
            song.id="recording-"+(++n);song.url="https://example.test/"+song.id+".wav";
            song.artist="Archive Ensemble";song.durationMs=160000;song.date=1740000000000L;
        }
        original.source="news";live.source="shmil";remix.source="nigun";
        original.title="Golden Autumn Sunrise";
        live.title=original.title+" (live)";remix.title=original.title+" (remix)";
        AppSettings policy=new AppSettings();
        org.junit.Assert.assertTrue(SourceFallback.grouped(original,live,policy));
        org.junit.Assert.assertFalse(SourceFallback.grouped(original,remix,policy));
    }
}
