package com.musicupdater.app;

import org.json.JSONObject;
import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.sql.*;
import java.text.Normalizer;
import java.time.*;
import java.util.*;
import java.util.function.BooleanSupplier;

/** Catalog downloads never take the last usable offline version out of service. */
final class WindowsCatalog {
    private static final Set<String> EXCLUDED=reviewed();
    private static Set<String> reviewed(){
        try(InputStream in=WindowsCatalog.class.getResourceAsStream("/exclusions.txt")){
            return Set.copyOf(new String(Objects.requireNonNull(in).readAllBytes(),java.nio.charset.StandardCharsets.UTF_8).lines().toList());
        }catch(IOException e){throw new ExceptionInInitializerError(e);}
    }
    static final ZoneId ZONE=ZoneId.of("Asia/Jerusalem");
    record Track(String source,String id,String artist,String title,String url,long date,long bytes,long groupId,String mime,String identity,String revision,long durationMs) {
        Track(String source,String id,String artist,String title,String url,long date,long bytes,long groupId,String mime,String identity,String revision){
            this(source,id,artist,title,url,date,bytes,groupId,mime,identity,revision,0);
        }
        boolean archive(){return WindowsZip.MIME.equals(mime);}
        String key(){return source+"\n"+id;}
        String name(){return artist.isBlank()||title.startsWith(artist)?title:artist+" - "+title;}
        String day(){return date>0?Instant.ofEpochMilli(date).atZone(ZONE).toLocalDate().toString():"";}
    }
    enum Order {
        ORIGINAL, NEWEST, OLDEST, NAME, LARGE, SMALL, LONGEST, SHORTEST;
        List<Track> apply(List<Track> rows) {
            if(this==ORIGINAL)return rows;
            if(this==NAME){
                var hebrew=java.text.Collator.getInstance(Locale.forLanguageTag("he-IL"));
                return rows.stream().sorted(Comparator.comparing(Track::name,hebrew)).toList();
            }
            java.util.function.ToLongFunction<Track> key=switch(this){
                case LARGE,SMALL -> Track::bytes;
                case LONGEST,SHORTEST -> Track::durationMs;
                default -> Track::date;
            };
            boolean desc=this==NEWEST||this==LARGE||this==LONGEST;
            return rows.stream().sorted(Comparator.comparingLong((Track t)->{
                long v=key.applyAsLong(t);
                return v<=0?Long.MAX_VALUE:desc?-v:v;
            })).toList();
        }
    }
    record Snapshot(Path db,long published,long verified) {}
    private volatile Snapshot current;
    private final Path home;
    WindowsCatalog(Path home)throws Exception{
        this.home=Files.createDirectories(home);
        Path pointer=home.resolve("catalog.json");
        if(Files.isRegularFile(pointer))try{
            var m=CatalogDeliveryPackage.verify(Files.readString(pointer),System.currentTimeMillis());
            Path db=home.resolve(m.dbSha256+".db");
            if(Files.isRegularFile(db)&&Files.size(db)==m.dbBytes&&digest(db).equals(m.dbSha256))
                current=new Snapshot(db,m.publishedAt,m.verifiedAt);
        }catch(java.security.GeneralSecurityException|org.json.JSONException|IOException unreadable){
            // Only a newly verified catalog may replace a damaged local copy.
            current=null;
        }
    }
    Snapshot snapshot(){return current;}
    static String digest(Path path)throws Exception{
        var md=java.security.MessageDigest.getInstance("SHA-256");
        try(InputStream in=new java.security.DigestInputStream(Files.newInputStream(path),md)){
            in.transferTo(OutputStream.nullOutputStream());
        }
        return CatalogDeliveryPackage.hex(md.digest());
    }
    static void transfer(String address,OutputStream out,long limit,BooleanSupplier cancelled)throws IOException{
        URL url=new URL(address);
        for(int hop=0;hop<7;hop++){
            if(!url.getProtocol().equals("https")||url.getUserInfo()!=null||url.getHost().isBlank()
                    ||(url.getPort()!=-1&&url.getPort()!=443))throw new IOException("Invalid source");
            HttpURLConnection c=(HttpURLConnection)url.openConnection();
            c.setConnectTimeout(10000);c.setReadTimeout(20000);c.setInstanceFollowRedirects(false);
            c.setRequestProperty("User-Agent","MusicUpdater-Windows/1.0");
            try{
                int code=c.getResponseCode();
                if(Set.of(301,302,303,307,308).contains(code)&&c.getHeaderField("Location")!=null){
                    url=new URL(url,c.getHeaderField("Location"));continue;
                }
                if(code!=200)throw new IOException("HTTP "+code);
                long expected=c.getContentLengthLong(),count=0;
                if(expected>limit)throw new WindowsLimits.Exceeded();
                try(InputStream in=c.getInputStream()){
                    byte[] buf=new byte[65536];
                    for(int n;(n=in.read(buf))!=-1;){
                        if(cancelled.getAsBoolean()||Thread.currentThread().isInterrupted())throw new InterruptedIOException();
                        if((count+=n)>limit)throw new WindowsLimits.Exceeded();
                        out.write(buf,0,n);
                    }
                }
                if(count==0||expected>=0&&count!=expected)throw new EOFException();
                return;
            }finally{c.disconnect();}
        }
        throw new IOException("Too many redirects");
    }
    synchronized boolean refresh(BooleanSupplier stop)throws Exception{
        ByteArrayOutputStream envelope=new ByteArrayOutputStream();
        transfer(CatalogDeliveryPackage.RELEASE_BASE+"catalog-latest/catalog.json",envelope,CatalogDeliveryPackage.ENVELOPE_LIMIT,stop);
        return install(envelope.toString(java.nio.charset.StandardCharsets.UTF_8),null,stop);
    }
    synchronized boolean bundled(Path folder)throws Exception{
        return install(Files.readString(folder.resolve("catalog.json")),folder.resolve("catalog.sqlite.gz"),()->false);
    }
    private boolean install(String raw,Path local,BooleanSupplier stop)throws Exception{
        var m=CatalogDeliveryPackage.verify(raw,System.currentTimeMillis());
        if(current!=null&&current.published()>=m.publishedAt)return false;
        Path packed=Files.createTempFile(home,"update",".gz"),staged=Files.createTempFile(home,"verify",".db");
        Path pointer=Files.createTempFile(home,"pointer",".tmp");
        try{
            if(local!=null)Files.copy(local,packed,StandardCopyOption.REPLACE_EXISTING);
            else try(OutputStream out=Files.newOutputStream(packed)){transfer(m.packageUrl(),out,m.gzipBytes,stop);}
            CatalogDeliveryPackage.verifyAndUnpack(packed.toFile(),staged.toFile(),m,stop);
            try(Connection db=open(staged);Statement stmt=db.createStatement()){
                try(ResultSet rs=stmt.executeQuery("PRAGMA integrity_check")){
                    if(!rs.next()||!"ok".equals(rs.getString(1)))throw new IOException("Integrity");
                }
                try(ResultSet rs=stmt.executeQuery("SELECT count(*) FROM items JOIN catalog_duplicate_index USING(source,id)")){
                    if(!rs.next()||rs.getLong(1)!=m.rows)throw new IOException("Incomplete catalog");
                }
            }
            Path target=home.resolve(m.dbSha256+".db");
            if(current==null||!current.db().equals(target))
                Files.move(staged,target,StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);
            Files.writeString(pointer,raw);
            Files.move(pointer,home.resolve("catalog.json"),StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);
            var old=current;
            current=new Snapshot(target,m.publishedAt,m.verifiedAt);
            if(old!=null&&!old.db().equals(target)){
                try{Files.deleteIfExists(old.db());}catch(IOException inUse){/* active Windows reader */}
            }
            return true;
        }finally{
            Files.deleteIfExists(packed);Files.deleteIfExists(staged);Files.deleteIfExists(pointer);
        }
    }
    static boolean allowed(String source,String id){return !EXCLUDED.contains(source+":"+id);}
    static Connection open(Path p)throws SQLException{
        return DriverManager.getConnection("jdbc:sqlite:"+p.toUri().toASCIIString()+"?mode=ro&immutable=1");
    }
    static String normalize(String text){
        return Normalizer.normalize(text,Normalizer.Form.NFKD).replaceAll("\\p{M}+","").toLowerCase(Locale.ROOT)
            .replaceAll("[^\\p{L}\\p{N}]+"," ").trim().replace('ך','כ').replace('ם','מ').replace('ן','נ').replace('ף','פ').replace('ץ','צ');
    }
    record Source(int count,List<Track> latest){}
    static Map<String,Source> overview(Path path)throws Exception{
        Map<String,Source> sources=new LinkedHashMap<>();
        try(Connection db=open(path);Statement stmt=db.createStatement();
            // Sort only identifiers. Load file details after exclusions and the per-source limit.
            PreparedStatement detail=db.prepareStatement("SELECT i.source,i.id,i.start,i.item,coalesce(f.size,0),d.smart_group,coalesce(f.duration_ms,0) FROM items i JOIN catalog_duplicate_index d USING(source,id) LEFT JOIN catalog_file_info f USING(source,id) WHERE i.source=? AND i.id=?");
            ResultSet ids=stmt.executeQuery("SELECT i.source,i.id FROM items i JOIN catalog_duplicate_index d USING(source,id) WHERE coalesce(json_extract(i.item,'$.mime'),'audio/mpeg') IN ('audio/mpeg','audio/mp4') ORDER BY i.start DESC,i.id")){
            Map<String,Integer> counts=new HashMap<>();
            Map<String,List<Track>> recent=new HashMap<>();
            while(ids.next()){
                String key=ids.getString(1),id=ids.getString(2);
                if(EXCLUDED.contains(key+":"+id))continue;
                if(counts.merge(key,1,Integer::sum)>50)continue;
                detail.setString(1,key);
                detail.setString(2,id);
                try(ResultSet r=detail.executeQuery()){
                    if(!r.next())throw new SQLException("Missing source detail");
                    JSONObject song=new JSONObject(r.getString(4));
                    recent.computeIfAbsent(key,k->new ArrayList<>()).add(new Track(key,id,song.optString("artist"),song.optString("title"),
                        song.optString("url"),r.getLong(3),r.getLong(5),r.getLong(6),song.optString("mime","audio/mpeg"),song.optString("botIdentity"),song.optString("botRevision"),r.getLong(7)));
                }
            }
            recent.forEach((key,tracks)->sources.put(key,new Source(counts.get(key),List.copyOf(tracks))));
        }
        return Map.copyOf(sources);
    }
    static List<Track> search(Path path,String name,LocalDate from,LocalDate to,Set<String> sources,boolean group,BooleanSupplier stop)throws Exception{
        return search(path,name,from,to,sources,group,false,false,"",null,stop);
    }
    static List<Track> search(Path path,String name,LocalDate from,LocalDate to,Set<String> sources,boolean group,
            boolean exact,boolean smaller,String preferred,WindowsLimits policy,BooleanSupplier stop)throws Exception{
        return search(path,name,from,to,sources,group,exact,smaller,preferred,policy,false,stop);
    }
    static List<Track> search(Path path,String name,LocalDate from,LocalDate to,Set<String> sources,boolean group,
            boolean exact,boolean smaller,String preferred,WindowsLimits policy,boolean archives,BooleanSupplier stop)throws Exception{
        if(name.length()>256||from!=null&&(to==null||to.isBefore(from)))throw new IllegalArgumentException();
        String term=normalize(name);
        if(term.isEmpty()&&from==null)throw new IllegalArgumentException();
        PreparedSearch q=term.isEmpty()?null:new PreparedSearch(term);
        if(sources.isEmpty())return List.of();
        // Apply selective source filters before joins and sorting. Leave the all-source plan alone.
        List<String> selected=sources.size()<4?List.copyOf(sources):List.of();
        String[] hints=q==null?new String[0]:q.requiredFragments();
        String sql="SELECT i.source,i.id,i.start,i.words,i.item,coalesce(f.size,0),"+(exact?"d.exact_group":"d.smart_group")+",coalesce(f.duration_ms,0) FROM items i JOIN catalog_duplicate_index d USING(source,id) LEFT JOIN catalog_file_info f USING(source,id) WHERE 1=1"
            +(selected.isEmpty()?"":" AND i.source IN ("+String.join(",",Collections.nCopies(selected.size(),"?"))+")")
            +(from==null?"":" AND i.start>0 AND i.end>=? AND i.start<?")
            +(hints.length==0?"":hints.length==1?" AND instr(i.words,?)>0":" AND (instr(i.words,?)>0 OR instr(i.words,?)>0)")
            +" ORDER BY i.start DESC,i.source,i.id";
        List<Track> tracks=new ArrayList<>();Map<Long,Integer> groups=new HashMap<>();
        try(Connection db=open(path);PreparedStatement stmt=db.prepareStatement(sql)){
            int arg=1;
            for(String source:selected)stmt.setString(arg++,source);
            if(from!=null){
                stmt.setLong(arg++,from.atStartOfDay(ZONE).toInstant().toEpochMilli());
                stmt.setLong(arg++,to.plusDays(1).atStartOfDay(ZONE).toInstant().toEpochMilli());
            }
            for(String hint:hints)stmt.setString(arg++,hint);
            try(ResultSet r=stmt.executeQuery()){
                while(r.next()){
                    if(stop.getAsBoolean())throw new InterruptedIOException();
                    if(!sources.contains(r.getString(1))||q!=null&&!q.matchesDocument(r.getString(4)))continue;
                    if(EXCLUDED.contains(r.getString(1)+":"+r.getString(2)))continue;
                    JSONObject s=new JSONObject(r.getString(5));
                    boolean archive=WindowsZip.MIME.equals(s.optString("mime"));
                    if(archive?!archives:!WindowsDownloads.supported(s.optString("mime","audio/mpeg")))continue;
                    long key=archive?0:r.getLong(7);
                    Track track=new Track(r.getString(1),r.getString(2),s.optString("artist"),s.optString("title"),
                        s.optString("url"),r.getLong(3),r.getLong(6),key,s.optString("mime","audio/mpeg"),s.optString("botIdentity"),s.optString("botRevision"),r.getLong(8));
                    if(policy!=null&&!policy.accept(track))continue;
                    if(group&&key>0){
                        Integer position=groups.putIfAbsent(key,tracks.size());
                        if(position!=null){
                            if(prefer(track,tracks.get(position),preferred,smaller))tracks.set(position,track);
                            continue;
                        }
                    }
                    tracks.add(track);
                }
            }
        }
        return List.copyOf(tracks);
    }
    private static int rankOf(String order,String key){
        int i=order.indexOf(key),end=i+key.length();
        return i>=0&&(i==0||order.charAt(i-1)==',')&&(end==order.length()||order.charAt(end)==',')?i:-1;
    }
    static boolean prefer(Track next,Track before,String preferred,boolean smaller){
        int a=rankOf(preferred,next.source()),b=rankOf(preferred,before.source());
        if(a!=b)return a>=0&&(b<0||a<b);
        return smaller&&next.bytes()>0&&(before.bytes()<=0||next.bytes()<before.bytes());
    }
}
