package com.musicupdater.app;

import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;
import java.util.Arrays;

public class SavedSearchesTest {
    @Test public void exactNamesAndDatesRoundTripWithoutDuplicateRows() throws Exception {
        String date=SongSearch.parseRequest(new JSONObject().put("mode","dates")
            .put("dateFrom","2026-01-01").put("dateTo","2026-01-31"));
        String saved=SavedSearches.update("[]"," מלך ",false);
        saved=SavedSearches.update(saved,date,false);
        saved=SavedSearches.update(saved,"מלך",false);
        assertEquals(Arrays.asList("מלך",date),SavedSearches.read(saved));
        saved=SavedSearches.update(saved,"מלך",true);
        assertEquals(Arrays.asList(date),SavedSearches.read(saved));
    }
    @Test public void brokenRowsDoNotHideValidSearches(){
        assertEquals(Arrays.asList("שיר"),SavedSearches.read("[null,123,\"\",\"שיר\"]"));
        assertThrows(UserMessage.Input.class,()->SavedSearches.update("[]"," ",false));
    }
}
