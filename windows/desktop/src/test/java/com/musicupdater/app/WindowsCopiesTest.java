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
}
