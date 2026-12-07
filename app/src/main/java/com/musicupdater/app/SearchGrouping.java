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
    private static int preparedOnly(SQLiteDatabase db,String query,AppSettings settings,String destination,String prefix,boolean exactOnly){
        // Prepared public rows are the only ones with a valid stamp. Drive
        // and any other unresolved rows take the explicit eligibility path.
        List<String> sources=new ArrayList<>();
        for(String source:new String[]{"nigun","news","bot","shmil"})if(settings.sourceEnabled(source))sources.add("'"+source+"'");
        if(sources.isEmpty())return 0;
        String tail="substr(r.group_key,"+(prefix.length()+1)+")";
        String group=exactOnly?"substr("+tail+",instr("+tail+",':')+1)":"substr("+tail+",1,instr("+tail+",':')-1)";
        String sql="WITH ready AS (SELECT r.id,r.sort_date AS date,"+sourceOrder(settings)+" AS rank,"+group+" AS group_id FROM search_results r JOIN songs s ON r.id=s.id WHERE r.query=? AND s.source IN ("+String.join(",",sources)+"))"
                +" SELECT ready.group_id,r.json FROM ready JOIN search_results r ON r.id=ready.id AND r.query=? WHERE ready.group_id IN (SELECT group_id FROM ready GROUP BY group_id HAVING COUNT(*)>1) ORDER BY ready.group_id,ready.rank,ready.date DESC,ready.id";
        int count=0;
        try(Cursor rows=db.rawQuery(sql,new String[]{query,query});
            SQLiteStatement insert=db.compileStatement("INSERT INTO "+destination+"(id,representative,priority) VALUES(?,?,?)")){
            String key=null;List<Song> songs=new ArrayList<>();
            while(rows.moveToNext()){
                String next=rows.getString(0);
                if(!next.equals(key)){count+=persist(songs,settings,insert);songs.clear();key=next;}
                try{songs.add(Song.fromJson(new JSONObject(rows.getString(1))));}catch(JSONException malformed){}
            }
            count+=persist(songs,settings,insert);
        }
        android.util.Log.i("MusicUpdater","SEARCH_DUPLICATES prepared-only hidden="+count);
        return count;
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
                        && MusicIdentity.compare(profile,anchor.profile).automaticMatch()
                        && compatibleMembers(db,id,profile,duration))return id;
            }
        }
        return "";
    }
    private static boolean compatibleMembers(SQLiteDatabase db,String anchor,MusicIdentity.Profile profile,long duration){
        try(Cursor c=db.rawQuery("SELECT r.json FROM "+CLUSTERS+" g JOIN search_results r ON r.id=g.id WHERE g.anchor=? AND g.id<>?",new String[]{anchor,anchor})){
            while(c.moveToNext())try{
                Song song=Song.fromJson(new JSONObject(c.getString(0)));
                if(!DuplicateDetector.compatibleDuration(duration,song.durationMs)
                        ||!MusicIdentity.compare(profile,CatalogAnalysis.profile(song)).automaticMatch())return false;
            }catch(JSONException malformed){return false;}
        }
        return true;
    }
    private static void putKey(SQLiteStatement put,String key,String anchor,int ordinal){
        put.clearBindings();put.bindString(1,key);put.bindString(2,anchor);put.bindLong(3,ordinal);put.executeInsert();
    }
    static int build(SQLiteDatabase db,String query,AppSettings settings,String destination){
        if(query.isEmpty())return 0;
        String prefix=PreparedDuplicates.prefix();
        boolean exactOnly="content".equals(settings.duplicateMode);
        boolean unresolved;
        try(Cursor c=db.rawQuery("SELECT 1 FROM search_results WHERE query=? AND group_key NOT LIKE ? LIMIT 1",new String[]{query,prefix+"%"})){
            unresolved=c.moveToFirst();
        }
        if(!unresolved&&!PreparedDuplicates.generation().isEmpty())return preparedOnly(db,query,settings,destination,prefix,exactOnly)+(exactOnly?0:mergeBotRecordings(db,query,settings,destination));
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
            // Known groups are installed first; only unresolved rows can
            // trigger comparisons against the prepared candidate groups.
            Map<String,String> preparedAnchors=new java.util.HashMap<>();
            try(Cursor candidates=db.rawQuery("SELECT r.id,r.json,r.group_key FROM search_results r JOIN songs s ON s.id=r.id WHERE r.query=? ORDER BY CASE WHEN r.group_key LIKE ? THEN 0 ELSE 1 END,"+sourceOrder(settings)+",r.sort_date DESC,r.id",new String[]{query,prefix+"%"});
                SQLiteStatement put=db.compileStatement("INSERT OR IGNORE INTO "+KEYS+"(match_key,anchor,ordinal) VALUES(?,?,?)");
                SQLiteStatement member=db.compileStatement("INSERT INTO "+CLUSTERS+"(id,anchor,ordinal) VALUES(?,?,?)")){
                int ordinal=0;
                while(candidates.moveToNext()){
                    Song song;
                    try{song=Song.fromJson(new JSONObject(candidates.getString(1)));}catch(JSONException malformed){continue;}
                    if(!candidates.getString(0).equals(song.id)||!Store.sourceEnabledForSong(settings,song.source,song.driveSourceId))continue;
                    int order=ordinal++;
                    List<String> exact=UpdateQueue.exactKeys(song);
                    String ready=PreparedDuplicates.groupFromKey(candidates.getString(2),exactOnly);
                    String anchor=ready.isEmpty()?exactAnchor(db,exact):preparedAnchors.getOrDefault(ready,"");
                    MusicIdentity.Profile profile=null;Set<String> artistKeys=Collections.emptySet(),titleKeys=Collections.emptySet();
                    if(anchor.isEmpty()&&!exactOnly){
                        profile=CatalogAnalysis.profile(song);artistKeys=MusicIdentity.candidateArtistKeys(profile);
                        titleKeys=MusicIdentity.candidateTitleKeys(profile);
                        if(ready.isEmpty())anchor=metadataAnchor(db,artistKeys,titleKeys,profile,song.durationMs,cache);
                    }
                    if(anchor.isEmpty()){
                        anchor=song.id;
                        if(!ready.isEmpty())preparedAnchors.put(ready,anchor);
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
            cache.clear();preparedAnchors.clear();
            try(Cursor rows=db.rawQuery("SELECT c.anchor,r.json FROM "+CLUSTERS+" c JOIN search_results r ON r.id=c.id JOIN songs s ON s.id=r.id WHERE c.anchor IN (SELECT anchor FROM "+CLUSTERS+" GROUP BY anchor HAVING COUNT(*)>1) ORDER BY c.anchor,"+sourceOrder(settings)+",r.sort_date DESC,r.id",null);
                SQLiteStatement insert=db.compileStatement("INSERT INTO "+destination+"(id,representative,priority) VALUES(?,?,?)")){
                String anchor=null;List<Song> group=new ArrayList<>();
                while(rows.moveToNext()){
                    String next=rows.getString(0);
                    if(!next.equals(anchor)){count+=persist(group,settings,insert);group.clear();anchor=next;}
                    try{group.add(Song.fromJson(new JSONObject(rows.getString(1))));}catch(JSONException malformed){}
                }
                count+=persist(group,settings,insert);
            }
            if(!exactOnly)count+=mergeBotRecordings(db,query,settings,destination);
            android.util.Log.i("MusicUpdater","SEARCH_DUPLICATES unresolved-fallback hidden="+count);
            return count;
        }finally{
            db.execSQL("DROP TABLE IF EXISTS "+CLUSTERS);
            db.execSQL("DROP TABLE IF EXISTS "+KEYS);
        }
    }

    /** The prebuilt group IDs can split a Bot recording when the structured
     * artist/title is short or metadata was enriched at different times.
     * Only supplement smart display grouping with exact names AND measured
     * duration. Different performances or unknown duration are not silently
     * collapsed. Keep every physical recording as an alternate. */
    private static int mergeBotRecordings(SQLiteDatabase db,String query,AppSettings settings,String destination){
        if(!settings.sourceBot)return 0;
        Map<String,List<Song>> candidates=new LinkedHashMap<>();
        String sql="SELECT r.sort_title,r.sort_artist,r.json FROM search_results r JOIN songs s ON r.id=s.id"
                +" WHERE r.query=? AND s.source='bot' AND r.sort_title<>'' AND r.sort_artist<>''"
                +" AND (r.sort_title,r.sort_artist) IN (SELECT x.sort_title,x.sort_artist FROM search_results x JOIN songs y ON x.id=y.id"
                +" WHERE x.query=? AND y.source='bot' GROUP BY x.sort_title,x.sort_artist HAVING COUNT(*)>1)"
                +" ORDER BY r.sort_title,r.sort_artist,r.id";
        try(Cursor rows=db.rawQuery(sql,new String[]{query,query})){
            while(rows.moveToNext())try{
                Song song=Song.fromJson(new JSONObject(rows.getString(2)));
                if(song.durationMs<=0||song.artist.isEmpty()||song.title.isEmpty())continue;
                String key=rows.getString(0)+"\u001f"+rows.getString(1);
                candidates.computeIfAbsent(key,k->new ArrayList<>()).add(song);
            }catch(JSONException malformed){}
        }
        int added=0;
        try(SQLiteStatement insert=db.compileStatement("INSERT INTO "+destination+"(id,representative,priority) VALUES(?,?,?)")){
            for(List<Song> bucket:candidates.values())for(int i=0;i<bucket.size();i++)for(int j=i+1;j<bucket.size();j++){
                Song a=bucket.get(i),b=bucket.get(j);
                if(Math.abs(a.durationMs-b.durationMs)>1500)continue;
                String left=representative(db,destination,a.id),right=representative(db,destination,b.id);
                if(left.equals(right))continue;
                List<Song> first=cluster(db,query,destination,left),second=cluster(db,query,destination,right);
                if(first.isEmpty()||second.isEmpty()||!compatibleBotClusters(first,second))continue;
                db.delete(destination,"representative IN (?,?)",new String[]{left,right});
                first.addAll(second);
                persist(first,settings,insert);
                added++;
            }
        }
        if(added>0)android.util.Log.i("MusicUpdater","SEARCH_DUPLICATES bot-duration bridge="+added);
        return added;
    }
    private static String representative(SQLiteDatabase db,String destination,String id){
        try(Cursor c=db.rawQuery("SELECT representative FROM "+destination+" WHERE id=?",new String[]{id})){return c.moveToFirst()?c.getString(0):id;}
    }
    private static List<Song> cluster(SQLiteDatabase db,String query,String destination,String rep){
        List<Song> songs=new ArrayList<>();
        try(Cursor c=db.rawQuery("SELECT json FROM search_results WHERE query=? AND (id=? OR id IN (SELECT id FROM "+destination+" WHERE representative=?))",new String[]{query,rep,rep})){
            while(c.moveToNext())try{songs.add(Song.fromJson(new JSONObject(c.getString(0))));}catch(JSONException malformed){return Collections.emptyList();}
        }
        return songs;
    }
    private static boolean compatibleBotClusters(List<Song> a,List<Song> b){
        for(Song left:a)for(Song right:b){
            if(left.durationMs>0&&right.durationMs>0&&Math.abs(left.durationMs-right.durationMs)>1500)return false;
            MusicIdentity.Profile l=CatalogAnalysis.profile(left),r=CatalogAnalysis.profile(right);
            if(!l.versions.equals(r.versions))return false;
            String la=MusicIdentity.normalize(left.album),ra=MusicIdentity.normalize(right.album);
            if(!la.isEmpty()&&!ra.isEmpty()&&!la.equals(ra))return false;
        }
        return true;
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
