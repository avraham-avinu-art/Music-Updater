package com.musicupdater.app;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import java.util.Arrays;
import java.util.List;
import static org.junit.Assert.*;

public final class SourceAudioOnlyTest {
    @Test public void videoOnlyPostMustNotAdvertiseGeneratedMp3() {
        String html="<article class='song' data-has-mp3='0' data-has-yt='1'>"
                +"<button class='pp' data-pid='clip' data-title='Clip'></button>"
                +"<a href='/generated.mp3'>MP3</a><a href='/movie.mp4'>Video</a></article>";
        assertTrue(SourceRepository.parseNigun(html,"https://nigun.pages.dev/").isEmpty());
        assertEquals(1,SourceRepository.parseNigun(html.replace("mp3='0'","mp3='1'"),"https://nigun.pages.dev/").size());
        assertEquals(1,SourceRepository.parseNigun(html.replace("generated.mp3","track.m4a"),"https://nigun.pages.dev/").size());
        String drive=html.replace("data-pid='clip'","data-pid='clip' data-src='/d/abc'").replace("/generated.mp3","/d/abc/song.mp3");
        assertEquals(1,SourceRepository.parseNigun(drive,"https://nigun.pages.dev/").size());
        assertTrue(SourceRepository.parseNigun(drive.replace("/d/abc/song","/d/abcd/song"),"https://nigun.pages.dev/").isEmpty());
    }
    @Test public void nigunChoosesAudioAndRejectsVideoMimeEncodedNamesAndQueryDisguise() {
        String html = "<article class='song'><button class='pp' data-pid='fixture' data-title='Artist - Track'></button>"
                + "<a href='/clip.mp4'>MP4</a><a href='/clip%2Emp4?filename=.mp3'>Download</a>"
                + "<a type='video/mp4' href='/wrong.mp3'>Download</a><a href='/actual.m4a' type='audio/mp4'>Audio</a></article>";
        List<Song> songs = SourceRepository.parseNigun(html, "https://nigun.pages.dev/");
        assertEquals(1, songs.size()); assertEquals("https://nigun.pages.dev/actual.m4a", songs.get(0).url);
        assertEquals("audio/mp4", songs.get(0).mime);
    }

    @Test public void newsPrefersRecognizedAudioAndNeverIncludesVideoAlternatives() {
        String html = post("<a href='https://archive.org/download/fixture/movie.mp4'>MP4</a>"
                + "<a href='https://drive.google.com/file/d/videoFile001/view'>להורדת קליפ MP4</a>"
                + "<a href='https://archive.org/download/fixture/audio.mp3'>MP3</a>");
        List<Song> songs = SourceRepository.parseNews(html, "https://newsmusic.blogspot.com/");
        assertEquals(1, songs.size()); assertEquals("https://archive.org/download/fixture/audio.mp3", songs.get(0).url);
    }

    @Test public void opaqueDriveLinksHonorTheirExplicitAudioOrVideoLabels() {
        String html = post("<a href='https://drive.google.com/file/d/videoFile001/view'>וידאו</a>"
                + "<a href='https://drive.google.com/file/d/audioFile001/view'>MP3 להורדה</a>"
                + "<a href='https://drive.google.com/file/d/videoFile002/view' download='clip.webm'>Download</a>");
        List<Song> songs = SourceRepository.parseNews(html, "https://newsmusic.blogspot.com/");
        assertEquals(1, songs.size()); assertEquals("audioFile001", songs.get(0).driveId);
    }

    @Test public void newsDoesNotTurnAVideoSourceElementIntoAnAudioDownload() {
        String html = post("<video><source src='https://archive.org/download/fixture/misleading.mp3' type='audio/mpeg'></video>"
                + "<audio><source src='https://archive.org/download/fixture/actual.wav' type='audio/wav'></audio>");
        List<Song> songs = SourceRepository.parseNews(html, "https://newsmusic.blogspot.com/");
        assertEquals(1, songs.size()); assertTrue(songs.get(0).url.endsWith("actual.wav"));
        assertTrue(SourceRepository.parseNews(post("<a href='https://drive.google.com/file/d/videoFile001/view'>MP4</a>"), "https://newsmusic.blogspot.com/").isEmpty());
    }

    @Test public void driveRequiresBothFilenameAndMimeToBeAudioSafe() throws Exception {
        for (String extension : Arrays.asList("mp4", "mkv", "webm", "mov", "avi", "m4v", "ogv"))
            assertNull(SourceRepository.driveSong(file("Clip." + extension, "audio/mp4")));
        assertNull(SourceRepository.driveSong(file("Track.mp3", "VIDEO/MP4; codecs=avc1")));
        Song audio = SourceRepository.driveSong(file("Track.m4a", "audio/mp4"));
        assertNotNull(audio); assertEquals("audio/mp4", audio.mime);
        assertNotNull(SourceRepository.driveSong(file("Track.mp3", "application/octet-stream")));
    }

    @Test public void botRejectsExplicitVideoMetadataButKeepsOpaqueAudioCandidates() throws Exception {
        JSONArray input = new JSONArray().put(bot("first", "Movie.mp4", "audio/mp4"))
                .put(bot("second", "Track.mp3", "video/mp4"))
                .put(bot("third", "Track", ""));
        List<Song> songs = SourceRepository.parseBot(input);
        assertEquals(1, songs.size()); assertEquals("s:third", songs.get(0).id);
    }

    @Test public void publicDriveHtmlAlsoExcludesVideoFilesBeforeSelection() throws Exception {
        AppSettings settings = new AppSettings(); settings.sourceNigun = false; settings.sourceNews = false; settings.sourceBot = false; settings.sourceShmil = false;
        settings.driveEnabled = true; settings.driveSources = Arrays.asList(new DriveSource("fixtureFolder01", "Fixture", true));
        String body = new JSONArray().put(new JSONArray()
                .put(new JSONArray().put("videoFile001").put(JSONObject.NULL).put("Movie.mp4").put("audio/mp4"))
                .put(new JSONArray().put("audioFile001").put(JSONObject.NULL).put("Track.m4a").put("audio/mp4")))
                .put(JSONObject.NULL).toString();
        String html = "<script>window['_DRIVE_ivd'] = '" + body + "';</script>";
        SourceRepository.Result result = new SourceRepository(settings, () -> false, (url, headers, limit, cancelled) -> html).load();
        assertEquals(1, result.songs.size()); assertEquals("audioFile001", result.songs.get(0).driveId);
    }

    private static String post(String links) { return "<div class='post-outer'><h3 class='post-title'>Artist - Track</h3>" + links + "</div>"; }
    private static JSONObject file(String name, String mime) throws Exception { return new JSONObject().put("id", "fixtureFile001").put("name", name).put("mimeType", mime); }
    private static JSONObject bot(String serial, String name, String mime) throws Exception { return new JSONObject().put("serial", serial).put("name", name).put("driveId", "fixtureFile" + serial).put("mimeType", mime); }
}
