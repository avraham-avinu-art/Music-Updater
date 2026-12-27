package com.musicupdater.app;

import java.time.Instant;
import org.junit.Test;
import static org.junit.Assert.assertEquals;

public class SearchCoverageTest {
    @Test public void overlappingDailyScansExtendWeeklyCoverageOnlyThroughContinuousDays(){
        long next=SearchArchive.advanceCovered(16,30,15,20);
        assertEquals(21,next);
        next=SearchArchive.advanceCovered(next,30,20,24);
        assertEquals(25,next);
        assertEquals(25,SearchArchive.advanceCovered(next,30,26,30));
        assertEquals(25,SearchArchive.advanceCovered(next,30,12,15));
        assertEquals(30,SearchArchive.advanceCovered(next,30,25,Long.MAX_VALUE));
    }
    @Test public void overlapRespectsIsraelMidnightAndDst(){
        assertEquals(Instant.parse("2026-12-25T22:00:00Z").toEpochMilli(),
            SearchArchive.publicOverlap(Instant.parse("2026-12-26T22:00:00Z").toEpochMilli()));
        assertEquals(Instant.parse("2026-03-26T22:00:00Z").toEpochMilli(),
            SearchArchive.publicOverlap(Instant.parse("2026-03-27T21:00:00Z").toEpochMilli()));
    }
}
