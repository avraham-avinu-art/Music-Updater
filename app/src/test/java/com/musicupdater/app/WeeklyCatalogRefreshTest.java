package com.musicupdater.app;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;
public final class WeeklyCatalogRefreshTest {
    @Test public void retainedDateAndMetadataSurviveSparseLiveFeed() {
        Song old=new Song();old.source="bot";old.id="stable";old.title="Known";old.artist="Artist";
        old.date=123;old.dateEnd=456;old.dateKind="publication";old.url="https://example.invalid/a";old.revision="1";
        old.size=150;old.durationMs=9000;old.observedMd5="abc";
        Song fresh=new Song();fresh.source=old.source;fresh.id=old.id;fresh.url=old.url;fresh.revision=old.revision;
        Song merged=RefreshHistoricalCatalog.mergeObservation(old,fresh);
        assertEquals("Known",merged.title);assertEquals("Artist",merged.artist);assertEquals(123,merged.date);
        assertEquals(150,merged.size);assertEquals(9000,merged.durationMs);assertEquals("abc",merged.observedMd5);
    }
    @Test public void changedFileNeverInheritsOldDurationOrChecksum() {
        Song old=new Song();old.url="https://example.invalid/a";old.revision="1";old.size=100;old.durationMs=9000;old.observedMd5="abc";
        Song fresh=new Song();fresh.url=old.url;fresh.revision="2";fresh.size=200;
        Song merged=RefreshHistoricalCatalog.mergeObservation(old,fresh);
        assertEquals(200,merged.size);assertEquals(0,merged.durationMs);assertEquals("",merged.observedMd5);
    }
    @Test public void noUnverifiedDriveCreationDateOverridesPublication() {
        Song old=new Song();old.source="bot";old.id="stable";old.url="https://example.invalid/a";old.revision="1";
        old.date=1000;old.dateKind="publication";
        Song fresh=new Song();fresh.source=old.source;fresh.id=old.id;fresh.url=old.url;fresh.revision=old.revision;
        fresh.date=2000;fresh.dateKind="archive-month";
        assertEquals(1000,RefreshHistoricalCatalog.mergeObservation(old,fresh).date);
    }
    @Test public void incompleteRecentScanNeverRenewsSourceCoverage() throws Exception {
        assertTrue(RefreshHistoricalCatalog.recentComplete(new JSONObject()));
        assertFalse(RefreshHistoricalCatalog.recentComplete(new JSONObject().put("recentComplete",false)));
        assertTrue(RefreshHistoricalCatalog.recentComplete(new JSONObject().put("recentComplete",true)));
    }
    @Test public void observationTimeIsNotPartOfCoverageIdentity() throws Exception {
        JSONObject first=new JSONObject().put("source","news").put("from",10).put("to",20).put("checkedAt",30);
        JSONObject next=new JSONObject(first.toString()).put("checkedAt",40);
        assertEquals(RefreshHistoricalCatalog.periodKey(first),RefreshHistoricalCatalog.periodKey(next));
    }
}
