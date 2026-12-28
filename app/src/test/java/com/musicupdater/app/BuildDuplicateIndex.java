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
    // Each review describes one or more distinct performances. Only siblings
    // in the SAME review are mutually exclusive. Independent reviews may overlap.
    private static final class Decisions {
        final Map<Integer,Integer> parent=new HashMap<>();
        final Map<Integer,Map<Integer,Integer>> labels=new HashMap<>();
        final Set<Integer> splits=new HashSet<>();

        int root(int id){
            int r=id;
            while(parent.containsKey(r))r=parent.get(r);
            if(r!=id)parent.put(id,r);
            return r;
        }
        boolean compatible(Collection<Integer> ids){
            Map<Integer,Integer> seen=new HashMap<>();
            for(int id:ids)for(var entry:labels.get(root(id)).entrySet()){
                Integer previous=seen.putIfAbsent(entry.getKey(),entry.getValue());
                if(previous!=null&&!previous.equals(entry.getValue()))return false;
            }
            return true;
        }
        void join(int a,int b){
            a=root(a);b=root(b);
            if(a==b)return;
            int target=Math.min(a,b),from=Math.max(a,b);
            parent.put(from,target);
            labels.get(target).putAll(labels.remove(from));
        }
    }
    static void reviewed(List<Membership> entries,java.nio.file.Path file) throws Exception {
        applyReviews(entries,file);
    }
    private static Decisions applyReviews(List<Membership> entries,java.nio.file.Path file) throws Exception {
        Decisions rules=new Decisions();
        if(!java.nio.file.Files.isRegularFile(file))return rules;
        org.json.JSONArray reviews=new org.json.JSONArray(new String(java.nio.file.Files.readAllBytes(file),java.nio.charset.StandardCharsets.UTF_8));
        Map<String,Membership> rows=new HashMap<>();
        for(Membership m:entries)rows.put(key(m),m);
        Map<Integer,Integer> decisions=new HashMap<>();
        int next=entries.size();
        for(int i=0;i<reviews.length();i++){
            org.json.JSONArray recordings=reviews.getJSONObject(i).getJSONArray("recordings");
            for(int j=0;j<recordings.length();j++){
                org.json.JSONArray files=recordings.getJSONObject(j).getJSONArray("files");
                int group=++next;
                Map<Integer,Integer> label=new HashMap<>();
                if(recordings.length()>1)label.put(i,j);
                rules.labels.put(group,label);
                for(int k=0;k<files.length();k++){
                    org.json.JSONArray ref=files.getJSONArray(k);
                    Membership m=rows.get(ref.getString(0)+"/"+ref.getString(1));
                    if(m==null||m.song.size!=ref.getLong(2))continue;
                    // Unknown size is never a wildcard. Require the reviewed title and duration too.
                    if(m.song.size==0&&(!m.song.title.equals(ref.optString(3))||
                            m.song.durationMs<=0||m.song.durationMs!=ref.optLong(4)))continue;
                    Integer previous=decisions.putIfAbsent(m.exact,group);
                    if(previous==null)continue;
                    if(!rules.compatible(Arrays.asList(previous,group)))
                        throw new IllegalStateException("Conflicting recording review: "+key(m));
                    rules.join(previous,group);
                }
            }
        }
        Map<Integer,Set<Integer>> targets=new HashMap<>();
        Map<Integer,String> first=new HashMap<>();
        for(Membership m:entries){
            Integer group=decisions.get(m.exact);
            if(group==null)continue;
            targets.computeIfAbsent(m.smart,k->new HashSet<>()).add(group);
            first.merge(m.smart,key(m),(a,b)->a.compareTo(b)<0?a:b);
        }
        List<Integer> order=new ArrayList<>(targets.keySet());
        order.sort(Comparator.comparing(first::get));
        for(int smart:order){
            Set<Integer> choices=targets.get(smart);
            if(!rules.compatible(choices)){
                rules.splits.add(smart);
                continue;
            }
            int anchor=choices.iterator().next();
            for(int choice:choices)rules.join(anchor,choice);
        }
        for(int i=0;i<entries.size();i++){
            Membership m=entries.get(i);
            Set<Integer> choices=targets.get(m.smart);
            if(choices==null)continue;
            Integer group=rules.splits.contains(m.smart)?decisions.get(m.exact):choices.iterator().next();
            if(group!=null)entries.set(i,new Membership(m.song,rules.root(group),m.exact));
        }
        return rules;
    }
    private static String key(Membership m){return m.song.source+"/"+m.song.id;}
    // Only join groups when every cross-pair has independent acoustic evidence.

    static void acousticLinks(List<Membership> entries,java.nio.file.Path file) throws Exception {
        acousticLinks(entries,file,new Decisions());
    }
    private static void acousticLinks(List<Membership> entries,java.nio.file.Path file,Decisions rules) throws Exception {
        if(!java.nio.file.Files.isRegularFile(file))return;
        org.json.JSONArray pairs=new org.json.JSONArray(new String(java.nio.file.Files.readAllBytes(file),java.nio.charset.StandardCharsets.UTF_8));
        if(pairs.length()==0)return;
        Map<String,Integer> byId=new HashMap<>();
        Map<Integer,List<Integer>> groups=new HashMap<>();
        Comparator<Integer> byKey=Comparator.comparing((Integer i)->entries.get(i).song.id).thenComparing(i->entries.get(i).song.source);
        Map<Integer,Set<Integer>> links=new TreeMap<>(byKey);
        for(int i=0;i<entries.size();i++){
            Membership m=entries.get(i);
            byId.put(m.song.source+"/"+m.song.id,i);
            groups.computeIfAbsent(m.smart,k->new ArrayList<>()).add(i);
        }
        for(int i=0;i<pairs.length();i++){
            org.json.JSONArray pair=pairs.getJSONArray(i);
            Integer a=boundRow(entries,byId,pair.getJSONArray(0));
            Integer b=boundRow(entries,byId,pair.getJSONArray(1));
            if(a==null||b==null||a.equals(b))continue;
            links.computeIfAbsent(a,k->new TreeSet<>(byKey)).add(b);
            links.computeIfAbsent(b,k->new TreeSet<>(byKey)).add(a);
        }
        for(int a:links.keySet())for(int b:links.get(a)){
            int left=entries.get(a).smart,right=entries.get(b).smart;
            if(byKey.compare(a,b)>=0||left==right)continue;
            if(rules.labels.containsKey(right)){
                if(rules.labels.containsKey(left)){
                    if(!rules.compatible(Arrays.asList(left,right)))continue;
                    if(right<left){int tmp=left;left=right;right=tmp;}
                }else{int tmp=left;left=right;right=tmp;}
            }
            List<Integer> members=groups.get(left),other=groups.get(right);
            if(!members.stream().allMatch(i->links.getOrDefault(i,Collections.emptySet()).containsAll(other)))continue;
            if(rules.labels.containsKey(right))rules.join(left,right);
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
    static void verifyContinuity(List<Membership> before,List<Membership> after,
                                 Map<String,String> anchors,Set<Integer> explicitSplits){
        Map<String,Integer> historical=new HashMap<>();
        Map<Integer,Integer> automatic=new HashMap<>(),exact=new HashMap<>();
        if(before.size()!=after.size())throw new IllegalStateException("Missing recording members");
        for(int i=0;i<before.size();i++){
            Membership old=before.get(i),now=after.get(i);
            String anchor=anchors.get(PreparedDuplicates.basis(old.song));
            if(old.song!=now.song||old.exact!=now.exact
                    ||exact.computeIfAbsent(old.exact,k->now.smart)!=now.smart
                    ||anchor!=null&&historical.computeIfAbsent(anchor,k->old.smart)!=old.smart
                    ||!explicitSplits.contains(old.smart)&&automatic.computeIfAbsent(old.smart,k->now.smart)!=now.smart)
                throw new IllegalStateException("Unexplained recording split: "+key(old));
        }
        System.out.println("RECORDING_CONTINUITY retained="+historical.size()+" explicitSplits="+explicitSplits.size());
    }
    static void resolve(List<Membership> entries,java.nio.file.Path file,Map<String,String> anchors) throws Exception {
        List<Membership> before=new ArrayList<>(entries);
        Decisions rules=applyReviews(entries,file);
        acousticLinks(entries,file.resolveSibling("recording-links.json"),rules);
        verifyContinuity(before,entries,anchors,rules.splits);
    }
    static void write(Connection db,List<Song> songs,String generation,java.nio.file.Path file,Map<String,String> previousBasis) throws Exception {
        Map<String,String> anchors=new HashMap<>();
        for(String line:java.nio.file.Files.readAllLines(file.resolveSibling("recording-groups.txt"))){
            String[] tokens=line.split(" ");
            for(String token:tokens)if(!token.matches("[a-zA-Z0-9_-]{22}")||anchors.put(token,tokens[0])!=null)
                throw new IllegalStateException("Invalid or repeated recording anchor: "+token);
        }
        if(anchors.isEmpty())throw new IllegalStateException("Missing recording baseline");
        // Carry over reviewed links when only the publication precision changed.
        previousBasis.forEach((day,old)->{
            String group=anchors.get(old);
            if(group!=null)anchors.putIfAbsent(day,group);
        });
        List<Membership> entries=new ArrayList<>();
        for(RecordingGroups.Membership m:RecordingGroups.compile(songs,Collections.emptyMap(),anchors))
            entries.add(new Membership(m.song,m.smart,m.exact));
        resolve(entries,file,anchors);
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
