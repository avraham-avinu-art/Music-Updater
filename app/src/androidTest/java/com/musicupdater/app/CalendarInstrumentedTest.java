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
        assertEquals("תשפ״ו-12 אב", hebrew("2026-08-01"));
        assertEquals("תשפ״ו-13 אלול", hebrew("2026-08-31"));
        assertEquals("תשפ״ז-02 חשוון", hebrew("2026-11-01"));
        assertEquals("תשפ״ז-03 כסלו", hebrew("2026-11-30"));
    }

    @Test public void yearChangesAtTheLocalDateBoundary() {
        long boundary = LocalDate.of(2026, 9, 12).atStartOfDay(UTC).toInstant().toEpochMilli();
        assertEquals("תשפ״ו-13 אלול", Storage.monthFolder("hebrew", boundary - 1, UTC));
        assertEquals("תשפ״ז-01 תשרי", Storage.monthFolder("hebrew", boundary, UTC));
        assertEquals("תשפ״ז-01 תשרי", Storage.monthFolder("hebrew", boundary + 1, UTC));
    }

    @Test public void leapAndCommonYearMonthNamesKeepTheirMonthIndices() {
        assertEquals("תשפ״ד-06 אדר א", hebrew("2024-02-15"));
        assertEquals("תשפ״ד-07 אדר ב", hebrew("2024-03-15"));
        assertEquals("תשפ״ה-07 אדר", hebrew("2025-03-15"));
        assertTrue(Storage.isHebrewLeapYear(5784));
        assertFalse(Storage.isHebrewLeapYear(5785));
    }

    @Test public void bothCalendarsUseTheExplicitTimezoneAtMonthOrYearBoundaries() {
        ZoneId local = ZoneId.of("Asia/Jerusalem");
        long yearBoundary = Instant.parse("2026-09-11T22:30:00Z").toEpochMilli();
        assertEquals("תשפ״ו-13 אלול", Storage.monthFolder("hebrew", yearBoundary, UTC));
        assertEquals("תשפ״ז-01 תשרי", Storage.monthFolder("hebrew", yearBoundary, local));
        long monthBoundary = Instant.parse("2026-08-31T22:30:00Z").toEpochMilli();
        assertEquals("2026-08", Storage.monthFolder("gregorian", monthBoundary, UTC));
        assertEquals("2026-09", Storage.monthFolder("gregorian", monthBoundary, local));
    }

    @Test public void fixedOffsetZonesDoNotFallBackToUtcInIcu() {
        long instant = Instant.parse("2026-09-11T22:30:00Z").toEpochMilli();
        assertEquals("תשפ״ז-01 תשרי", Storage.monthFolder("hebrew", instant, ZoneOffset.ofHours(3)));
        assertEquals("תשפ״ו-13 אלול", Storage.monthFolder("hebrew", instant, ZoneOffset.ofHours(-7)));
    }

    @Test public void folderLabelsRemainStableAcrossDeviceLocales() throws Exception {
        long date = noon("2026-11-30", UTC);
        for (Locale locale : new Locale[]{Locale.US, Locale.forLanguageTag("he-IL"), Locale.forLanguageTag("ar-EG"), Locale.forLanguageTag("th-TH")}) {
            Locale.setDefault(locale);
            JSONObject examples = Storage.folderExamples(date, UTC);
            assertEquals("תשפ״ז-03 כסלו", examples.getString("hebrew"));
            assertEquals("2026-11", examples.getString("gregorian"));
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
}
