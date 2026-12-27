package com.musicupdater.app;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class AppReleaseTest {
    private JSONObject release(int patch)throws Exception{
        String version="1.0."+patch+"-native-preview";
        String name="Music-Updater-"+version+".apk";
        JSONObject asset=new JSONObject().put("name",name).put("size",8000)
                .put("browser_download_url",CatalogDeliveryPackage.RELEASE_BASE+"v"+version+"/"+name);
        return new JSONObject().put("tag_name","v"+version).put("draft",false).put("assets",new JSONArray().put(asset));
    }
    @Test public void readsBothReleaseFormats()throws Exception{
        JSONObject clean=new JSONObject(release(204).toString().replace("-native-preview",""));
        AppRelease best=AppRelease.latest(new JSONArray().put(release(203)).put(clean));
        assertEquals("1.0.204",best.version);
        assertTrue(best.url.endsWith("/v1.0.204/Music-Updater-1.0.204.apk"));
    }
    @Test public void skipsDraftsCatalogAndUntrustedLinks()throws Exception{
        JSONObject altered=release(202);
        altered.getJSONArray("assets").getJSONObject(0).put("browser_download_url","https://example.org/app.apk");
        JSONArray feed=new JSONArray().put(release(201).put("draft",true)).put(altered)
                .put(release(99)).put(release(100)).put(release(300).put("tag_name","catalog-latest"));
        assertEquals(100,AppRelease.latest(feed).patch);
    }
    @Test(expected=java.io.IOException.class) public void oversizedApkRejected()throws Exception{
        JSONObject release=release(203);
        release.getJSONArray("assets").getJSONObject(0).put("size",Long.MAX_VALUE);
        AppRelease.latest(new JSONArray().put(release));
    }
}
