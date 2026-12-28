package com.musicupdater.app;

import java.io.*;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;
import org.json.*;

final class WindowsUpdates {
    private WindowsUpdates(){}
    private static final String REPO="avraham-avinu-art/Music-Updater";
    private static final Pattern TAG=Pattern.compile("windows-preview-([1-9][0-9]{0,7})");
    static int installed(){
        String version=WindowsView.tr("desktop_version");
        if(!version.matches("0\\.[1-9][0-9]{0,7}"))throw new IllegalStateException("Unknown installer version");
        return Integer.parseInt(version.substring(2));
    }
    static int latest(JSONArray releases){
        int newest=0;
        for(int i=0;i<releases.length();i++){
            JSONObject release=releases.getJSONObject(i);
            var match=TAG.matcher(release.optString("tag_name"));
            if(!match.matches()||release.optBoolean("draft",true))continue;
            JSONArray assets=release.optJSONArray("assets");
            if(assets==null)continue;
            for(int j=0;j<assets.length();j++){
                var file=assets.getJSONObject(j);
                if("MusicUpdater-Setup-x64.exe".equals(file.optString("name"))
                        &&"uploaded".equals(file.optString("state"))&&file.optLong("size")>0)
                    newest=Math.max(newest,Integer.parseInt(match.group(1)));
            }
        }
        return newest;
    }
    static int check(BooleanSupplier stop)throws IOException{
        ByteArrayOutputStream data=new ByteArrayOutputStream();
        WindowsCatalog.transfer("https://api.github.com/repos/"+REPO+"/releases?per_page=30",data,4194304,stop);
        int version=latest(new JSONArray(data.toString(StandardCharsets.UTF_8)));
        if(version==0)throw new IOException("No installer");
        return version;
    }
    static URI release(int version){
        return URI.create("https://github.com/"+REPO+"/releases/tag/windows-preview-"+version);
    }
}
