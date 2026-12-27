package com.musicupdater.app;

import java.io.IOException;
import org.junit.Test;
import static org.junit.Assert.*;

public final class ArchiveTracksTest {
    @Test public void extractionIsOptInAndOnlyForSupportedFormats() throws Exception {
        AppSettings preferences=new AppSettings();
        assertFalse(preferences.extractArchives);
        preferences.extractArchives=true;
        AppSettings restored=new AppSettings();
        restored.apply(preferences.toJson());
        assertTrue(restored.extractArchives);
        for(String ext:new String[]{".zip",".rar",".7z"})
            assertTrue(ArchiveTracks.supports(CompressedFile.extension("album"+ext,"")));
        assertFalse(ArchiveTracks.supports(".gz"));
        assertFalse(ArchiveTracks.supports(".apk"));
    }

    @Test public void discardRequiresExtractionAndSupportedFormat() throws Exception {
        AppSettings settings=new AppSettings();
        settings.extractArchives=true;
        assertFalse(settings.discardArchive(".zip"));
        settings.removeExtractedArchive=true;
        AppSettings restored=new AppSettings();
        restored.apply(settings.toJson());
        assertTrue(restored.discardArchive(".rar"));
        assertTrue(restored.discardArchive(".7z"));
        assertFalse(restored.discardArchive(".tar"));
        restored.includeArchives=false;
        assertFalse(restored.discardArchive(".zip"));
        restored.includeArchives=true;
        restored.extractArchives=false;
        assertFalse(restored.discardArchive(".zip"));
    }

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
