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
import java.util.HashSet;

/**
 * One representative per strongly matching recording, across the complete
 * search membership. The old exact group_key missed different spellings and
 * source aliases. The scratch index keeps IDs/keys on disk and only a small
 * cache of decoded anchors in RAM. No network or audio reads are performed.
 */
final class SearchGrouping {
    private static final String KEYS="native_search_match_scratch";
    private static final String CLUSTERS="native_search_cluster_scratch";
    private static final String ORDER="native_search_order_scratch";
    private static final int CACHE_LIMIT=16;
    private SearchGrouping(){}
    private static final class Anchor {
        final MusicIdentity.Profile profile;
        final Song song;
        Anchor(Song song,MusicIdentity.Profile profile){this.profile=profile;this.song=song;}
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
    private static String exactAnchor(SQLiteDatabase db,List<String> keys){
        if(keys.isEmpty())return "";
        try(Cursor c=db.rawQuery("SELECT anchor FROM "+KEYS+" WHERE match_key IN ("+slots(keys.size())+") ORDER BY ordinal,anchor LIMIT 1",keys.toArray(new String[0]))){
            return c.moveToFirst()?c.getString(0):"";
        }
    }
    private static String metadataAnchor(SQLiteDatabase db,Set<String> artistKeys,Set<String> titleKeys,MusicIdentity.Profile profile,Song incoming,Map<String,Anchor> cache){
        if(artistKeys.isEmpty()||titleKeys.isEmpty())return "";
        int best=-1;String selected="";
        List<String> args=new ArrayList<>(artistKeys);
        args.addAll(titleKeys);
        // Match the anchor, not an arbitrary member. This prevents transitive
        // chains of approximate titles from hiding a genuinely different song.
        // Intersect artist and title hints on disk. Without this condition a
        // search for a prolific artist repeatedly decodes every earlier title.
        // Full pairwise comparisons below decide membership.
        try(Cursor c=db.rawQuery("SELECT k.anchor,r.json FROM "+KEYS+" k JOIN search_results r ON r.id=k.anchor WHERE k.match_key IN ("+slots(artistKeys.size())+")"
                +" AND EXISTS (SELECT 1 FROM "+KEYS+" t WHERE t.anchor=k.anchor AND t.match_key IN ("+slots(titleKeys.size())+"))"
                +" GROUP BY k.anchor ORDER BY MIN(k.ordinal),k.anchor",args.toArray(new String[0]))){
            while(c.moveToNext()){
                String id=c.getString(0);Anchor anchor=cache.get(id);
                if(anchor==null)try{
                    Song song=Song.fromJson(new JSONObject(c.getString(1)));
                    anchor=new Anchor(song,CatalogAnalysis.profile(song));cache.put(id,anchor);
                }catch(JSONException malformed){continue;}
                int value=scoreMembers(db,id,profile,incoming,anchor);
                if(value>best){best=value;selected=id;}
            }
        }
        return selected;
    }
    private static int scoreMembers(SQLiteDatabase db,String anchor,MusicIdentity.Profile profile,Song incoming,Anchor first){
        boolean matches=CatalogDuplicateMatch.compatible(incoming,profile,first.song,first.profile);
        if(!matches&&UpdateQueue.exactKeys(first.song).isEmpty())return -1;
        List<Song> members=new ArrayList<>();
        members.add(first.song);
        try(Cursor c=db.rawQuery("SELECT r.json FROM "+CLUSTERS+" g JOIN search_results r ON r.id=g.id WHERE g.anchor=? AND g.id<>?",new String[]{anchor,anchor})){
            while(c.moveToNext())try{
                Song song=Song.fromJson(new JSONObject(c.getString(0)));
                members.add(song);
            }catch(JSONException malformed){return -1;}
        }
        if(!matches&&!CatalogDuplicateMatch.literalAlias(incoming,profile,first.song,members))return -1;
        for(int i=1;i<members.size();i++){
            Song song=members.get(i);
            if(!CatalogDuplicateMatch.compatible(incoming,profile,song,CatalogAnalysis.profile(song))
                    &&!CatalogDuplicateMatch.literalAlias(incoming,profile,song,members))return -1;
        }
        return CatalogDuplicateMatch.bestEvidence(incoming,members);
    }
    private static void putKey(SQLiteStatement put,String key,String anchor,int ordinal){
        put.clearBindings();put.bindString(1,key);put.bindString(2,anchor);put.bindLong(3,ordinal);put.executeInsert();
    }
    static int build(SQLiteDatabase db,String query,AppSettings settings,String destination){
        if(query.isEmpty())return 0;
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
        // Use the same strongest-first resolver as the compiler for bounded
        // mixed searches. Larger queries retain the disk-backed path.
        if(!exactOnly){
            try(Cursor count=db.rawQuery("SELECT COUNT(*) FROM search_results WHERE query=?",new String[]{query})){
                if(count.moveToFirst()&&count.getInt(0)<=512)return ranked(db,query,settings,destination);
            }
        }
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
            try(Cursor candidates=orderedRows(db,"SELECT r.id,r.group_key FROM search_results r JOIN songs s ON s.id=r.id WHERE r.query=? ORDER BY CASE WHEN r.group_key LIKE ? THEN 0 ELSE 1 END,"+sourceOrder(settings)+",r.sort_date DESC,r.id",new String[]{query,prefix+"%"});
                SQLiteStatement put=db.compileStatement("INSERT OR IGNORE INTO "+KEYS+"(match_key,anchor,ordinal) VALUES(?,?,?)");
                SQLiteStatement member=db.compileStatement("INSERT INTO "+CLUSTERS+"(id,anchor,ordinal) VALUES(?,?,?)")){
                int ordinal=0;
                while(candidates.moveToNext()){
                    PageRead.checkpoint();
                    Song song;
                    try{song=Song.fromJson(new JSONObject(candidates.getString(1)));}catch(JSONException malformed){continue;}
                    if(!candidates.getString(0).equals(song.id)||!Store.retainedSearchSource(settings,song.source,song.driveSourceId))continue;
                    int order=ordinal++;
                    List<String> exact=UpdateQueue.exactKeys(song);
                    String ready=PreparedDuplicates.groupFromKey(candidates.getString(2),exactOnly);
                    String anchor=ready.isEmpty()?"":preparedAnchors.getOrDefault(ready,"");
                    // The exact same file can arrive under a new source identity
                    // after the packaged index was prepared. Exact evidence
                    // remains authoritative even for a previously stamped row.
                    if(anchor.isEmpty())anchor=exactAnchor(db,exact);
                    if(!ready.isEmpty()&&!anchor.isEmpty())preparedAnchors.put(ready,anchor);
                    MusicIdentity.Profile profile=null;Set<String> artistKeys=Collections.emptySet(),titleKeys=Collections.emptySet();
                    if(anchor.isEmpty()&&!exactOnly&&!CompressedFile.is(song)){
                        profile=CatalogAnalysis.profile(song);artistKeys=CatalogDuplicateMatch.artistKeys(song,profile);
                        titleKeys=CatalogDuplicateMatch.titleKeys(song,profile);
                        if(ready.isEmpty())anchor=metadataAnchor(db,artistKeys,titleKeys,profile,song,cache);
                    }
                    if(anchor.isEmpty()){
                        anchor=song.id;
                        if(!ready.isEmpty())preparedAnchors.put(ready,anchor);
                        if(profile!=null)cache.put(anchor,new Anchor(song,profile));
                    }
                    // Only mixed membership queries reach this path. Retain
                    // all aliases of an existing group for indexed lookups.
                    if(!exactOnly&&!CompressedFile.is(song)){
                        if(profile==null){
                            profile=CatalogAnalysis.profile(song);
                            artistKeys=CatalogDuplicateMatch.artistKeys(song,profile);
                            titleKeys=CatalogDuplicateMatch.titleKeys(song,profile);
                        }
                        for(String key:artistKeys)putKey(put,key,anchor,order);
                        for(String key:titleKeys)putKey(put,key,anchor,order);
                    }
                    for(String key:exact)putKey(put,key,anchor,order);
                    member.clearBindings();member.bindString(1,song.id);member.bindString(2,anchor);member.bindLong(3,order);member.executeInsert();
                }
            }
            cache.clear();preparedAnchors.clear();
            try(Cursor rows=orderedRows(db,"SELECT c.id,c.anchor FROM "+CLUSTERS+" c JOIN search_results r ON r.id=c.id JOIN songs s ON s.id=r.id WHERE c.anchor IN (SELECT anchor FROM "+CLUSTERS+" GROUP BY anchor HAVING COUNT(*)>1) ORDER BY c.anchor,"+sourceOrder(settings)+",r.sort_date DESC,r.id",new String[0]);
                SQLiteStatement insert=db.compileStatement("INSERT INTO "+destination+"(id,representative,priority) VALUES(?,?,?)")){
                String anchor=null;List<Song> group=new ArrayList<>();
                while(rows.moveToNext()){
                    PageRead.checkpoint();
                    String next=rows.getString(2);
                    if(!next.equals(anchor)){count+=persist(group,settings,insert);group.clear();anchor=next;}
                    try{group.add(Song.fromJson(new JSONObject(rows.getString(1))));}catch(JSONException malformed){}
                }
                count+=persist(group,settings,insert);
            }
            android.util.Log.i("MusicUpdater","SEARCH_DUPLICATES unresolved-fallback hidden="+count);
            return count;
        }finally{
            clearOrder(db);
            db.execSQL("DROP TABLE IF EXISTS "+CLUSTERS);
            db.execSQL("DROP TABLE IF EXISTS "+KEYS);
        }
    }
    private static int ranked(SQLiteDatabase db,String query,AppSettings settings,String destination){
        List<Song> songs=new ArrayList<>();
        Map<String,String> ready=new java.util.HashMap<>();
        try(Cursor rows=db.rawQuery("SELECT r.id,r.json,r.group_key FROM search_results r JOIN songs s ON r.id=s.id WHERE r.query=? ORDER BY "
                +sourceOrder(settings)+",r.sort_date DESC,r.id",new String[]{query})){
            while(rows.moveToNext()){
                PageRead.checkpoint();
                Song song;
                try{song=Song.fromJson(new JSONObject(rows.getString(1)));}catch(JSONException malformed){continue;}
                if(!rows.getString(0).equals(song.id)||!Store.retainedSearchSource(settings,song.source,song.driveSourceId))continue;
                songs.add(song);
                String key=PreparedDuplicates.groupFromKey(rows.getString(2),false);
                if(!key.isEmpty())ready.put(song.id,key);
            }
        }
        Map<Integer,List<Song>> groups=new LinkedHashMap<>();
        for(RecordingGroups.Membership m:RecordingGroups.compile(songs,ready))
            groups.computeIfAbsent(m.smart,k->new ArrayList<>()).add(m.song);
        int count=0;
        try(SQLiteStatement insert=db.compileStatement("INSERT INTO "+destination+"(id,representative,priority) VALUES(?,?,?)")){
            for(List<Song> group:groups.values())count+=persist(group,settings,insert);
        }
        return count;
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
