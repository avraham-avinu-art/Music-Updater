package com.musicupdater.app;

import org.junit.Test;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;
import java.time.LocalDate;
import java.nio.file.*;
import java.io.IOException;
import static org.junit.Assert.*;

public class WindowsMonthsTest {
    @Rule public TemporaryFolder tmp=new TemporaryFolder();
    private static long day(String date){
        return LocalDate.parse(date).atStartOfDay(WindowsCatalog.ZONE).toInstant().toEpochMilli();
    }
    @Test public void usesIsraelDateAndHebrewLeapMonths(){
        assertEquals("אדר א תשפ״ד",WindowsMonths.HEBREW.folder(day("2024-02-10")));
        assertEquals("אדר ב תשפ״ד",WindowsMonths.HEBREW.folder(day("2024-03-11")));
        assertEquals("אדר תשפ״ה",WindowsMonths.HEBREW.folder(day("2025-03-10")));
        long newYear=day("2024-10-03");
        assertEquals("אלול תשפ״ד",WindowsMonths.HEBREW.folder(newYear-1));
        assertEquals("תשרי תשפ״ה",WindowsMonths.HEBREW.folder(newYear));
        assertEquals("12-2025",WindowsMonths.GREGORIAN.folder(day("2026-01-01")-1));
        assertEquals("01-2026",WindowsMonths.GREGORIAN.folder(day("2026-01-01")));
    }
    @Test public void noChangeToOldFilesAndNoOverwrite()throws Exception{
        Path root=tmp.getRoot().toPath();
        Path old=Files.writeString(root.resolve("song.mp3"),"old");
        assertEquals(root,WindowsMonths.load("unknown").directory(root,0));
        Path dir=WindowsMonths.HEBREW.directory(root,day("2024-10-03"));
        assertEquals(dir,WindowsMonths.HEBREW.directory(root,day("2024-10-04")));
        Files.writeString(dir.resolve("song.mp3"),"previous");
        Path newPath=WindowsDownloads.publish(Files.writeString(root.resolve("download.part"),"new"),"song",dir);
        assertEquals(dir.resolve("song (2).mp3"),newPath);
        assertEquals("old",Files.readString(old));
        assertEquals("previous",Files.readString(dir.resolve("song.mp3")));
        assertEquals("new",Files.readString(newPath));
        Files.writeString(root.resolve("ללא תאריך"),"occupied");
        assertThrows(IOException.class,()->WindowsMonths.HEBREW.directory(root,0));
    }
}
