package com.musicupdater.app;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;
public final class WeeklyCatalogRefreshTest {
    @Test public void dailyNewsOnlyCertifiesWholeDaysInsideFeedOverlap(){
        assertEquals(0,RefreshHistoricalCatalog.newsClosedStart(0));
        assertEquals(java.time.Instant.parse("2026-12-23T22:00:00Z").toEpochMilli(),
            RefreshHistoricalCatalog.newsClosedStart(java.time.Instant.parse("2026-12-24T15:42:00Z").toEpochMilli()));
    }
    @Test public void overnightArchiveBelongsToCompletedDay(){
        for(String time:new String[]{"2026-01-01T00:10","2026-07-01T05:10","2026-10-25T04:10"}){
            java.time.LocalDateTime local=java.time.LocalDateTime.parse(time);
            long stamp=local.atZone(java.time.ZoneId.of("Asia/Jerusalem")).toInstant().toEpochMilli();
            assertEquals(local.toLocalDate().minusDays(1),RefreshHistoricalCatalog.scanDay(stamp,true));
            assertEquals(local.toLocalDate(),RefreshHistoricalCatalog.scanDay(stamp,false));
        }
    }
    @Test public void unassignedBotDatesStayEmptyAcrossUpgrades() throws Exception {
        JSONObject legacy=new JSONObject().put("id","s:555").put("source","bot")
            .put("date",1746662400000L).put("dateKind","external-release")
            .put("driveUploadDate",1746662400000L).put("durationMs",123000);
        Song song=Song.fromJson(legacy);
        assertEquals(0,song.date);
        song.applyDriveDate(1746662400000L);
        assertEquals(0,song.toJson().getLong("date"));
        assertEquals("unknown",song.dateKind);
        assertEquals(123000,song.durationMs);
        assertEquals(1746662400000L,Song.fromJson(legacy.put("archiveMonthId","month")).date);
    }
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
    @Test public void userAdjudicationOutsideMonthSurvivesRefreshButSourceDayWins(){
        Song old=new Song();old.source="bot";old.id="stable";old.url="https://example.invalid/a";old.revision="1";
        old.date=1750000000000L;old.dateKind="user-approved";
        Song fresh=new Song();fresh.source=old.source;fresh.id=old.id;fresh.url=old.url;fresh.revision=old.revision;
        fresh.date=1735682400000L;fresh.dateEnd=fresh.date+29L*86400000L;fresh.dateKind="archive-month";
        Song merged=RefreshHistoricalCatalog.mergeObservation(old,fresh);
        assertEquals(old.date,merged.date);assertEquals("user-approved",merged.dateKind);assertEquals(0,merged.dateEnd);
        assertFalse(merged.toJson().has("driveUploadDate"));
        Song source=new Song();source.source=old.source;source.id=old.id;source.url=old.url;source.revision=old.revision;
        source.date=1735682400000L;source.dateKind="publication";
        assertEquals(source.date,RefreshHistoricalCatalog.mergeObservation(old,source).date);
    }
    @Test public void preciseExternalPublicationSurvivesMonthOnlyRefresh() {
        Song old=new Song();old.source="bot";old.id="stable";old.date=2500;old.dateKind="external-release";
        Song fresh=new Song();fresh.source=old.source;fresh.id=old.id;
        fresh.date=2000;fresh.dateEnd=3000;fresh.dateKind="archive-month";
        Song result=RefreshHistoricalCatalog.mergeObservation(old,fresh);
        assertEquals(2500,result.date);assertEquals("external-release",result.dateKind);
    }
    @Test public void onlyNewStableDriveIdsReceiveAnArrivalDate() throws Exception {
        JSONArray before=new JSONArray().put("old").put("still-here");
        JSONArray after=new JSONArray().put("still-here").put("new").put("returned").put("new");
        assertEquals(Set.of("new"),RefreshHistoricalCatalog.newBotDriveIds(before,after,Set.of("returned"),false));
        assertTrue(RefreshHistoricalCatalog.newBotDriveIds(null,after,Set.of(),false).isEmpty());
        assertEquals(Set.of("new"),RefreshHistoricalCatalog.newBotDriveIds(null,after,Set.of("still-here","returned"),true));
    }
    @Test public void archiveArrivalSurvivesSourceRefreshAndDriveCreation() {
        Song old=new Song();old.source="bot";old.id="stable";old.driveId="file";old.url="https://example.invalid/a";
        old.date=1000;old.dateKind=Song.ARCHIVE_ARRIVAL;old.firstSeenAt=1100;old.observedNew=true;
        Song fresh=new Song();fresh.source=old.source;fresh.id=old.id;fresh.driveId=old.driveId;fresh.url=old.url;
        fresh.date=2000;fresh.dateKind="archive-month";
        Song merged=RefreshHistoricalCatalog.mergeObservation(old,fresh);
        merged.applyDriveDate(500);
        assertEquals(1000,merged.date);assertEquals(Song.ARCHIVE_ARRIVAL,merged.dateKind);
        assertEquals(1100,merged.firstSeenAt);assertTrue(merged.observedNew);
    }
    @Test public void archiveArrivalNeverDisplacesVerifiedPublication(){
        Song old=new Song();old.source="bot";old.id="stable";old.driveId="file";old.url="https://example.invalid/a";
        old.date=1000;old.dateKind="publication";
        Song fresh=new Song();fresh.source=old.source;fresh.id=old.id;fresh.driveId=old.driveId;fresh.url=old.url;
        fresh.date=2000;fresh.dateKind=Song.ARCHIVE_ARRIVAL;
        assertEquals(1000,RefreshHistoricalCatalog.mergeObservation(old,fresh).date);
        assertEquals("publication",fresh.dateKind);
    }
    @Test public void deltaCrossesMonthAndIncludesMissedDays(){
        java.time.LocalDate day=java.time.LocalDate.of(2026,12,2);
        long last=day.minusDays(4).atStartOfDay(java.time.ZoneId.of("Asia/Jerusalem")).toInstant().toEpochMilli();
        assertEquals(day.minusDays(5),RefreshHistoricalCatalog.deltaStart(day,last));
        assertEquals(day.minusDays(6),RefreshHistoricalCatalog.deltaStart(day,0));
    }
    @Test public void nigunValidatesEachPageBeforeRetainingRecentRows(){
        Song s=new Song();s.date=SourceRepository.parseDate("2026-12-10");
        assertTrue(RefreshHistoricalCatalog.nigunDateInMonth(s,java.time.YearMonth.of(2026,12)));
        assertFalse(RefreshHistoricalCatalog.nigunDateInMonth(s,java.time.YearMonth.of(2026,11)));
        s.date=0;
        assertFalse(RefreshHistoricalCatalog.nigunDateInMonth(s,java.time.YearMonth.of(2026,12)));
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
