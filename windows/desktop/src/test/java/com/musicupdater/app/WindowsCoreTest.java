package com.musicupdater.app;

import org.junit.*;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;
import org.json.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.time.LocalDate;

public class WindowsCoreTest {
    @Test public void restorePreferencesDoesNotImportDeviceState()throws Exception{
        var prefs=java.util.prefs.Preferences.userRoot().node("MusicUpdaterTest/"+UUID.randomUUID());
        Path file=Files.createTempDirectory("backup-test").resolve("prefs.mub");
        try{
            prefs.putBoolean("dailyCatalog",true);prefs.putInt("resetDay",28);prefs.put("path","A");prefs.putBoolean("startup",true);
            prefs.putInt("updateFrom",20500);prefs.putBoolean("archives",true);prefs.putBoolean("unpack",true);
            WindowsBackup.export(file,false,prefs,null);
            prefs.clear();prefs.put("path","B");
            WindowsBackup.restore(file,false,prefs,null,null);
            assertEquals(20500,prefs.getInt("updateFrom",0));assertTrue(prefs.getBoolean("archives",false));assertTrue(prefs.getBoolean("unpack",false));
            assertTrue(prefs.getBoolean("dailyCatalog",false));assertEquals(28,prefs.getInt("resetDay",1));
            assertEquals("B",prefs.get("path",""));assertFalse(prefs.getBoolean("startup",false));
            assertThrows(IOException.class,()->WindowsBackup.restore(file,true,prefs,null,null));
        }finally{prefs.removeNode();Files.deleteIfExists(file);Files.delete(file.getParent());}
    }
    @Test public void sortingKeepsUnknownValuesLastAndOriginalOrderIntact(){
        var a=new WindowsCatalog.Track("s","1","","א","",50,8,0,"","","",12);
        var b=new WindowsCatalog.Track("s","2","","ב","",60,4,0,"","","",13);
        var c=new WindowsCatalog.Track("s","3","","ג","",0,0,0,"","","",0);
        var rows=List.of(c,b,a);
        for(var order:WindowsCatalog.Order.values()){
            var expected=switch(order){
                case ORIGINAL -> rows;
                case NEWEST,SMALL,LONGEST -> List.of(b,a,c);
                default -> List.of(a,b,c);
            };
            assertEquals(expected,order.apply(rows));
        }
    }
    @Test public void earlierLibraryDownloadsMigrateOnce()throws Exception{
        Path dir=temp.newFolder().toPath();
        try(var db=java.sql.DriverManager.getConnection("jdbc:sqlite:"+dir.resolve("library.db").toUri().toASCIIString());
            var sql=db.createStatement()){
            sql.execute("CREATE TABLE downloads(source TEXT,id TEXT,path TEXT,name TEXT,at INTEGER,PRIMARY KEY(source,id))");
            sql.execute("INSERT INTO downloads VALUES('news','1','original.mp3','song',1234)");
        }
        for(int attempt=0;attempt<2;attempt++){
            var storage=new WindowsLibrary(dir);
            assertEquals(List.of(new WindowsLibrary.Entry("news","song","original.mp3",1234)),storage.completed());
            assertEquals("original.mp3",storage.downloaded().get("news\n1"));
        }
    }
    @Rule public TemporaryFolder temp=new TemporaryFolder();
    @Test public void retrySurvivesRestartAndClearsOnSuccess()throws Exception{
        Path dir=temp.newFolder().toPath();
        var db=new WindowsLibrary(dir);
        var track=new WindowsCatalog.Track("news","123","a","b","https://example.org/a.mp3",50,60,70,"audio/mpeg","i","r");
        db.failed(track);db.failed(track);
        assertEquals(List.of(track),new WindowsLibrary(dir).failures());
        assertTrue(db.downloaded().isEmpty());
        db.record(track,dir.resolve("a.mp3"));
        assertTrue(db.failures().isEmpty());assertTrue(db.downloaded().containsKey(track.key()));
        db.record(track,dir.resolve("b.mp3"));
        var reopened=new WindowsLibrary(dir);
        assertEquals(2,reopened.completed().size());
        assertEquals(1,reopened.downloaded().size());
        assertEquals(dir.resolve("b.mp3").toString(),reopened.completed().get(0).path());
        assertEquals(dir.resolve("a.mp3").toString(),reopened.completed().get(1).path());
    }
    @Test public void reconnectChecksVolumeNotLetterAndFiresOnce()throws Exception{
        Path a=temp.newFolder().toPath().toRealPath(),b=temp.newFolder().toPath().toRealPath();
        Map<Path,String> ids=new HashMap<>();
        ids.put(a,"one");ids.put(b,"other");
        WindowsDestination.Volumes v=new WindowsDestination.Volumes(){
            public List<Path> roots(){return List.of(a,b);}
            public String id(Path p){return ids.get(p);}
        };
        var folder=Files.createDirectory(a.resolve("music"));
        var dest=WindowsDestination.choose(folder,v);
        var trigger=new WindowsDestination.Trigger();
        assertTrue(trigger.poll(dest,v).isEmpty());
        ids.put(a,"replacement");trigger.missed();
        assertTrue(trigger.poll(dest,v).isEmpty());
        ids.put(b,"one");assertTrue(trigger.poll(dest,v).isEmpty());
        Path expected=Files.createDirectory(b.resolve("music"));
        assertEquals(expected,trigger.poll(dest,v).orElseThrow());
        assertTrue(trigger.poll(dest,v).isEmpty());
        trigger.missed();trigger.cancel();assertTrue(trigger.poll(dest,v).isEmpty());
    }
    @Test public void avoidsClobberingAndRejectsHtml()throws Exception{
        Path part=temp.newFile().toPath();
        Files.writeString(part,"<html>Not music</html>");
        assertThrows(IOException.class,()->WindowsDownloads.mp3(part));
        byte[] bytes=new byte[417*3];
        for(int j=0;j<bytes.length;j+=417){bytes[j]=-1;bytes[j+1]=-5;bytes[j+2]=-112;}
        Files.write(part,bytes);WindowsDownloads.mp3(part);
        Path first=WindowsDownloads.publish(part,"song");
        var track=new WindowsCatalog.Track("news","id","artist","song","",0,bytes.length,0,"audio/mpeg","","");
        assertTrue(WindowsDownloads.playable(first,track));
        var history=new WindowsLibrary(temp.newFolder().toPath());
        history.record(track,first);
        Path second=Files.write(first.resolveSibling("repeat.mp3"),bytes);
        history.record(track,second);
        assertEquals(second,history.playableCopy(track));
        Files.delete(second);
        assertEquals(first,history.playableCopy(track));
        assertFalse(WindowsDownloads.playable(first.resolveSibling("missing.mp3"),track));
        assertFalse(WindowsDownloads.playable(null,track));
        Files.writeString(part,"other");
        assertEquals("song (2).mp3",WindowsDownloads.publish(part,"song").getFileName().toString());
        assertArrayEquals(bytes,Files.readAllBytes(first));
        assertFalse(WindowsDownloads.safeName("../CON\\music").contains("/"));
        assertEquals("_NUL",WindowsDownloads.safeName("NUL"));
    }
    @Test public void reassignedSerialIsNotAValidDownload()throws Exception{
        var t=new WindowsCatalog.Track("bot","s:1","A","T","",0,0,0,"audio/mpeg","a".repeat(32),"");
        var part=new JSONObject().put("1",new JSONArray().put("b".repeat(32)).put("c".repeat(32)));
        assertThrows(IOException.class,()->WindowsDownloads.entry(t,part,"1"));
        part.getJSONArray("1").put(0,t.identity());
        assertTrue(WindowsDownloads.entry(t,part,"1").endsWith("c".repeat(32)+".mp3"));
    }
    @Test public void preparedWordsMatchOnlyWholeTokens(){
        var q=new PreparedSearch(WindowsCatalog.normalize("מוזיקה"));
        assertTrue(q.matchesDocument("\nמוסיקה"));
        assertFalse(q.matchesDocument("\nמוזיקאי"));
    }
    @Test public void publishedCatalogRoundtrip()throws Exception{
        String input=System.getenv("WINDOWS_CATALOG_FIXTURE");
        if(input==null)throw new AssertionError("Provide the signed public catalog fixture");
        Path fixture=Path.of(input);
        String raw=Files.readString(fixture.resolve("catalog.json"));
        var m=CatalogDeliveryPackage.verify(raw,System.currentTimeMillis());
        Path dir=temp.newFolder().toPath();
        Path db=dir.resolve(m.dbSha256+".db");
        Path packed=Files.copy(fixture.resolve("catalog.sqlite.gz"),dir.resolve("staged.gz"));
        CatalogDeliveryPackage.verifyAndUnpack(packed.toFile(),db.toFile(),m,()->false);
        Files.writeString(dir.resolve("catalog.json"),raw);
        assertEquals(db,new WindowsCatalog(dir).snapshot().db());
        var sources=Set.of("bot","nigun","news","shmil");
        var summary=WindowsCatalog.overview(db);
        for(String source:sources){
            var latest=summary.get(source);
            assertTrue(latest.count()>=50);
            assertEquals(50,latest.latest().size());
            assertTrue(latest.latest().stream().allMatch(t->t.source().equals(source)));
        }
        var all=WindowsCatalog.search(db,"ניגון",null,null,sources,false,()->false);
        var groups=WindowsCatalog.search(db,"ניגון",null,null,sources,true,()->false);
        assertTrue(all.size()>200);
        for(var subset:List.of(Set.of("news"),Set.of("bot","shmil"),Set.of("shmil","news","nigun"))){
            assertEquals(all.stream().filter(t->subset.contains(t.source())).toList(),
                    WindowsCatalog.search(db,"ניגון",null,null,subset,false,()->false));
        }
        assertTrue(WindowsCatalog.search(db,"ניגון",null,null,Set.of(),false,()->false).isEmpty());
        assertTrue(groups.size()<=all.size());
        LocalDate d=LocalDate.parse("2026-12-24");
        var day=WindowsCatalog.search(db,"",d,d,Set.of("news"),false,()->false);
        assertTrue(day.stream().anyMatch(x->x.title().contains("ביז אהער")));
        assertTrue(day.stream().allMatch(x->x.day().equals(d.toString())));
        System.out.printf("catalog=%d all=%d groups=%d day=%d%n",m.rows,all.size(),groups.size(),day.size());
        assertTrue(WindowsCatalog.search(db,"בניין עדי עד",null,null,sources,false,()->false)
                .stream().noneMatch(t->t.id().equals("n:8pb5k4")));
        var library=new WindowsLibrary(dir);
        assertEquals("ניגון",library.save("ניגון",all));
        assertEquals("ניגון (2)",library.save("ניגון",groups));
        assertEquals(all,library.open("ניגון"));
        assertEquals(groups,library.open("ניגון (2)"));
        assertTrue(all.stream().anyMatch(t->t.durationMs()>0));
        assertEquals("שלישי",library.save("שלישי",groups));
        assertEquals("ניגון (3)",library.rename("שלישי","ניגון"));
        assertEquals(groups,library.open("ניגון (3)"));
        assertEquals("שינוי",library.rename("ניגון (3)","שינוי"));library.remove("שינוי");
        library.remove("ניגון");
        assertEquals(List.of("ניגון (2)"),library.names());
        Path backup=dir.resolve("saved.mub");
        WindowsBackup.export(backup,true,null,library);
        WindowsBackup.restore(backup,true,null,library,db);
        assertEquals(groups,library.open("ניגון (2) (2)"));
        byte[] bytes=Files.readAllBytes(backup);
        Files.write(backup,Arrays.copyOf(bytes,bytes.length-3));
        assertThrows(IOException.class,()->WindowsBackup.restore(backup,true,null,library,db));
        assertEquals(2,library.names().size());
        library.record(all.get(0),db);
        assertTrue(new WindowsLibrary(dir).downloaded().containsKey(all.get(0).key()));
        Files.writeString(db,"broken");
        assertNull(new WindowsCatalog(dir).snapshot());
    }
}
