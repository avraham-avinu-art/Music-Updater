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
    private static java.util.TreeSet<Integer> candidates(SQLiteDatabase db,java.util.Collection<String> keys){
        java.util.TreeSet<Integer> numbers=new java.util.TreeSet<>();
        if(keys.isEmpty())return numbers;
        List<String> args=new ArrayList<>();
        for(String key:keys)args.add(Long.toString(PreparedDuplicates.keyHash(key)));
        try(Cursor c=db.rawQuery("SELECT numbers FROM "+KEYS+" WHERE key_hash IN ("+slots(args.size())+")",args.toArray(new String[0]))){
            while(c.moveToNext())for(int number:CatalogPostings.decode(c.getBlob(0)))numbers.add(number);
        }
        return numbers;
    }
    private static String[] numberArgs(List<Integer> numbers,int start){
        int size=Math.min(400,numbers.size()-start);String[] args=new String[size];
        for(int i=0;i<size;i++)args[i]=Integer.toString(numbers.get(start+i));
        return args;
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
        List<Integer> numbers=new ArrayList<>(candidates(db,keys));
        for(int offset=0;offset<numbers.size();offset+=400){
            String[] args=numberArgs(numbers,offset);
            try(Cursor c=db.rawQuery(SELECT+JOIN+" WHERE d.number IN ("+slots(args.length)+") ORDER BY d.number",args)){
                while(c.moveToNext())try{
                    Song other=candidate(db,c);
                    if(PreparedDuplicates.indexKey(other).isEmpty()||other.id.equals(incoming.id)&&other.source.equals(incoming.source))continue;
                    if(!Collections.disjoint(wanted,UpdateQueue.exactKeys(other)))return new Match(c.getLong(0),c.getLong(1));
                }catch(JSONException malformed){/* Never infer a match from corrupt data. */}
            }
        }
        return null;
    }
    private static int score(SQLiteDatabase db,long group,Song incoming,MusicIdentity.Profile profile){
        List<Song> members=new ArrayList<>();
        try(Cursor c=db.rawQuery(SELECT+JOIN+" WHERE d.smart_group=?",new String[]{Long.toString(group)})){
            while(c.moveToNext())try{
                Song other=candidate(db,c);
                if(PreparedDuplicates.indexKey(other).isEmpty())return -1;
                members.add(other);
            }catch(JSONException malformed){return -1;}
        }
        for(Song member:members)
            if(!CatalogDuplicateMatch.compatible(incoming,profile,member,CatalogAnalysis.profile(member))
                    &&!CatalogDuplicateMatch.literalAlias(incoming,profile,member,members))return -1;
        return CatalogDuplicateMatch.bestEvidence(incoming,members);
    }
    /** Only return rows whose *current* archive stamp covers the entire
     * identity used for indexing. Unknown or changed rows stay on the full path.
     * Exact-key grouping and stamp grouping always run, even on returned rows. */
    static Set<String> outsideMetadataCandidates(SQLiteDatabase archive,List<Song> songs,
                                                  java.util.Map<String,String> stamps){
        Set<Integer> possible=new HashSet<>();
        java.util.Map<String,List<Song>> sources=new java.util.HashMap<>();
        for(Song song:songs){
            PageRead.checkpoint();
            if(stamps.containsKey(song.id)){
                sources.computeIfAbsent(song.source,k->new ArrayList<>()).add(song);
                continue;
            }
            if(CompressedFile.is(song))continue;
            MusicIdentity.Profile profile=CatalogAnalysis.profile(song);
            Set<Integer> hits=candidates(archive,CatalogDuplicateMatch.artistKeys(song,profile));
            hits.retainAll(candidates(archive,CatalogDuplicateMatch.titleKeys(song,profile)));
            possible.addAll(hits);
        }
        Set<String> outside=new HashSet<>();
        for(java.util.Map.Entry<String,List<Song>> entry:sources.entrySet()){
            PageRead.checkpoint();
            List<Song> batch=entry.getValue();
            java.util.Map<String,Song> byId=new java.util.HashMap<>();
            String[] args=new String[batch.size()+1];args[0]=entry.getKey();
            int n=1;
            for(Song song:batch){byId.put(song.id,song);args[n++]=song.id;}
            try(Cursor rows=archive.rawQuery("SELECT id,stamp,number FROM "+TABLE+
                    " WHERE source=? AND id IN ("+slots(batch.size())+")",args)){
                while(rows.moveToNext()){
                    if(possible.contains(rows.getInt(2)))continue;
                    Song song=byId.get(rows.getString(0));
                    if(song!=null && rows.getString(1).equals(song.duplicateStamp)
                            && stamps.get(song.id).equals(PreparedDuplicates.group(song,false)))outside.add(song.id);
                }
            }
        }
        return outside;
    }

    private static long metadata(SQLiteDatabase db,Song song,MusicIdentity.Profile profile){
        Set<String> artists=CatalogDuplicateMatch.artistKeys(song,profile),titles=CatalogDuplicateMatch.titleKeys(song,profile);
        if(artists.isEmpty()||titles.isEmpty())return 0;
        java.util.TreeSet<Integer> artistNumbers=candidates(db,artists);
        artistNumbers.retainAll(candidates(db,titles));
        List<Integer> numbers=new ArrayList<>(artistNumbers);
        Set<Long> examined=new HashSet<>();
        int best=-1;long selected=0;
        // Only candidate record numbers are decoded. Missing numbers are
        // obsolete postings, never evidence of a current recording.
        for(int offset=0;offset<numbers.size();offset+=400){
            String[] args=numberArgs(numbers,offset);
            try(Cursor c=db.rawQuery("SELECT DISTINCT smart_group FROM "+TABLE+" WHERE number IN ("+slots(args.length)+") ORDER BY smart_group",args)){
                while(c.moveToNext()){
                    long group=c.getLong(0);
                    if(!examined.add(group))continue;
                    int value=score(db,group,song,profile);
                    if(value>best){best=value;selected=group;}
                }
            }
        }
        return selected;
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
        try(Cursor c=db.rawQuery(PreparedDuplicates.NEXT_NUMBER,null)){
            if(!c.moveToFirst())throw new IllegalStateException("Duplicate index unavailable");number=c.getLong(0);
        }
        if(number<=0||number>=Integer.MAX_VALUE)throw new IllegalStateException("Duplicate index exhausted");
        db.execSQL("INSERT OR REPLACE INTO "+PreparedDuplicates.COUNTER+" VALUES(1,?)",new Object[]{number+1});
        // Old numbers can remain in untouched buckets. They never resolve
        // to a new recording, because the counter is durable and monotonic.
        // Shared buckets are compacted immediately; the next host snapshot
        // contains only the current memberships.
        if(old>0)db.delete(TABLE,"source=? AND id=?",identity);
        MusicIdentity.Profile profile=CatalogAnalysis.profile(song);
        Match same=exact(db,song);
        long exact=same==null?number:same.exact;
        long smart=same==null?metadata(db,song,profile):same.smart;
        if(smart==0)smart=number;
        String stamp=PreparedDuplicates.stamp(song,version,(int)smart,(int)exact);
        db.execSQL("INSERT INTO "+TABLE+"(source,id,stamp,smart_group,exact_group,number) VALUES(?,?,?,?,?,?)",
                new Object[]{song.source,song.id,stamp,smart,exact,number});
        try(SQLiteStatement put=db.compileStatement("INSERT OR REPLACE INTO "+KEYS+"(key_hash,numbers) VALUES(?,?)")){
            for(long key:PreparedDuplicates.keys(song,profile)){
                byte[] packed=null;
                try(Cursor c=db.rawQuery("SELECT numbers FROM "+KEYS+" WHERE key_hash=?",new String[]{Long.toString(key)})){
                    if(c.moveToFirst())packed=c.getBlob(0);
                }
                byte[] changed=CatalogPostings.replaceAndAppend(packed,(int)old,(int)number);
                put.clearBindings();put.bindLong(1,key);put.bindBlob(2,changed);put.executeInsert();
            }
        }
        song.duplicateStamp=stamp;
    }
}
