package com.musicupdater.app;

import org.junit.Test;
import static org.junit.Assert.*;

public final class WindowsFileNameTest {
    @Test public void deviceNamesAndExtensionsBecomeOrdinaryFiles() {
        for (String name : new String[]{"CON", "prn", "AUX", "NUL", "NUL.live", "COM1", "LPT9", "COM¹", "LPT²"})
            assertEquals("_" + name, CoreRules.safeName(name));
    }
    @Test public void ordinaryMusicNamesArePreserved() {
        for (String name : new String[]{"שיר חדש", "Concert", "Comet", "COM10", "LPT0", "Auxiliary", "Live.2026"})
            assertEquals(name, CoreRules.safeName(name));
    }
    @Test public void prohibitedCharactersAndTrailingDotsDoNotReachWindows() {
        assertEquals("Music Live", CoreRules.safeName("Music:Live. "));
        assertEquals("שיר חדש", CoreRules.safeName("שיר/חדש"));
        assertEquals("Music", CoreRules.safeName("..."));
    }
}
