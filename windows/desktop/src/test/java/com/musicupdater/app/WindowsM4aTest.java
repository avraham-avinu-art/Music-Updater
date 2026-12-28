package com.musicupdater.app;

import java.io.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.junit.Test;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class WindowsM4aTest {
    @Rule public TemporaryFolder folder=new TemporaryFolder();

    @Test public void onlyAcceptAudioContainers()throws Exception{
        // One second of generated 500 Hz sine, encoded with FFmpeg's AAC encoder.
        Path audio=folder.getRoot().toPath().resolve("audio.m4a");
        try(InputStream stream=getClass().getResourceAsStream("/test-tone.m4a")){
            Files.copy(stream,audio);
        }
        var track=new WindowsCatalog.Track("news","test","","tone","",0,0,0,"audio/mp4","","");
        assertTrue(WindowsDownloads.playable(audio,track));
        assertEquals(".m4a",WindowsDownloads.extension(track));
        byte[] raw=Files.readAllBytes(audio);
        int offset=new String(raw,StandardCharsets.ISO_8859_1).indexOf("soun");
        assertTrue(offset>0);
        Files.write(audio,Arrays.copyOf(raw,raw.length-1));
        assertFalse(WindowsDownloads.playable(audio,track));
        System.arraycopy("vide".getBytes(StandardCharsets.US_ASCII),0,raw,offset,4);
        Files.write(audio,raw);
        assertFalse(WindowsDownloads.playable(audio,track));
        Files.writeString(audio,"<html>Not music</html>");
        assertFalse(WindowsDownloads.playable(audio,track));
        assertFalse(WindowsDownloads.supported("video/mp4"));
    }
}
