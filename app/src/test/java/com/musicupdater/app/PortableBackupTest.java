package com.musicupdater.app;

import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class PortableBackupTest {
    @Test public void settingsArePortableWithoutCredentialsOrActivation() throws Exception {
        JSONObject source=new AppSettings().toJson().put("autoEnabled",true).put("treeUri","content://device")
                .put("driveApiKey","private").put("searchPageSize","50").put("unknown","value");
        JSONObject prefs=PortableBackup.preferences(source);
        for(String name:new String[]{"autoEnabled","treeUri","driveApiKey","unknown","driveSources","personalSites","newSince"})
            assertFalse(name,prefs.has(name));
        AppSettings restored=new AppSettings();restored.treeUri="content://local";
        restored.apply(prefs);restored.validate();
        assertEquals("50",restored.searchPageSize);
        assertEquals("content://local",restored.treeUri);
        assertFalse(restored.autoEnabled);
    }
    @Test public void oldPreferencesKeepSupportedSourcesWithoutRestoringRemovedEntries()throws Exception{
        JSONObject raw=new AppSettings().toJson().put("searchPageSize","40");
        raw.put("sourceOrder",new org.json.JSONArray(java.util.Arrays.asList(
                "news","site:example.org:1234567890abcdef12345678","drive","bot","shmil","nigun")));
        raw.put("sites",new org.json.JSONArray().put("https://example.org"));
        AppSettings restored=new AppSettings();
        restored.apply(PortableBackup.preferences(raw));
        restored.validate();
        assertEquals(java.util.Arrays.asList("news","drive","bot","shmil","nigun"),restored.scanOrder());
        assertEquals("40",restored.searchPageSize);
        assertFalse(restored.toJson().toString().contains("example.org"));
    }
    @Test public void unrelatedSettingsAreRejected(){
        assertThrows(java.io.IOException.class,()->PortableBackup.preferences(new JSONObject().put("unknown",1)));
    }
}
