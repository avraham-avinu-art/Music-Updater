package com.musicupdater.app;

import android.content.Context;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.*;
import org.json.*;

final class PortableBackup {
    static final int SETTINGS=0,SEARCHES=1,SITES=2;
    private static final String MAGIC="MusicUpdater/1/";
    private static final String[] FIELDS="wifiOnly chargingOnly sourceNigun sourceNews sourceBot sourceShmil driveRecursive driveAlbums completeAlbums includeArchives extractArchives removeExtractedArchive windowStart windowEnd dateMode dateFrom dateTo dateCalendar folderMode theme textScale displayScale listDensity sourceOrder freshUpdatesPolicy excludedTitleWords quotaMode monthlyLimitMb quotaResetDay generalQuotaMode generalMonthlyLimitMb generalQuotaResetDay maxFileMb deferFileMb updateDays scanIntervalMinutes fallbackDownload fallbackPlayback duplicateAudio filterDuplicates duplicateLevel lookupSearchSizes lookupUpdateDetails catalogAuto searchPageSize searchRetention preferSmaller parallelDownloads duplicatePriority dailyLimitMb lookbackDays".split(" ");
    static JSONObject preferences(JSONObject raw)throws Exception{
        JSONObject values=new JSONObject();
        for(String k:FIELDS)if(raw.has(k))values.put(k,raw.get(k));
        if(values.length()==0)throw new IOException();
        return values;
    }
    // A typed sequence of bounded records. Never open an external database.
    private long remaining=256L*1024*1024;
    private void check(int size)throws IOException{
        if(size<1||size>2097152||(remaining-=size+4)<0)throw new IOException();
    }
    private DataInputStream in;
    private DataOutputStream out;
    void write(JSONObject obj)throws Exception{
        byte[] data=obj.toString().getBytes(StandardCharsets.UTF_8);
        check(data.length);out.writeInt(data.length);out.write(data);
    }
    JSONObject read()throws Exception{
        int size=in.readInt();
        if(size==0){if(in.read()!=-1)throw new IOException();return null;}
        check(size);byte[] data=new byte[size];in.readFully(data);
        return new JSONObject(new String(data,StandardCharsets.UTF_8));
    }
    void exportFile(Context ctx,int kind,OutputStream dest)throws Exception{
        exportFile(ctx,kind,dest,AppSettings.load(ctx));
    }
    void exportFile(Context ctx,int kind,OutputStream dest,AppSettings settings)throws Exception{
        try(DataOutputStream stream=new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(dest)))){
            out=stream;out.writeUTF(MAGIC+kind);
            if(kind==SETTINGS){
                JSONArray sites=new JSONArray();
                for(PersonalSite site:settings.personalSites)
                    sites.put(new JSONObject().put("name",site.name).put("url",site.url));
                write(preferences(settings.toJson()).put("sites",sites));
            }
            else if(kind==SEARCHES)Store.get(ctx).exportLists(this);
            else throw new IOException();
            out.writeInt(0);
        }
    }
    private static void mergeSites(Context ctx,JSONObject values,List<PersonalSite> sites,SettingsSink sink)throws Exception{
        synchronized(App.SETTINGS_LOCK){
            AppSettings current=AppSettings.load(ctx);
            for(PersonalSite site:sites)if(current.site(site.id)==null)
                current.personalSites.add(new PersonalSite(site.url,false,site.name));
            sink.apply(values.put("personalSites",PersonalSite.encode(current.personalSites)));
        }
    }
    interface SettingsSink { void apply(JSONObject values)throws Exception; }
    void importFile(Context ctx,int kind,InputStream file,SettingsSink sink)throws Exception{
        try(DataInputStream stream=new DataInputStream(new BufferedInputStream(new GZIPInputStream(file)))){
            in=stream;
            String type=in.readUTF();
            // Older releases exported sites separately. Allow restoring those
            // files through Settings without offering a third export type.
            if(kind==SETTINGS&&(MAGIC+SITES).equals(type))kind=SITES;
            if(!(MAGIC+kind).equals(type))throw new IOException();
            if(kind==SEARCHES){Store.get(ctx).importLists(this);return;}
            JSONObject header=read();
            if(header==null)throw new IOException();
            if(kind==SETTINGS){
                JSONObject values=preferences(header);
                if(read()!=null)throw new IOException();
                if(!header.has("sites"))sink.apply(values);
                else mergeSites(ctx,values,PersonalSite.parse(header.getJSONArray("sites")),sink);
            }else if(kind==SITES){
                List<PersonalSite> sites=PersonalSite.parse(header.getJSONArray("sites"));
                SearchArchive.get(ctx).importSites(this,sites);
                mergeSites(ctx,new JSONObject(),sites,sink);
            }else throw new IOException();
        }
    }
    private static final String[] HEAD="name query ordering search_state sources".split(" ");
    private static final String[] ROW="id json query position handled_sequence sort_title sort_artist sort_album sort_date sort_size sort_duration group_key source published published_end archive_month".split(" ");
    private JSONObject record(Cursor c,String[] keys)throws Exception{
        JSONObject obj=new JSONObject();
        for(String key:keys)obj.put(key,c.getString(c.getColumnIndexOrThrow(key)));
        return obj;
    }
    void exportLists(SQLiteDatabase db)throws Exception{
        try(Cursor lists=db.rawQuery("SELECT * FROM saved_lists ORDER BY list_id",null)){
            while(lists.moveToNext()){
                write(record(lists,HEAD));
                try(Cursor rows=db.query("saved_rows",ROW,"list_id=?",new String[]{lists.getString(lists.getColumnIndexOrThrow("list_id"))},null,null,"position")){
                    while(rows.moveToNext())write(record(rows,ROW));
                }
            }
        }
    }
    void importLists(SQLiteDatabase db)throws Exception{
        Set<String> names=new HashSet<>();
        try(Cursor c=db.rawQuery("SELECT name FROM saved_lists",null)){while(c.moveToNext())names.add(c.getString(0));}
        long list=-1;String query="";int rows=0;
        for(JSONObject obj;(obj=read())!=null;){
            ContentValues fields=new ContentValues();
            if(obj.has("name")){
                if(list!=-1&&rows==0)throw new IOException();
                String name=SavedSearches.suggestion(obj.getString("name"),names);
                query=obj.getString("query");
                JSONObject state=new JSONObject(obj.getString("search_state"));
                if(name.isEmpty()||query.isEmpty()||!query.equals(state.getString("query"))||"running".equals(state.optString("status")))throw new IOException();
                new JSONArray(obj.getString("sources"));
                for(String key:HEAD)fields.put(key,obj.getString(key));
                names.add(name);fields.put("name",name);
                list=db.insertOrThrow("saved_lists",null,fields);rows=0;
            }else{
                if(list<0||!query.equals(obj.getString("query")))throw new IOException();
                Song song=Song.fromJson(new JSONObject(obj.getString("json")));
                if(song.id.isEmpty()||!song.id.equals(obj.getString("id"))||!song.source.equals(obj.getString("source")))throw new IOException();
                if(!song.url.isEmpty())NetClient.validatedUrl(song.url);
                for(String key:ROW)fields.put(key,obj.getString(key));
                fields.put("list_id",list);db.insertOrThrow("saved_rows",null,fields);rows++;
            }
        }
        if(list!=-1&&rows==0)throw new IOException();
    }
}
