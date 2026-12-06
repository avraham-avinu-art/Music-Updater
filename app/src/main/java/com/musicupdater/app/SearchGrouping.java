package com.musicupdater.app;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteStatement;
import org.json.JSONObject;
import org.json.JSONException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * One representative per strongly matching recording, across the complete
 * search membership. The old exact group_key missed different spellings and
 * source aliases. The scratch index keeps IDs/keys on disk and only a small
 * cache of decoded anchors in RAM. No network or audio reads are performed.
 */
final class SearchGrouping {
    private static final String KEYS="native_search_match_scratch";
    private static final String CLUSTERS="native_search_cluster_scratch";
    private static final int CACHE_LIMIT=16;
    private SearchGrouping(){}
    private static final class Anchor {
        final MusicIdentity.Profile profile;
        final long duration;
        Anchor(Song song,MusicIdentity.Profile profile){this.profile=profile;duration=song.durationMs;}
    }
    private static String slots(int count){return String.join(",",Collections.nCopies(count,"?"));}
    private static String sourceOrder(AppSettings settings){
        StringBuilder sql=new StringBuilder("CASE s.source");
        int rank=0;
        for(String source:settings.sourceOrder){
            if(java.util.Arrays.asList("nigun","news","bot","shmil","drive").contains(source))
                sql.append(" WHEN '").append(source).append("' THEN ").append(rank++);
        }
        return sql.append(" ELSE 100 END").toString();
    }
    private static String exactAnchor(SQLiteDatabase db,List<String> keys){
        if(keys.isEmpty())return "";
        try(Cursor c=db.rawQuery("SELECT anchor FROM "+KEYS+" WHERE match_key IN ("+slots(keys.size())+") ORDER BY ordinal,anchor LIMIT 1",keys.toArray(new String[0]))){
            return c.moveToFirst()?c.getString(0):"";
        }
    }
    private static String metadataAnchor(SQLiteDatabase db,Set<String> artistKeys,Set<String> titleKeys,MusicIdentity.Profile profile,long duration,Map<String,Anchor> cache){
        if(artistKeys.isEmpty()||titleKeys.isEmpty())return "";
        List<String> args=new ArrayList<>(artistKeys);
        args.addAll(titleKeys);
        // Match the anchor, not an arbitrary member. This prevents transitive
        // chains of approximate titles from hiding a genuinely different song.
        // Intersect artist and title hints on disk. Without this condition a
        // search for a prolific artist repeatedly decodes every earlier title.
        // The final duration and STRONG checks below remain authoritative.
        try(Cursor c=db.rawQuery("SELECT k.anchor,r.json FROM "+KEYS+" k JOIN search_results r ON r.id=k.anchor WHERE k.match_key IN ("+slots(artistKeys.size())+")"
                +" AND EXISTS (SELECT 1 FROM "+KEYS+" t WHERE t.anchor=k.anchor AND t.match_key IN ("+slots(titleKeys.size())+"))"
                +" GROUP BY k.anchor ORDER BY MIN(k.ordinal),k.anchor",args.toArray(new String[0]))){
            while(c.moveToNext()){
                String id=c.getString(0);Anchor anchor=cache.get(id);
                if(anchor==null)try{
                    Song song=Song.fromJson(new JSONObject(c.getString(1)));
                    anchor=new Anchor(song,CatalogAnalysis.profile(song));cache.put(id,anchor);
                }catch(JSONException malformed){continue;}
                if(DuplicateDetector.compatibleDuration(duration,anchor.duration)
                        && MusicIdentity.compare(profile,anchor.profile).automaticMatch())return id;
            }
        }
        return "";
    }
    private static void putKey(SQLiteStatement put,String key,String anchor,int ordinal){
        put.clearBindings();put.bindString(1,key);put.bindString(2,anchor);put.bindLong(3,ordinal);put.executeInsert();
    }
    static int build(SQLiteDatabase db,String query,AppSettings settings,String destination){
        if(query.isEmpty())return 0;
        // Scratch tables are rebuilt atomically inside Store's transaction.
        db.execSQL("DROP TABLE IF EXISTS "+KEYS);
        db.execSQL("DROP TABLE IF EXISTS "+CLUSTERS);
        db.execSQL("CREATE TABLE "+KEYS+" (match_key TEXT NOT NULL,anchor TEXT NOT NULL,ordinal INTEGER NOT NULL,PRIMARY KEY(match_key,anchor)) WITHOUT ROWID");
        db.execSQL("CREATE INDEX native_search_match_anchor ON "+KEYS+"(anchor,match_key)");
        db.execSQL("CREATE TABLE "+CLUSTERS+" (id TEXT PRIMARY KEY,anchor TEXT NOT NULL,ordinal INTEGER NOT NULL)");
        db.execSQL("CREATE INDEX native_search_cluster_anchor ON "+CLUSTERS+"(anchor,ordinal)");
        Map<String,Anchor> cache=new LinkedHashMap<String,Anchor>(CACHE_LIMIT,0.75f,true){
            @Override protected boolean removeEldestEntry(Map.Entry<String,Anchor> entry){return size()>CACHE_LIMIT;}
        };
        int count=0;
        try{
            try(Cursor candidates=db.rawQuery("SELECT r.id,r.json FROM search_results r JOIN songs s ON s.id=r.id WHERE r.query=? ORDER BY "+sourceOrder(settings)+",r.sort_date DESC,r.id",new String[]{query});
                SQLiteStatement put=db.compileStatement("INSERT OR IGNORE INTO "+KEYS+"(match_key,anchor,ordinal) VALUES(?,?,?)");
                SQLiteStatement member=db.compileStatement("INSERT INTO "+CLUSTERS+"(id,anchor,ordinal) VALUES(?,?,?)")){
                int ordinal=0;
                while(candidates.moveToNext()){
                    Song song;
                    try{song=Song.fromJson(new JSONObject(candidates.getString(1)));}catch(JSONException malformed){continue;}
                    if(!candidates.getString(0).equals(song.id)||!Store.sourceEnabledForSong(settings,song.source,song.driveSourceId))continue;
                    int order=ordinal++;
                    List<String> exact=UpdateQueue.exactKeys(song);
                    String anchor=exactAnchor(db,exact);
                    MusicIdentity.Profile profile=null;Set<String> artistKeys=Collections.emptySet(),titleKeys=Collections.emptySet();
                    if(anchor.isEmpty()&&!"content".equals(settings.duplicateMode)){
                        profile=CatalogAnalysis.profile(song);artistKeys=MusicIdentity.candidateArtistKeys(profile);
                        titleKeys=MusicIdentity.candidateTitleKeys(profile);
                        anchor=metadataAnchor(db,artistKeys,titleKeys,profile,song.durationMs,cache);
                    }
                    if(anchor.isEmpty()){
                        anchor=song.id;
                        if(profile!=null){
                            if(!artistKeys.isEmpty()&&!titleKeys.isEmpty()){
                                cache.put(anchor,new Anchor(song,profile));
                                for(String key:artistKeys)putKey(put,key,anchor,order);
                                for(String key:titleKeys)putKey(put,key,anchor,order);
                            }
                        }
                    }
                    for(String key:exact)putKey(put,key,anchor,order);
                    member.clearBindings();member.bindString(1,song.id);member.bindString(2,anchor);member.bindLong(3,order);member.executeInsert();
                }
            }
            cache.clear();
            try(Cursor rows=db.rawQuery("SELECT c.anchor,r.json FROM "+CLUSTERS+" c JOIN search_results r ON r.id=c.id WHERE c.anchor IN (SELECT anchor FROM "+CLUSTERS+" GROUP BY anchor HAVING COUNT(*)>1) ORDER BY c.anchor,c.ordinal",null);
                SQLiteStatement insert=db.compileStatement("INSERT INTO "+destination+"(id,representative,priority) VALUES(?,?,?)")){
                String anchor=null;List<Song> group=new ArrayList<>();
                while(rows.moveToNext()){
                    String next=rows.getString(0);
                    if(!next.equals(anchor)){count+=persist(group,settings,insert);group.clear();anchor=next;}
                    try{group.add(Song.fromJson(new JSONObject(rows.getString(1))));}catch(JSONException malformed){}
                }
                count+=persist(group,settings,insert);
            }
            return count;
        }finally{
            db.execSQL("DROP TABLE IF EXISTS "+CLUSTERS);
            db.execSQL("DROP TABLE IF EXISTS "+KEYS);
        }
    }
    private static int persist(List<Song> group,AppSettings settings,SQLiteStatement insert){
        if(group.size()<2)return 0;
        Song representative=UpdateQueue.preferredRepresentative(group,settings);
        int priority=0;
        for(Song song:group)if(song!=representative){
            insert.clearBindings();insert.bindString(1,song.id);insert.bindString(2,representative.id);
            insert.bindLong(3,priority++);insert.executeInsert();
        }
        return priority;
    }
}
