package com.musicupdater.app;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;

import static org.junit.Assert.*;

/** Boundary tests for user-visible scheduling, date, filename and identity policies. */
public class CoreRulesTest {
    @Test public void daytimeWindowIncludesStartAndExcludesEnd() {
        assertFalse(CoreRules.inWindow(LocalTime.of(8, 59), "09:00", "17:00"));
        assertTrue(CoreRules.inWindow(LocalTime.of(9, 0), "09:00", "17:00"));
        assertTrue(CoreRules.inWindow(LocalTime.of(16, 59, 59), "09:00", "17:00"));
        assertFalse(CoreRules.inWindow(LocalTime.of(17, 0), "09:00", "17:00"));
    }

    @Test public void overnightWindowCrossesMidnightWithoutIncludingDaytime() {
        assertTrue(CoreRules.inWindow(LocalTime.of(22, 0), "22:00", "06:00"));
        assertTrue(CoreRules.inWindow(LocalTime.MIDNIGHT, "22:00", "06:00"));
        assertTrue(CoreRules.inWindow(LocalTime.of(5, 59, 59), "22:00", "06:00"));
        assertFalse(CoreRules.inWindow(LocalTime.of(6, 0), "22:00", "06:00"));
        assertFalse(CoreRules.inWindow(LocalTime.NOON, "22:00", "06:00"));
    }

    @Test public void equalEndpointsMeanAllDay() {
        for (int hour = 0; hour < 24; hour++) {
            assertTrue(CoreRules.inWindow(LocalTime.of(hour, 30), "07:00", "07:00"));
        }
    }

    @Test public void dateRangeIncludesEveryMillisecondOfEndDay() {
        ZoneId zone = ZoneId.of("Asia/Jerusalem");
        long first = CoreRules.startOfDay("2026-11-01", zone);
        long last = CoreRules.endOfDay("2026-11-30", zone);
        assertTrue(CoreRules.inDateRange(first, first, last, false));
        assertTrue(CoreRules.inDateRange(last, first, last, false));
        assertFalse(CoreRules.inDateRange(first - 1, first, last, false));
        assertFalse(CoreRules.inDateRange(last + 1, first, last, false));
        assertEquals(CoreRules.startOfDay("2026-12-01", zone), last + 1);
    }

    @Test public void dateEndFollowsLocalCalendarAcrossSpringDst() {
        ZoneId zone = ZoneId.of("America/New_York");
        long start = CoreRules.startOfDay("2026-03-08", zone);
        long end = CoreRules.endOfDay("2026-03-08", zone);
        assertEquals(23 * 60 * 60 * 1000L, end - start + 1);
        assertEquals(LocalDate.of(2026, 3, 8),
                java.time.Instant.ofEpochMilli(end).atZone(zone).toLocalDate());
    }

    @Test public void dateEndIncludesRepeatedHourDuringAutumnDst() {
        ZoneId zone = ZoneId.of("America/New_York");
        long start = CoreRules.startOfDay("2026-11-01", zone);
        long end = CoreRules.endOfDay("2026-11-01", zone);
        assertEquals(25 * 60 * 60 * 1000L, end - start + 1);
        ZonedDateTime repeated = LocalDate.of(2026, 11, 1).atTime(1, 30).atZone(zone);
        assertTrue(CoreRules.inDateRange(repeated.withEarlierOffsetAtOverlap().toInstant().toEpochMilli(), start, end, false));
        assertTrue(CoreRules.inDateRange(repeated.withLaterOffsetAtOverlap().toInstant().toEpochMilli(), start, end, false));
    }

    @Test public void unknownDatesRequireExplicitOptIn() {
        assertFalse(CoreRules.inDateRange(0, 1000, 2000, false));
        assertFalse(CoreRules.inDateRange(-1, 1000, 2000, false));
        assertTrue(CoreRules.inDateRange(0, 1000, 2000, true));
        assertFalse(CoreRules.inDateRange(999, 1000, 2000, true));
    }

    @Test public void archiveMonthUsesInclusiveOverlapWithoutInventingAnExactDay() {
        Song month = new Song(); month.source = "bot"; month.dateKind = "archive-month";
        month.date = 1000; month.dateEnd = 3000; month.archiveMonthId = "5787-03"; month.archiveMonthLabel = "כסלו תשפז";
        assertTrue(CoreRules.inDateRange(month, 2000, 2100, false));
        assertTrue(CoreRules.inDateRange(month, 3000, 4000, false));
        assertTrue(CoreRules.inDateRange(month, 500, 1000, false));
        assertFalse(CoreRules.inDateRange(month, 3001, 4000, true));
        assertFalse(CoreRules.inDateRange(month, 1, 999, true));
        month.firstSeenAt = 9000; month.observedNew = true;
        Song persisted = Song.fromJson(month.toJson());
        assertEquals(1000, persisted.date); assertEquals(3000, persisted.dateEnd);
        assertEquals("archive-month", persisted.dateKind); assertEquals("כסלו תשפז", persisted.archiveMonthLabel);
        assertEquals(9000, persisted.firstSeenAt); assertTrue(persisted.observedNew);
        assertFalse("An observation date is never substituted for publication/month bounds",
                CoreRules.inDateRange(persisted, 8999, 9001, false));
    }

    @Test public void unknownBotRowsCannotExpandAutomaticDatesButOtherOptInIsPreserved() {
        Song unknown = new Song(); unknown.source = "bot";
        assertFalse(CoreRules.inDateRange(unknown, 1000, 2000, true));
        unknown.firstSeenAt = 1500; unknown.observedNew = true;
        assertFalse(CoreRules.inDateRange(unknown, 1000, 2000, true));
        unknown.source = "nigun";
        assertTrue(CoreRules.inDateRange(unknown, 1000, 2000, true));
        assertFalse(CoreRules.inDateRange(unknown, 1000, 2000, false));
        unknown.date = 1500;
        assertTrue(CoreRules.inDateRange(unknown, 1000, 2000, false));
    }

    @Test public void namesNormalizeHebrewPointsUnicodeAccentsAndPunctuation() {
        assertEquals(CoreRules.normalizedName("שִׁיר חָדָשׁ"), CoreRules.normalizedName("שיר-חדש"));
        assertEquals(CoreRules.normalizedName("Caf\u00e9"), CoreRules.normalizedName("CAFE\u0301"));
        assertEquals(CoreRules.normalizedName("Track 01"), CoreRules.normalizedName("track_01"));
        assertEquals("", CoreRules.normalizedName(null));
    }

    @Test public void nameNormalizationDoesNotConflateDistinctVersionsOrFinalLetters() {
        assertNotEquals(CoreRules.normalizedName("Track"), CoreRules.normalizedName("Track live"));
        assertNotEquals(CoreRules.normalizedName("שם"), CoreRules.normalizedName("שמ"));
    }

    @Test public void safeNameCannotCreateTraversalOrBidiControlNames() {
        String value = CoreRules.safeName("../..\\Folder/Track:\u0000\u202e?*.mp3  ");
        assertFalse(value.contains("/"));
        assertFalse(value.contains("\\"));
        assertFalse(value.contains("\u0000"));
        assertFalse(value.contains("\u202e"));
        assertFalse(value.startsWith("."));
        assertFalse(value.endsWith(" "));
        assertEquals("Music", CoreRules.safeName(".. / \\ ."));
        assertEquals("Music", CoreRules.safeName(null));
    }

    @Test public void unicodeFilenameLimitLeavesRoomForExtensionAndCollisionSuffix() {
        String value = CoreRules.safeName("🎧漢".repeat(120));
        assertTrue(value.getBytes(StandardCharsets.UTF_8).length <= 170);
        assertTrue((value + " [0123456789-999].flac").getBytes(StandardCharsets.UTF_8).length <= 255);
        assertFalse(Character.isHighSurrogate(value.charAt(value.length() - 1)));
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isHighSurrogate(c)) assertTrue(i + 1 < value.length() && Character.isLowSurrogate(value.charAt(++i)));
            else assertFalse(Character.isLowSurrogate(c));
        }
    }

    @Test public void canonicalUrlChangesOnlySafeIdentityComponents() {
        assertEquals("https://example.com/a.mp3?track=1", CoreRules.canonicalUrl("HTTPS://EXAMPLE.COM:443/a.mp3?track=1#preview"));
        assertNotEquals(CoreRules.canonicalUrl("https://example.com/a.mp3?track=1"),
                CoreRules.canonicalUrl("https://example.com/a.mp3?track=2"));
        assertNotEquals(CoreRules.canonicalUrl("https://example.com/a%2Fb.mp3"),
                CoreRules.canonicalUrl("https://example.com/a/b.mp3"));
        assertNotEquals(CoreRules.canonicalUrl("https://example.com/a.mp3?id=a%26b"),
                CoreRules.canonicalUrl("https://example.com/a.mp3?id=a&b"));
        assertEquals("", CoreRules.canonicalUrl("http://example.com/a.mp3"));
        assertEquals("", CoreRules.canonicalUrl("file:///private/a.mp3"));
        assertEquals("", CoreRules.canonicalUrl("https://user:secret@example.com/a.mp3"));
    }

    @Test public void monthFolderUsesLocalMonthAtUtcBoundary() {
        long timestamp = java.time.Instant.parse("2026-11-30T23:30:00Z").toEpochMilli();
        assertEquals("12-2026", CoreRules.gregorianMonth(timestamp, ZoneId.of("Asia/Jerusalem")));
        assertEquals("11-2026", CoreRules.gregorianMonth(timestamp, ZoneId.of("UTC")));
    }

    @Test public void remainingBudgetNeverBecomesNegativeOrRewardsNegativeUsage() {
        assertEquals(40, CoreRules.remaining(100, 60));
        assertEquals(0, CoreRules.remaining(100, 100));
        assertEquals(0, CoreRules.remaining(100, 120));
        assertEquals(100, CoreRules.remaining(100, -5));
    }
}
