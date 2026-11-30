package com.musicupdater.app;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.net.URL;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

public class SourceRepositoryTest {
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
        assertEquals("drive-modified", before.dateKind);
        assertEquals(Instant.parse("2026-11-29T10:00:00Z").toEpochMilli(), before.date);
        assertEquals(123456, before.size);
        assertTrue(before.url.contains("resourcekey=resourceKey001"));
        Song after = SourceRepository.driveSong(file.put("md5Checksum", "fedcba9876543210fedcba9876543210"));
        assertNotEquals(before.id, after.id);
        assertNotEquals(before.revision, after.revision);
    }

    @Test public void driveUsesCreationOnlyAsFallbackAndHonorsDownloadRestriction() throws Exception {
        JSONObject value = new JSONObject().put("id", "exampleFile001").put("name", "Track.flac")
                .put("mimeType", "audio/flac").put("createdTime", "2026-11-20T00:00:00Z");
        assertEquals("drive-created", SourceRepository.driveSong(value).dateKind);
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
}
