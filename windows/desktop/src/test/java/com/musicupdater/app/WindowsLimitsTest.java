package com.musicupdater.app;

import org.junit.*;
import org.junit.rules.TemporaryFolder;

import java.nio.file.*;
import java.time.LocalDate;
import java.util.List;
import static org.junit.Assert.*;
import static com.musicupdater.app.WindowsLimits.MB;
import static com.musicupdater.app.WindowsCatalog.Track;

public class WindowsLimitsTest {
    @Rule public TemporaryFolder folder=new TemporaryFolder();
    private Track song(String name,long bytes){
        return new Track("news",name,"",name,"",1,bytes,1,"audio/mpeg","","");
    }
    @Test public void endOfMonthAndYearBoundary(){
        var limits=new WindowsLimits(1,2,31,0,0,List.of());
        assertEquals(LocalDate.of(2024,2,29),limits.monthStart(LocalDate.of(2024,3,12)));
        assertEquals(LocalDate.of(2025,2,28),limits.monthStart(LocalDate.of(2025,2,28)));
        assertEquals(LocalDate.of(2025,12,31),limits.monthStart(LocalDate.of(2026,1,30)));
        assertEquals(10,limits.remaining(new WindowsLimits.Usage(12,2*MB-10)));
        assertEquals(0,limits.remaining(new WindowsLimits.Usage(MB,MB)));
        assertEquals(Long.MAX_VALUE,WindowsLimits.DEFAULT.remaining(new WindowsLimits.Usage(MB,MB)));
    }
    @Test public void filterWholePhrasesAndStableQueue(){
        var limits=new WindowsLimits(0,0,1,8,5,List.of("שיר חדש","LIVE"));
        var small=song("liveband",MB);
        var big=song("שירים",7*MB);
        var unknown=song("חדש",0);
        var songs=List.of(big,song("שִיר - חדש",888),small,song("live!",55),unknown,song("album",9*MB));
        assertEquals(List.of(small,unknown,big),limits.prioritize(songs.stream().filter(limits::accept).toList()));
        assertEquals(songs,WindowsLimits.DEFAULT.prioritize(songs.stream().filter(WindowsLimits.DEFAULT::accept).toList()));
        var news=new WindowsCatalog.Track("news","1","","title","",0,MB,1,"audio/mpeg","","");
        var bot=new WindowsCatalog.Track("bot","2","","title","",0,2*MB,1,"audio/mpeg","","");
        assertTrue(WindowsCatalog.prefer(bot,news,"shmil,bot,news",true));
        assertFalse(WindowsCatalog.prefer(bot,news,"news,bot",false));
        assertTrue(WindowsCatalog.prefer(small,big,"",true));
        assertFalse(WindowsCatalog.prefer(unknown,big,"",true));
    }
    @Test public void countOnlySavedFilesAcrossRestarts()throws Exception{
        var root=folder.getRoot().toPath();
        var store=new WindowsLibrary(root);
        var saved=Files.write(root.resolve("file.mp3"),new byte[46]);
        store.record(song("saved",999),saved);store.record(song("saved",999),saved);
        store.failed(song("failed",150));
        Files.delete(saved);
        var usage=new WindowsLibrary(root).usage(WindowsLimits.DEFAULT,LocalDate.now(WindowsCatalog.ZONE));
        assertEquals(92,usage.today());assertEquals(92,usage.month());
    }
    @Test public void hebrewDateCrossesYear(){
        assertEquals("23/09/2025",WindowsMonths.date(LocalDate.of(2025,9,23),false));
        assertTrue(WindowsMonths.date(LocalDate.of(2025,9,23),true).contains("תשרי"));
    }
    @Test public void verifyScanCacheAndRemoval() throws Exception {
        Path root=folder.newFolder().toPath();
        byte[] bytes={1,2,3};
        var file=Files.write(root.resolve("title.mp3"),bytes);
        var entries=new java.util.ArrayList<WindowsCopies.Stamp>();
        WindowsFolderScan.scan(root,()->false,x->{},entries::add);
        var refs=new WindowsReferences(root);
        refs.add(entries);
        var t=song("title",3);
        assertEquals(file,refs.match(t,null,false,()->false));
        assertNull(refs.match(t,null,true,()->false));
        assertTrue(refs.identical(t,Files.write(root.resolve("test.part"),bytes),()->false));
        assertEquals(file,new WindowsReferences(root).match(t,null,true,()->false));
        refs.clear();
        assertNull(refs.match(t,null,true,()->false));
        assertArrayEquals(bytes,Files.readAllBytes(file));
    }
}
