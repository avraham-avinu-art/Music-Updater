package com.musicupdater.app;

import java.io.IOException;
import org.json.JSONArray;
import org.json.JSONObject;

/** Ignore drafts, database releases and assets from other applications. */
final class AppRelease {
    static final String FEED="https://api.github.com/repos/avraham-avinu-art/Music-Updater/releases?per_page=10";
    final String version,url;
    final long size;
    final int patch;
    private AppRelease(int number,String version,String url,long size){
        this.patch=number;this.version=version;this.url=url;this.size=size;
    }
    static AppRelease latest(JSONArray releases) throws IOException {
        AppRelease best=null;
        for(int i=0;i<releases.length();i++){
            JSONObject release=releases.optJSONObject(i);
            if(release==null||release.optBoolean("draft",true))continue;
            String tag=release.optString("tag_name");
            if(!tag.matches("v1[.]0[.][0-9]{1,7}(?:-native-preview)?"))continue;
            String version=tag.substring(1);
            int patch=Integer.parseInt(version.substring(4).replace("-native-preview",""));
            if(best!=null&&best.patch>=patch)continue;
            String name=(BuildConfig.PERSONAL_EDITION?"Music-Updater-Personal-":"Music-Updater-")+version+".apk";
            String url=CatalogDeliveryPackage.RELEASE_BASE+tag+"/"+name;
            JSONArray assets=release.optJSONArray("assets");
            for(int j=0;assets!=null&&j<assets.length();j++){
                JSONObject asset=assets.optJSONObject(j);
                if(asset==null||!name.equals(asset.optString("name"))||!url.equals(asset.optString("browser_download_url")))continue;
                long size=asset.optLong("size");
                if(size>0&&size<=128L*1024*1024)best=new AppRelease(patch,version,url,size);
            }
        }
        if(best==null)throw new IOException("No supported Android release");
        return best;
    }
}
