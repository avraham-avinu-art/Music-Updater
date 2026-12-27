package com.musicupdater.app;

import android.content.Context;
import java.io.IOException;
import java.util.*;

final class DriveAccess {
    private static final String FILES = "https://www.googleapis.com/drive/v3/files/";
    private DriveAccess() {}

    static String account(Context context,String folder) {
        if(context==null || folder==null || !folder.matches("drive:[a-zA-Z0-9_-]{10,200}"))return "";
        return context.getSharedPreferences("drive-accounts",Context.MODE_PRIVATE).getString(folder,"");
    }

    static void bind(Context context,String folder,String name) {
        context.getSharedPreferences("drive-accounts",Context.MODE_PRIVATE).edit().putString(folder,name).apply();
    }

    static String folderUrl(DriveSource source) {
        return FILES+source.folderId()+"?supportsAllDrives=true&fields=id,mimeType,trashed,capabilities(canListChildren)";
    }

    static boolean readable(DriveSource source,org.json.JSONObject metadata) {
        org.json.JSONObject rights=metadata.optJSONObject("capabilities");
        return source.folderId().equals(metadata.optString("id"))
                && "application/vnd.google-apps.folder".equals(metadata.optString("mimeType"))
                && !metadata.optBoolean("trashed") && rights!=null && rights.optBoolean("canListChildren");
    }

    static String media(String file) throws IOException {
        if(file==null || !file.matches("[a-zA-Z0-9_-]{10,200}"))throw new IOException(AppText.drive_account_error);
        return FILES+file+"?alt=media&supportsAllDrives=true";
    }

    static String source(Context context,Song song) {
        return "drive".equals(song.source) && !account(context,song.driveSourceId).isEmpty()
                ?song.driveSourceId:song.source;
    }

    // Metadata probes are unauthenticated. Never submit a private link to a public viewer.
    static boolean skipPublicProbe(Context context,Song song) {
        return privateSource(source(context,song)) || !SiteAccount.profile(context,song.source).isEmpty();
    }

    static boolean privateSource(String source) {
        return source!=null && source.startsWith("drive:");
    }

    static boolean mediaAddress(String address) {
        if(address==null || !address.startsWith(FILES))return false;
        int query=address.indexOf('?');
        if(query<=FILES.length())return false;
        try{return media(address.substring(FILES.length(),query)).equals(address);}
        catch(IOException invalid){return false;}
    }

    static Map<String,String> headers(Context context,String source,String address) throws IOException {
        return headers(context,source,address,"");
    }

    static Map<String,String> headers(Context context,String source,String address,String key) throws IOException {
        if(!privateSource(source))return SiteAccount.headers(context,source,address);
        if(!mediaAddress(address))throw new IOException(AppText.drive_account_error);
        Map<String,String> result=new HashMap<>();
        if(key!=null && key.matches("[a-zA-Z0-9_-]{10,200}")){
            String file=address.substring(FILES.length(),address.indexOf('?'));
            result.put("X-Goog-Drive-Resource-Keys",file+"/"+key);
        }
        result.put("Authorization",DriveOAuth.authorization(context,source));
        return result;
    }
}
