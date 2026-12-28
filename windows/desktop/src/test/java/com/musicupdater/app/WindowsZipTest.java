package com.musicupdater.app;

import java.io.*;
import java.nio.file.*;
import java.time.LocalDate;
import java.util.*;
import java.util.zip.*;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class WindowsZipTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();
    private byte[] audio()throws Exception{
        try(var in=getClass().getResourceAsStream("/test-tone.m4a")){return in.readAllBytes();}
    }
    private Path archive(Map<String,byte[]> files)throws Exception{
        Path zip=tmp.newFile().toPath();
        try(var out=new ZipOutputStream(Files.newOutputStream(zip))){
            for(var file:files.entrySet()){
                out.putNextEntry(new ZipEntry(file.getKey()));
                out.write(file.getValue());out.closeEntry();
            }
        }
        return zip;
    }
    @Test public void safeNamesNoOverwriteAndSingleTransferCharge()throws Exception{
        var root=tmp.newFolder().toPath();
        Files.createDirectory(root.resolve("album"));
        byte[] bytes=audio(),next=bytes.clone();
        next[next.length-1]^=1;
        var zip=archive(Map.of("../../outside.m4a",bytes,"dir\\outside.m4a",next,
                "same.m4a",bytes,"run.exe",new byte[3]));
        long size=Files.size(zip);
        var saved=WindowsZip.save(zip,root,"album",true,false,()->false);
        assertEquals(size,saved.bytes());
        assertEquals(2,saved.paths().size());
        Path dir=root.resolve("album (2)");
        for(var p:saved.paths()){assertEquals(dir,p.getParent());WindowsM4a.verify(p);}
        assertTrue(Files.isRegularFile(dir.resolve("album.zip")));
        assertFalse(Files.exists(root.getParent().resolve("outside.m4a")));
        assertFalse(Files.exists(dir.resolve("run.exe")));
        Path historyDir=tmp.newFolder().toPath();
        var history=new WindowsLibrary(historyDir);
        var track=new WindowsCatalog.Track("news","a","","album","",0,size,0,WindowsZip.MIME,"","");
        history.record(track,saved.paths(),size);
        assertEquals(2,history.completed().size());
        var reopened=new WindowsLibrary(historyDir);
        var candidates=reopened.extracted();
        Path temp=tmp.newFile().toPath();
        Files.write(temp,bytes);
        assertNull(WindowsDownloads.matchingSong(temp,Map.of(),()->false));
        assertThrows(InterruptedIOException.class,()->WindowsDownloads.matchingSong(temp,candidates,()->true));
        Path match=WindowsDownloads.matchingSong(temp,candidates,()->false);
        assertNotNull(match);
        assertEquals(-1,Files.mismatch(temp,match));
        Files.delete(match);
        assertNull(WindowsDownloads.matchingSong(temp,candidates,()->false));
        assertEquals(size,history.usage(WindowsLimits.DEFAULT,LocalDate.now(WindowsCatalog.ZONE)).today());
    }
    @Test public void removeOnlyAfterSuccessfulExtractionAndKeepZipWhenRequested()throws Exception{
        Path root=tmp.newFolder().toPath();
        var zip=archive(Map.of("track.m4a",audio()));
        var saved=WindowsZip.save(zip,root,"music",true,true,()->false);
        assertEquals(1,saved.paths().size());
        assertFalse(Files.exists(root.resolve("music/music.zip")));
        var plain=WindowsZip.save(zip,root,"music",false,true,()->false);
        assertEquals(root.resolve("music.zip"),plain.paths().get(0));
        assertTrue(Files.isRegularFile(plain.paths().get(0)));
    }
    @Test public void noPartialDirectoryAfterBadTrackOrStop()throws Exception{
        Path root=tmp.newFolder().toPath();
        var invalid=new LinkedHashMap<String,byte[]>();
        invalid.put("valid.m4a",audio());invalid.put("bad.mp3","<html>".getBytes());
        var zip=archive(invalid);
        assertThrows(IOException.class,()->WindowsZip.save(zip,root,"music",true,true,()->false));
        assertThrows(InterruptedIOException.class,()->WindowsZip.save(zip,root,"music",true,true,()->true));
        try(var list=Files.list(root)){assertEquals(0,list.count());}
        assertTrue(Files.exists(zip));
    }
}
