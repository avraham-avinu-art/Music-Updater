package com.musicupdater.app;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class WindowsFolderScanTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();
    @Test public void nestedReadOnlyScanIgnoresEmptyAndNonAudio()throws Exception{
        Path root=tmp.newFolder().toPath(),child=Files.createDirectory(root.resolve("album"));
        Path first=Files.writeString(child.resolve("א.MP3"),"test"),second=Files.writeString(root.resolve("b.flac"),"test");
        Files.createFile(root.resolve("empty.mp3"));
        Files.writeString(root.resolve("a.mp3.exe"),"test");
        Files.writeString(root.resolve("v.mp4"),"test");
        var rows=WindowsFolderScan.scan(root,()->false,n->{});
        assertEquals(Set.of(first.toString(),second.toString()),new HashSet<>(rows.paths()));
        assertFalse(rows.stopped());assertEquals(0,rows.inaccessible());
        var joined=WindowsFolderScan.combine(List.of(first.toString(),root.resolve("absent.mp3").toString()),rows.paths());
        assertArrayEquals(new String[]{first.toString(),second.toString()},joined);
        assertEquals("test",Files.readString(first));
        assertThrows(java.io.IOException.class,()->WindowsFolderScan.scan(first,()->false,n->{}));
    }
    @Test public void partialResultsAndNoLinkTraversal()throws Exception{
        var root=tmp.newFolder().toPath();
        for(int i=0;i<300;i++)Files.writeString(root.resolve(i+".opus"),"x");
        if(!System.getProperty("os.name").startsWith("Windows")){
            Files.createSymbolicLink(root.resolve("loop"),root);
            Files.createSymbolicLink(root.resolve("alias.mp3"),root.resolve("1.opus"));
        }
        AtomicBoolean stop=new AtomicBoolean();
        var partial=WindowsFolderScan.scan(root,stop::get,n->stop.set(true));
        assertTrue(partial.stopped());assertEquals(256,partial.paths().size());
        assertEquals(300,WindowsFolderScan.scan(root,()->false,n->{}).paths().size());
    }
}
