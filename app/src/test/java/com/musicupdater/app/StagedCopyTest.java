package com.musicupdater.app;
import java.io.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import static org.junit.Assert.*;
public class StagedCopyTest {
    @Test public void byteIdentityAndFewerWrites() throws Exception{
        byte[] data=new byte[16*1024*1024+17];new java.util.Random(7).nextBytes(data);
        AtomicInteger writes=new AtomicInteger();
        ByteArrayOutputStream out=new ByteArrayOutputStream(){
            @Override public synchronized void write(byte[] b,int off,int len){writes.incrementAndGet();super.write(b,off,len);}
        };
        StagedCopy.copy(new ByteArrayInputStream(data),out,data.length,()->false);
        assertArrayEquals(data,out.toByteArray());
        assertEquals(65,writes.get());
        assertTrue(writes.get()<(data.length+65535)/65536);
    }
    @Test public void rejectsTruncationGrowthAndCancellation() throws Exception{
        assertThrows(IOException.class,()->StagedCopy.copy(new ByteArrayInputStream(new byte[2]),new ByteArrayOutputStream(),3,()->false));
        assertThrows(IOException.class,()->StagedCopy.copy(new ByteArrayInputStream(new byte[4]),new ByteArrayOutputStream(),3,()->false));
        assertThrows(InterruptedException.class,()->StagedCopy.copy(new ByteArrayInputStream(new byte[3]),new ByteArrayOutputStream(),3,()->true));
    }
}
