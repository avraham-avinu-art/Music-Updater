package com.musicupdater.app;

import org.json.JSONArray;
import org.json.JSONException;
import java.util.ArrayList;
import java.util.List;

/** Only explicit bookmarks. Never store results, headers, credentials or playback URLs. */
final class SavedSearches {
    private SavedSearches() {}
    static List<String> read(String encoded){
        List<String> keys=new ArrayList<>();
        try {
            JSONArray data=new JSONArray(encoded);
            for(int i=0;i<data.length();i++){
                Object row=data.opt(i);
                if(!(row instanceof String))continue;
                try {
                    String key=SongSearch.validateRequestKey((String)row);
                    if(!keys.contains(key))keys.add(key);
                }catch(UserMessage.Input ignored){ /* Keep other valid entries readable. */ }
            }
        }catch(JSONException ignored){ /* Unreadable preferences contain no usable list. */ }
        return keys;
    }
    static String update(String encoded,String value,boolean remove){
        String key=SongSearch.validateRequestKey(value);
        List<String> keys=read(encoded);
        keys.remove(key);
        if(!remove)keys.add(0,key);
        return new JSONArray(keys).toString();
    }
}
