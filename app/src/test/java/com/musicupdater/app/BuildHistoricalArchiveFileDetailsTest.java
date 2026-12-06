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
