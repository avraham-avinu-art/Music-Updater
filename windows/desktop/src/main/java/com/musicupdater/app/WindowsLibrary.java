package com.musicupdater.app;

import java.io.*;
import java.nio.file.*;
import java.sql.*;
import java.time.*;
import java.util.*;
import static com.musicupdater.app.WindowsCatalog.Track;

/** User-owned data remains separate from replaceable signed catalogs. */
final class WindowsLibrary {
    private final Path db;
    WindowsLibrary(Path dir)throws Exception{
        db=dir.resolve("library.db");
        try(Connection c=connect();Statement s=c.createStatement()){
            s.execute("CREATE TABLE IF NOT EXISTS extracted(path TEXT PRIMARY KEY,length INTEGER NOT NULL)");
            s.execute("CREATE TABLE IF NOT EXISTS failures(source TEXT,id TEXT,artist TEXT,title TEXT,url TEXT,date INTEGER,bytes INTEGER,groupId INTEGER,mime TEXT,identity TEXT,revision TEXT,PRIMARY KEY(source,id))");
            s.execute("CREATE TABLE IF NOT EXISTS downloads(source TEXT,id TEXT,path TEXT,name TEXT,at INTEGER,PRIMARY KEY(source,id))");
            // Preserve the latest-path map for automatic updates. Keep individual
            // completed downloads separately, including deliberate repeat downloads.
            c.setAutoCommit(false);
            try{
                s.execute("CREATE TABLE IF NOT EXISTS completed(event INTEGER PRIMARY KEY,source TEXT,id TEXT,path TEXT,name TEXT,at INTEGER)");
                boolean measured=false;
                try(ResultSet columns=s.executeQuery("PRAGMA table_info(completed)")){
                    while(columns.next())if(columns.getString("name").equals("bytes"))measured=true;
                }
                if(!measured)s.execute("ALTER TABLE completed ADD COLUMN bytes INTEGER NOT NULL DEFAULT 0");
                s.execute("CREATE INDEX IF NOT EXISTS completed_track ON completed(source,id,event DESC)");
                s.execute("CREATE INDEX IF NOT EXISTS completed_at ON completed(at)");
                s.execute("INSERT INTO completed(source,id,path,name,at) SELECT source,id,path,name,at FROM downloads WHERE NOT EXISTS(SELECT 1 FROM completed) ORDER BY at");
                c.commit();
            }catch(SQLException problem){c.rollback();throw problem;}
            finally{c.setAutoCommit(true);}
            s.execute("CREATE TABLE IF NOT EXISTS lists(number INTEGER PRIMARY KEY,name TEXT UNIQUE NOT NULL)");
            s.execute("CREATE TABLE IF NOT EXISTS results(list INTEGER NOT NULL REFERENCES lists(number) ON DELETE CASCADE,position INTEGER,source TEXT,id TEXT,artist TEXT,title TEXT,url TEXT,date INTEGER,bytes INTEGER,groupId INTEGER,mime TEXT,identity TEXT,revision TEXT,PRIMARY KEY(list,position))");
            for(String table:List.of("results","failures")){
                boolean present=false;
                try(ResultSet fields=s.executeQuery("PRAGMA table_info("+table+")")){
                    while(fields.next())if(fields.getString("name").equals("duration_ms"))present=true;
                }
                if(!present)s.execute("ALTER TABLE "+table+" ADD COLUMN duration_ms INTEGER NOT NULL DEFAULT 0");
            }
        }
    }
    private Connection connect()throws SQLException{
        Connection c=DriverManager.getConnection("jdbc:sqlite:"+db.toUri().toASCIIString());
        try(Statement s=c.createStatement()){s.execute("PRAGMA foreign_keys=ON");}
        return c;
    }
    synchronized String save(String requested,List<Track> rows)throws SQLException{
        try(Connection c=connect()){
            c.setAutoCommit(false);
            String name=save(c,requested,rows);c.commit();return name;
        }
    }
    synchronized void importLists(List<Map.Entry<String,List<Track>>> lists)throws SQLException{
        try(Connection c=connect()){
            c.setAutoCommit(false);
            try{
                for(var list:lists)save(c,list.getKey(),list.getValue());
                c.commit();
            }catch(SQLException|RuntimeException error){c.rollback();throw error;}
        }
    }
    private String save(Connection c,String requested,List<Track> rows)throws SQLException{
        String base=requested.trim();
        if(rows.isEmpty()||base.isEmpty())throw new IllegalArgumentException();
        String name=base;
        try(PreparedStatement p=c.prepareStatement("INSERT OR IGNORE INTO lists(name) VALUES(?)")){
            for(int i=2;;i++){
                p.setString(1,name);
                if(p.executeUpdate()==1)break;
                name=base+" ("+i+")";
            }
        }
        long id;
        try(Statement p=c.createStatement();ResultSet r=p.executeQuery("SELECT last_insert_rowid()")){r.next();id=r.getLong(1);}
        try(PreparedStatement p=c.prepareStatement("INSERT INTO results VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)")){
            int n=0;
            for(Track t:rows){
                p.setLong(1,id);p.setInt(2,n++);p.setString(3,t.source());p.setString(4,t.id());
                p.setString(5,t.artist());p.setString(6,t.title());p.setString(7,t.url());
                p.setLong(8,t.date());p.setLong(9,t.bytes());p.setLong(10,t.groupId());
                p.setString(11,t.mime());p.setString(12,t.identity());p.setString(13,t.revision());p.setLong(14,t.durationMs());
                p.addBatch();
                if(n%200==0)p.executeBatch();
            }
            p.executeBatch();
        }
        return name;
    }
    List<String> names()throws SQLException{
        List<String> out=new ArrayList<>();
        try(Connection c=connect();Statement p=c.createStatement();ResultSet r=p.executeQuery("SELECT name FROM lists ORDER BY number DESC")){
            while(r.next())out.add(r.getString(1));
        }
        return out;
    }
    List<Track> open(String name)throws SQLException{
        List<Track> out=new ArrayList<>();
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("SELECT * FROM results WHERE list=(SELECT number FROM lists WHERE name=?) ORDER BY position")){
            p.setString(1,name);
            try(ResultSet r=p.executeQuery()){
                while(r.next())out.add(new Track(r.getString(3),r.getString(4),r.getString(5),r.getString(6),r.getString(7),
                    r.getLong(8),r.getLong(9),r.getLong(10),r.getString(11),r.getString(12),r.getString(13),r.getLong(14)));
            }
        }
        return List.copyOf(out);
    }
    synchronized String rename(String previous,String requested)throws SQLException{
        String base=requested.trim();
        if(base.isBlank())throw new IllegalArgumentException();
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("UPDATE lists SET name=? WHERE name=?")){
            Set<String> taken=new HashSet<>(names());
            taken.remove(previous);
            String name=base;
            for(int i=2;taken.contains(name);i++)name=base+" ("+i+")";
            p.setString(1,name);p.setString(2,previous);
            if(p.executeUpdate()!=1)throw new SQLException("Missing list");
            return name;
        }
    }
    void remove(String name)throws SQLException{
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("DELETE FROM lists WHERE name=?")){
            p.setString(1,name);p.executeUpdate();
        }
    }
    void failed(Track t)throws SQLException{
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("INSERT OR REPLACE INTO failures VALUES(?,?,?,?,?,?,?,?,?,?,?,?)")){
            p.setString(1,t.source());p.setString(2,t.id());p.setString(3,t.artist());p.setString(4,t.title());
            p.setString(5,t.url());p.setLong(6,t.date());p.setLong(7,t.bytes());p.setLong(8,t.groupId());
            p.setString(9,t.mime());p.setString(10,t.identity());p.setString(11,t.revision());p.setLong(12,t.durationMs());p.executeUpdate();
        }
    }
    List<Track> failures()throws SQLException{
        List<Track> rows=new ArrayList<>();
        try(Connection c=connect();Statement s=c.createStatement();ResultSet r=s.executeQuery("SELECT * FROM failures ORDER BY rowid DESC")){
            while(r.next())rows.add(new Track(r.getString(1),r.getString(2),r.getString(3),r.getString(4),
                r.getString(5),r.getLong(6),r.getLong(7),r.getLong(8),r.getString(9),r.getString(10),r.getString(11),r.getLong(12)));
        }
        return List.copyOf(rows);
    }
    WindowsLimits.Usage usage(WindowsLimits limits,LocalDate today)throws SQLException{
        try(Connection c=connect();PreparedStatement p=c.prepareStatement(
            "SELECT sum(CASE WHEN at>=? THEN bytes ELSE 0 END),sum(bytes) FROM completed WHERE at>=? AND at<?")){
            p.setLong(1,today.atStartOfDay(WindowsCatalog.ZONE).toInstant().toEpochMilli());
            p.setLong(2,limits.monthStart(today).atStartOfDay(WindowsCatalog.ZONE).toInstant().toEpochMilli());
            p.setLong(3,today.plusDays(1).atStartOfDay(WindowsCatalog.ZONE).toInstant().toEpochMilli());
            try(ResultSet r=p.executeQuery()){r.next();return new WindowsLimits.Usage(r.getLong(1),r.getLong(2));}
        }
    }
    void record(Track t,Path path)throws SQLException{
        record(t,List.of(path),path.toFile().length());
    }
    void record(Track t,List<Path> paths,long transferred)throws SQLException{
        Path path=paths.get(0);
        try(Connection c=connect();PreparedStatement p=c.prepareStatement("INSERT OR REPLACE INTO downloads VALUES(?,?,?,?,?)")){
            c.setAutoCommit(false);
            p.setString(1,t.source());p.setString(2,t.id());p.setString(3,path.toString());
            p.setString(4,t.name());p.setLong(5,System.currentTimeMillis());p.executeUpdate();
            try(PreparedStatement event=c.prepareStatement("INSERT INTO completed(source,id,path,name,at,bytes) VALUES(?,?,?,?,?,?)")){
                long now=System.currentTimeMillis();
                for(Path saved:paths){
                    event.setString(1,t.source());event.setString(2,t.id());event.setString(3,saved.toString());
                    event.setString(4,t.archive()?saved.getFileName().toString():t.name());event.setLong(5,now);
                    event.setLong(6,transferred);event.addBatch();
                    transferred=0; // An album is one network transfer, including when it yields multiple songs.
                }
                event.executeBatch();
            }
            if(t.archive()){
                try(PreparedStatement add=c.prepareStatement("INSERT OR REPLACE INTO extracted VALUES(?,?)")){
                    for(Path song:paths){
                        if(!WindowsFolderScan.audioName(song))continue;
                        long length=song.toFile().length();
                        if(length<=0)continue;
                        add.setString(1,song.toString());add.setLong(2,length);add.addBatch();
                    }
                    add.executeBatch();
                }
            }
            try(PreparedStatement clear=c.prepareStatement("DELETE FROM failures WHERE source=? AND id=?")){
                clear.setString(1,t.source());clear.setString(2,t.id());clear.executeUpdate();
            }
            c.commit();
        }
    }
    Map<Long,List<Path>> extracted()throws SQLException{
        Map<Long,List<Path>> files=new HashMap<>();
        try(Connection c=connect();Statement s=c.createStatement();
            ResultSet rows=s.executeQuery("SELECT length,path FROM extracted")){
            while(rows.next())files.computeIfAbsent(rows.getLong(1),k->new ArrayList<>()).add(Path.of(rows.getString(2)));
        }
        return files;
    }
    record Entry(String source,String name,String path,long at){}
    List<Entry> completed()throws SQLException{
        List<Entry> out=new ArrayList<>();
        try(Connection c=connect();Statement s=c.createStatement();ResultSet r=s.executeQuery("SELECT source,name,path,at FROM completed ORDER BY event DESC")){
            while(r.next())out.add(new Entry(r.getString(1),r.getString(2),r.getString(3),r.getLong(4)));
        }
        return List.copyOf(out);
    }
    // A later manual download may have been removed while an earlier copy still exists.
    Path playableCopy(Track track)throws SQLException{
        try(Connection c=connect();PreparedStatement p=c.prepareStatement(
                "SELECT path FROM completed WHERE source=? AND id=? ORDER BY event DESC")){
            p.setString(1,track.source());
            p.setString(2,track.id());
            try(ResultSet matches=p.executeQuery()){
                while(matches.next()){
                    String stored=matches.getString(1);
                    if(stored==null)continue;
                    try{
                        Path file=Path.of(stored);
                        if(file.isAbsolute()&&file.getFileName()!=null&&WindowsDownloads.playable(file,track))return file;
                    }catch(InvalidPathException|SecurityException unavailable){ /* Try the previous copy. */ }
                }
            }
        }
        return null;
    }
    Map<String,String> downloaded()throws SQLException{
        Map<String,String> out=new LinkedHashMap<>();
        try(Connection c=connect();Statement s=c.createStatement();ResultSet r=s.executeQuery("SELECT source,id,path FROM downloads ORDER BY at DESC")){
            while(r.next())out.put(r.getString(1)+"\n"+r.getString(2),r.getString(3));
        }
        return out;
    }
}
