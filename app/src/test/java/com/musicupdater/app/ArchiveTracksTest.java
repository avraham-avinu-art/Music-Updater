package com.musicupdater.app;

import java.io.IOException;
import org.junit.Test;
import static org.junit.Assert.*;

public final class ArchiveTracksTest {
    @Test public void onlySafeLeafNames() throws IOException {
        assertEquals("01.mp3",ArchiveTracks.leaf("album/disc1/01.mp3"));
        for(String path:new String[]{"../song","/song","a/../song","a\\song","C:/song","a//song","a/","a\0song"})
            assertThrows(IOException.class,()->ArchiveTracks.leaf(path));
    }
    @Test public void declaredSizesMustFitBothBudgets() throws IOException {
        assertEquals(5,ArchiveTracks.reserve(15,10));
        for(long size:new long[]{0,-1,16,Long.MAX_VALUE})
            assertThrows(IOException.class,()->ArchiveTracks.reserve(15,size));
        assertThrows(IOException.class,()->ArchiveTracks.reserve(Long.MAX_VALUE,536870913));
    }
}
