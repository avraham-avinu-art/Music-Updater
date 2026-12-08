package com.musicupdater.app;
import org.json.JSONObject;
import org.junit.Test;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.zip.ZipOutputStream;
import java.util.zip.ZipEntry;
import static org.junit.Assert.*;
public class CompressedFileTest {
    @Test public void recognizesCommonFormatsAndNotVideoOrApplications() {
        for(String ext:new String[]{"zip","rar","7z","tar.gz","tar.bz2","tar.xz","zst","tgz","cab","lz4"})assertTrue(ext,CompressedFile.is("Album."+ext,""));
        assertFalse(CompressedFile.is("Movie.mp4",""));assertFalse(CompressedFile.is("app.apk","application/zip"));
        assertFalse(CompressedFile.is("Album.zip","video/mp4"));
    }
    @Test public void readsArchiveWithoutExtracting() throws Exception {
        ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        try(ZipOutputStream out=new ZipOutputStream(bytes)){out.putNextEntry(new ZipEntry("sample.txt"));out.write(new byte[]{1,2,3});out.closeEntry();}
        AudioHasher.Hashes h=CompressedFile.hash(new ByteArrayInputStream(bytes.toByteArray()),"Album.zip","application/zip",()->false);
        assertEquals(bytes.size(),h.size);assertEquals(".zip",h.extension);assertEquals("application/zip",h.mime);
        assertEquals(64,h.fullSha256.length());assertTrue(h.audioSha256.isEmpty());
    }
    @Test public void rejectsHtmlMasqueradingAsArchive() throws Exception {
        try{CompressedFile.hash(new ByteArrayInputStream("<html>Error</html>".getBytes("UTF-8")),"Album.zip","application/zip",()->false);fail();}
        catch(DownloadFailurePolicy.TechnicalException expected){}
    }
    @Test public void sourcesKeepArchives() throws Exception {
        Song drive=SourceRepository.driveSong(new JSONObject().put("id","fixtureFile001").put("name","Album.7z").put("mimeType","application/x-7z-compressed").put("size",1000));
        assertNotNull(drive);assertTrue(CompressedFile.is(drive));assertEquals(0,drive.durationMs);
        Song bot=SourceRepository.botSong(new JSONObject().put("driveId","fixtureFile001").put("name","Album.rar").put("serial","1"));
        assertNotNull(bot);assertTrue(CompressedFile.is(bot));
        Song shmil=MusicShmil.song(new JSONObject().put("id","1").put("title","Album.zip").put("download_url","https://music.newsupdates.click/Album.zip"));
        assertNotNull(shmil);assertTrue(CompressedFile.is(shmil));
        assertEquals(1,SourceRepository.parseNigun("<article class='song'><button class='pp' data-pid='1' data-title='Album'></button><a href='/Album.7z'>Download</a></article>","https://nigun.pages.dev/").size());
        assertEquals(1,SourceRepository.parseNews("<div class='post-outer'><h3 class='post-title'>Album</h3><a href='https://archive.org/download/fixture/Album.rar'>Download</a></div>","https://newsmusic.blogspot.com/").size());
    }
    @Test public void archiveDurationNeverDue(){
        Song s=new Song();s.fileName="Album.zip";assertFalse(SearchSizeResolver.durationDue(s,1000));
    }
}
