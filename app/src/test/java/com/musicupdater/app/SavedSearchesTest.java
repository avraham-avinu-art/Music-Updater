package com.musicupdater.app;

import java.util.Arrays;
import org.junit.Test;
import static org.junit.Assert.*;

public class SavedSearchesTest {
    @Test public void repeatedSearchHasDistinctEditableTitle(){
        assertEquals("מלך (3)",SavedSearches.suggestion(" מלך ",Arrays.asList("מלך (2)","מלך")));
        assertEquals("מלך",SavedSearches.suggestion("מלך",Arrays.asList("אחר")));
    }
    @Test public void titleIsSeparateFromSearchSyntax(){
        assertEquals("מוזיקה לשבת",SavedSearches.title(" מוזיקה\nלשבת "));
        assertEquals("",SavedSearches.title(" \n "));
        assertEquals("",SavedSearches.title(null));
    }
}
