package com.musicupdater.app;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.*;

/** Fixtures retain the verified public archive markup; calendar conversion itself runs on Android. */
public final class BotArchiveTest {
    static final String KISLEV = "כסלו תשפז", HESHVAN = "חשון תשפז";
    static final BotArchive.MonthBounds BOUNDS = (year, month) -> {
        if (year != 5787) throw new AssertionError("Unexpected fixture year " + year);
        String start, next;
        switch (month) {
            case 0: start = "2026-09-12"; next = "2026-10-12"; break;
            case 1: start = "2026-10-12"; next = "2026-11-11"; break;
            case 2: start = "2026-11-11"; next = "2026-12-11"; break;
            case 5: start = "2027-02-08"; next = "2027-03-10"; break;
            case 6: start = "2027-03-10"; next = "2027-04-08"; break;
            default: throw new AssertionError("Unexpected fixture month " + month);
        }
        return new long[]{CoreRules.startOfDay(start, ZoneId.systemDefault()), CoreRules.startOfDay(next, ZoneId.systemDefault()) - 1};
    };

    @Test public void monthIdentityIgnoresSpellingAndYearQuotesAndKeepsRealCalendarBounds() {
        BotArchive.Month a = BotArchive.parseMonth("חשון תשפז", "fixture", BOUNDS);
        BotArchive.Month b = BotArchive.parseMonth("חשוון תשפ״ז", "fixture", BOUNDS);
        assertEquals("5787-02", a.id); assertEquals(a.id, b.id);
        assertEquals(5787, a.hebrewYear); assertEquals(1, a.month);
        assertEquals(BOUNDS.resolve(5787, 1)[0], a.start); assertEquals(BOUNDS.resolve(5787, 1)[1], a.end);
        assertEquals("5787-06", BotArchive.parseMonth("אדר א׳ תשפ״ז", "fixture", BOUNDS).id);
        assertEquals("5787-07", BotArchive.parseMonth("אדר ב תשפז", "fixture", BOUNDS).id);
    }

    @Test public void invalidAmbiguousAndNonCanonicalMonthYearsCannotBecomeDates() {
        for (String label : Arrays.asList("אדר תשפז", "אדר א תשפו", "אדר ב תשפו", "תשפז", "כסלו 2026", "כסלו זתשפ", "חודש חדש תשפז"))
            assertThrows(label, IllegalArgumentException.class, () -> BotArchive.parseMonth(label, "fixture", BOUNDS));
        assertThrows(IllegalArgumentException.class, () -> BotArchive.parseMonth(KISLEV, "fixture", (year, month) -> new long[]{0, 1}));
    }

    @Test public void indexReadsAdvertisedMonthLinksOnlyAndOrdersThemByCalendar() throws Exception {
        String html = "<a href='https://other.example/archive/כסלו-תשפז/'>Unrelated</a>" + index(HESHVAN, KISLEV, KISLEV);
        List<BotArchive.Month> months = BotArchive.parseIndex(html, BOUNDS);
        assertEquals(2, months.size()); assertEquals("5787-03", months.get(0).id); assertEquals("5787-02", months.get(1).id);
        assertEquals("https://shir-bot.ze-kal.top/archive/כסלו-תשפז/", decoded(months.get(0).url));
        assertFalse(months.get(0).url.contains("כסלו"));
        assertTrue(months.get(0).overlaps(months.get(0).start, months.get(0).start));
        assertTrue(months.get(0).overlaps(months.get(0).end, months.get(0).end));
        assertFalse(months.get(0).overlaps(months.get(0).end + 1, months.get(0).end + 100));
    }

    @Test public void currentArchiveCardCountsAndExplicitMonthlyCellsAreSupported() throws Exception {
        String index="<section class='archive-year-group'><h2>תשפז</h2><ul class='card-grid'><li>"
                +"<a class='link-card' href='/archive/כסלו-תשפז/'><span class='link-card-title'>כסלו תשפז</span><span class='link-card-meta'>2 שירים</span><i></i></a></li></ul></section>";
        BotArchive.Month month=BotArchive.parseIndex(index,BOUNDS).get(0);
        assertEquals(KISLEV,month.label);assertEquals(2,month.advertisedRows);
        String first="<tr data-song-serial='1' data-drive-id='fixtureDriveId001'><td class='song-name'><a href='/song/1/'>Track</a></td>"
                +"<td class='song-artist'><a href='/artists/fixture/'>Artist</a></td>"
                +"<td class='song-album'><a href='/archive/כסלו-תשפז/'>כסלו תשפז</a></td><td class='song-actions'></td></tr>";
        String second=first.replace("data-song-serial='1'","data-song-serial='2'").replace("fixtureDriveId001","fixtureDriveId002");
        List<Song> songs=BotArchive.parseSongs(page(KISLEV,first+second),month);
        assertEquals(2,songs.size());assertEquals("Artist",songs.get(0).artist);
        assertEquals("archive-month",songs.get(0).dateKind);
        assertThrows(IOException.class,()->BotArchive.parseSongs(page(KISLEV,first),month));
        assertThrows(IOException.class,()->BotArchive.parseSongs(page(KISLEV,first+second.replace("href='/archive/כסלו-תשפז/'","href='/archive/חשון-תשפז/'")),month));
        assertThrows(IOException.class,()->BotArchive.parseIndex(index.replace("link-card-title'>כסלו תשפז","link-card-title'>חשון תשפז"),BOUNDS));
    }

    @Test public void brokenOrUntrustedIndexNeverGuessesAnotherArchiveUrl() {
        for (String html : Arrays.asList("<html>Unavailable</html>", "[]",
                index(KISLEV).replace("<h2>תשפז</h2>", "<h2>תשפו</h2>"),
                index(KISLEV).replace("href='/archive/", "href='https://other.example/archive/"),
                index(KISLEV).replace("href='/archive/כסלו-תשפז/", "href='/archive/חשון-תשפז/"),
                index(KISLEV).replace("href='/archive/", "href='http://shir-bot.ze-kal.top/archive/")))
            assertThrows(IOException.class, () -> BotArchive.parseIndex(html, BOUNDS));
    }

    @Test public void monthlyRowsPreserveSourceIdentityAndMonthPrecisionAndIgnoreAdsAndRepeatedDriveFiles() throws Exception {
        BotArchive.Month month = BotArchive.parseMonth(KISLEV, "fixture", BOUNDS);
        String html = page(KISLEV, row(72713, "fixtureDriveId001", "Artist &amp; Band - Track", KISLEV)
                + "<tr class='inline-ad-row'><td colspan='4'>Advertisement</td></tr>"
                + row(72712, "fixtureDriveId001", "Other spelling", KISLEV)
                + row(72711, "fixtureDriveId002", "Video.mp4", KISLEV));
        List<Song> songs = BotArchive.parseSongs(html, month);
        assertEquals(1, songs.size()); Song song = songs.get(0);
        assertEquals("s:72713", song.id); assertEquals("fixtureDriveId001", song.driveId);
        assertEquals("Artist & Band - Track", song.title); assertEquals("Fixture artist", song.artist);
        assertEquals("", song.album); assertEquals(KISLEV, song.archiveMonthLabel); assertEquals(month.id, song.archiveMonthId);
        assertEquals(month.start, song.date); assertEquals(month.end, song.dateEnd); assertEquals("archive-month", song.dateKind);
        assertEquals(0, song.firstSeenAt); assertFalse(song.observedNew);
        assertTrue(song.url.contains("id=fixtureDriveId001"));
    }

    @Test public void incompleteEmptyWrongMonthOrPaginatedTablesNeverProduceCompleteRecords() {
        BotArchive.Month month = BotArchive.parseMonth(KISLEV, "fixture", BOUNDS);
        String valid = page(KISLEV, row(1, "fixtureDriveId001", "Track", KISLEV));
        for (String html : Arrays.asList(page(KISLEV, ""), valid.replace("data-drive-id='fixtureDriveId001'", ""),
                valid.replace("data-song-serial='1'", "data-song-serial='bad'"),
                valid.replace("data-album-name='כסלו תשפז'", "data-album-name='חשון תשפז'"),
                valid.replace("שירי כסלו תשפז", "שירי חשון תשפז"),
                valid + "<a rel='next' href='/page/2'>Next</a>", valid.replace("songs-list", "unknown-table")))
            assertThrows(IOException.class, () -> BotArchive.parseSongs(html, month));
    }

    @Test public void snapshotsDefensivelyCopyUniqueStableDriveIdentities() {
        List<String> values = new ArrayList<>(Arrays.asList("fixtureDriveId001", "fixtureDriveId001"));
        BotArchive.Snapshot snapshot = new BotArchive.Snapshot(BotArchive.parseMonth(KISLEV, "fixture", BOUNDS), values, 100);
        values.add("fixtureDriveId002");
        assertEquals(Collections.singletonList("fixtureDriveId001"), snapshot.driveIds); assertEquals(100, snapshot.observedAt);
        assertThrows(UnsupportedOperationException.class, () -> snapshot.driveIds.add("other"));
    }

    @Test public void ordinaryUpdateReadsOnlyIntersectingMonthsEvenWhenUnknownDatesAreAllowed() throws Exception {
        for (boolean includeUnknown : new boolean[]{false, true}) {
            AppSettings settings = settings("2026-11-30", "2026-11-30"); settings.includeUndated = includeUnknown;
            List<String> requested = new ArrayList<>();
            SourceRepository repository = repository(settings, (url, headers, limit, cancel) -> {
                requested.add(decoded(url));
                if (url.equals(BotArchive.INDEX_URL)) return index(HESHVAN, KISLEV);
                assertTrue(decoded(url).endsWith("/כסלו-תשפז/"));
                return page(KISLEV, row(1, "fixtureDriveId001", "Pending first", KISLEV) + row(2, "fixtureDriveId002", "Pending second", KISLEV));
            });
            SourceRepository.Result first = repository.load(), second = repository.load();
            assertEquals(4, requested.size()); assertEquals(2, first.songs.size()); assertEquals(2, second.songs.size());
            assertEquals(1, first.botArchiveSnapshots.size()); assertEquals(1, second.botArchiveSnapshots.size());
            assertEquals(Arrays.asList("fixtureDriveId001", "fixtureDriveId002"), second.botArchiveSnapshots.get(0).driveIds);
            assertTrue(second.botArchiveSnapshots.get(0).observedAt > 0);
            assertEquals("ok", status(second).getString("status"));
            assertEquals("archive-month", second.songs.get(0).dateKind);
            assertTrue(second.songs.get(0).date < settings.earliestDate());
            assertTrue(CoreRules.inDateRange(second.songs.get(0), settings.earliestDate(), settings.latestDate(), false));
        }
    }

    @Test public void successfulMonthSurvivesAnotherMonthFailureWithoutSavingTheFailedSnapshot() throws Exception {
        List<String> requested = new ArrayList<>();
        SourceRepository.Result result = repository(settings("2026-11-01", "2026-11-30"), (url, headers, limit, cancel) -> {
            requested.add(decoded(url));
            if (url.equals(BotArchive.INDEX_URL)) return index(HESHVAN, KISLEV);
            if (decoded(url).endsWith("/חשון-תשפז/")) throw new IOException("Fixture outage");
            return page(KISLEV, row(1, "fixtureDriveId001", "Still pending", KISLEV));
        }).load();
        assertEquals(3, requested.size()); assertEquals(1, result.songs.size()); assertEquals(1, result.botArchiveSnapshots.size());
        assertEquals("5787-03", result.botArchiveSnapshots.get(0).month.id);
        assertEquals("partial", status(result).getString("status")); assertTrue(status(result).getLong("lastSuccess") > 0);
    }

    @Test public void unknownArchiveOrFailedMonthNeverFallsBackToTheUndatedCatalog() throws Exception {
        for (boolean brokenIndex : new boolean[]{false, true}) {
            List<String> requested = new ArrayList<>(); AppSettings settings = settings("2026-11-30", "2026-11-30"); settings.includeUndated = true;
            SourceRepository.Result result = repository(settings, (url, headers, limit, cancel) -> {
                requested.add(url); assertFalse(url.endsWith("all_songs.json")); assertFalse(url.endsWith("new_songs.json"));
                return url.equals(BotArchive.INDEX_URL) && !brokenIndex ? index(KISLEV) : "<html>Unavailable</html>";
            }).load();
            assertEquals(brokenIndex ? 1 : 2, requested.size()); assertTrue(result.songs.isEmpty()); assertTrue(result.botArchiveSnapshots.isEmpty());
            assertEquals("error", status(result).getString("status")); assertEquals(0, status(result).getLong("lastSuccess"));
        }
    }

    @Test public void historicalRangeWithoutAnAdvertisedMonthDoesNotDownloadTheWholeCatalog() throws Exception {
        List<String> requested = new ArrayList<>();
        SourceRepository.Result result = repository(settings("2010-01-01", "2010-01-31"), (url, headers, limit, cancel) -> {
            requested.add(url); assertEquals(BotArchive.INDEX_URL, url); return index(KISLEV);
        }).load();
        assertEquals(1, requested.size()); assertTrue(result.songs.isEmpty()); assertTrue(result.botArchiveSnapshots.isEmpty());
        assertTrue(status(result).getString("message").contains("אין חודשים"));
    }

    @Test public void nameSearchReadsBothComplementaryFeedsAndKeepsMonthPrecision() throws Exception {
        String oldBody=new JSONArray().put(new JSONObject().put("serial","5").put("driveId","fixtureDriveId005").put("name","Historical target")).toString();
        String newBody=new JSONArray().put(new JSONObject().put("serial","72785").put("driveId","fixtureDriveId785").put("name","Recent target").put("album",KISLEV)).toString();
        List<String> requested=new ArrayList<>();
        SourceRepository.Result result=repository(settings("2026-11-30","2026-11-30"),(url,headers,limit,cancel)->{
            requested.add(url);
            if(url.endsWith("new_songs.json"))return newBody;
            assertTrue(url.endsWith("all_songs.json"));return oldBody;
        }).search("target");
        assertEquals(2,requested.size());assertEquals(2,result.songs.size());
        Song recent=result.songs.get(0),old=result.songs.get(1);
        assertEquals("s:72785",recent.id);assertEquals("archive-month",recent.dateKind);
        assertEquals("5787-03",recent.archiveMonthId);assertEquals("",recent.album);
        assertEquals("s:5",old.id);assertEquals(0,old.date);
        assertTrue(result.botArchiveSnapshots.isEmpty());
    }

    @Test public void tevetSongLinksAreBoundToNumericShirBotSerials() {
        for(String serial:new String[]{"72803","72804","72805"})
            assertEquals("https://shir-bot.ze-kal.top/song/"+serial+"/",SourceRepository.botPage("s:"+serial));
        assertEquals("",SourceRepository.botPage("s:72805/../"));
        assertEquals("",SourceRepository.botPage("shmil:72805"));
    }

    @Test public void downloadUsesTheSitePublicEntryPointWithoutChangingStoredIdentity() {
        Song song=new Song();song.source="bot";song.driveId="fixtureDriveId005";song.resourceKey="0-fixture";
        song.url=SourceRepository.driveDownloadUrl(song.driveId,song.resourceKey);
        String original=song.url;
        assertEquals("https://drive.google.com/uc?export=download&id=fixtureDriveId005&resourcekey=0-fixture",SourceRepository.transferAddress(song));
        assertEquals("https://drive.google.com/file/d/fixtureDriveId005/view?resourcekey=0-fixture",
                SourceRepository.driveViewer(SourceRepository.transferAddress(song)));
        assertEquals("",SourceRepository.driveViewer("https://example.org/uc?id=fixtureDriveId005"));
        assertEquals("",SourceRepository.driveViewer(original+"%26bad"));
        assertEquals(original,song.url);
        song.source="shmil";assertEquals(original,SourceRepository.transferAddress(song));
        song.source="bot";song.driveId="fixtureDriveId999";
        assertThrows(IllegalArgumentException.class,()->SourceRepository.transferAddress(song));
    }

    @Test public void cancellationAfterFetchingAMonthCannotPublishItsSnapshot() {
        AtomicBoolean cancelled = new AtomicBoolean();
        SourceRepository repository = new SourceRepository(settings("2026-11-30", "2026-11-30"), cancelled::get, (url, headers, limit, cancel) -> {
            if (url.equals(BotArchive.INDEX_URL)) return index(KISLEV);
            cancelled.set(true); return page(KISLEV, row(1, "fixtureDriveId001", "Track", KISLEV));
        }, BOUNDS);
        assertThrows(InterruptedIOException.class, repository::load);
    }

    @Test public void largeMonthIsFullyScannedBeforeAdvancingSnapshot() throws Exception {
        StringBuilder rows = new StringBuilder();
        for (int i = 0; i < 5001; i++) rows.append(row(i + 1, "fixtureDriveId" + i, "Track " + i, KISLEV));
        String body = page(KISLEV, rows.toString());
        SourceRepository.Result result = repository(settings("2026-11-30", "2026-11-30"), (url, headers, limit, cancel) ->
                url.equals(BotArchive.INDEX_URL) ? index(KISLEV) : body).load();
        assertEquals(5001, result.songs.size()); assertEquals(1, result.botArchiveSnapshots.size());
        assertEquals("ok", status(result).getString("status"));
    }

    static String index(String... months) {
        StringBuilder links = new StringBuilder();
        for (String label : months) links.append("<li><a href='/archive/").append(label.replace(' ', '-')).append("/'>").append(label).append("</a></li>");
        return "<div class='archive-year-group'><h2>תשפז</h2><ul>" + links + "</ul></div>";
    }
    static String page(String label, String rows) { return "<h1>שירי " + label + " להורדה חינם</h1><table><tbody class='songs-list'>" + rows + "</tbody></table>"; }
    static String row(int serial, String driveId, String title, String month) {
        return "<tr data-song-serial='" + serial + "' data-drive-id='" + driveId + "'><td>" + title + "</td><td><button data-album-name='" + month + "'>" + month
                + "</button></td><td><button data-singer-name='Fixture artist'>Fixture artist</button></td><td class='actions-cell'><button class='download-button' data-song-serial='"
                + serial + "' data-drive-id='" + driveId + "'>Download</button></td></tr>";
    }
    private static AppSettings settings(String from, String to) {
        AppSettings settings = new AppSettings(); settings.sourceNigun = false; settings.sourceNews = false; settings.sourceBot = true; settings.sourceShmil = false; settings.driveEnabled = false;
        settings.dateMode = "range"; settings.dateFrom = from; settings.dateTo = to; return settings;
    }
    private static SourceRepository repository(AppSettings settings, SourceRepository.TextFetcher fetcher) { return new SourceRepository(settings, () -> false, fetcher, BOUNDS); }
    private static String decoded(String url) { return URLDecoder.decode(url, StandardCharsets.UTF_8); }
    private static JSONObject status(SourceRepository.Result result) throws Exception {
        for (int i = 0; i < result.statuses.length(); i++) if ("bot".equals(result.statuses.getJSONObject(i).optString("id"))) return result.statuses.getJSONObject(i);
        throw new AssertionError("Missing bot status");
    }
}
