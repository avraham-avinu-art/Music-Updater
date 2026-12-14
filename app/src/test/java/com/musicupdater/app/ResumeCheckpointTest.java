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
    @Test public void externallyAlteredStagingCannotCreateCheckpoint() throws Exception {
        File dir=folder.newFolder("changed"),input=folder.newFile("staged");
        byte[] prefix=new byte[]{1,2,3,4};Files.write(input.toPath(),prefix);
        byte[] bad=ResumePolicy.digest().digest(new byte[]{1,2,3,5});
        ResumeCheckpoint checkpoint=new ResumeCheckpoint(dir,"source");
        assertThrows(IOException.class,()->checkpoint.save(input,ResumePolicy.fromFull(200,URL,TAG,null,10),4,bad));
        assertNull(checkpoint.inspect());
    }
}
