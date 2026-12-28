package com.musicupdater.app;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class WindowsCopiesTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();
    private Path file(String name,String body)throws Exception{
        return Files.writeString(tmp.newFile(name).toPath(),body);
    }
    @Test public void sameSizeIsInsufficientAndOnlyExtraCopiesAreMarked()throws Exception{
        Path a=file("a.mp3","one"),b=file("b.mp3","two"),c=file("c.mp3","one");
        var paths=List.of(a.toString(),b.toString(),c.toString(),a.toString());
        var copies=WindowsCopies.find(paths,()->false);
        assertEquals(Set.of(c.toString()),copies.keySet());
        var pair=copies.get(c.toString());
        assertEquals(a,pair.keep().path());
        assertTrue(pair.recycle(f->f.equals(c.toFile()),()->false));
        assertTrue(WindowsCopies.find(paths,()->true).isEmpty());
    }
    @Test public void changedOrCancelledNeverMoves()throws Exception{
        Path a=file("a.mp3","one"),b=file("b.mp3","one");
        var pair=WindowsCopies.find(List.of(a.toString(),b.toString()),()->false).get(b.toString());
        var called=new AtomicBoolean();
        assertFalse(pair.recycle(f->{called.set(true);return true;},()->true));
        Files.writeString(a,"two");
        Files.setLastModifiedTime(a,pair.keep().attrs().lastModifiedTime());
        assertFalse(pair.recycle(f->{called.set(true);return true;},()->false));
        assertFalse(called.get());
    }
    @Test public void equalSamplesNeverProveEqualFiles() throws Exception {
        byte[] bytes=new byte[1024*1024];
        Path a=Files.write(tmp.newFile("a.mp3").toPath(),bytes);
        Path b=Files.write(tmp.newFile("b.mp3").toPath(),bytes);
        bytes[bytes.length-1]=1;
        Path tail=Files.write(tmp.newFile("tail.mp3").toPath(),bytes);
        bytes[bytes.length/2]=1;
        Path middle=Files.write(tmp.newFile("middle.mp3").toPath(),bytes);
        var files=List.of(a.toString(),tail.toString(),middle.toString(),b.toString());
        var copies=WindowsCopies.find(files,()->false);
        assertEquals(Set.of(b.toString()),copies.keySet());
        assertEquals(a,copies.get(b.toString()).keep().path());
    }
    @Test public void walkMetadataSkipsUniqueSizesAndIgnoresReplacedFiles()throws Exception{
        var a=file("first.mp3","music");
        var b=file("second.mp3","music");
        file("other.mp3","other recording");
        List<WindowsCopies.Stamp> scanned=new ArrayList<>();
        var scan=WindowsFolderScan.scan(tmp.getRoot().toPath(),()->false,n->{},scanned::add);
        var fresh=WindowsCopies.find(scan.paths(),()->false);
        var found=WindowsCopies.findScanned(scanned,()->false);
        assertEquals(1,found.size());
        assertEquals(fresh.keySet(),found.keySet());
        assertTrue(WindowsCopies.findScanned(scanned,()->true).isEmpty());
        Files.writeString(b,"new recording");
        assertTrue(WindowsCopies.findScanned(scanned,()->false).isEmpty());
        assertEquals("music",Files.readString(a));
    }
    @Test public void blockComparisonChecksCancellationAndTailBytes()throws Exception{
        byte[] data=new byte[3*65536];
        Path a=Files.write(tmp.newFile("first.mp3").toPath(),data);
        Path b=Files.write(tmp.newFile("second.mp3").toPath(),data);
        assertTrue(WindowsCopies.sameContents(a,b,()->false));
        int[] polls={0};
        assertThrows(java.io.InterruptedIOException.class,
                ()->WindowsCopies.sameContents(a,b,()->++polls[0]==3));
        Files.write(b,new byte[]{1},StandardOpenOption.APPEND);
        assertFalse(WindowsCopies.sameContents(a,b,()->false));
        data[data.length-1]=1;
        Files.write(b,data);
        assertFalse(WindowsCopies.sameContents(a,b,()->false));
    }
}
