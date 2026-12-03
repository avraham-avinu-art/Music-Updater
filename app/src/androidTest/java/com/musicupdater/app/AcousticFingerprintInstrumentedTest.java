package com.musicupdater.app;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.net.Uri;
import android.os.SystemClock;
import androidx.core.content.FileProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import java.io.File;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.Assert.*;

/** Original synthetic audio only; codecs and descriptors are the real Android implementations. */
@RunWith(AndroidJUnit4.class)
public final class AcousticFingerprintInstrumentedTest {
    private static final int RATE = 44100;
    private final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
    private File fixture;
    @Before public void createFixture() {
        fixture = new File(new File(context.getFilesDir(), "Music"), "acoustic-qa-" + UUID.randomUUID());
        assertTrue(fixture.mkdirs());
    }
    @After public void removeFixture() { delete(fixture); }
    private static void delete(File file) {
        if (file == null) return;
        File[] children = file.listFiles(); if (children != null) for (File child : children) delete(child);
        file.delete();
    }
    interface Samples { double sample(double t); }
    static double sound(double t, int seed) {
        int note = (int)(t / .31), hash = note * 1103515245 + seed * 12345;
        int key = 45 + ((hash >>> 16) & 31); double f = 440*Math.pow(2, (key-69)/12.0), phase=(t/.31)%1;
        double voice = .23*Math.exp(-phase*2)*(Math.sin(2*Math.PI*f*t)+.35*Math.sin(4*Math.PI*f*t)+.13*Math.sin(6*Math.PI*f*t));
        double bass = .12*Math.sin(2*Math.PI*(55+((hash >>> 20)&31))*t)*(.7+.3*Math.sin(t*3.7));
        double noise = .025*Math.sin(t*13879+Math.sin(t*943))*Math.exp(-(t%.47)*22);
        return (voice+bass+noise)*(.65+.25*Math.sin(t*.73));
    }
    private static short sample(Samples source, int frame) {
        return (short)Math.round(Math.max(-1, Math.min(1, source.sample(frame/(double)RATE)))*32767);
    }
    private File wave(String name, int seconds, Samples source) throws Exception {
        return wave(fixture, name, seconds, source);
    }
    static File wave(File directory, String name, int seconds, Samples source) throws Exception {
        File file = new File(directory, name); int frames = RATE*seconds;
        ByteBuffer header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
        header.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36+frames*2).put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII));
        header.putInt(16).putShort((short)1).putShort((short)1).putInt(RATE).putInt(RATE*2).putShort((short)2).putShort((short)16);
        header.put("data".getBytes(StandardCharsets.US_ASCII)).putInt(frames*2);
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(header.array()); ByteBuffer block=ByteBuffer.allocate(8192).order(ByteOrder.LITTLE_ENDIAN);
            for(int i=0;i<frames;i++) { block.putShort(sample(source,i)); if(!block.hasRemaining()){out.write(block.array());block.clear();} }
            if(block.position()>0)out.write(block.array(),0,block.position());
        }
        return file;
    }
    private File aac(String name, int seconds, int bitrate, Samples source) throws Exception {
        return aac(fixture, name, seconds, bitrate, source);
    }
    static File aac(File directory, String name, int seconds, int bitrate, Samples source) throws Exception {
        File file = new File(directory,name); MediaCodec encoder=null; MediaMuxer muxer=null;
        boolean encoderStarted=false, muxerStarted=false;
        try {
            MediaFormat format=MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC,RATE,1);
            format.setInteger(MediaFormat.KEY_AAC_PROFILE,MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            format.setInteger(MediaFormat.KEY_BIT_RATE,bitrate); format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE,16384);
            encoder=MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);encoder.configure(format,null,null,MediaCodec.CONFIGURE_FLAG_ENCODE);
            encoder.start();encoderStarted=true;
            muxer=new MediaMuxer(file.getPath(),MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int frame=0,total=RATE*seconds,track=-1;boolean inputDone=false,outputDone=false;
            long end=SystemClock.elapsedRealtime()+45000;MediaCodec.BufferInfo info=new MediaCodec.BufferInfo();
            while(!outputDone){
                assertTrue("Native test encoding deadline",SystemClock.elapsedRealtime()<end);
                if(!inputDone){
                    int index=encoder.dequeueInputBuffer(0);
                    if(index>=0){
                        ByteBuffer input=encoder.getInputBuffer(index);assertNotNull(input);input.clear();input.order(ByteOrder.nativeOrder());
                        int count=Math.min(input.remaining()/2,total-frame);long pts=frame*1000000L/RATE;
                        for(int i=0;i<count;i++) input.putShort(sample(source,frame++));
                        inputDone=frame==total;
                        encoder.queueInputBuffer(index,0,count*2,pts,inputDone?MediaCodec.BUFFER_FLAG_END_OF_STREAM:0);
                    }
                }
                int index=encoder.dequeueOutputBuffer(info,10000);
                if(index==MediaCodec.INFO_OUTPUT_FORMAT_CHANGED){
                    assertFalse(muxerStarted);track=muxer.addTrack(encoder.getOutputFormat());muxer.start();muxerStarted=true;
                } else if(index>=0){
                    try {
                        if(info.size>0&&(info.flags&MediaCodec.BUFFER_FLAG_CODEC_CONFIG)==0){
                            assertTrue(muxerStarted);ByteBuffer output=encoder.getOutputBuffer(index);assertNotNull(output);
                            output.position(info.offset);output.limit(info.offset+info.size);muxer.writeSampleData(track,output,info);
                        }
                        outputDone=(info.flags&MediaCodec.BUFFER_FLAG_END_OF_STREAM)!=0;
                    }finally{encoder.releaseOutputBuffer(index,false);}
                }
            }
        } finally {
            if(encoder!=null){if(encoderStarted)try{encoder.stop();}catch(RuntimeException ignored){}try{encoder.release();}catch(RuntimeException ignored){}}
            if(muxer!=null){if(muxerStarted)try{muxer.stop();}catch(RuntimeException ignored){}try{muxer.release();}catch(RuntimeException ignored){}}
        }
        assertTrue(file.length()>1000);return file;
    }
    private AcousticFingerprint.Result fingerprint(File file) throws Exception {
        long started=SystemClock.elapsedRealtime(),cpu=android.os.Process.getElapsedCpuTime();
        AcousticFingerprint.Result result=AcousticFingerprint.read(file,()->false);
        android.util.Log.i("MusicUpdaterQA","ACOUSTIC_BENCH file="+file.getName()+" bytes="+file.length()+" wallMs="+(SystemClock.elapsedRealtime()-started)+" cpuMs="+(android.os.Process.getElapsedCpuTime()-cpu)+" usable="+result.usable+" reason="+result.reason);
        assertTrue(file.getName()+": "+result.reason,result.usable);assertFalse(result.signature.isEmpty());return result;
    }
    private void report(String name,JSONObject value)throws Exception{
        File evidence=new File(context.getFilesDir(),"native-qa");assertTrue(evidence.mkdirs()||evidence.isDirectory());
        value.put("status","PASS").put("sdk",android.os.Build.VERSION.SDK_INT).put("signatureVersion",AcousticSignature.VERSION);
        try(FileOutputStream out=new FileOutputStream(new File(evidence,"acoustic-"+name+".json"))){out.write(value.toString(2).getBytes(StandardCharsets.UTF_8));}
    }
    @Test public void sameRecordingMatchesAcrossWavAndTwoAacBitratesAndContentDescriptor()throws Exception{
        Samples source=t->sound(t,1);
        File original=wave("original.wav",36,source),low=aac("same-64.m4a",36,64000,source),high=aac("same-192.m4a",36,192000,source);
        AcousticFingerprint.Result wav=fingerprint(original),aac64=fingerprint(low),aac192=fingerprint(high);
        AcousticSignature.Match lowMatch=AcousticSignature.compare(wav.signature,aac64.signature);
        AcousticSignature.Match highMatch=AcousticSignature.compare(wav.signature,aac192.signature);
        assertTrue("AAC64 similarity="+lowMatch.similarity,lowMatch.sameRecording);
        assertTrue("AAC192 similarity="+highMatch.similarity,highMatch.sameRecording);
        assertTrue(AcousticSignature.compare(aac64.signature,aac192.signature).sameRecording);
        assertNotEquals("Compressed bytes must actually differ",AudioHasher.hash(original,()->false).fullSha256,AudioHasher.hash(low,()->false).fullSha256);
        Uri uri=FileProvider.getUriForFile(context,context.getPackageName()+".files",high);
        AcousticFingerprint.Result descriptor=AcousticFingerprint.read(context,uri,()->false);
        assertTrue(descriptor.reason,descriptor.usable);assertEquals(aac192.signature,descriptor.signature);
        report("codec-identity",new JSONObject().put("formats","PCM WAV, AAC-LC MPEG4 64kbps, AAC-LC MPEG4 192kbps")
                .put("aac64Similarity",lowMatch.similarity).put("aac192Similarity",highMatch.similarity)
                .put("aac64ComparedFrames",lowMatch.comparedFrames).put("aac192ComparedFrames",highMatch.comparedFrames)
                .put("wavDurationMs",wav.durationMs).put("aac64DurationMs",aac64.durationMs).put("aac192DurationMs",aac192.durationMs)
                .put("contentDescriptor",true).put("differentFileHashes",true).put("signatureBytes",wav.signature.length()));
    }
    @Test public void distinctRecordingAndDifferentEndingAreNotSuppressed()throws Exception{
        File originalFile=wave("first.wav",36,t->sound(t,1));
        AcousticFingerprint.Result original=fingerprint(originalFile);
        AcousticFingerprint.Result distinct=fingerprint(wave("different.wav",36,t->sound(t,900)));
        AcousticFingerprint.Result commonIntro=fingerprint(wave("same-intro-only.wav",36,t->sound(t,t<12?1:900)));
        assertFalse(AcousticSignature.compare(original.signature,distinct.signature).sameRecording);
        assertFalse(AcousticSignature.compare(original.signature,commonIntro.signature).sameRecording);
        File truncated=new File(fixture,"truncated.wav");Files.copy(originalFile.toPath(),truncated.toPath());
        try(RandomAccessFile input=new RandomAccessFile(truncated,"rw")){input.setLength(44+RATE*2L*28);}
        assertFalse(AcousticSignature.compare(original.signature,AcousticFingerprint.read(truncated,()->false).signature).sameRecording);
        report("negative-recordings",new JSONObject().put("sameDurationDifferentRecordingRejected",true).put("sharedIntroDifferentEndingRejected",true).put("truncatedCopyRejected",true));
    }
    @Test public void silenceShortToneAndUnsupportedContentRemainUnusable()throws Exception{
        assertFalse(AcousticFingerprint.read(wave("silent.wav",16,t->0),()->false).usable);
        assertFalse(AcousticFingerprint.read(wave("tone.wav",16,t->.4*Math.sin(t*2*Math.PI*440)),()->false).usable);
        assertFalse(AcousticFingerprint.read(wave("short.wav",3,t->sound(t,1)),()->false).usable);
        File invalid=new File(fixture,"not-audio.mp3");try(FileOutputStream out=new FileOutputStream(invalid)){out.write("<html>not audio</html>".getBytes(StandardCharsets.UTF_8));}
        assertFalse(AcousticFingerprint.read(invalid,()->false).usable);
        assertFalse(AcousticFingerprint.read(context,Uri.parse("https://example.invalid/audio.mp3"),()->false).usable);
        report("insufficient-evidence",new JSONObject().put("silenceRejected",true).put("toneRejected",true).put("shortRejected",true).put("unsupportedFailsOpen",true).put("networkUriRejected",true));
    }
    @Test public void cancellationStopsDecodingAndReleasesTheFileForTheNextAnalysis()throws Exception{
        File file=wave("cancel.wav",36,t->sound(t,1));AtomicInteger checks=new AtomicInteger();
        try{AcousticFingerprint.read(file,()->checks.incrementAndGet()>12);fail("Cancellation must propagate");}catch(InterruptedException expected){}
        assertTrue(checks.get()>12);assertTrue(fingerprint(file).usable);
        report("cancellation",new JSONObject().put("cancellationPropagated",true).put("subsequentReadSucceeded",true));
    }
}
