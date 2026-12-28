package com.musicupdater.app;

import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;
import org.json.*;

/** Public ShirBot name index. Treat the serial as a lookup key, never as proof
 * that the recording or its searchable fields are unchanged. */
final class BotSearchDelta {
    private static final Pattern SERIAL=Pattern.compile("[0-9]{1,12}");
    private static final Pattern ID=Pattern.compile("[0-9a-f]{32}");
    private final Map<String,JSONArray> pending=new LinkedHashMap<>();
    private final List<String> artists=new ArrayList<>(), albums=new ArrayList<>(), labels=new ArrayList<>();
    private final Set<String> months=new HashSet<>();
    private final String revision;
    private byte[] responseDigest;
    void rememberDigest(byte[] digest){responseDigest=digest.clone();}
    boolean unchanged(byte[] digest){return Arrays.equals(responseDigest,digest);}
    final int total;
    BotSearchDelta(JSONObject index,BooleanSupplier stop) throws Exception {
        revision=index.getString("revision");
        if(!revision.matches("[a-zA-Z0-9_-]{1,100}"))throw new IllegalArgumentException();
        JSONArray people=index.getJSONArray("artists"),releases=index.getJSONArray("albums"),
                periods=index.getJSONArray("months"),rows=index.getJSONArray("songs");
        for(int i=0;i<people.length();i++)artists.add(people.getJSONArray(i).getString(0));
        for(int i=0;i<periods.length();i++)months.add(periods.getJSONArray(i).getString(0));
        for(int i=0;i<releases.length();i++){
            String album=releases.getString(i);
            albums.add(album);
            labels.add(months.contains(album)?"":Song.albumLabel(album));
        }
        total=rows.length();
        if(total==0)throw new IllegalArgumentException();
        // As in the two-feed search, recent entries take priority over older aliases.
        List<JSONArray> historical=new ArrayList<>();
        for(int i=total-1;i>=0;i--){
            if((i&127)==0)NetClient.checkCancelled(stop);
            JSONArray row=rows.getJSONArray(i);
            String serial=row.getString(0);
            if(!SERIAL.matcher(serial).matches()||!ID.matcher(row.getString(5)).matches()
                    ||row.getString(1).trim().isEmpty()||row.getInt(2)<0||row.getInt(2)>=albums.size()
                    ||row.getInt(3)<0||row.getInt(3)>=artists.size())
                throw new IllegalArgumentException();
            if(dated(row))add(row);else historical.add(row);
        }
        for(JSONArray row:historical)add(row);
    }
    private void add(JSONArray row)throws JSONException{
        if(pending.put("s:"+row.getString(0),row)!=null)throw new IllegalArgumentException();
    }
    void check(String key,JSONObject stored) throws JSONException {
        checkFields(key,stored.optString("botIdentity"),stored.optString("archiveMonthLabel"),
                stored.optString("artist"),stored.optString("album"),stored.optString("title"),
                stored.optString("sourceTitle"),stored.optString("fileName"));
    }
    void checkFields(String key,String botIdentity,String archiveMonthLabel,String artist,String albumName,
                     String storedTitle,String sourceTitle,String fileName) throws JSONException {
        JSONArray row=pending.get(key);
        if(row==null||!row.getString(5).equals(botIdentity))return;
        int album=row.getInt(2);
        String month=months.contains(albums.get(album))?albums.get(album):"";
        if(!month.equals(archiveMonthLabel))return;
        String title=row.getString(1);
        if(artists.get(row.getInt(3)).equals(artist)
                &&labels.get(album).equals(albumName)
                &&(title.equals(storedTitle)||title.equals(sourceTitle))){
            pending.remove(key);
            return;
        }
        // The catalog may have separated a singer credit from the title.
        // Only discard it if the exact search inputs still agree after that same cleanup.
        Song song=SourceRepository.botSong(item(row));
        if(song==null)return;
        if(!month.isEmpty())song.album="";
        CatalogRecordPolicy.normalize(song);
        if(SongSearch.sameDocumentInputs(song,storedTitle,artist,albumName,sourceTitle,fileName))pending.remove(key);
    }
    int size(){return pending.size();}
    Collection<JSONArray> rows(){return pending.values();}
    JSONObject item(JSONArray row) throws JSONException {
        return new JSONObject().put("serial",row.getString(0)).put("name",row.getString(1))
                .put("album",albums.get(row.getInt(2))).put("singer",artists.get(row.getInt(3)))
                .put("botRevision",revision).put("botIdentity",row.getString(5));
    }
    boolean dated(JSONArray row)throws JSONException{return months.contains(albums.get(row.getInt(2)));}
}
