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
    @Test public void unrelatedSettingsAreRejected(){
        assertThrows(java.io.IOException.class,()->PortableBackup.preferences(new JSONObject().put("unknown",1)));
    }
}
