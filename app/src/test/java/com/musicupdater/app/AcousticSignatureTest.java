package com.musicupdater.app;

import org.junit.Test;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import static org.junit.Assert.*;

public final class AcousticSignatureTest {
    private interface Sound { double value(double time); }
    private static double sound(double t, int seed) {
        if (t < 0) return 0;
        int note = (int)(t / 0.31), hash = note * 1103515245 + seed * 12345;
        int key = 45 + ((hash >>> 16) & 31);
        double f = 440 * Math.pow(2, (key - 69) / 12.0), phase = (t / 0.31) % 1;
        double voice = .23 * Math.exp(-2 * phase) * (Math.sin(2*Math.PI*f*t) + .35*Math.sin(4*Math.PI*f*t) + .13*Math.sin(6*Math.PI*f*t));
        double bass = .12*Math.sin(2*Math.PI*(55 + ((hash >>> 20) & 31))*t) * (.7 + .3*Math.sin(t*3.7));
        double noise = .025*Math.sin(t*13879 + Math.sin(t*943))*Math.exp(-(t % .47)*22);
        return (voice + bass + noise) * (.65 + .25*Math.sin(t*.73));
    }
    private static String signature(int rate, long duration, Sound sound) {
        List<AcousticSignature.Segment> segments = new ArrayList<>();
        for (long start : AcousticSignature.windowStarts(duration)) {
            AcousticSignature.Collector collector = new AcousticSignature.Collector(rate);
            long samples = AcousticSignature.windowLength(duration) * rate / 1000;
            for (int i = 0; i < samples; i++) collector.add(sound.value(start / 1000.0 + i / (double)rate));
            segments.add(collector.finish());
        }
        return AcousticSignature.encode(duration, segments);
    }
    @Test public void cachedButterfliesExactlyMatchThePreviousTransform() throws Exception {
        int n=AcousticSignature.FFT_SIZE;
        double[] real=new double[n],imag=new double[n];
        for(int i=0;i<n;i++){real[i]=Math.sin(i*.21)+Math.cos(i*.03);imag[i]=Math.cos(i*.17);}
        double[] expectedR=real.clone(),expectedI=imag.clone();
        for(int i=1,j=0;i<n;i++){
            int bit=n>>1;for(;(j&bit)!=0;bit>>=1)j^=bit;j^=bit;
            if(i<j){double x=expectedR[i];expectedR[i]=expectedR[j];expectedR[j]=x;x=expectedI[i];expectedI[i]=expectedI[j];expectedI[j]=x;}
        }
        for(int length=2;length<=n;length<<=1){
            double angle=-2*Math.PI/length,stepR=Math.cos(angle),stepI=Math.sin(angle);
            for(int start=0;start<n;start+=length){
                double wr=1,wi=0;
                for(int j=0;j<length/2;j++){
                    int a=start+j,b=a+length/2;
                    double br=expectedR[b]*wr-expectedI[b]*wi,bi=expectedR[b]*wi+expectedI[b]*wr;
                    expectedR[b]=expectedR[a]-br;expectedI[b]=expectedI[a]-bi;expectedR[a]+=br;expectedI[a]+=bi;
                    double next=wr*stepR-wi*stepI;wi=wr*stepI+wi*stepR;wr=next;
                }
            }
        }
        java.lang.reflect.Method transform=AcousticSignature.class.getDeclaredMethod("transform",double[].class,double[].class);
        transform.setAccessible(true);transform.invoke(null,real,imag);
        assertArrayEquals(expectedR,real,0);assertArrayEquals(expectedI,imag,0);
    }
    @Test public void sameRecordingSurvivesSampleRateAndVolumeChanges() {
        String first = signature(44100, 16000, t -> sound(t, 1));
        String second = signature(48000, 16000, t -> sound(t, 1) * .4);
        assertFalse(first.isEmpty()); assertFalse(second.isEmpty());
        AcousticSignature.Match match = AcousticSignature.compare(first, second);
        assertTrue("Similarity=" + match.similarity, match.sameRecording);
        assertTrue(match.comparedFrames >= 125);
    }
    @Test public void boundedAlignmentAccommodatesEncoderPadding() {
        String first = signature(44100, 16000, t -> sound(t, 1));
        for (int padding : new int[]{23, 32, 47, 128}) {
            String padded = signature(44100, 16000 + padding, t -> sound(t - padding / 1000.0, 1));
            AcousticSignature.Match match = AcousticSignature.compare(first, padded);
            assertTrue("Padding=" + padding + "; similarity=" + match.similarity, match.sameRecording);
        }
    }
    @Test public void distinctRecordingOfSameDurationDoesNotMatch() {
        String first = signature(16000, 16000, t -> sound(t, 1));
        String different = signature(16000, 16000, t -> sound(t, 900));
        assertFalse(first.isEmpty()); assertFalse(different.isEmpty());
        assertFalse(AcousticSignature.compare(first, different).sameRecording);
    }
    @Test public void sharedOpeningDoesNotHideDifferentMiddleAndEnding() {
        String first = signature(16000, 36000, t -> sound(t, 1));
        String different = signature(16000, 36000, t -> sound(t, t < 12 ? 1 : 900));
        assertFalse(first.isEmpty()); assertFalse(different.isEmpty());
        assertFalse(AcousticSignature.compare(first, different).sameRecording);
    }
    @Test public void silenceCannotProduceAnIdentity() {
        assertEquals("", signature(8000, 16000, t -> 0));
        assertFalse(AcousticSignature.compare("", "").sameRecording);
    }
    @Test public void aConstantToneIsInsufficientEvidence() {
        assertEquals("", signature(44100, 16000, t -> .4*Math.sin(t*2*Math.PI*440)));
    }
    @Test public void shortAudioAndNonFiniteSamplesAreNotMatched() {
        assertEquals("", signature(8000, 5000, t -> sound(t, 1)));
        assertEquals("", signature(8000, 16000, t -> Double.NaN));
    }
    @Test public void consistentAudioSurvivesFourSecondsOfExtraMaterial() {
        String first = signature(16000, 16000, t -> sound(t, 1));
        String extended = signature(16000, 20000, t -> sound(t, 1));
        assertTrue(AcousticSignature.compare(first, extended).sameRecording);
    }
    @Test public void serializationIsBoundedAndRejectsCorruptionAndUnknownVersions() {
        String signature = signature(16000, 36000, t -> sound(t, 1));
        assertFalse(signature.isEmpty()); assertTrue(signature.length() < 16000);
        assertTrue(AcousticSignature.compare(signature, signature).sameRecording);
        byte[] bytes = Base64.getDecoder().decode(signature); bytes[4] = 99;
        assertFalse(AcousticSignature.compare(signature, Base64.getEncoder().encodeToString(bytes)).sameRecording);
        assertFalse(AcousticSignature.compare(signature, signature.substring(0, signature.length() - 8)).sameRecording);
        assertFalse(AcousticSignature.compare(signature, "x".repeat(25000)).sameRecording);
        assertFalse(AcousticSignature.compare(null, signature).sameRecording);
    }
    @Test public void alignmentChecksBeginningMiddleAndEndAfterPadding() {
        String original=signature(16000,60000,t->sound(t,1));
        String padded=signature(16000,64096,t->sound(t-4.096,1));
        String excerpt=signature(16000,64096,t->sound(t-4.096,t<40?1:900));
        assertTrue(AcousticSignature.compare(original,padded).sameRecording);
        assertFalse(AcousticSignature.compare(original,excerpt).sameRecording);
    }
}
