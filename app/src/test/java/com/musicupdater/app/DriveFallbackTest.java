package com.musicupdater.app;

import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class DriveFallbackTest {
    @Test public void modificationDayIsDisplayedUntilUploadArrives() throws Exception {
        for(String kind:new String[]{"drive-modified","drive-modified-day"}){
            Song song=new Song();
            song.source="bot";
            song.dateKind=kind;
            song.date=java.time.Instant.parse("2024-02-01T23:00:00Z").toEpochMilli();
            assertTrue(NativeUi.resultDetails(new JSONObject().put("source","bot")
                    .put("dateKind",kind).put("date",song.date)).contains("02.02.2024"));
            long upload=song.date-86400000L;
            song.applyDriveDate(upload);
            assertEquals("drive-created",song.dateKind);
            assertEquals(upload,song.date);
        }
    }
}
