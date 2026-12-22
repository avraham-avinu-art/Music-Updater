package com.musicupdater.app;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.Assert.*;

public final class SourceSearchTest {
    @Test public void independentSearchWindowKeepsManualNetworkThroughCopies() throws Exception {
        AppSettings settings=new AppSettings();
        settings.continuousUpdates=true;settings.chargingOnly=true;settings.wifiOnly=true;
        SourceRepository source=repository(settings,(url,headers,limit,cancel)->"");
        String key=SongSearch.parseRequest(object("mode","dates","dateFrom","2026-11-30","dateTo","2026-11-30"));
        AppSettings searched=source.searchSettings(key);
        assertTrue(searched.manualNetwork);assertFalse(searched.continuousUpdates);
        assertEquals("2026-11-30",searched.dateTo);
        assertTrue(settings.continuousUpdates);assertFalse(settings.manualNetwork);
        assertFalse(source.copySettings().manualNetwork);
        settings.manualNetwork=true;
        assertTrue(source.copySettings().manualNetwork);
        assertFalse(settings.toJson().has("manualNetwork"));
    }
    @Test public void configuredOrderControlsRequestsAndStatuses() throws Exception {
        AppSettings settings = new AppSettings(); settings.sourceOrder = Arrays.asList("bot", "shmil", "drive", "news", "nigun");
        List<String> calls = new ArrayList<>();
        SourceRepository.Result result = repository(settings, (url, headers, limit, cancel) -> {
            calls.add(url);
            if (url.contains("shir-bot")) return "[]";
            if (url.equals(MusicShmil.URL)) return "<script>let songsData = [];</script>";
            if (url.contains("newsmusic")) return "<div id='Blog1'></div>";
            return nigun("one", "Artist - Track", "28/11/2026");
        }).load();
        assertTrue(calls.get(0).contains("shir-bot")); assertEquals(MusicShmil.URL, calls.get(1));
        assertTrue(calls.get(2).contains("newsmusic")); assertTrue(calls.get(3).contains("nigun"));
        for (int i = 0; i < 5; i++) assertEquals(settings.sourceOrder.get(i), result.statuses.getJSONObject(i).getString("id"));
    }

    @Test public void recentPassDoesNotChangeTheOriginalHistoricalSettings() throws Exception {
        AppSettings settings = only("news"); settings.dateMode = "range"; settings.dateFrom = "2010-01-01"; settings.dateTo = "2010-01-31";
        settings.includeUndated = true; String before = settings.toJson().toString(); List<String> calls = new ArrayList<>();
        repository(settings, (url, headers, limit, cancel) -> { calls.add(url); return "<div id='Blog1'></div>"; }).loadRecent();
        YearMonth now = YearMonth.from(Instant.now().atZone(ZoneId.of("Asia/Jerusalem")));
        assertTrue(calls.get(0).contains("/" + now.getYear() + "/" + String.format(java.util.Locale.ROOT, "%02d", now.getMonthValue()) + "/"));
        assertEquals(before, settings.toJson().toString());
    }

    @Test public void botSearchExaminesRecordsBeyondTheOrdinaryCatalogCapAndIncludesUnknownDates() throws Exception {
        AppSettings settings = only("bot"); assertFalse(settings.includeUndated);
        JSONArray all = new JSONArray().put(bot("target", "Quiet path", "North artist", ""));
        for (int i = 0; i < 5500; i++) all.put(bot("other" + i, "Unrelated track", "Other artist", ""));
        AtomicInteger calls = new AtomicInteger(); String body = all.toString();
        SourceRepository.Result result = repository(settings, (url, headers, limit, cancel) -> {
            calls.incrementAndGet();
            if(url.endsWith("new_songs.json"))return new JSONArray().put(bot("recent","Recent unrelated track","Other artist","")).toString();
            assertTrue(url.endsWith("all_songs.json"));return body;
        }).search("north quiet");
        assertEquals(2, calls.get()); assertEquals(1, result.songs.size()); assertEquals(0, result.songs.get(0).date);
        assertEquals("s:target", result.songs.get(0).id);
        assertEquals(5502, status(result, "bot").getInt("scanned"));
    }

    @Test public void secondFeedEnrichesFirstMatchingAliasWithoutReplacingIt() throws Exception {
        String recent=new JSONArray().put(object("serial","one","name","Matching song","driveId","sameFixtureFile01")).toString();
        String older=new JSONArray().put(object("serial","two","name","Different description","driveId","sameFixtureFile01",
                "size",8000000,"durationMs",210000)).toString();
        SourceRepository.Result result=repository(only("bot"),(url,headers,limit,cancel)->url.contains("new_songs")?recent:older).search("matching");
        assertEquals(1,result.songs.size()); Song song=result.songs.get(0);
        assertEquals("s:one",song.id);assertEquals(8000000,song.size);assertEquals(210000,song.durationMs);
    }
    @Test public void botAliasesAreMatchedBeforeDriveFileDeduplication() throws Exception {
        JSONArray all = new JSONArray().put(object("serial", "old", "name", "Matching alias", "driveId", "sameFixtureFile01"))
                .put(object("serial", "new", "name", "Different description", "driveId", "sameFixtureFile01"));
        SourceRepository.Result result = repository(only("bot"), (url, headers, limit, cancel) -> all.toString()).search("matching");
        assertEquals(1, result.songs.size()); assertEquals("s:old", result.songs.get(0).id);
    }

    @Test public void dateSearchReadsOnlyOverlappingBotArchiveMonthsAndPreservesSettings() throws Exception {
        AppSettings settings = only("bot"); settings.includeUndated = true; String before = settings.toJson().toString();
        String key = SongSearch.parseRequest(object("mode", "dates", "dateFrom", "2026-11-30", "dateTo", "2026-11-30"));
        AtomicInteger calls = new AtomicInteger();
        SourceRepository.Result result = new SourceRepository(settings, () -> false, (url, headers, limit, cancel) -> {
            calls.incrementAndGet();
            if (url.equals(BotArchive.INDEX_URL)) return BotArchiveTest.index(BotArchiveTest.HESHVAN, BotArchiveTest.KISLEV);
            assertTrue(java.net.URLDecoder.decode(url, java.nio.charset.StandardCharsets.UTF_8).endsWith("/כסלו-תשפז/"));
            return BotArchiveTest.page(BotArchiveTest.KISLEV,
                    BotArchiveTest.row(2, "fixtureDriveId002", "Monthly first", BotArchiveTest.KISLEV)
                            + BotArchiveTest.row(1, "fixtureDriveId001", "Monthly last", BotArchiveTest.KISLEV));
        }, BotArchiveTest.BOUNDS).search(key);
        assertEquals(2, calls.get()); assertEquals(2, result.songs.size());
        assertEquals("s:2", result.songs.get(0).id); assertEquals("s:1", result.songs.get(1).id);
        assertEquals("archive-month", result.songs.get(0).dateKind);
        assertTrue(result.botArchiveSnapshots.isEmpty());
        assertEquals(before, settings.toJson().toString());
    }

    @Test public void newsUsesItsAdvertisedPublicSearchAndKeepsHistoricalMatchingTitles() throws Exception {
        AppSettings settings = only("news"); settings.lookbackDays = 1; List<String> calls = new ArrayList<>();
        SourceRepository.Result result = repository(settings, (url, headers, limit, cancel) -> {
            calls.add(url); assertTrue(url.startsWith("https://newsmusic.blogspot.com/search?"));
            return "<div id='Blog1'>" + news("Artist - Quiet path", "old", "2010-01-05T12:00:00Z")
                    + news("Other - Unrelated", "other", "2026-11-29T12:00:00Z") + "</div>";
        }).search("quiet artist");
        assertEquals(1, calls.size()); assertEquals("quiet artist", SourceRepository.queryValue(calls.get(0), "q"));
        assertEquals(1, result.songs.size()); assertEquals(Instant.parse("2010-01-05T12:00:00Z").toEpochMilli(), result.songs.get(0).date);
    }

    @Test public void nigunSearchFollowsMoreThanSixteenPagesAndStopsAtRepeatedContent() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        SourceRepository.Result result = repository(only("nigun"), (url, headers, limit, cancel) -> {
            int page = calls.incrementAndGet();
            assertTrue(page <= 21);
            int id = Math.min(page, 20);
            return nigunPage("entry" + id, "Quiet track " + id, "01/01/2025", false);
        }).search("quiet");
        assertEquals(21, calls.get());
        assertEquals(20, result.songs.size());
        assertEquals("partial", status(result, "nigun").getString("status"));
    }

    @Test public void nigunNameSearchDoesNotStopAtTheAutomaticDateBoundary() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        SourceRepository.Result result = repository(only("nigun"), (url, headers, limit, cancel) -> {
            int call = calls.incrementAndGet();
            assertEquals("quiet", SourceRepository.queryValue(url, "q"));
            assertEquals(call == 1 ? "0" : "1", SourceRepository.queryValue(url, "offset"));
            return call == 1 ? nigunPage("old", "Unrelated", "01/01/2010", false)
                    : nigun("target", "Artist - Quiet path", "01/01/2009");
        }).search("quiet");
        assertEquals(2, calls.get()); assertEquals(1, result.songs.size()); assertEquals("ok", status(result, "nigun").getString("status"));
    }

    @Test public void driveSearchFiltersBeforeItsResultCapAndRetainsFolderContext() throws Exception {
        AppSettings settings = only("drive"); settings.useDriveKey = true; settings.driveApiKey = "fixture-key";
        settings.driveSources = Arrays.asList(new DriveSource("fixtureFolder01", "Fixture folder", true)); settings.driveAlbums = false;
        AtomicInteger calls = new AtomicInteger();
        SourceRepository.Result result = repository(settings, (url, headers, limit, cancel) -> {
            int page = calls.incrementAndGet(); JSONArray files = new JSONArray();
            if (page <= 5) for (int i = 0; i < 1000; i++) files.put(object("id", "fixture" + page + "file" + i, "name", "Unrelated.mp3", "mimeType", "audio/mpeg"));
            else files.put(object("id", "targetFixtureFile", "name", "Artist - Quiet path.mp3", "mimeType", "audio/mpeg"));
            return object("files", files, "nextPageToken", page <= 5 ? "page" + (page + 1) : "").toString();
        }).search("quiet artist");
        assertEquals(6, calls.get()); assertEquals(1, result.songs.size());
        assertEquals("drive:fixtureFolder01", result.songs.get(0).driveSourceId); assertEquals("Fixture folder", result.songs.get(0).parentFolderName);
    }

    @Test public void searchPreservesSourceIsolationAndCancellation() throws Exception {
        AppSettings settings = only("bot"); settings.sourceNigun = true;
        SourceRepository.Result result = repository(settings, (url, headers, limit, cancel) -> {
            if (url.contains("nigun")) throw new IOException("Fixture unavailable");
            return new JSONArray().put(bot("match", "Quiet", "Artist", "")).toString();
        }).search("quiet");
        assertEquals(1, result.songs.size()); assertEquals("error", status(result, "nigun").getString("status"));
        AtomicBoolean cancelled = new AtomicBoolean();
        SourceRepository repository = new SourceRepository(only("bot"), cancelled::get, (url, headers, limit, cancel) -> {
            cancelled.set(true); return new JSONArray().put(bot("match", "Quiet", "Artist", "")).toString();
        });
        try { repository.search("quiet"); fail("Cancelled search returned success"); }
        catch (InterruptedIOException expected) { /* Expected. */ }
    }

    @Test public void searchPublishesEachPageBeforeOpeningTheNextPageOfTheSameSource() throws Exception {
        List<String> published = new ArrayList<>();
        AtomicInteger calls = new AtomicInteger();
        SourceRepository.Result result = repository(only("nigun"), (url, headers, limit, cancel) -> {
            if (calls.incrementAndGet() == 1)
                return nigunPage("first", "Artist - Quiet path", "20/11/2026", false);
            assertEquals("The first matching file must be published while the same source is still scanning", 1, published.size());
            return nigun("second", "Artist - Quiet road", "19/11/2026");
        }).search("quiet", (added, statuses, activeLabel) -> {
            for (Song song : added) published.add(song.id);
        });
        assertEquals(2, calls.get()); assertEquals(2, published.size()); assertEquals(2, result.songs.size());
    }

    @Test public void searchPublishesFirstSourceBeforeOpeningTheNextAndDoesNotFetchAudioLengths() throws Exception {
        AppSettings settings = only("nigun"); settings.sourceNews = true;
        settings.sourceOrder = Arrays.asList("nigun", "news", "shmil", "bot", "drive");
        List<String> calls = new ArrayList<>(), published = new ArrayList<>();
        SourceRepository.Result result = repository(settings, (url, headers, limit, cancel) -> {
            calls.add(url);
            if (url.contains("newsmusic")) {
                assertEquals("First source must already be visible", 1, published.size());
                return "<div id='Blog1'>" + news("Artist - Quiet", "news", "2026-11-20T12:00:00Z") + "</div>";
            }
            assertTrue(url.contains("nigun")); assertFalse(url.endsWith(".mp3"));
            return nigun("early", "Artist - Quiet", "20/11/2026");
        }).search("quiet", (added, statuses, activeLabel) -> {
            for (Song song : added) published.add(song.id);
        });
        assertEquals(2, calls.size()); assertEquals(2, published.size()); assertEquals(2, result.songs.size());
    }

    private static AppSettings only(String source) {
        AppSettings settings = new AppSettings(); settings.sourceNigun = source.equals("nigun"); settings.sourceNews = source.equals("news");
        settings.sourceBot = source.equals("bot"); settings.sourceShmil = source.equals("shmil"); settings.driveEnabled = source.equals("drive"); return settings;
    }
    private static SourceRepository repository(AppSettings settings, SourceRepository.TextFetcher fetcher) { return new SourceRepository(settings, () -> false, fetcher); }
    private static JSONObject object(Object... fields) {
        try { JSONObject object = new JSONObject(); for (int i = 0; i < fields.length; i += 2) object.put((String)fields[i], fields[i + 1]); return object; }
        catch (org.json.JSONException invalid) { throw new AssertionError(invalid); }
    }
    private static JSONObject bot(String id, String name, String artist, String date) { return object("serial", id, "name", name, "singer", artist, "driveId", "fixturefile" + id, "releaseDate", date); }
    private static String nigun(String id, String title, String date) throws java.io.IOException { return nigunPage(id, title, date, true); }
    private static String nigunPage(String id, String title, String date, boolean done) throws java.io.IOException {
        try {return new JSONObject().put("count", 1).put("done", done).put("html", "<article class='song'><span class='d-greg'>" + date + "</span><button class='pp' data-pid='" + id + "' data-title='" + title + "'></button><a href='https://nigun.pages.dev/audio/" + id + ".mp3'>Audio</a></article>").toString();} catch (org.json.JSONException error) {throw new java.io.IOException(error);} }
    private static String news(String title, String id, String date) { return "<div class='post-outer'><h3 class='post-title'>" + title + "</h3><abbr itemprop='datePublished' title='" + date + "'></abbr><a href='https://archive.org/download/fixture/" + id + ".mp3'>Audio</a></div>"; }
    private static JSONObject status(SourceRepository.Result result, String source) throws Exception { for (int i = 0; i < result.statuses.length(); i++) if (source.equals(result.statuses.getJSONObject(i).optString("id"))) return result.statuses.getJSONObject(i); throw new AssertionError(); }

    @Test public void shirBotResolvesOnePublishedRouteForEachSerial() throws Exception {
        String identity="0123456789abcdef0123456789abcdef",token="abcdef0123456789abcdef0123456789";
        JSONObject raw=new JSONObject().put("serial","7").put("name","שמחה").put("singer","משה כהן");
        JSONObject index=new JSONObject().put("revision","rev1")
                .put("songs",new JSONArray().put(new JSONArray().put("7").put("שמחה").put(0).put(0)))
                .put("artists",new JSONArray().put(new JSONArray().put("משה כהן")));
        Song song=SourceRepository.botSong(SourceRepository.indexedFeed(index,new JSONArray().put(raw)).getJSONObject(0));
        JSONObject part=new JSONObject().put("revision","rev1").put("7",new JSONArray().put(identity).put(token));
        assertEquals("https://media.shir-bot.ze-kal.top/download/"+token+".mp3",SourceRepository.publicEntry(song,part));
        part.put("revision","rev2");
        assertThrows(IOException.class,()->SourceRepository.publicEntry(song,part));
        index.put("revision","rev2");
        assertTrue(SourceRepository.publicEntry(SourceRepository.revalidateBot(song,index),part).endsWith(token+".mp3"));
        index.getJSONArray("songs").getJSONArray(0).put(1,"שיר שונה");
        assertThrows(IOException.class,()->SourceRepository.revalidateBot(song,index));
        song.botIdentity=identity;
        part.put("7",new JSONArray().put(identity).put(JSONObject.NULL).put("publicDriveKey"));
        assertEquals("https://drive.google.com/uc?export=download&id=publicDriveKey",SourceRepository.publicEntry(song,part));
        part.put("7",new JSONArray().put(identity).put("bad").put("publicDriveKey"));
        assertThrows(IOException.class,()->SourceRepository.publicEntry(song,part));
        part.put("7",new JSONArray().put(token).put(identity));
        assertThrows(IOException.class,()->SourceRepository.publicEntry(song,part));
    }
    @Test public void priorBotFactsAreShownButChecksumsNeverFollowAnAddressChange() throws Exception {
        Song prior=new Song(),current=new Song();
        for(Song s:new Song[]{prior,current}){
            s.source="bot";s.id="s:8";s.artist="משה כהן";s.title="שמחה";
        }
        prior.url="https://example.org/old";prior.durationMs=178000;prior.size=2500000;prior.bitrateKbps=112;
        prior.observedMd5="unverified";current.url="https://example.org/new";
        current.restoreBotDetails(prior);
        Song result=Song.fromJson(current.toJson());
        assertEquals(prior.durationMs,result.durationMs);assertEquals(prior.size,result.size);
        assertEquals(112,result.bitrateKbps);assertTrue(result.priorBotDetails);
        assertTrue(result.observedMd5.isEmpty());
        current.durationMs=220000;current.restoreBotDetails(prior);
        assertEquals(220000,current.durationMs);
    }
}
