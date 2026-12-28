package com.musicupdater.app;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteStatement;
import org.json.JSONObject;
import org.json.JSONException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.HashSet;

/**
 * One representative per strongly matching recording, across the complete
 * search membership. The old exact group_key missed different spellings and
 * source aliases. Decoded rows are reused within a bounded budget. No network or audio reads are performed.
 */
final class SearchGrouping {
    private static final String ORDER="native_search_order_scratch";
    private SearchGrouping(){}
    private static String sourceOrder(AppSettings settings){
        StringBuilder sql=new StringBuilder("CASE s.source");
        int rank=0;
        for(String source:settings.scanOrder()){
            if(java.util.Arrays.asList("nigun","news","bot","shmil","drive").contains(source))
                sql.append(" WHEN '").append(source).append("' THEN ").append(rank++);
        }
        return sql.append(" ELSE 100 END").toString();
    }
    /**
     * Sort only compact identity/group columns, never the wide song JSON.
     * The table lives on the transaction's SQLite connection and is discarded
     * before it ends. CROSS JOIN forces ordered rowid iteration and primary-key
     * lookup of one song at a time, avoiding a second wide-row sort.
     */
    private static Cursor orderedRows(SQLiteDatabase db,String select,String[] args){
        db.execSQL("CREATE TEMP TABLE IF NOT EXISTS "+ORDER+" (ordinal INTEGER PRIMARY KEY,id TEXT NOT NULL,group_key TEXT NOT NULL)");
        db.execSQL("DELETE FROM temp."+ORDER);
        db.execSQL("INSERT INTO temp."+ORDER+"(id,group_key) "+select,args);
        return db.rawQuery("SELECT o.id,r.json,o.group_key FROM temp."+ORDER+" o CROSS JOIN search_results r ON r.id=o.id ORDER BY o.ordinal",null);
    }
    private static void clearOrder(SQLiteDatabase db){
        db.execSQL("DROP TABLE IF EXISTS temp."+ORDER);
    }
    private static int preparedOnly(SQLiteDatabase db,String query,AppSettings settings,String destination,String prefix,boolean exactOnly){
        // Prepared public rows are the only ones with a valid stamp. Drive
        // and any other unresolved rows take the explicit eligibility path.
        List<String> sources=new ArrayList<>();
        for(String source:new String[]{"nigun","news","bot","shmil"})sources.add("'"+source+"'");
        if(sources.isEmpty())return 0;
        String tail="substr(r.group_key,"+(prefix.length()+1)+")";
        String group=exactOnly?"substr("+tail+",instr("+tail+",':')+1)":"substr("+tail+",1,instr("+tail+",':')-1)";
        String sql="WITH ready AS (SELECT r.id,r.sort_date AS date,"+sourceOrder(settings)+" AS rank,"+group+" AS group_id FROM search_results r JOIN songs s ON r.id=s.id WHERE r.query=? AND s.source IN ("+String.join(",",sources)+"))"
                +" SELECT ready.id,ready.group_id FROM ready WHERE ready.group_id IN (SELECT group_id FROM ready GROUP BY group_id HAVING COUNT(*)>1) ORDER BY ready.group_id,ready.rank,ready.date DESC,ready.id";
        int count=0;
        try(Cursor rows=orderedRows(db,sql,new String[]{query});
            SQLiteStatement insert=db.compileStatement("INSERT INTO "+destination+"(id,representative,priority) VALUES(?,?,?)")){
            String key=null;List<Song> songs=new ArrayList<>();
            while(rows.moveToNext()){
                String next=rows.getString(2);
                if(!next.equals(key)){count+=persist(songs,settings,insert);songs.clear();key=next;}
                try{songs.add(Song.fromJson(new JSONObject(rows.getString(1))));}catch(JSONException malformed){}
            }
            count+=persist(songs,settings,insert);
        }finally{clearOrder(db);}
        android.util.Log.i("MusicUpdater","SEARCH_DUPLICATES prepared-only hidden="+count);
        return count;
    }
    static int build(SQLiteDatabase db,String query,AppSettings settings,String destination){
        if(query.isEmpty()||!settings.filterDuplicates)return 0;
        // Streaming publishes an empty page and then the first song before the
        // rest. Two indexed entries suffice to decide whether grouping is possible.
        try(Cursor pair=db.rawQuery("SELECT 1 FROM search_results WHERE query=? LIMIT 1 OFFSET 1",new String[]{query})){
            if(!pair.moveToFirst())return 0;
        }
        String prefix=PreparedDuplicates.prefix();
        // A retained search can still use its validated, generation-consistent
        // SQL keys. Never compare numeric group IDs across generations.
        try(Cursor c=db.rawQuery("SELECT group_key FROM search_results WHERE query=? AND group_key LIKE 'pd:%' LIMIT 1",new String[]{query})){
            if(c.moveToFirst()){
                String retained=PreparedDuplicates.generationFromKey(c.getString(0));
                if(!retained.isEmpty()){
                    String oldPrefix="pd:"+retained+":";
                    try(Cursor other=db.rawQuery("SELECT 1 FROM search_results WHERE query=? AND group_key NOT LIKE ? LIMIT 1",new String[]{query,oldPrefix+"%"})){
                        if(!other.moveToFirst())return preparedOnly(db,query,settings,destination,oldPrefix,"content".equals(settings.duplicateMode));
                    }
                }
            }
        }
        boolean exactOnly="content".equals(settings.duplicateMode);
        boolean unresolved;
        try(Cursor c=db.rawQuery("SELECT 1 FROM search_results WHERE query=? AND group_key NOT LIKE ? LIMIT 1",new String[]{query,prefix+"%"})){
            unresolved=c.moveToFirst();
        }
        if(!unresolved&&!PreparedDuplicates.generation().isEmpty())return preparedOnly(db,query,settings,destination,prefix,exactOnly);
        return ranked(db,query,settings,destination,exactOnly,512);
    }
    // Partition only by necessary candidate evidence. Hash collisions may put
    // extra rows in a partition but never decide recording identity.
    private static final class Partitions {
        final Map<String,Integer> exact=new HashMap<>();
        final Map<Integer,List<Integer>> artists=new HashMap<>(),titles=new HashMap<>();
        final List<Integer> parent=new ArrayList<>();
        int root(int n){
            while(parent.get(n)!=n){
                parent.set(n,parent.get(parent.get(n)));
                n=parent.get(n);
            }
            return n;
        }
        void join(int a,int b){
            int x=root(a),y=root(b);
            parent.set(Math.max(x,y),Math.min(x,y));
        }
        MusicIdentity.Profile add(Song song,String stamp,boolean exactOnly){
            int index=parent.size();parent.add(index);
            List<String> keys=UpdateQueue.exactKeys(song);
            if(!stamp.isEmpty())keys.add("stamp:"+stamp);
            for(String key:keys){
                Integer earlier=exact.putIfAbsent(key,index);
                if(earlier!=null)join(index,earlier);
            }
            if(exactOnly||CompressedFile.is(song))return null;
            MusicIdentity.Profile profile=CatalogAnalysis.profile(song);
            Set<Integer> possible=new HashSet<>();
            for(String key:CatalogDuplicateMatch.artistKeys(song,profile)){
                List<Integer> ids=artists.computeIfAbsent(key.hashCode(),unused->new ArrayList<>());
                possible.addAll(ids);ids.add(index);
            }
            for(String key:CatalogDuplicateMatch.titleKeys(song,profile)){
                List<Integer> ids=titles.computeIfAbsent(key.hashCode(),unused->new ArrayList<>());
                for(int id:ids)if(possible.contains(id))join(index,id);
                ids.add(index);
            }
            return profile;
        }
    }
    static int ranked(SQLiteDatabase db,String query,AppSettings settings,String destination,boolean exactOnly,int reuseLimit){
        return MusicIdentity.withBatchMatchers(()->rankedPass(db,query,settings,destination,exactOnly,reuseLimit));
    }
    private static int rankedPass(SQLiteDatabase db,String query,AppSettings settings,String destination,boolean exactOnly,int reuseLimit){
        String sql="SELECT r.id,r.group_key FROM search_results r JOIN songs s ON r.id=s.id WHERE r.query=? ORDER BY "
                +sourceOrder(settings)+",r.sort_date DESC,r.id";
        long started=BuildConfig.DEBUG?android.os.SystemClock.elapsedRealtime():0;
        int unprepared=0;
        Partitions parts=new Partitions();
        List<String> ids=new ArrayList<>();
        // The partition pass already decoded these rows. Keep a bounded prefix
        // only for this transaction. Large searches retain the disk fallback.
        Map<Song,MusicIdentity.Profile> profiles=new java.util.IdentityHashMap<>();
        Map<String,Song> decoded=new HashMap<>();
        Map<String,String> stamps=new HashMap<>();
        int budget=1024*1024;
        int count=0;
        List<Song> deferred=new ArrayList<>();
        boolean bounded=true;
        try{
            try(Cursor rows=orderedRows(db,sql,new String[]{query})){
                while(rows.moveToNext()){
                    PageRead.checkpoint();
                    Song song;
                    String json=rows.getString(1);
                    try{song=Song.fromJson(new JSONObject(json));}catch(JSONException malformed){continue;}
                    if(!rows.getString(0).equals(song.id)||!Store.retainedSearchSource(settings,song.source,song.driveSourceId))continue;
                    ids.add(song.id);
                    String stamp=PreparedDuplicates.groupFromKey(rows.getString(2),exactOnly);
                    if(stamp.isEmpty())unprepared++;
                    if(bounded && decoded.size()<reuseLimit && json.length()<=budget){
                        decoded.put(song.id,song);
                        deferred.add(song);
                        if(!stamp.isEmpty())stamps.put(song.id,stamp);
                        budget-=json.length();
                    }else{
                        if(bounded){
                            for(Song prior:deferred){
                                PageRead.checkpoint();
                                parts.add(prior,stamps.getOrDefault(prior.id,""),exactOnly);
                            }
                            bounded=false;deferred.clear();
                        }
                        parts.add(song,stamp,exactOnly);
                    }
                }
            }
            // A stamp is sufficient for prepared/prepared membership. Only
            // unresolved rows can create a metadata edge to a prepared row.
            Set<String> outside=bounded&&!exactOnly&&unprepared>0&&unprepared<=8&&stamps.size()>=32
                    ?SearchArchive.outsideSearchCandidates(deferred,stamps):java.util.Collections.emptySet();
            for(Song song:deferred){
                PageRead.checkpoint();
                MusicIdentity.Profile profile=parts.add(song,stamps.getOrDefault(song.id,""),exactOnly||outside.contains(song.id));
                if(profile!=null && profiles.size()<128)profiles.put(song,profile);
            }
            deferred.clear();
            parts.exact.clear();parts.artists.clear();parts.titles.clear();
            if(BuildConfig.DEBUG)android.util.Log.i("CatalogQA","SEARCH_PARTITION rows="+ids.size()
                    +" bounded="+bounded+" outside="+outside.size()+" unprepared="+unprepared+" elapsedMs="+(android.os.SystemClock.elapsedRealtime()-started));
            Map<Integer,List<String>> batches=new LinkedHashMap<>();
            for(int i=0;i<ids.size();i++)batches.computeIfAbsent(parts.root(i),k->new ArrayList<>()).add(ids.get(i));
            try(SQLiteStatement insert=db.compileStatement("INSERT INTO "+destination+"(id,representative,priority) VALUES(?,?,?)")){
                for(List<String> batch:batches.values()){
                    if(batch.size()<2)continue;
                    List<Song> songs=new ArrayList<>();
                    Map<String,String> ready=new HashMap<>();
                    for(String id:batch){
                        PageRead.checkpoint();
                        Song cached=decoded.remove(id);
                        if(cached!=null){
                            songs.add(cached);
                            String key=stamps.remove(id);
                            if(key!=null)ready.put(id,key);
                            continue;
                        }
                        try(Cursor row=db.rawQuery("SELECT json,group_key FROM search_results WHERE id=?",new String[]{id})){
                            if(!row.moveToFirst())continue;
                            try{songs.add(Song.fromJson(new JSONObject(row.getString(0))));}catch(JSONException malformed){continue;}
                            String key=PreparedDuplicates.groupFromKey(row.getString(1),exactOnly);
                            if(!key.isEmpty())ready.put(id,key);
                        }
                    }
                    if(exactOnly){count+=persist(songs,settings,insert);continue;}
                    Map<Integer,List<Song>> groups=new LinkedHashMap<>();
                    for(RecordingGroups.Membership m:RecordingGroups.compile(songs,ready,java.util.Collections.emptyMap(),profiles,outside))
                        groups.computeIfAbsent(m.smart,k->new ArrayList<>()).add(m.song);
                    for(List<Song> group:groups.values())count+=persist(group,settings,insert);
                }
            }
            return count;
        }finally{clearOrder(db);}
    }
    private static int persist(List<Song> group,AppSettings settings,SQLiteStatement insert){
        if(group.size()<2)return 0;
        Song representative=UpdateQueue.preferredRepresentative(group,settings);
        // Negative priorities stay in the same lookup table for retry only.
        // Compare against each visible alternative as well as the main result.
        Set<List<String>> shown=new HashSet<>();
        List<String> first=SourceFallback.mirrorKey(representative);
        if(first!=null)shown.add(first);
        int priority=0;
        for(Song song:group)if(song!=representative){
            insert.clearBindings();insert.bindString(1,song.id);insert.bindString(2,representative.id);
            List<String> key=SourceFallback.mirrorKey(song);
            boolean backup=key!=null&&!shown.add(key);
            insert.bindLong(3,backup?-1-priority:priority);insert.executeInsert();priority++;
        }
        return priority;
    }
}
