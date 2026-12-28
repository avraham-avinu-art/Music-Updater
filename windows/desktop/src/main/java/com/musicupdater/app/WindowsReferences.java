package com.musicupdater.app;

import java.io.*;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.function.BooleanSupplier;
import static com.musicupdater.app.WindowsCatalog.Track;

/** Read-only user files. The index is separate from both the library and download history. */
final class WindowsReferences {
    private final Path db;
    WindowsReferences(Path dir)throws SQLException{
        db=dir.resolve("references.db");
        try(Connection c=open();Statement s=c.createStatement()){
            s.execute("CREATE TABLE IF NOT EXISTS files(path TEXT PRIMARY KEY,bytes INTEGER NOT NULL,modified INTEGER NOT NULL)");
            s.execute("CREATE INDEX IF NOT EXISTS by_size ON files(bytes)");
            s.execute("CREATE TABLE IF NOT EXISTS matches(track TEXT PRIMARY KEY,path TEXT,bytes INTEGER,modified INTEGER)");
        }
    }
    private Connection open()throws SQLException{
        return DriverManager.getConnection("jdbc:sqlite:"+db.toUri().toASCIIString());
    }
    long count()throws SQLException{
        try(Connection c=open();Statement s=c.createStatement();ResultSet r=s.executeQuery("SELECT count(*) FROM files")){
            r.next();return r.getLong(1);
        }
    }
    void clear()throws SQLException{
        try(Connection c=open();Statement s=c.createStatement()){s.executeUpdate("DELETE FROM files");s.executeUpdate("DELETE FROM matches");}
    }
    void add(List<WindowsCopies.Stamp> entries)throws SQLException{
        try(Connection c=open();PreparedStatement p=c.prepareStatement("INSERT OR REPLACE INTO files VALUES(?,?,?)")){
            c.setAutoCommit(false);
            int n=0;
            for(var entry:entries){
                p.setString(1,entry.path().toString());p.setLong(2,entry.attrs().size());
                p.setLong(3,entry.attrs().lastModifiedTime().toMillis());p.addBatch();
                if(++n%500==0)p.executeBatch();
            }
            p.executeBatch();c.commit();
        }
    }
    List<Path> candidates(long size){
        if(size<=0)return List.of();
        List<Path> result=new ArrayList<>();
        try(Connection c=open();PreparedStatement q=c.prepareStatement("SELECT path,modified FROM files WHERE bytes=?")){
            q.setLong(1,size);
            try(ResultSet r=q.executeQuery()){
                while(r.next()){
                    Path file=Path.of(r.getString(1));
                    try{
                        var now=WindowsCopies.Stamp.read(file).attrs();
                        if(now.size()==size&&now.lastModifiedTime().toMillis()==r.getLong(2))result.add(file);
                    }catch(IOException|SecurityException missing){/* Removable or moved file. */}
                }
            }
        }catch(SQLException unavailable){return List.of();}
        return result;
    }
    private String key(Track track){
        return track.key()+"\n"+track.url()+"\n"+track.revision()+"\n"+track.bytes();
    }
    private void remember(Track track,WindowsCopies.Stamp stamp){
        try(Connection c=open();PreparedStatement p=c.prepareStatement("INSERT OR REPLACE INTO matches VALUES(?,?,?,?)")){
            p.setString(1,key(track));p.setString(2,stamp.path().toString());p.setLong(3,stamp.attrs().size());
            p.setLong(4,stamp.attrs().lastModifiedTime().toMillis());p.executeUpdate();
        }catch(SQLException unavailable){/* Cache only. */}
    }
    Path match(Track track,Path catalog,boolean compareBytes,BooleanSupplier stop){
        if(compareBytes)try(Connection c=open();PreparedStatement q=c.prepareStatement(
                "SELECT path,bytes,modified FROM matches JOIN files USING(path,bytes,modified) WHERE track=?")){
            q.setString(1,key(track));
            try(ResultSet r=q.executeQuery()){
                if(r.next()){
                    Path path=Path.of(r.getString(1));
                    var attr=WindowsCopies.Stamp.read(path).attrs();
                    if(attr.size()==r.getLong(2)&&attr.lastModifiedTime().toMillis()==r.getLong(3))return path;
                }
            }
        }catch(SQLException|IOException|SecurityException unavailable){/* Fall through to a fresh match. */}
        var files=candidates(track.bytes());
        if(files.isEmpty())return null;
        String original="",digest="";
        if(catalog!=null)try(Connection c=WindowsCatalog.open(catalog);PreparedStatement q=c.prepareStatement(
                "SELECT json_extract(i.item,'$.fileName'),f.observed_md5 FROM items i LEFT JOIN catalog_file_info f USING(source,id) WHERE i.source=? AND i.id=?")){
            q.setString(1,track.source());q.setString(2,track.id());
            try(ResultSet r=q.executeQuery()){
                if(r.next()){original=r.getString(1);digest=r.getString(2);}
            }
        }catch(SQLException ignored){return null;}
        String generated=WindowsDownloads.safeName(track.name())+WindowsDownloads.extension(track);
        for(Path file:files){
            if(stop.getAsBoolean())return null;
            String name=file.getFileName().toString();
            if(!compareBytes){
                if(name.equalsIgnoreCase(original)||name.equalsIgnoreCase(generated))return file;
            }else if(digest!=null&&digest.matches("(?i)[0-9a-f]{32}")){
                try(InputStream in=Files.newInputStream(file,LinkOption.NOFOLLOW_LINKS)){
                    var before=WindowsCopies.Stamp.read(file);
                    var md=java.security.MessageDigest.getInstance("MD5");
                    byte[] block=new byte[65536];
                    for(int n;(n=in.read(block))!=-1;){
                        if(stop.getAsBoolean())return null;
                        md.update(block,0,n);
                    }
                    if(HexFormat.of().formatHex(md.digest()).equalsIgnoreCase(digest)&&before.current()){remember(track,before);return file;}
                }catch(IOException|java.security.GeneralSecurityException|SecurityException ignored){}
            }
        }
        return null;
    }
    boolean identical(Track track,Path temp,BooleanSupplier stop)throws IOException{
        for(Path file:candidates(Files.size(temp))){
            if(stop.getAsBoolean())throw new InterruptedIOException();
            try{
                var before=WindowsCopies.Stamp.read(file);
                if(WindowsCopies.sameContents(file,temp,stop)&&before.current()){remember(track,before);return true;}
            }catch(InterruptedIOException stopped){throw stopped;}
            catch(IOException|SecurityException missing){/* Try remaining same-size files. */}
        }
        return false;
    }
}
