package com.musicupdater.app;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.net.URL;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class SourceRepositoryTest {
    @Test public void publicSiteDenialNeverSuggestsChangingDrivePermissions(){
        for(int code:new int[]{401,403}){
            NetClient.HttpFailure denied=new NetClient.HttpFailure(code);
            assertEquals(AppText.source_repository_friendly_error,SourceRepository.friendlyError(denied,true));
            assertEquals(AppText.format(AppText.source_http_unavailable,code),SourceRepository.friendlyError(denied,false));
        }
    }
    @Test public void botIndexChecksBothFeedsIndependently() throws Exception {
        JSONObject index=new JSONObject("{'revision':'r1','artists':[['A'],['B']],'songs':[['1','old',0,0],['2','new',0,1]]}");
        SourceRepository.BotFeedIndex lookup=new SourceRepository.BotFeedIndex(index);
        JSONArray recent=lookup.match(new JSONArray("[{'serial':'2','name':'new','singer':'B'}]"));
        assertEquals("shirbot_row_2",recent.getJSONObject(0).getString("botArchiveKey"));
        JSONArray older=lookup.match(new JSONArray("[{'serial':'1','name':'old','singer':'B'},"
                +"{'serial':'2','name':'old','singer':'B'},{'serial':'1','name':'old','singer':'A'}]"));
        assertEquals(1,older.length());
        assertEquals("1",older.getJSONObject(0).getString("serial"));
        assertEquals("r1",older.getJSONObject(0).getString("botRevision"));
    }

    @Test public void durationParsesMillisecondsNotHours() throws Exception {
        assertEquals(228220L,SourceRepository.sourceDuration(new JSONObject().put("duration","03:48:220")));
        assertEquals(228220L,SourceRepository.sourceDuration(new JSONObject().put("duration","03:48.220")));
        assertEquals(3723000L,SourceRepository.sourceDuration(new JSONObject().put("duration","1:02:03")));
        assertEquals(0L,SourceRepository.sourceDuration(new JSONObject().put("duration","3:48:9999")));
    }
    @Test public void nigunMultipleFilesDoNotShareTrackDuration(){
        String card="<article class='song'><button class='pp' data-pid='one' data-title='First' data-duration-ms='120000'></button>"
            +"<a href='/a.mp3'>First</a><a href='/a.mp3'>Again</a>"
            +"<a href='/b.mp3' data-title='Second' data-duration-ms='176000'>Next</a></article>";
        List<Song> songs=SourceRepository.parseNigun(card,"https://nigun.pages.dev/");
        assertEquals(2,songs.size());assertEquals("n:one",songs.get(0).id);
        assertEquals(120000,songs.get(0).durationMs);
        assertEquals("Second",songs.get(1).title);assertEquals(176000,songs.get(1).durationMs);
    }
    @Test public void concurrentMetadataUsesOneTransferAndDoesNotCacheOldResults() throws Exception {
        String url="https://example.org/audio.mp3";
        AtomicInteger calls=new AtomicInteger();
        java.util.concurrent.CountDownLatch started=new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch waiting=new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.ExecutorService pool=java.util.concurrent.Executors.newSingleThreadExecutor();
        try{
            java.util.concurrent.Future<NetClient.HeaderDetails> first=pool.submit(()->NetClient.sharedProbe(url,()->false,new NetClient.SizeProbeScope(),5000,()->{
                calls.incrementAndGet();started.countDown();
                try{assertTrue(waiting.await(5,java.util.concurrent.TimeUnit.SECONDS));}
                catch(InterruptedException e){throw new java.io.InterruptedIOException();}
                return new NetClient.HeaderDetails(123,456);
            }));
            assertTrue(started.await(5,java.util.concurrent.TimeUnit.SECONDS));
            AtomicInteger checks=new AtomicInteger();
            NetClient.HeaderDetails second=NetClient.sharedProbe(url,()->{
                if(checks.incrementAndGet()>1)waiting.countDown();
                return false;
            },new NetClient.SizeProbeScope(),5000,()->{calls.incrementAndGet();return null;});
            assertSame(first.get(),second);assertEquals(1,calls.get());
            assertEquals(789,NetClient.sharedProbe(url,()->false,new NetClient.SizeProbeScope(),5000,()->new NetClient.HeaderDetails(789,0)).size);
        }finally{waiting.countDown();pool.shutdownNow();}
    }
    @Test public void nigunUsesCardScopeAndDecodedAttributes() {
        String html = "<article class='song' data-artist='Artist &amp; Band'>"
                + "<span class='d-greg'>28/11/2026</span>"
                + "<button data-cover='/art.jpg' data-title='Artist &amp; Band - Track' data-pid='abc' class='other pp'></button>"
                + "<a href='/dl/abc.mp3'>Download</a></article>"
                + "<article class='song'><span class='d-greg'>27/11/2026</span>"
                + "<button class='pp' data-pid='video' data-title='Video only'></button></article>";
        List<Song> songs = SourceRepository.parseNigun(html, "https://nigun.pages.dev/");
        assertEquals(1, songs.size());
        Song song = songs.get(0);
        assertEquals("n:abc", song.id);
        assertEquals("Artist & Band - Track", song.title);
        assertEquals("Artist & Band", song.artist);
        assertEquals("https://nigun.pages.dev/dl/abc.mp3", song.url);
        assertEquals(SourceRepository.parseDate("2026-11-28"), song.date);
        assertEquals("publication", song.dateKind);
    }

    @Test public void nigunReadsPublishedVisibleAndNestedDurationWithoutMediaRequests() {
        String card="<article class='song' data-pid='a'><button class='pp' data-pid='a' data-title='Fixture'></button>"
                +"<a href='/dl/a.mp3'>Download</a><span>⏱\uFE0F\u200F 4 : 34 · 10.5MB</span></article>";
        List<Song> songs=SourceRepository.parseNigun(card,"https://nigun.pages.dev/");
        assertEquals(1,songs.size());assertEquals(274000,songs.get(0).durationMs);
        assertTrue(songs.get(0).catalogSize()>0);
        String nested=card.replace("<span>⏱\uFE0F\u200F 4 : 34 · 10.5MB</span>","<span data-duration-ms='228220'></span>");
        assertEquals(228220,SourceRepository.parseNigun(nested,"https://nigun.pages.dev/").get(0).durationMs);
        String conflicting=card.replace("4 : 34 · 10.5MB","4 : 34 · ⏱ 6:20");
        assertEquals(0,SourceRepository.parseNigun(conflicting,"https://nigun.pages.dev/").get(0).durationMs);
    }
    @Test public void nigunPublicPageFillsMissingFeedDurationOnlyForSameFile(){
        String card="<article class='song'><button class='pp' data-pid='stable-id' data-title='Fixture'></button>"
                +"<a href='/dl/stable.mp3'>Audio</a></article>";
        List<Song> api=SourceRepository.parseNigun(card,"https://nigun.pages.dev/");
        String page=card.replace("</article>","<span>⏱ 4:34 · 10.5MB</span></article>");
        List<Song> direct=SourceRepository.parseNigun(page,"https://nigun.pages.dev/");
        assertEquals(0,api.get(0).durationMs);
        assertEquals(1,SourceRepository.mergeNigunPublishedDetails(api,direct));
        assertEquals(274000,api.get(0).durationMs);
        assertTrue(api.get(0).catalogSize()>0);
        assertEquals("provider-catalog-metadata",api.get(0).fileEvidence.optJSONArray("durationMs").optString(1));
        assertEquals(0,SourceRepository.mergeNigunPublishedDetails(api,direct));
        List<Song> unrelated=SourceRepository.parseNigun(card.replace("/dl/stable.mp3","/dl/other.mp3"),"https://nigun.pages.dev/");
        assertEquals(0,SourceRepository.mergeNigunPublishedDetails(unrelated,direct));
        assertEquals(0,unrelated.get(0).durationMs);
        List<Song> labelled=SourceRepository.parseNigun(card.replace("</article>","<span aria-label='משך השמע: 3:44'></span></article>"),"https://nigun.pages.dev/");
        assertEquals(224000,labelled.get(0).durationMs);
        List<Song> exact=SourceRepository.parseNigun(card.replace("</article>","<span data-size-bytes='160044'>⏱ 0:10</span></article>"),"https://nigun.pages.dev/");
        assertEquals(160044,exact.get(0).size);
        assertEquals(10000,exact.get(0).durationMs);
    }
    @Test public void nigunHistoricalNameIndexRequiresFreshObservation(){
        assertTrue(SourceRepository.requiresRecentNameObservation("nigun"));
        assertTrue(SourceRepository.requiresRecentNameObservation("bot"));
        assertFalse(SourceRepository.requiresRecentNameObservation("drive"));
    }
    @Test public void nigunReadsActualPublishedDurationClasses(){
        String html="<article class='song'><button class='pp' data-pid='real-layout' data-title='Fixture'></button>"
                +"<span class='durchip' dir='ltr' aria-hidden='true'>4:31</span>"
                +"<span class='meta'><span class='mdur'>4:31</span></span>"
                +"<a href='/dl/track.mp3'>Audio</a></article>";
        Song song=SourceRepository.parseNigun(html,"https://nigun.pages.dev/").get(0);
        assertEquals(271000,song.durationMs);
        assertEquals("provider-catalog-metadata",song.fileEvidence.optJSONArray("durationMs").optString(1));
        assertEquals(0,SourceRepository.parseNigun(html.replace("class='mdur'>4:31","class='mdur'>5:31"),"https://nigun.pages.dev/").get(0).durationMs);
    }
    @Test public void newsKeepsFileSpecificPublishedFieldsSeparate(){
        String html="<div class='post-outer'><h3 class='post-title'>Fixture - Album</h3><div class='post-body'>"
                +"<p><a href='https://archive.org/download/example/One.mp3'>One</a><span>משך: 3:15 · 7.2MB</span></p>"
                +"<p><a href='https://archive.org/download/example/Two.mp3'>Two</a><span class='track-duration'>4:12</span><span data-size-bytes='9000000'></span></p>"
                +"<p><a href='https://archive.org/download/example/Album.zip'>הורדת אלבום - 90 מ״ב</a><span class='track-duration'>22:00</span></p>"
                +"<p><a href='https://archive.org/download/example/Unknown.mp3'>Unknown</a></p></div></div>";
        List<Song> songs=SourceRepository.parseNews(html,"https://newsmusic.blogspot.com/");
        assertEquals(4,songs.size());
        assertEquals(195000,songs.get(0).durationMs);
        assertEquals(Math.round(7.2*1048576),songs.get(0).sizeEstimate);
        assertEquals(252000,songs.get(1).durationMs);assertEquals(9000000,songs.get(1).size);
        assertEquals("ZIP never inherits audio duration",0,songs.get(2).durationMs);
        assertEquals("ZIP size in link label",90L*1048576,songs.get(2).sizeEstimate);
        assertEquals(0,songs.get(3).durationMs);assertEquals(0,songs.get(3).catalogSize());
    }
    @Test public void newsKeepsEveryAlbumTrackWithDistinctNames() {
        String html = "<div class='post-outer'><h3 class='post-title'>Album overview</h3>"
                + "<abbr itemprop='datePublished' title='2026-11-27T08:30:00+02:00'></abbr>"
                + "<a href='https://archive.org/download/example/Artist%20-%20One.mp3'>Download</a>"
                + "<a href='https://archive.org/download/example/Artist%20-%20Two.mp3'>Download</a>"
                + "<a href='https://drive.google.com/file/d/duplicate0001/view'>Alternative</a></div>";
        List<Song> songs = SourceRepository.parseNews(html, "https://newsmusic.blogspot.com/");
        assertEquals(2, songs.size());
        assertEquals("Artist - One", songs.get(0).title);
        assertEquals("Artist", songs.get(0).artist);
        assertEquals("Artist - Two", songs.get(1).title);
        assertNotEquals(songs.get(0).id, songs.get(1).id);
        assertEquals(Instant.parse("2026-11-27T06:30:00Z").toEpochMilli(), songs.get(0).date);
    }

    @Test public void untitledNewsPostRecoversSourceFilenameAndKeepsIdentity() throws Exception {
        String content="<div class='post-outer'><h3 class='post-title'></h3>"
                + "<abbr itemprop='datePublished' title='2016-09-11T12:00:00-07:00'></abbr>"
                + "<a href='https://archive.org/download/example/Artist%20-%20Track.mp3'>File</a></div>";
        Song recovered=SourceRepository.parseNews(content,"https://newsmusic.blogspot.com/").get(0);
        assertEquals("Artist - Track",recovered.title);
        assertEquals("Artist",recovered.artist);
        assertEquals(Instant.parse("2016-09-11T19:00:00Z").toEpochMilli(),recovered.date);
        Song original=SourceRepository.parseNews(content.replace("class='post-title'></h3>","class='post-title'>Original title</h3>"),"https://newsmusic.blogspot.com/").get(0);
        assertEquals("Original title",original.title);
        assertEquals(original.id,recovered.id);
        JSONObject legacy=recovered.toJson().put("title","").put("artist","");
        Song repaired=Song.fromJson(legacy);
        assertEquals(recovered.id,repaired.id);
        assertEquals(recovered.title,repaired.title);
        assertEquals(recovered.date,repaired.date);
    }

    @Test public void newsDriveLinkPreservesResourceKeyAndRejectsLookalikeHost() {
        String html = "<div class='post-outer'><h3 class='post-title'>Artist - Track</h3>"
                + "<a href='https://drive.google.com/file/d/exampleFile001/view?resourcekey=resourceKey001'>File</a>"
                + "<a href='https://drive.google.com.evil.example/file/d/evilFile00001/view'>Other</a></div>";
        List<Song> songs = SourceRepository.parseNews(html, "https://newsmusic.blogspot.com/");
        assertEquals(1, songs.size());
        assertEquals("exampleFile001", songs.get(0).driveId);
        assertTrue(songs.get(0).url.contains("resourcekey=resourceKey001"));
        assertEquals(0, songs.get(0).date);
    }

    @Test public void botDoesNotInventDatesOrRepeatDriveFiles() throws Exception {
        JSONArray values = new JSONArray("["
                + "{\"serial\":1,\"name\":\"Track\",\"singer\":\"Artist\",\"driveId\":\"exampleFile001\"},"
                + "{\"serial\":2,\"name\":\"Another spelling\",\"driveId\":\"exampleFile001\"},"
                + "{\"serial\":3,\"name\":\"Invalid\",\"driveId\":\"../bad\"}]");
        List<Song> songs = SourceRepository.parseBot(values);
        assertEquals(1, songs.size());
        assertEquals("Artist - Track", songs.get(0).title);
        assertEquals(0, songs.get(0).date);
        assertEquals("unknown", songs.get(0).dateKind);
    }

    @Test public void driveRevisionChangesWhenAudioChecksumChanges() throws Exception {
        JSONObject file = new JSONObject().put("id", "exampleFile001").put("name", "Artist - Track.MP3")
                .put("mimeType", "audio/mpeg").put("size", "123456")
                .put("createdTime", "2020-01-01T00:00:00Z").put("modifiedTime", "2026-11-29T10:00:00Z")
                .put("md5Checksum", "0123456789abcdef0123456789abcdef").put("resourceKey", "resourceKey001");
        Song before = SourceRepository.driveSong(file);
        assertNotNull(before);
        assertEquals("Artist - Track", before.title);
        assertEquals("Artist", before.artist);
        assertEquals("drive-created", before.dateKind);
        assertEquals(Instant.parse("2020-01-01T00:00:00Z").toEpochMilli(), before.date);
        assertEquals(123456, before.size);
        assertTrue(before.url.contains("resourcekey=resourceKey001"));
        Song after = SourceRepository.driveSong(file.put("md5Checksum", "fedcba9876543210fedcba9876543210"));
        assertNotEquals(before.id, after.id);
        assertNotEquals(before.revision, after.revision);
        assertEquals(before.date,after.date);
    }

    @Test public void driveUsesCreationAndHonorsDownloadRestriction() throws Exception {
        JSONObject value = new JSONObject().put("id", "exampleFile001").put("name", "Track.flac")
                .put("mimeType", "audio/flac").put("createdTime", "2026-11-20T00:00:00Z");
        assertEquals("drive-created", SourceRepository.driveSong(value).dateKind);
        value.remove("createdTime");value.put("modifiedTime","2026-11-29T10:00:00Z");
        assertEquals(Instant.parse("2026-11-29T10:00:00Z").toEpochMilli(), SourceRepository.driveSong(value).date);
        assertEquals("drive-modified", SourceRepository.driveSong(value).dateKind);
        value.put("capabilities", new JSONObject().put("canDownload", false));
        assertNull(SourceRepository.driveSong(value));
    }

    @Test public void publicDriveJavascriptEscapesDecodeWithoutExecution() throws Exception {
        JSONArray row = new JSONArray();
        row.put("exampleFile001").put(new JSONArray().put("parentFolder001")).put("Artist - \"Track\".mp3").put("audio/mpeg");
        for (int i = 4; i < 9; i++) row.put(JSONObject.NULL);
        row.put(1795900000000L).put(1796000000000L);
        JSONArray data = new JSONArray().put(new JSONArray().put(row)).put(JSONObject.NULL);
        String escaped = data.toString().replace("\\", "\\\\").replace("'", "\\'")
                .replace("[", "\\x5b").replace("]", "\\x5d").replace("\"", "\\x22");
        JSONArray decoded = SourceRepository.parsePublicDriveFolder("<script>window['_DRIVE_ivd'] = '" + escaped + "';</script>");
        assertEquals("exampleFile001", decoded.getJSONArray(0).getJSONArray(0).getString(0));
        assertEquals("Artist - \"Track\".mp3", decoded.getJSONArray(0).getJSONArray(0).getString(2));
        assertEquals(1796000000000L, decoded.getJSONArray(0).getJSONArray(0).getLong(10));
    }

    @Test public void missingPublicDriveDataDoesNotPretendAnEmptyFolder() {
        assertThrows(Exception.class, () -> SourceRepository.parsePublicDriveFolder("<html>Sign in</html>"));
    }

    @Test public void largePublicDrivePayloadDoesNotOverflowRegexStack() throws Exception {
        JSONArray rows = new JSONArray();
        for (int i = 0; i < 80; i++) rows.put(new JSONArray().put("exampleFile00" + i)
                .put(JSONObject.NULL).put("Track " + "x".repeat(400)).put("audio/mpeg"));
        String payload = new JSONArray().put(rows).put(JSONObject.NULL).toString()
                .replace("[", "\\x5b").replace("]", "\\x5d").replace("\"", "\\x22");
        JSONArray result = SourceRepository.parsePublicDriveFolder("window['_DRIVE_ivd'] = '" + payload + "';");
        assertEquals(80, result.getJSONArray(0).length());
    }

    @Test public void unknownAndImpossibleDatesRemainUnknown() {
        assertEquals(0, SourceRepository.parseDate(""));
        assertEquals(0, SourceRepository.parseDate("31/02/2026"));
        assertEquals(0, SourceRepository.parseDate("not-a-date"));
        assertTrue(SourceRepository.parseDate("29/02/2024") > 0);
    }

    @Test public void songRoundTripPreservesRevisionAndDateMeaning() throws Exception {
        Song song = new Song(); song.id = "g:test:rev"; song.title = "Track";
        song.revision = "rev"; song.dateKind = "drive-modified"; song.size = 100;
        Song copy = Song.fromJson(new JSONObject(song.toJson().toString()));
        assertEquals(song.id, copy.id); assertEquals(song.revision, copy.revision);
        assertEquals(song.dateKind, copy.dateKind); assertEquals(song.size, copy.size);
    }

    @Test public void redirectsRejectInsecureTargetsAndUrlCredentials() throws Exception {
        assertThrows(Exception.class, () -> NetClient.validatedUrl("http://example.com/file.mp3"));
        assertThrows(Exception.class, () -> NetClient.validatedUrl("https://user:password@example.com/file.mp3"));
        assertThrows(Exception.class, () -> NetClient.validatedUrl("https://localhost/file.mp3"));
        assertEquals("example.com", NetClient.validatedUrl("https://example.com/file.mp3").getHost());
    }

    @Test public void crossOriginRedirectStripsKeysAndAuthorizationButRetainsRange() throws Exception {
        Map<String, String> headers = new HashMap<>();
        headers.put("X-Goog-Api-Key", "test-key"); headers.put("Authorization", "Bearer test-token");
        headers.put("Cookie", "test-cookie"); headers.put("X-Goog-Drive-Resource-Keys", "id/key");
        headers.put("Range", "bytes=100-");
        Map<String, String> output = NetClient.headersAfterRedirect(new URL("https://www.googleapis.com/drive/v3/files/id"),
                new URL("https://storage.example.com/file"), headers);
        assertEquals(1, output.size()); assertEquals("bytes=100-", output.get("Range"));
        assertEquals(5, headers.size()); // the caller's headers are never modified
        Map<String, String> same = NetClient.headersAfterRedirect(new URL("https://www.googleapis.com/a"),
                new URL("https://www.googleapis.com:443/b"), headers);
        assertEquals(headers, same);
    }

    @Test public void driveRequiresMultipleDistinctTracksInOneChildFolder() throws Exception {
        AppSettings settings=driveSettings(true,new DriveSource("rootFolder0001","Root",true));
        Map<String,String> pages=new HashMap<>();
        pages.put("rootFolder0001",page(audio("rootSong00001"),folder("albumFolder001","שם מקורי"),folder("albumFolder002","עוד תיקייה")));
        pages.put("albumFolder001",page(audio("albumFile0001"),audio("albumFile0002")));
        pages.put("albumFolder002",page(audio("singleFile001"),audio("singleFile001")));
        SourceRepository.Result found=repository(settings,(url,headers,limit,cancelled)->pages.get(requestedFolder(url))).load();
        AlbumGrouping.Plan plan=new AlbumGrouping.Plan();
        for(String id:new String[]{"albumFile0001","albumFile0002"})
            assertEquals("שם מקורי",plan.identify(Song.fromJson(findSong(found,id).toJson())).name);
        for(String id:new String[]{"rootSong00001","singleFile001"})assertFalse(plan.identify(findSong(found,id)).present());
    }

    @Test public void multipleApiRootsDeduplicateFilesAndPreserveAlbumContext() throws Exception {
        AppSettings settings = driveSettings(true,
                new DriveSource("rootFolder0001", "First collection", true),
                new DriveSource("rootFolder0002", "Second collection", true));
        Map<String, String> pages = new HashMap<>();
        pages.put("rootFolder0001", page(audio("sharedFile001"), folder("albumFolder001", "Actual album")));
        pages.put("albumFolder001", page(audio("albumFile0001")));
        pages.put("rootFolder0002", page(audio("sharedFile001"), audio("secondFile001")));
        List<String> requested = new ArrayList<>();
        SourceRepository.Result result = repository(settings, (url, headers, limit, cancelled) -> {
            String id = requestedFolder(url); requested.add(id); return pages.get(id);
        }).load();
        assertEquals(Arrays.asList("rootFolder0001", "albumFolder001", "rootFolder0002"), requested);
        assertEquals(3, result.songs.size());
        Song shared = findSong(result, "sharedFile001"), album = findSong(result, "albumFile0001");
        assertEquals("drive:rootFolder0001", shared.driveSourceId);
        assertEquals("First collection", shared.parentFolderName);
        assertEquals(0, shared.parentFolderDepth);
        assertEquals("First collection", album.driveSourceName);
        assertEquals("albumFolder001", album.parentFolderId);
        assertEquals("Actual album", album.parentFolderName);
        assertEquals(1, album.parentFolderDepth);
        assertEquals("", album.album); // Native tags and destination policy decide the actual album name later.
        JSONObject state = driveStatus(result);
        assertEquals("ok", state.getString("status"));
        assertEquals(3, state.getInt("count"));
        assertEquals(2, state.getJSONArray("folders").getJSONObject(0).getInt("count"));
        assertEquals(2, state.getJSONArray("folders").getJSONObject(1).getInt("count"));
        Song restored = Song.fromJson(album.toJson());
        assertEquals(album.driveSourceId, restored.driveSourceId);
        assertEquals(album.parentFolderName, restored.parentFolderName);
        assertEquals(1, restored.parentFolderDepth);
    }

    @Test public void oneRootFailureDoesNotStopAnotherValidEmptyFolder() throws Exception {
        AppSettings settings = driveSettings(true,
                new DriveSource("rootFolder0001", "Unavailable", true),
                new DriveSource("rootFolder0002", "Empty but valid", true));
        AtomicInteger requests = new AtomicInteger();
        SourceRepository.Result result = repository(settings, (url, headers, limit, cancelled) -> {
            requests.incrementAndGet();
            if (url.startsWith("https://drive.google.com/")) throw new NetClient.HttpFailure(403);
            if (requestedFolder(url).equals("rootFolder0001")) throw new NetClient.HttpFailure(403);
            return page();
        }).load();
        JSONObject state = driveStatus(result);
        assertEquals(3, requests.get());
        assertEquals("partial", state.getString("status"));
        assertEquals(0, state.getInt("count"));
        assertEquals("error", state.getJSONArray("folders").getJSONObject(0).getString("status"));
        assertEquals(0, state.getJSONArray("folders").getJSONObject(0).getLong("lastSuccess"));
        assertEquals("ok", state.getJSONArray("folders").getJSONObject(1).getString("status"));
        assertTrue(state.getJSONArray("folders").getJSONObject(1).getLong("lastSuccess") > 0);
    }

    @Test public void failedNextPageAndChildKeepReceivedSongsAndContinueSiblings() throws Exception {
        AppSettings settings = driveSettings(true, new DriveSource("rootFolder0001", "", true));
        AtomicInteger requests = new AtomicInteger();
        SourceRepository.Result result = repository(settings, (url, headers, limit, cancelled) -> {
            requests.incrementAndGet();
            String id = requestedFolder(url);
            if (id.equals("rootFolder0001")) {
                if (!SourceRepository.queryValue(url, "pageToken").isEmpty()) throw new IOException("test interrupted response");
                return pageWithToken("next-page", audio("firstFile0001"), folder("badChild00001", "Unavailable album"),
                        folder("goodChild0001", "Available album"));
            }
            if (id.equals("badChild00001")) throw new NetClient.HttpFailure(404);
            return page(audio("otherFile0001"));
        }).load();
        assertEquals(4, requests.get());
        assertEquals(2, result.songs.size());
        assertEquals("partial", driveStatus(result).getString("status"));
        assertEquals("Available album", findSong(result, "otherFile0001").parentFolderName);
    }

    @Test public void allFailedRootsNeverPretendToBeSuccessfullyEmpty() throws Exception {
        AppSettings settings = driveSettings(true,
                new DriveSource("rootFolder0001", "", true), new DriveSource("rootFolder0002", "", true));
        SourceRepository.Result result = repository(settings, (url, headers, limit, cancelled) -> "{}").load();
        JSONObject state = driveStatus(result);
        assertEquals("error", state.getString("status"));
        assertEquals(0, state.getLong("lastSuccess"));
        for (int i = 0; i < 2; i++) {
            JSONObject own = state.getJSONArray("folders").getJSONObject(i);
            assertEquals("error", own.getString("status"));
            assertEquals(0, own.getLong("lastSuccess"));
        }
    }

    @Test public void disabledRootsAreNotRequestedAndLegacyFallbackIsNotResurrected() throws Exception {
        AppSettings settings = driveSettings(true, new DriveSource("rootFolder0001", "Disabled", false));
        settings.driveFolderUrl = "legacyFolder001";
        SourceRepository.Result result = repository(settings, (url, headers, limit, cancelled) -> {
            fail("Disabled roots must not issue requests"); return "";
        }).load();
        JSONObject state = driveStatus(result);
        assertEquals("disabled", state.getString("status"));
        assertEquals(0, state.getLong("lastSuccess"));
        assertEquals(1, state.getJSONArray("folders").length());
        assertEquals("drive:rootFolder0001", state.getJSONArray("folders").getJSONObject(0).getString("id"));
        settings.driveEnabled = false;
        assertEquals("disabled", driveStatus(repository(settings, (url, headers, limit, cancelled) -> {
            fail("Global disabled source must not issue requests"); return "";
        }).load()).getString("status"));
    }

    @Test public void legacySingleFolderStillLoadsWithEmptyRootLabel() throws Exception {
        AppSettings settings = driveSettings(true);
        settings.driveFolderUrl = "legacyFolder001";
        SourceRepository.Result result = repository(settings, (url, headers, limit, cancelled) -> {
            assertEquals("legacyFolder001", requestedFolder(url)); return page(audio("legacyFile0001"));
        }).load();
        Song song = result.songs.get(0);
        assertEquals("drive:legacyFolder001", song.driveSourceId);
        assertEquals("", song.driveSourceName);
        assertEquals("", song.parentFolderName);
        assertEquals(0, song.parentFolderDepth);
    }

    @Test public void albumsScanExactlyOneLevelUnlessRecursionIsEnabled() throws Exception {
        for (int mode = 0; mode < 3; mode++) {
            AppSettings settings = driveSettings(true, new DriveSource("rootFolder0001", "", true));
            settings.driveAlbums = mode == 1;
            settings.driveRecursive = mode == 2;
            List<String> visited = new ArrayList<>();
            SourceRepository.Result result = repository(settings, (url, headers, limit, cancelled) -> {
                String id = requestedFolder(url); visited.add(id);
                if (id.equals("rootFolder0001")) return page(audio("rootFile00001"), folder("albumFolder001", "Album one"));
                if (id.equals("albumFolder001")) return page(audio("albumFile0001"), folder("deeperFolder001", "Disc two"));
                return page(audio("deeperFile001"), folder("rootFolder0001", "Cycle back to root"));
            }).load();
            assertEquals(mode==2?3:2, visited.size());
            assertEquals(mode==2?3:2, result.songs.size());
            assertEquals("ok", driveStatus(result).getString("status"));
            if (mode == 2) {
                Song deep = findSong(result, "deeperFile001");
                assertEquals(2, deep.parentFolderDepth);
                assertEquals("Disc two", deep.parentFolderName);
            }
        }
    }

    private static String embeddedRow(String id, String name) {
        return "<div class='flip-entry' id='entry-" + id + "'><a href='https://drive.google.com/file/d/"
                + id + "/view'><div class='flip-entry-title'>" + name + "</div></a>"
                + "<div class='flip-entry-last-modified'>Dec 10, 2025</div></div>";
    }

    @Test public void publicListExtendsPreviewWithoutKeyAndPreservesExactRows() throws Exception {
        AppSettings settings = driveSettings(false, new DriveSource("rootFolder0001", "Music", true));
        JSONArray[] first = new JSONArray[50];
        StringBuilder full = new StringBuilder();
        for (int i = 0; i < first.length; i++) {
            first[i] = publicRow("previewFile" + i, "Song" + i + ".mp3", "audio/mpeg", 1735689600000L, 0);
            full.append(embeddedRow("previewFile" + i, "Song" + i + ".mp3"));
        }
        full.append(embeddedRow("extraFile001", "New.mp3")).append(embeddedRow("extraFile001", "New.mp3"))
                .append(embeddedRow("extraFile002", "Clip.mp4"));
        SourceRepository repo = repository(settings, (url, headers, limit, cancelled) -> {
            assertTrue(headers.isEmpty());
            if (!url.contains("embeddedfolderview")) return publicPage(first);
            assertEquals("rootFolder0001", SourceRepository.queryValue(url, "id"));
            return full.toString();
        });
        SourceRepository.Result result = repo.load();
        assertEquals(51, result.songs.size());
        assertEquals(1735689600000L, findSong(result, "previewFile1").date);
        Song extra = Song.fromJson(findSong(result, "extraFile001").toJson());
        assertEquals("drive-modified-day", extra.dateKind);
        assertEquals("rootFolder0001", extra.parentFolderId);
        long next = Instant.parse("2025-12-11T00:00:00Z").toEpochMilli();
        assertTrue(CoreRules.inDateRange(extra, next, next, false));
        assertFalse(CoreRules.inDateRange(extra, next + 86400000L, next + 86400000L, false));
    }

    @Test public void publicDriveThousandRowsRemainVisibleWithAlbumRoutingOff() throws Exception {
        AppSettings settings=driveSettings(false,new DriveSource("rootFolder0001","Music",true));
        settings.driveAlbums=false;
        JSONArray[] preview=new JSONArray[50];
        StringBuilder html=new StringBuilder();
        for(int i=0;i<1001;i++){
            String id="publicTrack"+i,name="Track"+i+".mp3";
            if(i<50)preview[i]=publicRow(id,name,"audio/mpeg",1735689600000L,0);
            html.append(embeddedRow(id,name));
        }
        AtomicInteger calls=new AtomicInteger();
        SourceRepository.Result result=repository(settings,(url,headers,limit,cancelled)->{
            calls.incrementAndGet();assertTrue(headers.isEmpty());
            return url.contains("embeddedfolderview")?html.toString():publicPage(preview);
        }).load();
        assertEquals(2,calls.get());assertEquals(1001,result.songs.size());
        assertEquals("drive-modified-day",findSong(result,"publicTrack1000").dateKind);
        assertEquals("drive-created",findSong(result,"publicTrack0").dateKind);
    }
    @Test public void failedExtendedListRetainsPreviewAndReportsPartial() throws Exception {
        AppSettings settings = driveSettings(false, new DriveSource("rootFolder0001", "Music", true));
        JSONArray[] first = new JSONArray[50];
        for (int i = 0; i < first.length; i++)
            first[i] = publicRow("previewFile" + i, "Song" + i + ".mp3", "audio/mpeg", 1735689600000L, 0);
        SourceRepository.Result result = repository(settings, (url, headers, limit, cancelled) -> {
            if (url.contains("embeddedfolderview")) throw new IOException("unavailable");
            return publicPage(first);
        }).load();
        assertEquals(50, result.songs.size());
        assertEquals("partial", driveStatus(result).getString("status"));
    }

    @Test public void driveSearchMatchesOnlyActualEventDays() throws Exception {
        long created = Instant.parse("2026-12-10T10:00:00Z").toEpochMilli();
        long changed = Instant.parse("2026-12-12T10:00:00Z").toEpochMilli();
        AppSettings settings = driveSettings(false, new DriveSource("rootFolder0001", "Music", true));
        SourceRepository repo = repository(settings, (url, headers, limit, cancelled) ->
                publicPage(publicRow("publicFile001", "Track.mp3", "audio/mpeg", created, changed)));
        for (String day : Arrays.asList("2026-12-10", "2026-12-11", "2026-12-12")) {
            String key = SongSearch.parseRequest(fixtureObject("mode", "dates", "dateFrom", day, "dateTo", day));
            SourceRepository.Result result = repo.search(key);
            boolean included = !day.equals("2026-12-11");
            assertEquals(day, included ? 1 : 0, result.songs.size());
            if (!included) continue;
            Song saved = Song.fromJson(result.songs.get(0).toJson());
            assertEquals(created, saved.date);
            assertEquals(changed, saved.driveModifiedDate);
            assertTrue(CoreRules.inDateRange(saved, changed, changed, false));
            assertFalse(CoreRules.inDateRange(saved, created + 1, changed - 1, false));
        }
    }

    @Test public void publicFallbackKeepsActualChildNamesAndDriveDatesAcrossRoots() throws Exception {
        AppSettings settings = driveSettings(false,
                new DriveSource("rootFolder0001", "Public collection", true),
                new DriveSource("rootFolder0002", "Unavailable", true),
                new DriveSource("rootFolder0003", "", true));
        List<String> visited = new ArrayList<>();
        SourceRepository.Result result = repository(settings, (url, headers, limit, cancelled) -> {
            assertEquals("drive.google.com", new URL(url).getHost());
            assertTrue(headers.isEmpty());
            String id = requestedFolder(url); visited.add(id);
            if (id.equals("rootFolder0001")) return publicPage(publicRow("albumFolder001", "Actual public album", "application/vnd.google-apps.folder", 0, 0));
            if (id.equals("albumFolder001")) return publicPage(publicRow("publicFile001", "Artist - Track.mp3", "audio/mpeg", 1735689600000L, 1764547200000L),
                    publicRow("deeperFolder001", "Do not enter", "application/vnd.google-apps.folder", 0, 0));
            if (id.equals("rootFolder0002")) return "<html>Sign in</html>";
            return publicPage(publicRow("publicFile002", "Track.flac", "audio/flac", 1735689600000L, 0));
        }).load();
        assertEquals(Arrays.asList("rootFolder0001", "albumFolder001", "rootFolder0002", "rootFolder0003"), visited);
        assertEquals(2, result.songs.size());
        Song first = findSong(result, "publicFile001"), last = findSong(result, "publicFile002");
        assertEquals("Actual public album", first.parentFolderName);
        assertEquals(1, first.parentFolderDepth);
        assertEquals("drive:rootFolder0001", first.driveSourceId);
        assertEquals(1735689600000L, first.date);
        assertEquals("drive-created", first.dateKind);
        assertEquals(1735689600000L, last.date);
        assertEquals("drive-created", last.dateKind);
        JSONArray statuses = driveStatus(result).getJSONArray("folders");
        assertEquals("partial", statuses.getJSONObject(0).getString("status"));
        assertEquals("error", statuses.getJSONObject(1).getString("status"));
        assertEquals("partial", statuses.getJSONObject(2).getString("status"));
    }

    @Test public void publicFallbackDoesNotInventMissingDates() throws Exception {
        AppSettings settings = driveSettings(false, new DriveSource("rootFolder0001", "", true));
        SourceRepository.Result result = repository(settings, (url, headers, limit, cancelled) ->
                publicPage(publicRow("publicFile001", "Track.mp3", "audio/mpeg", 0, 0))).load();
        assertEquals(0, result.songs.get(0).date);
        assertEquals("unknown", result.songs.get(0).dateKind);
        assertEquals("partial", driveStatus(result).getString("status"));
    }

    @Test public void allRootsAreScannedBeyondSixtyFourPages() throws Exception {
        AppSettings settings = driveSettings(true,
                new DriveSource("rootFolder0001", "First", true),
                new DriveSource("rootFolder0002", "Second", true),
                new DriveSource("rootFolder0003", "Third", true));
        AtomicInteger requests = new AtomicInteger();
        Map<String, Integer> perRoot = new HashMap<>();
        SourceRepository.Result result = repository(settings, (url, headers, limit, cancelled) -> {
            requests.incrementAndGet();
            String root = requestedFolder(url);
            int pageIndex = perRoot.merge(root, 1, Integer::sum);
            String token = pageIndex < (root.equals("rootFolder0001") ? 32 : 50) ? "page-" + pageIndex : "";
            return pageWithToken(token, audio(root + "File" + pageIndex));
        }).load();
        assertEquals(132, requests.get());
        assertEquals(132, result.songs.size());
        assertTrue(perRoot.containsKey("rootFolder0003"));
        JSONArray states = driveStatus(result).getJSONArray("folders");
        assertEquals("ok", states.getJSONObject(0).getString("status"));
        assertEquals("ok", states.getJSONObject(1).getString("status"));
        assertEquals("ok", states.getJSONObject(2).getString("status"));
        assertEquals(50, states.getJSONObject(2).getInt("count"));
    }

    @Test public void allSixThousandFilesAcrossRootsAreIncluded() throws Exception {
        AppSettings settings = driveSettings(true,
                new DriveSource("rootFolder0001", "First", true),
                new DriveSource("rootFolder0002", "Second", true));
        AtomicInteger requests = new AtomicInteger();
        SourceRepository.Result result = repository(settings, (url, headers, limit, cancelled) -> {
            requests.incrementAndGet();
            String root = requestedFolder(url);
            String token = SourceRepository.queryValue(url, "pageToken");
            int page = token.isEmpty() ? 0 : Integer.parseInt(token);
            JSONArray rows = new JSONArray();
            for (int i = 0; i < 1000; i++) rows.put(audio(root + "File" + (page * 1000 + i)));
            return pageWithToken(page < 2 ? Integer.toString(page + 1) : "", rows);
        }).load();
        assertEquals(6, requests.get());
        assertEquals(6000, result.songs.size());
        JSONObject state = driveStatus(result);
        assertEquals("ok", state.getString("status"));
        assertEquals(3000, state.getJSONArray("folders").getJSONObject(0).getInt("count"));
        assertEquals(3000, state.getJSONArray("folders").getJSONObject(1).getInt("count"));
        assertEquals("ok", state.getJSONArray("folders").getJSONObject(1).getString("status"));
    }

    @Test public void apiHeadersCarryKeysWithoutLeakingThemToUrlsOrStatus() throws Exception {
        AppSettings settings = driveSettings(true, new DriveSource(
                "https://drive.google.com/drive/folders/rootFolder0001?resourcekey=rootResource001", "Collection", true));
        SourceRepository.Result result = repository(settings, (url, headers, limit, cancelled) -> {
            assertEquals("modifiedTime desc", SourceRepository.queryValue(url, "orderBy"));
            assertFalse(url.contains("fixture-api-key"));
            assertFalse(url.contains("rootResource001"));
            assertFalse(url.contains("childResource001"));
            assertEquals("fixture-api-key", headers.get("X-Goog-Api-Key"));
            if (requestedFolder(url).equals("rootFolder0001")) {
                assertEquals("rootFolder0001/rootResource001", headers.get("X-Goog-Drive-Resource-Keys"));
                return page(folder("albumFolder001", "Album", "childResource001"));
            }
            assertEquals("albumFolder001/childResource001", headers.get("X-Goog-Drive-Resource-Keys"));
            return page(audio("albumFile0001"));
        }).load();
        String status = result.statuses.toString();
        assertFalse(status.contains("fixture-api-key"));
        assertFalse(status.contains("rootResource001"));
        assertFalse(status.contains("childResource001"));
        assertFalse(status.contains("https://"));
    }

    @Test public void apiFailureTriesPublicFolderOnceAndHonoursDenial() throws Exception {
        AppSettings settings = driveSettings(true, new DriveSource("rootFolder0001", "", true));
        AtomicInteger requests = new AtomicInteger();
        SourceRepository.Result result = repository(settings, (url, headers, limit, cancelled) -> {
            requests.incrementAndGet();
            assertEquals(requests.get()==1?"www.googleapis.com":"drive.google.com", new URL(url).getHost());
            throw new NetClient.HttpFailure(403);
        }).load();
        assertEquals(2, requests.get());
        assertEquals("error", driveStatus(result).getString("status"));
    }

    @Test public void cancellationStopsBeforeAnyFollowingRootOrCatalogCommit() {
        AppSettings settings = driveSettings(true,
                new DriveSource("rootFolder0001", "", true), new DriveSource("rootFolder0002", "", true));
        AtomicBoolean cancelled = new AtomicBoolean();
        AtomicInteger requests = new AtomicInteger();
        SourceRepository repository = new SourceRepository(settings, cancelled::get, (url, headers, limit, stop) -> {
            requests.incrementAndGet(); cancelled.set(true); return page(audio("firstFile0001"));
        });
        assertThrows(InterruptedIOException.class, repository::load);
        assertEquals(1, requests.get());
    }

    @Test public void driveContextDoesNotLeakToOtherCatalogProviders() throws Exception {
        AppSettings settings = driveSettings(true, new DriveSource("rootFolder0001", "Collection", true));
        settings.sourceNigun = true;
        SourceRepository.Result result = repository(settings, (url, headers, limit, cancelled) -> {
            if (new URL(url).getHost().equals("nigun.pages.dev")) return "{\"count\":1,\"done\":true,\"html\":\"<article class='song'>"
                    + "<button class='pp' data-pid='fixture' data-title='Artist - Track'></button>"
                    + "<a href='/fixture.mp3'>Download</a></article>\"}";
            return page(audio("firstFile0001"));
        }).load();
        assertEquals(2, result.songs.size());
        Song nigun = result.songs.get(0);
        assertEquals("nigun", nigun.source);
        assertEquals("", nigun.driveSourceId);
        assertEquals("", nigun.parentFolderName);
        assertEquals("drive:rootFolder0001", result.songs.get(1).driveSourceId);
    }

    private static AppSettings driveSettings(boolean api, DriveSource... sources) {
        AppSettings settings = new AppSettings();
        settings.sourceNigun = settings.sourceNews = settings.sourceBot = settings.sourceShmil = false;
        settings.driveEnabled = true;
        settings.useDriveKey = api; settings.driveApiKey = api ? "fixture-api-key" : "";
        settings.driveSources = new ArrayList<>(Arrays.asList(sources));
        return settings;
    }

    private static SourceRepository repository(AppSettings settings, SourceRepository.TextFetcher fetcher) {
        return new SourceRepository(settings, () -> false, fetcher);
    }

    private static String requestedFolder(String url) throws IOException {
        String query = SourceRepository.queryValue(url, "q");
        if (!query.isEmpty()) return query.substring(1, query.indexOf('\'', 1));
        String path = new URL(url).getPath();
        return path.substring(path.lastIndexOf('/') + 1);
    }

    private static JSONObject audio(String id) {
        return fixtureObject("id", id, "name", "Artist - Track.mp3", "mimeType", "audio/mpeg",
                "createdTime", "2020-01-01T00:00:00Z", "modifiedTime", "2026-11-29T10:00:00Z", "size", "1000");
    }

    private static JSONObject folder(String id, String name) { return folder(id, name, ""); }

    private static JSONObject folder(String id, String name, String resourceKey) {
        return fixtureObject("id", id, "name", name, "mimeType", "application/vnd.google-apps.folder", "resourceKey", resourceKey);
    }

    private static String page(JSONObject... files) { return pageWithToken("", files); }

    private static String pageWithToken(String token, JSONObject... files) {
        return pageWithToken(token, new JSONArray(Arrays.asList(files)));
    }

    private static String pageWithToken(String token, JSONArray files) {
        return fixtureObject("files", files, "nextPageToken", token).toString();
    }

    private static JSONObject fixtureObject(Object... fields) {
        try {
            JSONObject value = new JSONObject();
            for (int i = 0; i < fields.length; i += 2) value.put((String)fields[i], fields[i + 1]);
            return value;
        } catch (org.json.JSONException invalidFixture) { throw new AssertionError(invalidFixture); }
    }

    private static JSONArray publicRow(String id, String name, String mime, long created, long modified) {
        JSONArray row = new JSONArray().put(id).put(JSONObject.NULL).put(name).put(mime);
        for (int i = 4; i < 14; i++) row.put(JSONObject.NULL);
        try { return row.put(9, created).put(10, modified).put(13, 1000); }
        catch (org.json.JSONException invalidFixture) { throw new AssertionError(invalidFixture); }
    }

    private static String publicPage(JSONArray... rows) {
        String json = new JSONArray().put(new JSONArray(Arrays.asList(rows))).put(JSONObject.NULL).toString();
        return "<script>window['_DRIVE_ivd'] = '" + json.replace("\\", "\\\\").replace("'", "\\'") + "';</script>";
    }

    private static JSONObject driveStatus(SourceRepository.Result result) throws Exception {
        for (int i = 0; i < result.statuses.length(); i++) {
            JSONObject state = result.statuses.getJSONObject(i);
            if (state.getString("id").equals("drive")) return state;
        }
        throw new AssertionError("Missing Drive status");
    }

    private static Song findSong(SourceRepository.Result result, String driveId) {
        for (Song song : result.songs) if (song.driveId.equals(driveId)) return song;
        throw new AssertionError("Missing fixture file");
    }
}
