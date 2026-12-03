package com.musicupdater.app;
import org.junit.Test;
import static org.junit.Assert.*;
public final class SizePolicyTest {
    @Test public void automaticProbesAreNecessaryOnlyForLengthDependentPolicies(){
        AppSettings settings=new AppSettings();
        assertFalse(SyncSession.needsFileLengths(settings));
        settings.preferSmaller=true;assertTrue(SyncSession.needsFileLengths(settings));
        settings.preferSmaller=false;settings.deferFileMb=5;assertTrue(SyncSession.needsFileLengths(settings));
        settings.deferFileMb=0;settings.maxFileMb=10;assertTrue(SyncSession.needsFileLengths(settings));
    }
}
