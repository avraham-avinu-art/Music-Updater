package com.musicupdater.app;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.*;

/** Build-host compiler. Every input record gets both an exact-file group
 * and a conservative metadata group, including singleton groups.
 * No device-side name matching is required for unchanged catalog members. */
final class BuildDuplicateIndex {
    static final class Membership {
        final Song song;final int smart,exact;
        Membership(Song song,int smart,int exact){this.song=song;this.smart=smart;this.exact=exact;}
    }
    static List<Membership> compile(List<Song> input){
        List<Membership> result=new ArrayList<>(input.size());
        for(RecordingGroups.Membership m:RecordingGroups.compile(input))
            result.add(new Membership(m.song,m.smart,m.exact));
        return result;
    }
    // Apply reviewed recording boundaries before signing the catalog rows.
    // Keep exact file identities intact, including when a new mirror appears.
    static void reviewed(List<Membership> entries,java.nio.file.Path file) throws Exception {
        if(!java.nio.file.Files.isRegularFile(file))return;
        org.json.JSONArray reviews=new org.json.JSONArray(new String(java.nio.file.Files.readAllBytes(file),java.nio.charset.StandardCharsets.UTF_8));
        Map<String,Membership> rows=new HashMap<>();
        for(Membership m:entries)rows.put(m.song.source+"/"+m.song.id,m);
        Map<Integer,Integer> decisions=new HashMap<>();
        int next=entries.size();
        for(int i=0;i<reviews.length();i++){
            org.json.JSONArray recordings=reviews.getJSONObject(i).getJSONArray("recordings");
            for(int j=0;j<recordings.length();j++){
                org.json.JSONArray files=recordings.getJSONObject(j).getJSONArray("files");
                int group=++next;
                for(int k=0;k<files.length();k++){
                    org.json.JSONArray ref=files.getJSONArray(k);
                    Membership m=rows.get(ref.getString(0)+"/"+ref.getString(1));
                    if(m==null||m.song.size!=ref.getLong(2))continue;
                    Integer previous=decisions.put(m.exact,group);
                    if(previous!=null&&previous!=group)throw new IllegalStateException("Conflicting recording review: "+m.song.id);
                }
            }
        }
        // A positive review attaches the whole automatic group unless another
        // review explicitly assigns a member to a different recording.
        Map<Integer,Set<Integer>> targets=new HashMap<>();
        for(Membership m:entries){
            Integer group=decisions.get(m.exact);
            if(group!=null)targets.computeIfAbsent(m.smart,k->new HashSet<>()).add(group);
        }
        for(int i=0;i<entries.size();i++){
            Membership m=entries.get(i);
            Integer group=decisions.get(m.exact);
            Set<Integer> choices=targets.get(m.smart);
            if(group==null&&choices!=null&&choices.size()==1)group=choices.iterator().next();
            if(group!=null)entries.set(i,new Membership(m.song,group,m.exact));
        }
    }
    // Only join groups when every cross-pair has independent acoustic evidence.
    // Manually reviewed memberships use IDs above the inventory size.
    static void acousticLinks(List<Membership> entries,java.nio.file.Path file) throws Exception {
        if(!java.nio.file.Files.isRegularFile(file))return;
        org.json.JSONArray pairs=new org.json.JSONArray(new String(java.nio.file.Files.readAllBytes(file),java.nio.charset.StandardCharsets.UTF_8));
        if(pairs.length()==0)return;
        Map<String,Integer> byId=new HashMap<>();
        Map<Integer,List<Integer>> groups=new HashMap<>();
        Map<Integer,Set<Integer>> links=new TreeMap<>();
        for(int i=0;i<entries.size();i++){
            Membership m=entries.get(i);
            if(m.smart>entries.size())continue;
            byId.put(m.song.source+"/"+m.song.id,i);
            groups.computeIfAbsent(m.smart,k->new ArrayList<>()).add(i);
        }
        for(int i=0;i<pairs.length();i++){
            org.json.JSONArray pair=pairs.getJSONArray(i);
            Integer a=boundRow(entries,byId,pair.getJSONArray(0));
            Integer b=boundRow(entries,byId,pair.getJSONArray(1));
            if(a==null||b==null||a.equals(b))continue;
            links.computeIfAbsent(a,k->new TreeSet<>()).add(b);
            links.computeIfAbsent(b,k->new TreeSet<>()).add(a);
        }
        for(int a:links.keySet())for(int b:links.get(a)){
            int left=entries.get(a).smart,right=entries.get(b).smart;
            if(a>=b||left==right)continue;
            List<Integer> members=groups.get(left),other=groups.get(right);
            if(!members.stream().allMatch(i->links.getOrDefault(i,Collections.emptySet()).containsAll(other)))continue;
            for(int i:other){
                Membership m=entries.get(i);
                entries.set(i,new Membership(m.song,left,m.exact));
            }
            members.addAll(other);
            groups.remove(right);
        }
    }
    private static Integer boundRow(List<Membership> entries,Map<String,Integer> byId,org.json.JSONArray ref) throws Exception {
        Integer index=byId.get(ref.getString(0)+"/"+ref.getString(1));
        if(index==null)return null;
        Song song=entries.get(index).song;
        if(!song.url.equals(ref.getString(2))||!song.revision.equals(ref.getString(3))
                ||song.size>0&&song.size!=ref.getLong(4)||!song.artist.equals(ref.getString(5))
                ||!song.title.equals(ref.getString(6))||!song.botIdentity.equals(ref.getString(7)))return null;
        return index;
    }
    static void write(Connection db,List<Song> songs,String generation,java.nio.file.Path file) throws Exception {
        List<Membership> entries=compile(songs);
        reviewed(entries,file);
        acousticLinks(entries,file.resolveSibling("recording-links.json"));
        try(Statement schema=db.createStatement()){
            // Temporary relational staging is convenient for the host.
            // It is deliberately not retained in the packaged database.
            schema.execute("CREATE TEMP TABLE build_duplicate_keys(key_hash INTEGER NOT NULL,number INTEGER NOT NULL,PRIMARY KEY(key_hash,number)) WITHOUT ROWID");
        }
        try(PreparedStatement insert=db.prepareStatement("INSERT INTO "+PreparedDuplicates.TABLE+"(source,id,stamp,smart_group,exact_group,number) VALUES(?,?,?,?,?,?)");
            PreparedStatement key=db.prepareStatement("INSERT OR IGNORE INTO build_duplicate_keys(key_hash,number) VALUES(?,?)")){
            int n=0;
            for(Membership member:entries){
                insert.setString(1,member.song.source);insert.setString(2,member.song.id);
                insert.setString(3,PreparedDuplicates.stamp(member.song,generation,member.smart,member.exact));
                insert.setInt(4,member.smart);insert.setInt(5,member.exact);insert.setInt(6,++n);insert.addBatch();
                for(long hash:PreparedDuplicates.keys(member.song,CatalogAnalysis.profile(member.song))){
                    key.setLong(1,hash);key.setInt(2,n);key.addBatch();
                }
                if(n%128==0){insert.executeBatch();key.executeBatch();}
            }
            insert.executeBatch();key.executeBatch();
        }
        long associations=0,buckets=0;
        try(Statement query=db.createStatement();ResultSet rows=query.executeQuery("SELECT key_hash,number FROM build_duplicate_keys ORDER BY key_hash,number");
            PreparedStatement put=db.prepareStatement("INSERT INTO "+PreparedDuplicates.KEY_TABLE+"(key_hash,numbers) VALUES(?,?)")){
            java.io.ByteArrayOutputStream packed=new java.io.ByteArrayOutputStream();
            long previousKey=0;int previousNumber=0;boolean started=false;
            while(rows.next()){
                long key=rows.getLong(1);int number=rows.getInt(2);
                if(!started||key!=previousKey){
                    if(started){put.setLong(1,previousKey);put.setBytes(2,packed.toByteArray());put.addBatch();if(++buckets%1024==0)put.executeBatch();}
                    packed.reset();previousNumber=0;previousKey=key;started=true;
                }
                CatalogPostings.writeDelta(packed,number-previousNumber);previousNumber=number;associations++;
            }
            if(started){put.setLong(1,previousKey);put.setBytes(2,packed.toByteArray());put.addBatch();buckets++;}
            put.executeBatch();
        }
        try(Statement schema=db.createStatement()){
            schema.execute("DROP TABLE build_duplicate_keys");
            schema.execute("INSERT INTO "+PreparedDuplicates.COUNTER+" VALUES(1,("+PreparedDuplicates.NEXT_NUMBER+"))");
        }
        System.out.println("CATALOG_POSTINGS buckets="+buckets+" associations="+associations);
        try(Statement query=db.createStatement();ResultSet rows=query.executeQuery("SELECT COUNT(*),COUNT(DISTINCT smart_group),COUNT(DISTINCT exact_group) FROM "+PreparedDuplicates.TABLE)){
            if(!rows.next()||rows.getLong(1)!=songs.size())throw new IllegalStateException("Incomplete duplicate index");
            System.out.println("CATALOG_DUPLICATES rows="+rows.getLong(1)+" smartGroups="+rows.getLong(2)
                    +" smartAlternatives="+(rows.getLong(1)-rows.getLong(2))+" exactGroups="+rows.getLong(3)
                    +" exactAlternatives="+(rows.getLong(1)-rows.getLong(3)));
        }
        try(Statement query=db.createStatement();ResultSet rows=query.executeQuery("SELECT COUNT(*) FROM items i LEFT JOIN "+PreparedDuplicates.TABLE+" d USING(source,id) WHERE d.id IS NULL")){
            if(!rows.next()||rows.getLong(1)!=0)throw new IllegalStateException("Missing duplicate membership for a catalog row");
        }
    }
}
