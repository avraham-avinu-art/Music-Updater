package com.musicupdater.app;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteStatement;
import org.json.JSONObject;
import org.json.JSONException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.HashSet;

/** Update only new/changed public archive identities. All unchanged rows
 * already carry a group and indexed candidate keys compiled on the host.
 * Called from the same transaction as the archive item and evidence write. */
final class ArchiveDuplicateIndex {
    private static final String TABLE=PreparedDuplicates.TABLE, KEYS=PreparedDuplicates.KEY_TABLE;
    private ArchiveDuplicateIndex(){}
    private static final class Match {
        final long smart,exact;
        Match(long smart,long exact){this.smart=smart;this.exact=exact;}
    }
    private static final String JOIN=" FROM "+TABLE+" d JOIN items i USING(source,id)"
            +" LEFT JOIN catalog_analysis a USING(source,id)";
    private static final String SELECT="SELECT d.smart_group,d.exact_group,i.item,a.analysis,d.stamp";
    private static String slots(int n){return String.join(",",Collections.nCopies(n,"?"));}
    private static String[] hashes(java.util.Collection<String> keys){
        List<String> args=new ArrayList<>();
        for(String key:keys)args.add(Long.toString(PreparedDuplicates.keyHash(key)));
        return args.toArray(new String[0]);
    }
    private static Song candidate(SQLiteDatabase db,Cursor c) throws JSONException {
        Song song=Song.fromJson(new JSONObject(c.getString(2)));
        CatalogAnalysis.attach(song,c.getString(3));SearchArchive.enrichFileInfo(db,song);
        PreparedDuplicates.attach(song,c.getString(4));return song;
    }
    private static Match exact(SQLiteDatabase db,Song incoming){
        List<String> keys=UpdateQueue.exactKeys(incoming);
        if(keys.isEmpty())return null;
        Set<String> wanted=new HashSet<>(keys);
        try(Cursor c=db.rawQuery(SELECT+JOIN+" JOIN "+KEYS+" k ON k.number=d.number WHERE k.key_hash IN ("+slots(keys.size())+") GROUP BY d.number ORDER BY d.number",hashes(keys))){
            while(c.moveToNext())try{
                Song other=candidate(db,c);
                if(PreparedDuplicates.indexKey(other).isEmpty()||other.id.equals(incoming.id)&&other.source.equals(incoming.source))continue;
                if(!Collections.disjoint(wanted,UpdateQueue.exactKeys(other)))return new Match(c.getLong(0),c.getLong(1));
            }catch(JSONException malformed){/* Never infer a match from corrupt data. */}
        }
        return null;
    }
    private static boolean compatible(SQLiteDatabase db,long group,Song incoming,MusicIdentity.Profile profile){
        boolean found=false;
        try(Cursor c=db.rawQuery(SELECT+JOIN+" WHERE d.smart_group=?",new String[]{Long.toString(group)})){
            while(c.moveToNext())try{
                Song other=candidate(db,c);
                if(PreparedDuplicates.indexKey(other).isEmpty()||!DuplicateDetector.compatibleDuration(incoming.durationMs,other.durationMs)
                        ||!MusicIdentity.compare(profile,CatalogAnalysis.profile(other)).automaticMatch())return false;
                found=true;
            }catch(JSONException malformed){return false;}
        }
        return found;
    }
    private static long metadata(SQLiteDatabase db,Song song,MusicIdentity.Profile profile){
        Set<String> artists=MusicIdentity.candidateArtistKeys(profile),titles=MusicIdentity.candidateTitleKeys(profile);
        if(artists.isEmpty()||titles.isEmpty())return 0;
        List<String> args=new ArrayList<>();
        Collections.addAll(args,hashes(artists));Collections.addAll(args,hashes(titles));
        // Intersect both prepared hints on the same record. Compare all
        // members of the candidate group only for this changed/new identity.
        String sql="SELECT DISTINCT d.smart_group FROM "+KEYS+" k JOIN "+TABLE+" d ON d.number=k.number"
                +" WHERE k.key_hash IN ("+slots(artists.size())+") AND EXISTS (SELECT 1 FROM "+KEYS
                +" t WHERE t.number=k.number AND t.key_hash IN ("+slots(titles.size())+")) ORDER BY d.smart_group";
        try(Cursor c=db.rawQuery(sql,args.toArray(new String[0]))){
            while(c.moveToNext()){long group=c.getLong(0);if(compatible(db,group,song,profile))return group;}
        }
        return 0;
    }
    static void observe(SQLiteDatabase db,Song song){
        String version=PreparedDuplicates.generation();
        if(version.isEmpty()||!CatalogAnalysis.publicSource(song.source))return;
        String[] identity={song.source,song.id};
        long old=0;
        try(Cursor c=db.rawQuery("SELECT stamp,number FROM "+TABLE+" WHERE source=? AND id=?",identity)){
            if(c.moveToFirst()){
                PreparedDuplicates.attach(song,c.getString(0));
                if(!song.duplicateStamp.isEmpty())return;
                old=c.getLong(1);
            }
        }
        // A group ID may survive removal of its original anchor; never reuse
        // it for a changed file. Allocate above all membership and group IDs.
        long number;
        try(Cursor c=db.rawQuery("SELECT max((SELECT COALESCE(max(number),0) FROM "+TABLE+"),(SELECT COALESCE(max(smart_group),0) FROM "+TABLE+"),(SELECT COALESCE(max(exact_group),0) FROM "+TABLE+"))+1",null)){
            if(!c.moveToFirst())throw new IllegalStateException("Duplicate index unavailable");number=c.getLong(0);
        }
        if(number<=0||number>Integer.MAX_VALUE)throw new IllegalStateException("Duplicate index exhausted");
        if(old>0){db.delete(KEYS,"number=?",new String[]{Long.toString(old)});db.delete(TABLE,"source=? AND id=?",identity);}
        MusicIdentity.Profile profile=CatalogAnalysis.profile(song);
        Match same=exact(db,song);
        long exact=same==null?number:same.exact;
        long smart=same==null?metadata(db,song,profile):same.smart;
        if(smart==0)smart=number;
        String stamp=PreparedDuplicates.stamp(song,version,(int)smart,(int)exact);
        db.execSQL("INSERT INTO "+TABLE+"(source,id,stamp,smart_group,exact_group,number) VALUES(?,?,?,?,?,?)",
                new Object[]{song.source,song.id,stamp,smart,exact,number});
        try(SQLiteStatement put=db.compileStatement("INSERT OR IGNORE INTO "+KEYS+"(key_hash,number) VALUES(?,?)")){
            for(long key:PreparedDuplicates.keys(song,profile)){
                put.clearBindings();put.bindLong(1,key);put.bindLong(2,number);put.executeInsert();
            }
        }
        song.duplicateStamp=stamp;
    }
}
