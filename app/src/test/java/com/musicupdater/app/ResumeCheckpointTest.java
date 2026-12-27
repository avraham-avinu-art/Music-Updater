package com.musicupdater.app;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import java.io.*;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Arrays;
import static org.junit.Assert.*;

public class ResumeCheckpointTest {
    @Rule public TemporaryFolder folder=new TemporaryFolder();
    private static final String URL="https://fixture.example/audio.mp3",TAG="\"version-1\"";
    @Test public void onlyAnExactStrongRangeCanAppend(){
        ResumePolicy.Validator v=ResumePolicy.fromFull(200,URL,TAG,"identity",1000);
        assertNotNull(v);
        assertTrue(v.accepts(300,206,URL,TAG,null,"bytes 300-999/1000",700));
        assertFalse(v.accepts(300,200,URL,TAG,null,"bytes 300-999/1000",700));
        assertFalse(v.accepts(300,206,URL,"\"version-2\"",null,"bytes 300-999/1000",700));
        assertFalse(v.accepts(300,206,URL,"W/"+TAG,null,"bytes 300-999/1000",700));
        assertFalse(v.accepts(300,206,URL,TAG,"gzip","bytes 300-999/1000",700));
        assertFalse(v.accepts(300,206,URL+"?changed=1",TAG,null,"bytes 300-999/1000",700));
        assertFalse(v.accepts(300,206,URL,TAG,null,"bytes 301-999/1000",699));
        assertFalse(v.accepts(300,206,URL,TAG,null,"bytes 300-999/1001",700));
        assertFalse(v.accepts(300,206,URL,TAG,null,"bytes 300-998/1000",699));
        assertFalse(v.accepts(300,206,URL,TAG,null,"bytes 300-999/*",700));
        assertFalse(v.accepts(300,206,URL,TAG,null,"bytes 300-999/1000",699));
        assertNull(ResumePolicy.fromFull(200,URL,"W/"+TAG,null,1000));
        assertNull(ResumePolicy.fromFull(200,URL,null,null,1000));
        assertNull(ResumePolicy.fromFull(200,URL,TAG,"gzip",1000));
        assertNull(ResumePolicy.fromFull(206,URL,TAG,null,1000));
    }
    @Test public void privateCheckpointRestoresOnlyExactPrefixAndRejectsChangedIdentity() throws Exception {
        File dir=folder.newFolder("resume"),input=folder.newFile("staged"),output=folder.newFile("restored");
        byte[] prefix=new byte[131077];Arrays.fill(prefix,(byte)17);Files.write(input.toPath(),prefix);
        ResumePolicy.Validator v=ResumePolicy.fromFull(200,URL,TAG,null,prefix.length+100);
        ResumeCheckpoint checkpoint=new ResumeCheckpoint(dir,"source/version-1");
        checkpoint.save(input,v,prefix.length,ResumePolicy.digest().digest(prefix));
        ResumeCheckpoint.Record record=checkpoint.inspect();assertNotNull(record);assertEquals(prefix.length,record.count);
        assertNull(new ResumeCheckpoint(dir,"source/version-2").inspect());
        MessageDigest digest=ResumePolicy.digest();
        checkpoint.restore(record,output,digest,()->false);
        assertArrayEquals(prefix,Files.readAllBytes(output.toPath()));
        assertArrayEquals(ResumePolicy.digest().digest(prefix),digest.digest());
        assertThrows(InterruptedException.class,()->checkpoint.restore(record,output,ResumePolicy.digest(),()->true));
        File[] files=dir.listFiles();assertNotNull(files);assertEquals(1,files.length);
        try(RandomAccessFile corrupt=new RandomAccessFile(files[0],"rw")){
            long last=corrupt.length()-1;corrupt.seek(last);int old=corrupt.read();corrupt.seek(last);corrupt.write(old^0xff);
        }
        assertThrows(IOException.class,()->checkpoint.restore(record,output,ResumePolicy.digest(),()->false));
        checkpoint.discard();assertNull(checkpoint.inspect());
    }
    @Test public void durableProgressSurvivesAbandonedStageWithoutConsumingRollingDigest() throws Exception {
        File dir=folder.newFolder("durable"),stage=folder.newFile("abandoned"),restored=folder.newFile("reopened");
        byte[] prefix=new byte[(int)ResumeCheckpoint.FIRST_PROGRESS],suffix=new byte[65536];
        new java.util.Random(13).nextBytes(prefix);new java.util.Random(14).nextBytes(suffix);
        Files.write(stage.toPath(),prefix);
        ResumePolicy.Validator v=ResumePolicy.fromFull(200,URL,TAG,null,prefix.length+suffix.length+100);
        MessageDigest rolling=ResumePolicy.digest();rolling.update(prefix);
        ResumeCheckpoint first=new ResumeCheckpoint(dir,"same-transfer");
        assertTrue(ResumeCheckpoint.progressDue(prefix.length,0,v.total));
        assertTrue(first.saveProgress(stage,v,prefix.length,rolling));
        try(FileOutputStream out=new FileOutputStream(stage,true)){out.write(suffix);}
        rolling.update(suffix);
        MessageDigest expected=ResumePolicy.digest();expected.update(prefix);expected.update(suffix);
        assertArrayEquals(expected.digest(),rolling.digest());
        // Simulate the stage being removed on startup, with no interruption
        // handler executed; the private committed checkpoint is independent.
        assertTrue(stage.delete());
        ResumeCheckpoint reopened=new ResumeCheckpoint(dir,"same-transfer");
        ResumeCheckpoint.Record record=reopened.inspect();assertNotNull(record);assertEquals(prefix.length,record.count);
        reopened.restore(record,restored,ResumePolicy.digest(),()->false);
        assertArrayEquals(prefix,Files.readAllBytes(restored.toPath()));
        assertFalse(ResumeCheckpoint.progressDue(prefix.length+suffix.length,prefix.length,v.total));
        assertFalse(ResumeCheckpoint.progressDue(v.total,0,v.total));
        assertFalse(ResumeCheckpoint.progressDue(ResumeCheckpoint.MAX_PREFIX+1,0,ResumeCheckpoint.MAX_PREFIX+2));
    }
    @Test public void externallyAlteredStagingCannotCreateCheckpoint() throws Exception {
        File dir=folder.newFolder("changed"),input=folder.newFile("staged");
        byte[] prefix=new byte[]{1,2,3,4};Files.write(input.toPath(),prefix);
        byte[] bad=ResumePolicy.digest().digest(new byte[]{1,2,3,5});
        ResumeCheckpoint checkpoint=new ResumeCheckpoint(dir,"source");
        assertThrows(IOException.class,()->checkpoint.save(input,ResumePolicy.fromFull(200,URL,TAG,null,10),4,bad));
        assertNull(checkpoint.inspect());
    }

    @Test public void shortReadsAreFlushedBeforeSnapshotAndInterruptedAppend() throws Exception {
        File dir=folder.newFolder("partial-buffer"),stage=folder.newFile("in-progress"),restored=folder.newFile("resumed");
        int cut=(int)ResumeCheckpoint.FIRST_PROGRESS+31;
        byte[] data=new byte[cut+1437];
        new java.util.Random(74).nextBytes(data);
        ResumeCheckpoint checkpoint=new ResumeCheckpoint(dir,"staged-short-reads");
        ResumePolicy.Validator validator=ResumePolicy.fromFull(200,URL,TAG,null,data.length);
        MessageDigest rolling=ResumePolicy.digest();
        try(java.io.BufferedOutputStream out=DownloadEngine.bufferedStage(new FileOutputStream(stage))){
            for(int offset=0;offset<cut;offset+=1437){
                int n=Math.min(cut-offset,1437);
                out.write(data,offset,n);
                rolling.update(data,offset,n);
            }
            out.flush();
            assertTrue(checkpoint.saveProgress(stage,validator,cut,rolling));
        }
        checkpoint.restore(checkpoint.inspect(),restored,ResumePolicy.digest(),()->false);
        try(java.io.BufferedOutputStream out=DownloadEngine.bufferedStage(new FileOutputStream(restored,true))){
            out.write(data,cut,data.length-cut);
            throw new java.io.InterruptedIOException();
        }catch(java.io.InterruptedIOException expected){
            assertArrayEquals(data,Files.readAllBytes(restored.toPath()));
        }
    }
}
