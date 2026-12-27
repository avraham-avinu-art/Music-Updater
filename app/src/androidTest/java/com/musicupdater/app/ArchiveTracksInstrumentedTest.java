package com.musicupdater.app;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import org.junit.Test;
import org.junit.runner.RunWith;
import java.io.*;
import java.nio.file.Files;
import java.util.zip.*;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public final class ArchiveTracksInstrumentedTest {
    // Synthetic mono WAV, one second of 500 Hz at 16 kHz, stored in each test archive.
    @Test public void rarAndSevenZipAudio() throws Exception {
        android.app.Instrumentation instrumentation=InstrumentationRegistry.getInstrumentation();
        File cache=instrumentation.getTargetContext().getCacheDir();
        for(String asset:new String[]{"sample-rar4.rar","sample-rar5.rar","sample.7z"}){
            File source=File.createTempFile("fixture-", ".part",cache);
            try(InputStream input=instrumentation.getContext().getAssets().open(asset)){
                Files.copy(input,source.toPath(),java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                try(ArchiveTracks result=ArchiveTracks.stage(source,cache,()->false)){
                    assertEquals(asset,1,result.tracks.size());
                    assertEquals("01.wav",result.tracks.get(0).name);
                    assertEquals(32044L,result.tracks.get(0).file.length());
                }
            } finally { source.delete(); }
        }
    }

    @Test public void verifiesAudioAndCleansUpAfterSuccessOrFailure() throws Exception {
        File cache=InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir();
        File dir=Files.createTempDirectory(cache.toPath(),"archive-test").toFile();
        try {
            File audio=AcousticFingerprintInstrumentedTest.aac(dir,"sample.m4a",2,64000,
                    t -> AcousticFingerprintInstrumentedTest.sound(t,47));
            File source=new File(dir,"download.part");
            for(boolean corrupt:new boolean[]{false,true}){
                try(ZipOutputStream out=new ZipOutputStream(new FileOutputStream(source))){
                    out.putNextEntry(new ZipEntry("album/01.m4a"));
                    Files.copy(audio.toPath(),out);
                    out.closeEntry();
                    if(corrupt){
                        out.putNextEntry(new ZipEntry("album/02.mp3"));
                        out.write(new byte[128]);
                        out.closeEntry();
                    }
                }
                if(corrupt){
                    assertThrows(IOException.class,()->{
                        try(ArchiveTracks ignored=ArchiveTracks.stage(source,dir,()->false)){fail();}
                    });
                }else{
                    try(ArchiveTracks result=ArchiveTracks.stage(source,dir,()->false)){
                        assertEquals(1,result.tracks.size());
                        assertArrayEquals(Files.readAllBytes(audio.toPath()),
                                Files.readAllBytes(result.tracks.get(0).file.toPath()));
                    }
                }
                assertEquals(0,dir.list((parent,name)->name.startsWith("album-")).length);
                assertTrue(source.exists());
            }
        } finally {
            for(File file:dir.listFiles())file.delete();
            dir.delete();
        }
    }
}
