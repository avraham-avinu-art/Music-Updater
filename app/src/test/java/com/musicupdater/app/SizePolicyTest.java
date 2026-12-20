package com.musicupdater.app;
import org.junit.Test;
import static org.junit.Assert.*;
public final class SizePolicyTest {
    @Test public void publishedSizeIsCompleteCatalogInformation(){
        Song s=new Song();s.sizeEstimate=8388608;
        assertEquals(8388608L,s.catalogSize());
        assertEquals(8388608L,CatalogAnalysis.publishedSize("גודל הקובץ: 8 MB"));
        assertEquals(0L,CatalogAnalysis.publishedSize("8 MB / 9 MB"));
        AppSettings settings=new AppSettings();settings.maxFileMb=7;
        assertFalse(settings.sizeBlocked(s));
        s.sizeEstimate=settings.maxFileBytes()+524288;
        assertFalse(settings.sizeBlocked(s));
        s.size=settings.maxFileBytes()+1;
        assertTrue(settings.sizeBlocked(s));
        s.size=6291456;
        assertFalse(settings.sizeBlocked(s));assertEquals(6291456L,s.catalogSize());
    }
    @Test public void automaticProbesAreNecessaryOnlyForLengthDependentPolicies(){
        AppSettings settings=new AppSettings();
        assertFalse(SyncSession.needsFileLengths(settings));
        settings.preferSmaller=true;assertTrue(SyncSession.needsFileLengths(settings));
        settings.preferSmaller=false;settings.deferFileMb=5;assertTrue(SyncSession.needsFileLengths(settings));
        settings.deferFileMb=0;settings.maxFileMb=10;assertTrue(SyncSession.needsFileLengths(settings));
    }
}
