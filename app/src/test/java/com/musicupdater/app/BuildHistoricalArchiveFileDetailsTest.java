package com.musicupdater.app;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class BuildHistoricalArchiveFileDetailsTest {
    private Song song() {
        Song s=new Song();
        s.source="news";s.id="fixture";s.url="https://example.invalid/a.mp3";s.revision="r1";
        s.size=100;s.durationMs=2000;s.sizeCheckedAt=5;
        s.recordEvidence("size",100,"audio-header",5);
        s.recordEvidence("durationMs",2000,"audio-header",5);
        return s;
    }
    private JSONObject detail(Song s) throws Exception {
        return new JSONObject().put("source",s.source).put("id",s.id).put("url",s.url).put("revision",s.revision)
                .put("size",12345).put("durationMs",3210).put("checkedAt",30).put("method","whole-audio-packets")
                .put("fieldEvidence",new JSONObject().put("size",new JSONArray().put(12345).put("audio-header").put(10))
                        .put("durationMs",new JSONArray().put(3210).put("whole-audio-packets").put(30)));
    }
    @Test public void exactMeasuredValuesOverrideSourceEstimatesAndPreserveFieldTimestamps() throws Exception {
        Song s=song();BuildHistoricalArchive.applyMeasuredFields(s,detail(s));
        assertEquals(12345,s.size);assertEquals(3210,s.durationMs);assertEquals(10,s.sizeCheckedAt);
        assertEquals(12345,s.fileEvidence.getJSONArray("size").getLong(0));
        assertEquals(30,s.fileEvidence.getJSONArray("durationMs").getLong(2));
    }
    @Test public void newerCanonicalDurationSurvivesOlderInventory() throws Exception {
        Song s=song();s.durationMs=4321;s.recordEvidence("durationMs",4321,"reviewed-exact-duration",40);
        BuildHistoricalArchive.applyMeasuredFields(s,detail(s));
        assertEquals(4321,s.durationMs);
        assertEquals(40,s.fileEvidence.getJSONArray("durationMs").getLong(2));
    }
    @Test public void verifiedDriveDateReplacesMonthAndSurvivesRefresh() throws Exception {
        Song s=song();s.date=1;s.dateEnd=29;s.dateKind="archive-month";
        JSONObject d=detail(s).put("date",20).put("dateKind","drive-created");
        d.getJSONObject("fieldEvidence").put("date",new JSONArray().put(20).put("provider-catalog-metadata").put(30));
        BuildHistoricalArchive.applyMeasuredFields(s,d);
        assertEquals(20,s.date);assertEquals(0,s.dateEnd);assertEquals("drive-created",s.dateKind);
        Song incoming=song();incoming.date=1;incoming.dateEnd=29;incoming.dateKind="archive-month";
        incoming.retainDriveDate(s);assertEquals(20,incoming.date);assertEquals(0,incoming.dateEnd);
        incoming.revision="another";incoming.date=1;incoming.dateKind="archive-month";
        incoming.retainDriveDate(s);assertEquals(1,incoming.date);
    }
    @Test public void botAssignedAndUnassignedUploadDaysUseOneDate() throws Exception {
        long start=1735682400000L,end=start+29L*86400000L,day=start+10L*86400000L,checked=day+1000;
        Song assigned=song();assigned.source="bot";assigned.archiveMonthId="fixture-month";
        assigned.date=start;assigned.dateEnd=end;assigned.dateKind="archive-month";
        JSONObject d=detail(assigned).put("date",day).put("dateKind","drive-created").put("datePrecision","day").put("checkedAt",checked);
        d.getJSONObject("fieldEvidence").put("date",new JSONArray().put(day).put("provider-catalog-metadata").put(checked));
        BuildHistoricalArchive.applyMeasuredFields(assigned,d);
        assertEquals(day,assigned.date);assertEquals(0,assigned.dateEnd);assertEquals("drive-created",assigned.dateKind);
        assertEquals(day,assigned.driveUploadDate);assertFalse(assigned.driveUploadDateNeedsReview);
        Song unassigned=song();unassigned.source="bot";
        BuildHistoricalArchive.applyMeasuredFields(unassigned,d);
        assertEquals(day,unassigned.date);assertEquals("drive-created",unassigned.dateKind);assertFalse(unassigned.driveUploadDateNeedsReview);
        assertFalse(unassigned.toJson().has("driveUploadDate"));
        Song restored=Song.fromJson(unassigned.toJson());assertEquals(day,restored.date);
        Song next=song();next.source="bot";next.archiveMonthId="fixture-month";next.date=start;next.dateEnd=end;next.dateKind="archive-month";
        next.retainDriveDate(restored);assertEquals(day,next.date);assertFalse(next.driveUploadDateNeedsReview);
        Song conflicting=song();conflicting.source="bot";conflicting.archiveMonthId="other-month";
        conflicting.date=end+86400000L;conflicting.dateEnd=end+30L*86400000L;conflicting.dateKind="archive-month";
        BuildHistoricalArchive.applyMeasuredFields(conflicting,d);
        assertEquals("external-release",conflicting.dateKind);assertEquals(conflicting.date, end+86400000L);assertEquals(0,conflicting.driveUploadDate);
        Song distant=song();distant.source="bot";distant.date=end+60L*86400000L;distant.dateEnd=end+89L*86400000L;distant.dateKind="archive-month";
        BuildHistoricalArchive.applyMeasuredFields(distant,d);
        assertEquals("archive-month",distant.dateKind);assertEquals(0,distant.driveUploadDate);
    }
    @Test public void siteDayWinsOverDriveAndExternalDate() throws Exception {
        Song s=song();s.date=1735682400000L;s.dateKind="publication";
        s.applyDriveDate(s.date+86400000L);
        assertEquals(1735682400000L,s.date);assertFalse(s.toJson().has("driveUploadDate"));
        Song old=song();old.date=1735682400000L;old.dateKind="publication";old.durationMs=0;
        Song fresh=song();fresh.date=old.date+86400000L;fresh.dateKind="external-release";fresh.durationMs=227000;
        Song merged=BuildHistoricalArchive.mergeVerifiedLive(old,fresh);
        assertEquals(old.date,merged.date);assertEquals(227000,merged.durationMs);
    }
    @Test public void unverifiedDateDoesNotReplaceExistingDate() throws Exception {
        Song s=song();s.date=5;s.dateKind="publication";
        BuildHistoricalArchive.applyMeasuredFields(s,detail(s).put("date",20).put("dateKind","drive-created"));
        assertEquals(5,s.date);
    }
    @Test public void otherRevisionOrUrlNeverApplies() throws Exception {
        Song s=song();BuildHistoricalArchive.applyMeasuredFields(s,detail(s).put("revision","r2"));
        BuildHistoricalArchive.applyMeasuredFields(s,detail(s).put("url","https://example.invalid/b.mp3"));
        assertEquals(100,s.size);assertEquals(2000,s.durationMs);
    }
    @Test public void missingOrInvalidMeasuredFieldsDoNotEraseKnownValues() throws Exception {
        Song s=song();BuildHistoricalArchive.applyMeasuredFields(s,detail(s).put("size",0).put("durationMs",86400001));
        assertEquals(100,s.size);assertEquals(2000,s.durationMs);
        assertEquals(100,s.fileEvidence.getJSONArray("size").getLong(0));
    }
}
