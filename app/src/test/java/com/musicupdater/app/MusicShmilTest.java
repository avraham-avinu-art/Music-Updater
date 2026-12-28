package com.musicupdater.app;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public final class MusicShmilTest {
    @Test public void pathDetectionIgnoresMisleadingQueryAndKeepsEncodedExtensions() throws Exception {
        assertTrue(SourceRepository.explicitVideo("clip+mix.mp4#song.mp3?x", ""));
        assertTrue(SourceRepository.explicitVideo("clip%2Emp4?download=music.mp3", ""));
        assertEquals("audio/mpeg",SourceRepository.guessMime("mix+.mp3?name=clip.mp4#x",""));
        JSONObject item=new JSONObject().put("id","42").put("title","One_ __Two")
                .put("artist","A__ B").put("created_at","2026-12-18")
                .put("download_url","https://music.newsupdates.click/clip.mp4?name=track.mp3")
                .put("play_url","https://music.newsupdates.click/song%2Emp3");
        Song result=MusicShmil.song(item);
        assertNotNull(result);
        assertEquals("One Two",result.title);
        assertEquals("A B",result.artist);
        assertEquals(item.getString("play_url"),result.url);
    }

    @Test public void initialServerJsonWinsOverTheLaterDemoFallbackAndEscapedDelimiters() throws Exception {
        JSONObject item = record(1109, "Artist - A \"quoted\" title ]; \\ backslash", "2026-11-29 20:09:57");
        String page = html(new JSONArray().put(item)) + "<script>songsData = [{id:1,title:'demo',audio:'audio1.mp3'}];</script>";
        JSONArray parsed = MusicShmil.parseCatalog(page, () -> false);
        assertEquals(1, parsed.length()); assertEquals(item.getString("title"), parsed.getJSONObject(0).getString("title"));
        Song song = MusicShmil.song(parsed.getJSONObject(0));
        assertNotNull(song); assertEquals("shmil:1109", song.id); assertEquals("shmil", song.source);
        assertEquals("https://music.newsupdates.click/audio/1109.mp3", song.url);
        assertEquals("audio/mpeg", song.mime); assertEquals(0, song.size);
        assertEquals("", song.revision);
    }

    @Test public void emptyRealCatalogNeverImportsHardcodedDemoSongs() throws Exception {
        String page = html(new JSONArray())
                + "<script>if (!songsData.length) { songsData = [{id:1,title:'demo',audio:'audio1.mp3'}]; }</script>";
        assertEquals(0, MusicShmil.parseCatalog(page, () -> false).length());
        assertThrows(IOException.class, () -> MusicShmil.parseCatalog(
                "<script>songsData = [{id:1,title:'demo',audio:'audio1.mp3'}];</script>", () -> false));
    }

    @Test public void incompleteAmbiguousAndExecutableCatalogExpressionsFailInsteadOfInventingRows() {
        for (String page : Arrays.asList("<html>Temporarily unavailable</html>",
                "<script>let songsData = null;</script>", "<script>let songsData = [{\"id\":\"1\"}</script>",
                "<script>let songsData = [].concat(otherRows);</script>",
                "<script>let songsData = [{\"unexpected\":true}];</script>",
                "<script>let songsData = [];</script><script>const songsData = [];</script>"))
            assertThrows(IOException.class, () -> MusicShmil.parseCatalog(page, () -> false));
    }

    @Test public void uploadDayPreservesTheSitesCalendarDateWithoutGuessingItsTimezone() throws Exception {
        TimeZone previous = TimeZone.getDefault();
        try {
            for (String zone : Arrays.asList("Asia/Jerusalem", "America/New_York")) {
                TimeZone.setDefault(TimeZone.getTimeZone(zone));
                Song first = MusicShmil.song(record(1, "First", "2026-11-29 00:00:01"));
                Song last = MusicShmil.song(record(2, "Last", "2026-11-29 23:59:59"));
                long start = CoreRules.startOfDay("2026-11-29", ZoneId.of(zone));
                long end = CoreRules.endOfDay("2026-11-29", ZoneId.of(zone));
                assertEquals(start, first.date); assertEquals(end, first.dateEnd);
                assertEquals(first.date, last.date); assertEquals(first.dateEnd, last.dateEnd);
                assertEquals("source-upload", first.dateKind);
                assertTrue(CoreRules.inDateRange(last, start, end, false));
                assertFalse(CoreRules.inDateRange(last, end + 1, end + 86_400_000L, false));
            }
        } finally { TimeZone.setDefault(previous); }
    }

    @Test public void creationDateTakesPrecedenceAndUnknownDatesNeverBecomeToday() throws Exception {
        JSONObject item = record(1, "Track", "2026-11-21 12:34:56").put("update_date", "2026-11-29 23:00:00");
        Song created = MusicShmil.song(item);
        assertEquals(LocalDate.of(2026, 11, 21), java.time.Instant.ofEpochMilli(created.date).atZone(ZoneId.systemDefault()).toLocalDate());
        Song fallback = MusicShmil.song(item.put("created_at", ""));
        assertEquals(LocalDate.of(2026, 11, 29), java.time.Instant.ofEpochMilli(fallback.date).atZone(ZoneId.systemDefault()).toLocalDate());
        for (String invalid : Arrays.asList("2026-02-30 12:00:00", "2026-11-29 25:00:00", "not-a-date")) {
            assertEquals(fallback.date, MusicShmil.song(item.put("created_at",invalid).put("update_date","2026-11-29 23:00:00")).date);
            Song unknown = MusicShmil.song(item.put("update_date", invalid));
            assertEquals(0, unknown.date); assertEquals(0, unknown.dateEnd); assertEquals("unknown", unknown.dateKind);
        }
        Song hebrewOnly = MusicShmil.song(item.put("created_at", "").put("update_date", "תאריך עדכון: י״ז בְּאָב תשפ״ה"));
        assertEquals(0, hebrewOnly.date);
    }

    @Test public void advertisedAudioAllowsPlayFallbackAndDriveButRejectsVideoAndMalformedLinks() throws Exception {
        JSONObject direct = record(1, "Track", "2026-11-29 10:00:00");
        Song fallback = MusicShmil.song(direct.put("download_url", "").put("play_url", "/audio/actual.m4a"));
        assertNotNull(fallback); assertEquals("audio/mp4", fallback.mime);
        JSONObject drive = record(2, "Singer - Track.mp3", "2026-11-29 10:00:00")
                .put("artist", "גודל הקובץ: 8.01 MB").put("download_url", "https://drive.google.com/uc?export=download&id=fixtureAudioFile01&resourcekey=resource");
        Song audio = MusicShmil.song(drive);
        assertNotNull(audio); assertEquals("Singer", audio.artist); assertEquals("fixtureAudioFile01", audio.driveId);
        assertEquals("resource", audio.resourceKey); assertEquals("drive:fixtureAudioFile01", MusicShmil.fileIdentity(audio));
        assertEquals("https://drive.usercontent.google.com/download?id=fixtureAudioFile01&export=download&confirm=t&resourcekey=resource", audio.url);
        assertNull(MusicShmil.song(drive.put("title", "Singer - Video.mp4")));
        assertNull(MusicShmil.song(drive.put("title", "Singer - Book.pdf")));
        assertNull(MusicShmil.song(drive.put("title", "Opaque unknown file")));
        for (String url : Arrays.asList("/audio/broken.mp", "/audio/video.mp4", "/audio/video%2Emp4?filename=.mp3",
                "https://youtu.be/fixtureAudio", "https://www.youtube.com/watch.mp3", "https://localhost/audio.mp3",
                "http://music.newsupdates.click/audio/file.mp3", "javascript:alert(1)", ""))
            assertNull(MusicShmil.song(record(3, "Track", "2026-11-29 10:00:00").put("download_url", url).put("play_url", "")));
    }

    @Test public void sourceUsesOneBoundedHtmlRequestAndDeduplicatesDirectAndDriveAliases() throws Exception {
        JSONArray input = new JSONArray().put(record(1, "First", "2026-11-29 10:00:00"))
                .put(record(2, "Direct alias", "2026-11-29 10:00:00").put("download_url", "/audio/1.mp3#player"))
                .put(record(3, "Drive first.mp3", "2026-11-29 10:00:00").put("download_url", "https://drive.google.com/uc?id=fixtureAudioFile01&export=download"))
                .put(record(4, "Drive alias.mp3", "2026-11-29 10:00:00").put("download_url", "https://drive.google.com/file/d/fixtureAudioFile01/view"));
        AtomicInteger calls = new AtomicInteger();
        SourceRepository.Result result = repository(settings(), (url, headers, limit, cancel) -> {
            assertEquals(MusicShmil.URL, url); assertTrue(headers.isEmpty()); assertEquals(6 * 1024 * 1024, limit);
            calls.incrementAndGet(); return html(input);
        }).load();
        assertEquals(1, calls.get()); assertEquals(2, result.songs.size());
        assertEquals("shmil:1", result.songs.get(0).id); assertEquals("shmil:3", result.songs.get(1).id);
        assertEquals("ok", status(result, "shmil").getString("status")); assertTrue(result.botArchiveSnapshots.isEmpty());
    }

    @Test public void nameSearchMatchesAliasesBeforeFileDedupAndSearchesPastTheResultCap() throws Exception {
        JSONArray input = new JSONArray().put(record(1, "Unrelated alias", "2026-11-29 10:00:00"));
        for (int index = 2; index <= 5501; index++) input.put(record(index, "Unrelated", "2026-11-29 10:00:00"));
        input.put(record(5502, "Quiet path", "2010-01-01 12:00:00").put("artist", "North singer").put("download_url", "/audio/1.mp3"));
        SourceRepository.Result result = repository(settings(), (url, headers, limit, cancel) -> html(input)).search("north quiet");
        assertEquals(1, result.songs.size()); assertEquals("shmil:5502", result.songs.get(0).id);
        assertEquals(5502, status(result, "shmil").getInt("scanned"));
    }

    @Test public void ordinaryAndDateSearchFilterBeforeTheCapAndRespectUnknownDatePolicy() throws Exception {
        JSONArray input = new JSONArray();
        for (int index = 1; index <= 5100; index++) input.put(record(index, "Old", "2010-01-01 12:00:00"));
        input.put(record(5101, "Current", "2026-11-29 12:00:00"));
        input.put(record(5102, "Unknown", "").put("update_date", ""));
        String body = html(input); AppSettings settings = settings(); String before = settings.toJson().toString();
        SourceRepository repository = repository(settings, (url, headers, limit, cancel) -> body);
        SourceRepository.Result ordinary = repository.load();
        assertEquals(1, ordinary.songs.size()); assertEquals("shmil:5101", ordinary.songs.get(0).id);
        String request = SongSearch.parseRequest(new JSONObject().put("mode", "dates").put("dateFrom", "2026-11-29").put("dateTo", "2026-11-29"));
        assertEquals(1, repository.search(request).songs.size()); assertEquals(before, settings.toJson().toString());
        settings.includeUndated = true;
        assertEquals(2, repository.load().songs.size());
        assertEquals(1, repository.search(request).songs.size());
        assertEquals(1, repository.search("unknown").songs.size());
    }

    @Test public void largeCatalogIsCompleteAndDisabledSourceNeverRequestsTheSite() throws Exception {
        JSONArray input = new JSONArray();
        for (int index = 1; index <= 5001; index++) input.put(record(index, "Track", "2026-11-29 10:00:00"));
        SourceRepository.Result capped = repository(settings(), (url, headers, limit, cancel) -> html(input)).load();
        assertEquals(5001, capped.songs.size()); assertEquals("ok", status(capped, "shmil").getString("status"));
        AppSettings disabled = settings(); disabled.sourceShmil = false;
        SourceRepository.Result result = repository(disabled, (url, headers, limit, cancel) -> { throw new AssertionError("Disabled source requested the network"); }).load();
        assertEquals("disabled", status(result, "shmil").getString("status"));
    }

    @Test public void sourceFailureDoesNotEraseOtherProvidersAndCancellationRemainsAnAbort() throws Exception {
        AppSettings settings = settings(); settings.sourceNigun = true; List<String> calls = new ArrayList<>();
        SourceRepository.Result result = repository(settings, (url, headers, limit, cancel) -> {
            calls.add(url);
            return url.equals(MusicShmil.URL) ? "<html>Unavailable</html>"
                    : "{\"count\":1,\"done\":true,\"html\":\"<article class='song'><button class='pp' data-pid='fixture' data-title='Track'></button><a href='/audio/fixture.mp3'>Audio</a></article>\"}";
        }).load();
        assertEquals(2, calls.size()); assertEquals(1, result.songs.size());
        assertEquals("nigun", result.songs.get(0).source); assertEquals("error", status(result, "shmil").getString("status"));
        AtomicBoolean cancelled = new AtomicBoolean();
        SourceRepository cancelledRepository = new SourceRepository(settings(), cancelled::get, (url, headers, limit, cancel) -> {
            cancelled.set(true); return html(new JSONArray().put(record(1, "Track", "2026-11-29 10:00:00")));
        });
        assertThrows(InterruptedIOException.class, cancelledRepository::load);
        assertThrows(InterruptedIOException.class, () -> MusicShmil.parseCatalog(html(new JSONArray()), () -> true));
    }

    private static JSONObject record(int id, String title, String date) {
        try { return new JSONObject().put("id", String.valueOf(id)).put("google_message_id", String.valueOf(id + 10000))
                .put("title", title).put("artist", "").put("genre", "מוזיקה יהודית")
                .put("download_url", MusicShmil.URL + "audio/" + id + ".mp3").put("play_url", "")
                .put("youtube_url", "https://youtu.be/fixtureOnly").put("image_url", "https://newsupdates.click/t/images/fixture.jpg")
                .put("file_size", "גודל הקובץ: 7.16 MB").put("created_at", date).put("update_date", date); }
        catch (org.json.JSONException invalid) { throw new AssertionError(invalid); }
    }
    private static String html(JSONArray items) { return "<!doctype html><html><script>\n// Convert PHP songs array to JavaScript\nlet songsData = " + items + ";\n</script></html>"; }
    private static AppSettings settings() {
        AppSettings settings = new AppSettings();
        settings.sourceNigun = settings.sourceNews = settings.sourceBot = settings.driveEnabled = false; settings.sourceShmil = true;
        settings.dateMode = "range"; settings.dateFrom = "2026-11-29"; settings.dateTo = "2026-11-29";
        return settings;
    }
    private static SourceRepository repository(AppSettings settings, SourceRepository.TextFetcher fetcher) { return new SourceRepository(settings, () -> false, fetcher); }
    private static JSONObject status(SourceRepository.Result result, String id) throws Exception {
        for (int index = 0; index < result.statuses.length(); index++)
            if (id.equals(result.statuses.getJSONObject(index).getString("id"))) return result.statuses.getJSONObject(index);
        throw new AssertionError("Source status missing: " + id);
    }

    @Test public void unchangedArtistPrefixIsNotANewTrack(){
        Song song=new Song();song.source="shmil";song.id="shmil:9";
        song.title="Singer - Song";song.artist="Singer";
        Song catalog=Song.fromJson(song.toJson());
        CatalogRecordPolicy.normalize(catalog);
        assertEquals("Song",catalog.title);
        assertTrue(MusicShmil.alreadySearched(song,catalog.toJson()));
        assertEquals("Singer - Song",song.title);
        song.artist="Changed";
        assertFalse(MusicShmil.alreadySearched(song,catalog.toJson()));
    }
    @Test public void sameCalendarDayMatchesAcrossCatalogAndDeviceZones() throws Exception {
        TimeZone previous=TimeZone.getDefault();
        try{
            TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"));
            Song song=new Song();song.id="shmil:42";song.dateKind="source-upload";
            LocalDate day=LocalDate.of(2026,3,27);
            ZoneId israel=ZoneId.of("Asia/Jerusalem");
            song.date=day.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli();
            song.dateEnd=day.plusDays(1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()-1;
            JSONObject row=new JSONObject().put("id",song.id).put("dateKind",song.dateKind)
                    .put("date",day.atStartOfDay(israel).toInstant().toEpochMilli())
                    .put("dateEnd",day.plusDays(1).atStartOfDay(israel).toInstant().toEpochMilli()-1);
            assertTrue(MusicShmil.alreadySearched(song,row));
            song.date+=86400000L;song.dateEnd+=86400000L;
            assertFalse(MusicShmil.alreadySearched(song,row));
        }finally{TimeZone.setDefault(previous);}
    }
    @Test public void onlyIdenticalPreparedRowsCanSkipNameSearch() throws Exception {
        Song song=new Song();
        song.id="shmil:42";song.title="Title";song.artist="Artist";song.url="https://example.org/a.mp3";
        JSONObject row=new JSONObject().put("id",song.id).put("title",song.title)
                .put("artist",song.artist).put("url",song.url).put("durationMs",1000);
        assertFalse(MusicShmil.alreadySearched(song,null));
        assertTrue(MusicShmil.alreadySearched(song,row));
        for(String field:new String[]{"id","title","artist","url","cover","driveId","date","dateEnd"})
            assertFalse(field,MusicShmil.alreadySearched(song,new JSONObject(row.toString()).put(field,123)));
        song.durationMs=2000;
        assertFalse(MusicShmil.alreadySearched(song,row));
    }
}
