package com.musicupdater.app;

import org.junit.Test;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import static org.junit.Assert.*;

public final class AutomaticScheduleTest {
    private static final ZoneId ZONE = ZoneId.of("Asia/Jerusalem");
    private static long at(String time) { return LocalDateTime.parse(time).atZone(ZONE).toInstant().toEpochMilli(); }
    @Test public void manualUpdateRequiresNetworkDestinationAndNoActiveAutomaticWindow() {
        LocalDateTime inside=LocalDateTime.parse("2026-12-02T04:30");
        AppSettings s=new AppSettings();
        s.windowStart="01:00";s.windowEnd="07:00";
        assertFalse(s.showManualUpdate(true,inside));
        s.treeUri="content://fixture";
        assertFalse(s.showManualUpdate(false,inside));
        assertTrue(s.showManualUpdate(true,inside));
        s.autoEnabled=true;
        assertFalse(s.showManualUpdate(true,inside));
        assertFalse(s.showManualUpdate(false,inside.plusHours(5)));
        assertTrue(s.showManualUpdate(true,inside.plusHours(5)));
        s.updateDays=1<<5;
        assertTrue(s.showManualUpdate(true,inside));
    }
    @Test public void onlyAllowedTimeWindowsAndDaysAreScheduled() {
        AppSettings s = new AppSettings(); s.windowStart = "01:00"; s.windowEnd = "07:00";
        assertEquals(at("2026-12-03T01:00"), AutomaticSchedule.nextAllowedAt(s, at("2026-12-02T07:00"), ZONE));
        assertEquals(at("2026-12-02T04:30"), AutomaticSchedule.nextAllowedAt(s, at("2026-12-02T04:30"), ZONE));
        s.updateDays = 1 << 5;
        assertEquals(at("2026-12-04T01:00"), AutomaticSchedule.nextAllowedAt(s, at("2026-12-02T04:30"), ZONE));
        s.updateDays = 0;
        assertEquals(Long.MAX_VALUE, AutomaticSchedule.nextAllowedAt(s, at("2026-12-02T04:30"), ZONE));
    }
    @Test public void overnightAndAllDayWindowsKeepExistingCalendarDaySemantics() {
        AppSettings s = new AppSettings(); s.windowStart = "23:00"; s.windowEnd = "02:00";
        assertEquals(at("2026-12-02T23:00"), AutomaticSchedule.nextAllowedAt(s, at("2026-12-02T12:00"), ZONE));
        assertEquals(at("2026-12-02T01:00"), AutomaticSchedule.nextAllowedAt(s, at("2026-12-02T01:00"), ZONE));
        s.updateDays = 1 << 4;
        assertEquals(at("2026-12-03T00:00"), AutomaticSchedule.nextAllowedAt(s, at("2026-12-02T23:30"), ZONE));
        s.windowStart = "00:00"; s.windowEnd = "00:00";
        assertEquals(at("2026-12-03T00:00"), AutomaticSchedule.nextAllowedAt(s, at("2026-12-02T23:30"), ZONE));
    }
    @Test public void exhaustedQuotasWaitForLatestApplicableReset() {
        AppSettings s = new AppSettings(); s.quotaMode = "both"; s.generalQuotaMode = "monthly";
        s.quotaResetDay = 31; s.generalQuotaResetDay = 15;
        LocalDate today = LocalDate.parse("2026-12-02");
        assertEquals(at("2026-12-03T00:00"), AutomaticSchedule.quotaOpening(s, today, ZONE, s.activeDailyLimit(), 0, 0));
        assertEquals(at("2026-12-31T00:00"), AutomaticSchedule.quotaOpening(s, today, ZONE, s.activeDailyLimit(), s.activeMonthlyLimit(), s.generalMonthlyLimit()));
        assertEquals(at("2026-12-15T00:00"), AutomaticSchedule.quotaOpening(s, today, ZONE, 0, 0, s.generalMonthlyLimit()));
    }
}
