package com.musicupdater.app;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import static org.junit.Assert.*;

/** Real Android ICU calendar checks; no storage grant, network or database is required. */
@RunWith(AndroidJUnit4.class)
public final class CalendarInstrumentedTest {
    private static final ZoneId UTC = ZoneId.of("UTC");
    private Locale originalLocale;
    private TimeZone originalZone;

    @Before public void rememberDefaults() {
        originalLocale = Locale.getDefault();
        originalZone = TimeZone.getDefault();
    }
    @After public void restoreDefaults() {
        Locale.setDefault(originalLocale);
        TimeZone.setDefault(originalZone);
    }
    private static long noon(String date, ZoneId zone) {
        return LocalDate.parse(date).atTime(12, 0).atZone(zone).toInstant().toEpochMilli();
    }
    private static String hebrew(String date) {
        return Storage.monthFolder("hebrew", noon(date, UTC), UTC);
    }

    @Test public void augustAndNovember2026UseTheCorrectHebrewYear() {
        assertEquals("אב תשפ״ו", hebrew("2026-08-01"));
        assertEquals("אלול תשפ״ו", hebrew("2026-08-31"));
        assertEquals("חשוון תשפ״ז", hebrew("2026-11-01"));
        assertEquals("כסלו תשפ״ז", hebrew("2026-11-30"));
    }

    @Test public void yearChangesAtTheLocalDateBoundary() {
        long boundary = LocalDate.of(2026, 9, 12).atStartOfDay(UTC).toInstant().toEpochMilli();
        assertEquals("אלול תשפ״ו", Storage.monthFolder("hebrew", boundary - 1, UTC));
        assertEquals("תשרי תשפ״ז", Storage.monthFolder("hebrew", boundary, UTC));
        assertEquals("תשרי תשפ״ז", Storage.monthFolder("hebrew", boundary + 1, UTC));
    }

    @Test public void leapAndCommonYearMonthNamesKeepTheirMonthIndices() {
        assertEquals("אדר א תשפ״ד", hebrew("2024-02-15"));
        assertEquals("אדר ב תשפ״ד", hebrew("2024-03-15"));
        assertEquals("אדר תשפ״ה", hebrew("2025-03-15"));
        assertTrue(Storage.isHebrewLeapYear(5784));
        assertFalse(Storage.isHebrewLeapYear(5785));
    }

    @Test public void bothCalendarsUseTheExplicitTimezoneAtMonthOrYearBoundaries() {
        ZoneId local = ZoneId.of("Asia/Jerusalem");
        long yearBoundary = Instant.parse("2026-09-11T22:30:00Z").toEpochMilli();
        assertEquals("אלול תשפ״ו", Storage.monthFolder("hebrew", yearBoundary, UTC));
        assertEquals("תשרי תשפ״ז", Storage.monthFolder("hebrew", yearBoundary, local));
        long monthBoundary = Instant.parse("2026-08-31T22:30:00Z").toEpochMilli();
        assertEquals("08-2026", Storage.monthFolder("gregorian", monthBoundary, UTC));
        assertEquals("09-2026", Storage.monthFolder("gregorian", monthBoundary, local));
    }

    @Test public void fixedOffsetZonesDoNotFallBackToUtcInIcu() {
        long instant = Instant.parse("2026-09-11T22:30:00Z").toEpochMilli();
        assertEquals("תשרי תשפ״ז", Storage.monthFolder("hebrew", instant, ZoneOffset.ofHours(3)));
        assertEquals("אלול תשפ״ו", Storage.monthFolder("hebrew", instant, ZoneOffset.ofHours(-7)));
    }

    @Test public void folderLabelsRemainStableAcrossDeviceLocales() throws Exception {
        long date = noon("2026-11-30", UTC);
        for (Locale locale : new Locale[]{Locale.US, Locale.forLanguageTag("he-IL"), Locale.forLanguageTag("ar-EG"), Locale.forLanguageTag("th-TH")}) {
            Locale.setDefault(locale);
            JSONObject examples = Storage.folderExamples(date, UTC);
            assertEquals("כסלו תשפ״ז", examples.getString("hebrew"));
            assertEquals("11-2026", examples.getString("gregorian"));
            assertEquals("", examples.getString("none"));
        }
    }

    @Test public void nativeExamplesMatchTheSavingFormatterAndRefreshAcrossYears() throws Exception {
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Jerusalem"));
        AppSettings settings = new AppSettings();
        Storage storage = new Storage(null, null, settings);
        for (String date : new String[]{"2026-08-01", "2026-09-11", "2026-09-12", "2026-11-30"}) {
            long instant = noon(date, ZoneId.systemDefault());
            JSONObject examples = Storage.folderExamples(instant, ZoneId.systemDefault());
            assertEquals(3, examples.length());
            for (String mode : new String[]{"none", "gregorian", "hebrew"}) {
                settings.folderMode = mode;
                assertEquals(storage.monthFolder(instant), examples.getString(mode));
            }
        }
    }

    @Test public void unknownDatesAndUngroupedFilesKeepTheirExistingBehavior() throws Exception {
        for (long date : new long[]{0, -1}) {
            JSONObject examples = Storage.folderExamples(date, UTC);
            assertEquals("", examples.getString("none"));
            assertEquals("ללא תאריך", examples.getString("hebrew"));
            assertEquals("ללא תאריך", examples.getString("gregorian"));
        }
        assertEquals("", Storage.monthFolder("none", noon("2026-11-30", UTC), UTC));
    }

    private static void assertArchiveBounds(int year, int month, ZoneId zone,
                                            String firstDate, String followingMonthDate) {
        long[] actual = BotArchive.monthBounds(year, month, zone);
        assertArrayEquals(new long[]{
                LocalDate.parse(firstDate).atStartOfDay(zone).toInstant().toEpochMilli(),
                LocalDate.parse(followingMonthDate).atStartOfDay(zone).toInstant().toEpochMilli() - 1
        }, actual);
    }

    private static BotArchive.Month archiveMonth(String label, ZoneId zone) {
        return BotArchive.parseMonth(label, BotArchive.INDEX_URL + "fixture/",
                (year, month) -> BotArchive.monthBounds(year, month, zone));
    }

    @Test public void shirBot5787MonthsUseVerifiedCivilDateIntervals() {
        // Independently verified at hebcal.com/converter, not derived from this resolver.
        assertArchiveBounds(5787, android.icu.util.HebrewCalendar.HESHVAN, UTC, "2026-10-12", "2026-11-11");
        assertArchiveBounds(5787, android.icu.util.HebrewCalendar.KISLEV, UTC, "2026-11-11", "2026-12-11");
        BotArchive.Month kislev = archiveMonth("כסלו תשפז", UTC);
        assertEquals(5787, kislev.hebrewYear);
        assertEquals(android.icu.util.HebrewCalendar.KISLEV, kislev.month);
        assertEquals("5787-03", kislev.id);
        assertEquals("כסלו תשפז", kislev.label);
        assertEquals(30L * 24 * 60 * 60 * 1000, kislev.end - kislev.start + 1);
    }

    @Test public void shirBotLeapAndCommonAdarIntervalsUseRealIcuMonthArithmetic() {
        assertArchiveBounds(5784, android.icu.util.HebrewCalendar.ADAR_1, UTC, "2024-02-10", "2024-03-11");
        assertArchiveBounds(5784, android.icu.util.HebrewCalendar.ADAR, UTC, "2024-03-11", "2024-04-09");
        assertArchiveBounds(5786, android.icu.util.HebrewCalendar.SHEVAT, UTC, "2026-01-19", "2026-02-18");
        assertArchiveBounds(5786, android.icu.util.HebrewCalendar.ADAR, UTC, "2026-02-18", "2026-03-19");
        assertArchiveBounds(5787, android.icu.util.HebrewCalendar.ADAR_1, UTC, "2027-02-08", "2027-03-10");
        assertArchiveBounds(5787, android.icu.util.HebrewCalendar.ADAR, UTC, "2027-03-10", "2027-04-08");
        BotArchive.Month firstAdar = archiveMonth("אדר א׳ תשפ״ז", UTC);
        BotArchive.Month secondAdar = archiveMonth("אדר ב׳ תשפ״ז", UTC);
        assertEquals(firstAdar.end + 1, secondAdar.start);
        assertNotEquals(firstAdar.id, secondAdar.id);
        assertEquals(android.icu.util.HebrewCalendar.ADAR, archiveMonth("אדר תשפו", UTC).month);
    }

    @Test public void shirBotYearAndMonthBoundariesIncludeOnlyTheirOwnEndpoints() {
        assertArchiveBounds(5786, android.icu.util.HebrewCalendar.ELUL, UTC, "2026-08-14", "2026-09-12");
        assertArchiveBounds(5787, android.icu.util.HebrewCalendar.TISHRI, UTC, "2026-09-12", "2026-10-12");
        BotArchive.Month elul = archiveMonth("אלול תשפו", UTC);
        BotArchive.Month tishri = archiveMonth("תשרי תשפז", UTC);
        assertEquals(elul.end + 1, tishri.start);
        assertTrue(elul.overlaps(elul.start, elul.start));
        assertTrue(elul.overlaps(elul.end, elul.end));
        assertFalse(elul.overlaps(elul.start - 1, elul.start - 1));
        assertFalse(elul.overlaps(tishri.start, tishri.start));
        assertFalse(tishri.overlaps(elul.end, elul.end));
        assertTrue(tishri.overlaps(tishri.start, tishri.start));
        assertTrue(elul.overlaps(elul.end, tishri.start));
        assertTrue(tishri.overlaps(elul.end, tishri.start));
    }

    @Test public void shirBotBoundsHonorLocalMidnightDstAndFixedOffsets() {
        ZoneId jerusalem = ZoneId.of("Asia/Jerusalem");
        long[] heshvan = BotArchive.monthBounds(5787, android.icu.util.HebrewCalendar.HESHVAN, jerusalem);
        assertEquals(Instant.parse("2026-10-11T21:00:00Z").toEpochMilli(), heshvan[0]);
        assertEquals(Instant.parse("2026-11-10T22:00:00Z").toEpochMilli() - 1, heshvan[1]);
        assertEquals((30L * 24 + 1) * 60 * 60 * 1000, heshvan[1] - heshvan[0] + 1);
        assertArchiveBounds(5787, android.icu.util.HebrewCalendar.KISLEV, ZoneOffset.ofHours(3), "2026-11-11", "2026-12-11");
        assertArchiveBounds(5787, android.icu.util.HebrewCalendar.KISLEV, ZoneOffset.ofHours(-7), "2026-11-11", "2026-12-11");
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Jerusalem"));
        BotArchive.Month nativeDefault = BotArchive.parseMonth("חשון תשפז", BotArchive.INDEX_URL + "fixture/");
        assertEquals(heshvan[0], nativeDefault.start);
        assertEquals(heshvan[1], nativeDefault.end);
    }

    @Test public void shirBotParsedSongsPreserveMonthPrecisionWithoutAnInventedReleaseDay() throws Exception {
        BotArchive.Month month = archiveMonth("כסלו תשפז", UTC);
        String html = "<h1>שירי כסלו תשפז להורדה חינם</h1><table><tbody class='songs-list'>"
                + "<tr data-song-serial='72713' data-drive-id='fixtureDriveMonthA'>"
                + "<td>אמן - שיר בדיקה</td><td><button data-album-name='כסלו תשפז'>כסלו תשפז</button></td>"
                + "<td><button data-singer-name='אמן'>אמן</button></td><td></td></tr></tbody></table>";
        List<Song> rows = BotArchive.parseSongs(html, month);
        assertEquals(1, rows.size());
        Song song = rows.get(0);
        assertEquals("s:72713", song.id);
        assertEquals("fixtureDriveMonthA", song.driveId);
        assertEquals("archive-month", song.dateKind);
        assertEquals(month.start, song.date);
        assertEquals(month.end, song.dateEnd);
        assertEquals("5787-03", song.archiveMonthId);
        assertEquals("כסלו תשפז", song.archiveMonthLabel);
        assertEquals(0, song.firstSeenAt);
        assertFalse(song.observedNew);
        assertTrue(CoreRules.inDateRange(song, noon("2026-11-25", UTC), noon("2026-11-25", UTC), false));
        assertFalse(CoreRules.inDateRange(song, month.end + 1, month.end + 1, false));
        Song restored = Song.fromJson(song.toJson());
        assertEquals("archive-month", restored.dateKind);
        assertEquals(song.date, restored.date);
        assertEquals(song.dateEnd, restored.dateEnd);
        assertEquals(song.archiveMonthId, restored.archiveMonthId);
        assertEquals(song.archiveMonthLabel, restored.archiveMonthLabel);
    }

    @Test public void shirBotInvalidLeapMonthCannotSilentlyBecomeAnotherMonth() {
        try {
            BotArchive.monthBounds(5786, android.icu.util.HebrewCalendar.ADAR_1, UTC);
            fail("Android ICU must reject Adar I in a common year");
        } catch (IllegalArgumentException expected) { }
        for (String label : new String[]{"אדר א תשפו", "אדר ב תשפו", "אדר תשפז"}) {
            try {
                archiveMonth(label, UTC);
                fail("Ambiguous or nonexistent archive month accepted: " + label);
            } catch (IllegalArgumentException expected) { }
        }
    }
}
