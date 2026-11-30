package com.musicupdater.app;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import org.json.JSONObject;
import org.json.JSONArray;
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

    @Test public void datePickerKnownDatesRoundTripAcrossLocalesAndTimezones() throws Exception {
        Object[][] fixtures = {
                {"2026-11-30", 5787, 2, 20}, {"2026-09-12", 5787, 0, 1},
                {"2024-02-10", 5784, 5, 1}, {"2024-03-11", 5784, 6, 1}, {"2026-02-18", 5786, 6, 1}
        };
        for (Locale locale : new Locale[]{Locale.US, Locale.forLanguageTag("ar-EG")}) {
            Locale.setDefault(locale);
            for (ZoneId zone : new ZoneId[]{UTC, ZoneId.of("Asia/Jerusalem"), ZoneOffset.ofHours(14), ZoneOffset.ofHours(-12)}) {
                for (Object[] fixture : fixtures) {
                    String iso = (String) fixture[0]; int year = (int) fixture[1], month = (int) fixture[2], day = (int) fixture[3];
                    JSONObject info = NativeCalendar.calendarDate(iso, zone);
                    assertTrue(info.toString(), info.getBoolean("ok")); assertEquals(iso, info.getString("iso"));
                    assertEquals(year, info.getInt("year")); assertEquals(month, info.getInt("month")); assertEquals(day, info.getInt("day"));
                    JSONObject resolved = NativeCalendar.resolveHebrewDate(year, month, day, zone);
                    assertTrue(resolved.toString(), resolved.getBoolean("ok")); assertEquals(iso, resolved.getString("iso"));
                }
            }
        }
        JSONObject current = NativeCalendar.calendarDate("2026-11-30", UTC);
        assertEquals("כסלו", current.getString("monthLabel")); assertEquals("תשפ״ז", current.getString("yearLabel"));
        assertEquals("כ׳ כסלו תשפ״ז", current.getString("label"));
    }

    @Test public void datePickerMonthOptionsKeepIcuIndicesAndRejectMissingAdar() throws Exception {
        JSONObject leap = NativeCalendar.resolveHebrewDate(5787, 5, 1, UTC);
        assertTrue(leap.getBoolean("ok")); assertEquals(13, leap.getJSONArray("months").length());
        assertEquals("אדר א", monthOption(leap, 5).getString("label"));
        assertEquals("אדר ב", monthOption(leap, 6).getString("label"));
        assertEquals(30, monthOption(leap, 5).getInt("days")); assertEquals(29, monthOption(leap, 6).getInt("days"));
        JSONObject common = NativeCalendar.resolveHebrewDate(5786, 6, 1, UTC);
        assertTrue(common.getBoolean("ok")); assertEquals(12, common.getJSONArray("months").length());
        assertNull(monthOption(common, 5)); assertEquals("אדר", monthOption(common, 6).getString("label"));
        assertEquals(7, common.getJSONArray("months").getJSONObject(6).getInt("value"));
        JSONObject missing = NativeCalendar.resolveHebrewDate(5786, 5, 1, UTC);
        assertFalse(missing.getBoolean("ok")); assertFalse(missing.has("iso"));
        assertEquals(12, missing.getJSONArray("months").length()); assertNull(monthOption(missing, 5));
    }

    @Test public void datePickerVariableMonthLengthsRejectOverflowInsteadOfRollingForward() throws Exception {
        // Hebcal's independent converter: Kislev5784 starts2023-11-14 and Tevet starts2023-12-13.
        JSONObject shortMonth = NativeCalendar.resolveHebrewDate(5784, 2, 29, UTC);
        assertTrue(shortMonth.getBoolean("ok")); assertEquals("2023-12-12", shortMonth.getString("iso"));
        assertEquals(29, shortMonth.getInt("monthLength"));
        JSONObject invalid = NativeCalendar.resolveHebrewDate(5784, 2, 30, UTC);
        assertFalse(invalid.getBoolean("ok")); assertFalse(invalid.has("iso"));
        assertEquals(29, invalid.getInt("monthLength")); assertFalse(invalid.getString("error").isEmpty());
        JSONObject longMonth = NativeCalendar.resolveHebrewDate(5787, 1, 30, UTC);
        assertTrue(longMonth.getBoolean("ok")); assertEquals("2026-11-10", longMonth.getString("iso"));
        assertEquals(30, longMonth.getInt("monthLength"));
        for (int day : new int[]{0, 31, Integer.MAX_VALUE})
            assertFalse(NativeCalendar.resolveHebrewDate(5787, 1, day, UTC).getBoolean("ok"));
    }

    @Test public void datePickerRejectsInvalidIsoAndOutOfBoundsYearsWhileSupportingBothLimits() throws Exception {
        for (String invalid : new String[]{null, "", "2026-02-30", "2026-1-01", "2026-11-30T00:00:00Z", "1600-01-01", "2500-01-01"}) {
            JSONObject result = NativeCalendar.calendarDate(invalid, UTC);
            assertFalse(result.toString(), result.getBoolean("ok")); assertFalse(result.has("iso"));
        }
        for (int year : new int[]{0, NativeCalendar.MIN_YEAR - 1, NativeCalendar.MAX_YEAR + 1, Integer.MAX_VALUE})
            assertFalse(NativeCalendar.resolveHebrewDate(year, 0, 1, UTC).getBoolean("ok"));
        for (int month : new int[]{-1, 13, Integer.MAX_VALUE})
            assertFalse(NativeCalendar.resolveHebrewDate(5787, month, 1, UTC).getBoolean("ok"));
        for (int year : new int[]{NativeCalendar.MIN_YEAR, NativeCalendar.MAX_YEAR}) {
            JSONObject first = NativeCalendar.resolveHebrewDate(year, 0, 1, UTC);
            JSONObject last = NativeCalendar.resolveHebrewDate(year, 12, 29, UTC);
            assertTrue(first.toString(), first.getBoolean("ok")); assertTrue(last.toString(), last.getBoolean("ok"));
            assertEquals(year, NativeCalendar.calendarDate(first.getString("iso"), UTC).getInt("year"));
            assertEquals(year, NativeCalendar.calendarDate(last.getString("iso"), UTC).getInt("year"));
        }
    }

    @Test public void newSearchDefaultsUseTheCurrentHebrewMonthAndLocalTodayAtMidnight() throws Exception {
        long now = Instant.parse("2026-11-10T22:30:00Z").toEpochMilli();
        JSONObject local = NativeCalendar.defaults(now, ZoneId.of("Asia/Jerusalem"));
        assertTrue(local.toString(), local.getBoolean("ok")); assertEquals("hebrew", local.getString("defaultCalendar"));
        assertEquals("2026-11-11", local.getString("today")); assertEquals("2026-11-11", local.getString("hebrewMonthStart"));
        assertEquals(1, local.getJSONObject("todayInfo").getInt("day")); assertEquals(2, local.getJSONObject("todayInfo").getInt("month"));
        JSONObject utc = NativeCalendar.defaults(now, UTC);
        assertEquals("2026-11-10", utc.getString("today")); assertEquals("2026-10-12", utc.getString("hebrewMonthStart"));
        assertEquals(30, utc.getJSONObject("todayInfo").getInt("day"));
        JSONObject normal = NativeCalendar.defaults(noon("2026-11-30", UTC), UTC);
        assertEquals("2026-11-30", normal.getString("today")); assertEquals("2026-11-11", normal.getString("hebrewMonthStart"));
        JSONObject year = NativeCalendar.defaults(Instant.parse("2026-09-11T22:30:00Z").toEpochMilli(), ZoneId.of("Asia/Jerusalem"));
        assertEquals("2026-09-12", year.getString("hebrewMonthStart")); assertEquals(5787, year.getJSONObject("todayInfo").getInt("year"));
    }

    @Test public void datePickerMonthAndYearRolloversKeepTheAdjacentCanonicalDates() throws Exception {
        Object[][] adjacent = {
                {5786, 12, 29, "2026-09-11", 5787, 0, 1, "2026-09-12"},
                {5784, 5, 30, "2024-03-10", 5784, 6, 1, "2024-03-11"},
                {5786, 4, 30, "2026-02-17", 5786, 6, 1, "2026-02-18"}
        };
        for (Object[] fixture : adjacent) {
            JSONObject before = NativeCalendar.resolveHebrewDate((int)fixture[0], (int)fixture[1], (int)fixture[2], UTC);
            JSONObject after = NativeCalendar.resolveHebrewDate((int)fixture[4], (int)fixture[5], (int)fixture[6], UTC);
            assertEquals(fixture[3], before.getString("iso")); assertEquals(fixture[7], after.getString("iso"));
            assertEquals(LocalDate.parse(before.getString("iso")).plusDays(1).toString(), after.getString("iso"));
        }
    }

    private static JSONObject monthOption(JSONObject date, int month) throws Exception {
        JSONArray options = date.getJSONArray("months");
        for (int index = 0; index < options.length(); index++)
            if (options.getJSONObject(index).getInt("value") == month) return options.getJSONObject(index);
        return null;
    }
}
