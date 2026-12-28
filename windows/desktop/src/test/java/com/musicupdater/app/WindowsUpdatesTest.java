package com.musicupdater.app;

import org.json.*;
import org.junit.Test;
import static org.junit.Assert.*;

public class WindowsUpdatesTest {
    @Test public void onlyPublishedDesktopInstallersCount(){
        assertTrue(WindowsUpdates.installed()>0);
        JSONArray releases=new JSONArray();
        for(String tag:new String[]{"windows-preview-9","windows-preview-11","windows-preview-10",
                "v1.0.222","windows-preview-13","windows-preview-99/other"}){
            JSONObject file=new JSONObject().put("name","MusicUpdater-Setup-x64.exe").put("state","uploaded")
                    .put("size",tag.endsWith("13")?0:100);
            releases.put(new JSONObject().put("tag_name",tag).put("draft",tag.endsWith("11"))
                    .put("assets",new JSONArray().put(file)));
        }
        assertEquals(10,WindowsUpdates.latest(releases));
        assertEquals("github.com",WindowsUpdates.release(10).getHost());
    }
}
