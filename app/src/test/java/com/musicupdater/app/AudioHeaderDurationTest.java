package com.musicupdater.app;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.Test;
import static org.junit.Assert.*;

public final class AudioHeaderDurationTest {
    @Test public void pcmWaveDurationUsesSampleCountNotFileSizeEstimate(){
        ByteBuffer b=ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
        b.put(new byte[]{'R','I','F','F'}).putInt(96036).put(new byte[]{'W','A','V','E'});
        b.put(new byte[]{'f','m','t',' '}).putInt(16).putShort((short)1).putShort((short)1);
        b.putInt(48000).putInt(96000).putShort((short)2).putShort((short)16);
        b.put(new byte[]{'d','a','t','a'}).putInt(96000);
        assertEquals(1000,AudioHeaderDuration.milliseconds(b.array(),96044));
        assertEquals(0,AudioHeaderDuration.milliseconds(b.array(),44));
    }
    @Test public void flacStreamInfoCarriesTotalSamples(){
        byte[] b=new byte[42];b[0]='f';b[1]='L';b[2]='a';b[3]='C';b[7]=34;
        long packed=(44100L<<44)|(15L<<36)|88200L;
        for(int i=25;i>=18;i--){b[i]=(byte)packed;packed>>>=8;}
        assertEquals(2000,AudioHeaderDuration.milliseconds(b,200000));
        assertEquals(0,AudioHeaderDuration.milliseconds(new byte[12],200000));
    }
    @Test public void xingFrameCountWorksButMissingFrameCountRemainsUnknown(){
        byte[] b=new byte[128];
        ByteBuffer.wrap(b).putInt(0xfffb9000);
        b[36]='X';b[37]='i';b[38]='n';b[39]='g';
        ByteBuffer.wrap(b).putInt(40,1).putInt(44,100);
        assertEquals(2612,AudioHeaderDuration.milliseconds(b,50000));
        ByteBuffer.wrap(b).putInt(40,0);
        assertEquals(0,AudioHeaderDuration.milliseconds(b,50000));
    }
}