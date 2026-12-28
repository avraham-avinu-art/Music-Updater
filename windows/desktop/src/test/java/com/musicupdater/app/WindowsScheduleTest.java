package com.musicupdater.app;

import java.time.LocalDateTime;
import org.junit.Test;
import static org.junit.Assert.*;

public class WindowsScheduleTest {
    private final LocalDateTime sunday=LocalDateTime.of(2026,12,27,0,0);
    @Test public void selectedDayIncludesStartExcludesEnd(){
        var s=new WindowsSchedule(1,33,36,30);
        assertFalse(s.allows(sunday.plusHours(8).plusMinutes(14)));
        assertTrue(s.allows(sunday.plusHours(8).plusMinutes(15)));
        assertFalse(s.allows(sunday.plusHours(9)));
        assertFalse(s.allows(sunday.plusDays(1).plusHours(8).plusMinutes(30)));
    }
    @Test public void overnightRespectsEachCalendarDay(){
        var s=new WindowsSchedule(63,88,8,120);
        assertTrue(s.allows(sunday.plusHours(23)));
        assertTrue(s.allows(sunday.plusHours(1)));
        assertFalse(s.allows(sunday.plusHours(2)));
        assertFalse(s.allows(sunday.minusDays(1).plusHours(1)));
    }
    @Test public void existingAndMalformedPreferencesRemainHourly(){
        var s=new WindowsSchedule(0,-1,96,0);
        assertEquals(new WindowsSchedule(127,0,0,60),s);
        for(int h=0;h<168;h++)assertTrue(s.allows(sunday.plusHours(h)));
    }
    @Test public void dailyCatalogRespectsSuccessAndFailureCooldowns(){
        long now=2_000_000_000_000L;
        assertTrue(WindowsApp.catalogDue(now,0,0));
        assertFalse(WindowsApp.catalogDue(now,now-86_399_999,0));
        assertTrue(WindowsApp.catalogDue(now,now-86_400_000,0));
        assertFalse(WindowsApp.catalogDue(now,0,now+3_600_000));
        assertTrue(WindowsApp.catalogDue(now,now+1,now+3_600_001));
    }
}
