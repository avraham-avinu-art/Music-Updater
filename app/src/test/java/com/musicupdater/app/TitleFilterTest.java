package com.musicupdater.app;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import static org.junit.Assert.*;

public final class TitleFilterTest {
    @Test public void userWordsMatchHebrewMarksCaseAndPunctuation() {
        assertTrue(TitleFilter.matches("שיר חדש — לַיְיב!", Collections.singletonList("לייב")));
        assertTrue(TitleFilter.matches("Song (LiVe)", Collections.singletonList("LIVE")));
        assertEquals("ווקאלי", TitleFilter.matchedWord("אמן - שיר ווקאלי", Arrays.asList("לייב", "ווקאלי")));
    }
    @Test public void wholeWordsAndPhrasesDoNotBlockUnrelatedSubstrings() {
        assertFalse(TitleFilter.matches("Olive grove", Collections.singletonList("live")));
        assertFalse(TitleFilter.matches("Livestream", Collections.singletonList("live")));
        assertTrue(TitleFilter.matches("A LIVE — SHOW tonight", Collections.singletonList("live show")));
        assertFalse(TitleFilter.matches("live new show", Collections.singletonList("live show")));
    }
    @Test public void emptySettingHasNoImplicitExamplesOrBlockedWords() {
        assertFalse(TitleFilter.matches("לייב ווקאלי LIVE", Collections.emptyList()));
        assertEquals("", TitleFilter.matchedWord("", Arrays.asList("לייב", "ווקאלי")));
    }
    @Test public void submittedTermsAreBoundedAndSemanticallyUnique() {
        assertThrows(IllegalArgumentException.class, () -> TitleFilter.parse(null));
        for (Object invalid : new Object[]{JSONObject.NULL, 42, "", "---", "x".repeat(65), "word\u0000value"})
            assertThrows(IllegalArgumentException.class, () -> TitleFilter.parse(new JSONArray().put(invalid)));
        assertThrows(IllegalArgumentException.class, () -> TitleFilter.parse(new JSONArray().put("live").put("LiVE")));
        JSONArray words = new JSONArray();
        for (int i = 0; i < 100; i++) words.put("term" + i);
        assertEquals(100, TitleFilter.parse(words).size()); words.put("extra");
        assertThrows(IllegalArgumentException.class, () -> TitleFilter.parse(words));
    }
    @Test public void displaySpellingIsPreservedAndCompiledPolicyCannotRetainRemovedWords() {
        assertEquals(Collections.singletonList("LiVe  Show"), TitleFilter.parse(new JSONArray().put("  LiVe  Show  ")));
        ArrayList<String> words = new ArrayList<>(Collections.singletonList("live"));
        assertTrue(TitleFilter.matches("live show", words));
        words.clear(); words.add("vocal");
        assertFalse(TitleFilter.matches("live show", words));
        assertTrue(TitleFilter.matches("vocal", words));
    }
    @Test public void settingsRoundTripAndStoredRepairPreserveUnrelatedPreferences() throws Exception {
        AppSettings settings = new AppSettings();
        settings.apply(new JSONObject().put("excludedTitleWords", new JSONArray().put("לייב").put("LIVE")));
        settings.validate();
        AppSettings restored = AppSettings.fromPersistedJson(settings.toJson());
        assertEquals(settings.excludedTitleWords, restored.excludedTitleWords);
        assertTrue(settings.sameUpdateConfiguration(restored));
        assertFalse(settings.sameUpdateConfiguration(new AppSettings()));
        JSONObject damaged = settings.toJson().put("autoEnabled", true).put("dailyLimitMb", 123).put("theme", "dim")
                .put("treeUri", "content://fixture/persisted").put("excludedTitleWords", new JSONArray().put("לייב").put(42).put("לַיְיב"));
        AppSettings repaired = AppSettings.fromPersistedJson(damaged);
        assertEquals(Collections.singletonList("לייב"), repaired.excludedTitleWords);
        assertFalse(repaired.autoEnabled); assertEquals(123, repaired.dailyLimitMb); assertEquals("dim", repaired.theme);
        assertEquals("content://fixture/persisted", repaired.treeUri); assertFalse(repaired.repairWarning.isEmpty());
    }
}
