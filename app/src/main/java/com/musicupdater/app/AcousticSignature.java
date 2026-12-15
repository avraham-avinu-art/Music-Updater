package com.musicupdater.app;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;

/**
 * Local, conservative recording comparison. The versioned signature describes
 * spectral shape and its changes over time, rather than compressed or PCM bytes.
 * A score is an engineering similarity measure, not a probability of identity.
 * Unknown, short, quiet or low-information input never produces a match.
 * Sampling cannot establish full-track equality: an edit confined to the gaps
 * between sampled windows may be indistinguishable from the original recording.
 */
public final class AcousticSignature {
    public static final int VERSION = 1;
    static final int RATE = 8000, FFT_SIZE = 2048, HOP = 512;
    static final long MIN_DURATION_MS = 12000, WINDOW_MS = 12000;
    private static final int BANDS = 33, MAX_FRAMES = 400, MAX_ENCODED = 24000;
    private static final double[] HANN = new double[FFT_SIZE];
    private static final int[] EDGES = new int[BANDS + 1];
    // Cache the exact previous butterfly coefficients. This keeps version-1
    // signatures unchanged while avoiding millions of repeated multiplications.
    private static final int[] REVERSE = new int[FFT_SIZE];
    private static final double[] TWIDDLE_R = new double[FFT_SIZE-1], TWIDDLE_I = new double[FFT_SIZE-1];
    static {
        for (int i = 0; i < FFT_SIZE; i++) HANN[i] = 0.5 - 0.5 * Math.cos(2 * Math.PI * i / (FFT_SIZE - 1));
        int bits=Integer.numberOfTrailingZeros(FFT_SIZE);
        for(int i=0;i<FFT_SIZE;i++)REVERSE[i]=Integer.reverse(i) >>> (32-bits);
        for(int length=2;length<=FFT_SIZE;length<<=1){
            int half=length/2,offset=half-1;
            double angle=-2*Math.PI/length,stepR=Math.cos(angle),stepI=Math.sin(angle);
            double wr=1,wi=0;
            for(int j=0;j<half;j++){
                TWIDDLE_R[offset+j]=wr;TWIDDLE_I[offset+j]=wi;
                double next=wr*stepR-wi*stepI;wi=wr*stepI+wi*stepR;wr=next;
            }
        }
        for (int i = 0; i <= BANDS; i++)
            EDGES[i] = Math.max(i == 0 ? 1 : EDGES[i - 1] + 1,
                    (int)Math.round(70 * Math.pow(3000.0 / 70, i / (double)BANDS) * FFT_SIZE / RATE));
    }
    private AcousticSignature() { }

    public static final class Match {
        public final boolean sameRecording;
        public final double similarity;
        public final int comparedFrames;
        public final String reason;
        private Match(boolean same, double score, int frames, String reason) {
            this.sameRecording = same; this.similarity = score; this.comparedFrames = frames; this.reason = reason;
        }
    }
    static final class Frame {
        final int shape, change, reliable, shapeReliable;
        Frame(int shape, int change, int reliable, int shapeReliable) {
            this.shape = shape; this.change = change; this.reliable = reliable; this.shapeReliable = shapeReliable;
        }
    }
    static final class Segment {
        final Frame[] frames;
        Segment(Frame[] frames) { this.frames = frames; }
    }
    static final class Decoded {
        final long durationMs;
        final Segment[] segments;
        Decoded(long durationMs, Segment[] segments) { this.durationMs = durationMs; this.segments = segments; }
    }

    static long[] windowStarts(long durationMs) {
        return durationMs < WINDOW_MS * 2 ? new long[]{0}
                : new long[]{0, (durationMs - WINDOW_MS) / 2, durationMs - WINDOW_MS};
    }
    static long windowLength(long durationMs) { return durationMs < WINDOW_MS * 2 ? durationMs : WINDOW_MS; }

    /** Package-private PCM interface also makes the DSP independently testable. */
    static final class Collector {
        private final double[] ring = new double[FFT_SIZE], real = new double[FFT_SIZE], imaginary = new double[FFT_SIZE];
        private final List<Frame> frames = new ArrayList<>();
        private final Resampler resampler;
        private int position, samples, sinceFrame, audible;
        private double[] previous;
        Collector(int sampleRate) { resampler = new Resampler(sampleRate, this::sample); }
        void add(double mono) { resampler.add(Double.isFinite(mono) ? Math.max(-1, Math.min(1, mono)) : 0); }
        private void sample(double value) {
            ring[position] = value; position = (position + 1) % FFT_SIZE; samples++; sinceFrame++;
            if (samples < FFT_SIZE || sinceFrame < HOP || frames.size() >= MAX_FRAMES) return;
            sinceFrame = 0;
            double square = 0;
            for (int i = 0; i < FFT_SIZE; i++) {
                double v = ring[(position + i) % FFT_SIZE]; square += v * v;
                real[i] = v * HANN[i]; imaginary[i] = 0;
            }
            if (square / FFT_SIZE < 0.00000001) { frames.add(new Frame(0, 0, 0, 0)); previous = null; return; }
            transform(real, imaginary);
            double[] energy = new double[BANDS], contrast = new double[BANDS - 1];
            for (int b = 0; b < BANDS; b++) {
                double power = 0;
                for (int i = EDGES[b]; i < EDGES[b + 1]; i++) power += real[i] * real[i] + imaginary[i] * imaginary[i];
                energy[b] = Math.log(1e-14 + power / (EDGES[b + 1] - EDGES[b]));
            }
            double peak = -Double.MAX_VALUE; for (double power : energy) peak = Math.max(peak, power);
            int shape = 0, change = 0, reliable = 0, shapeReliable = 0;
            for (int b = 0; b < BANDS - 1; b++) {
                contrast[b] = energy[b] - energy[b + 1];
                if (contrast[b] > 0) shape |= 1 << b;
                boolean informative = Math.max(energy[b], energy[b + 1]) >= peak - 10;
                if (informative && Math.abs(contrast[b]) >= 0.15) shapeReliable |= 1 << b;
                if (previous != null) {
                    double delta = contrast[b] - previous[b];
                    if (delta > 0) change |= 1 << b;
                    if (informative && Math.abs(delta) >= 0.20) reliable |= 1 << b;
                }
            }
            previous = contrast; audible++;
            frames.add(new Frame(shape, change, reliable, shapeReliable));
        }
        Segment finish() {
            if (frames.size() < 150 || audible < frames.size() * 0.55) return null;
            HashSet<Integer> distinct = new HashSet<>(); int transitions = 0, reliable = 0;
            for (int i = 0; i < frames.size(); i++) {
                Frame f = frames.get(i); distinct.add(f.shape); reliable += Integer.bitCount(f.reliable);
                if (i > 0) transitions += Integer.bitCount(f.shape ^ frames.get(i - 1).shape);
            }
            // Reject tones, silence and uninformative padding instead of making
            // a broad match from repeated identical spectral frames.
            if (distinct.size() < 16 || transitions < frames.size() || reliable < frames.size() * 5) return null;
            return new Segment(frames.toArray(new Frame[0]));
        }
    }

    static String encode(long durationMs, List<Segment> segments) {
        if (durationMs < MIN_DURATION_MS || segments.size() != windowStarts(durationMs).length) return "";
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(); DataOutputStream out = new DataOutputStream(bytes);
            out.writeInt(0x4d554146); out.writeByte(VERSION); out.writeLong(durationMs); out.writeByte(segments.size());
            for (Segment segment : segments) {
                if (segment == null || segment.frames.length < 150 || segment.frames.length > MAX_FRAMES) return "";
                out.writeShort(segment.frames.length);
                for (Frame f : segment.frames) { out.writeInt(f.shape); out.writeInt(f.change); out.writeInt(f.reliable); out.writeInt(f.shapeReliable); }
            }
            out.flush(); return Base64.getEncoder().encodeToString(bytes.toByteArray());
        } catch (java.io.IOException impossible) { return ""; }
    }
    private static Decoded decode(String signature) {
        if (signature == null || signature.isEmpty() || signature.length() > MAX_ENCODED) return null;
        try {
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(Base64.getDecoder().decode(signature)));
            if (in.readInt() != 0x4d554146 || in.readUnsignedByte() != VERSION) return null;
            long duration = in.readLong(); int count = in.readUnsignedByte();
            if (duration < MIN_DURATION_MS || duration > 24 * 60 * 60 * 1000L || count != windowStarts(duration).length) return null;
            Segment[] segments = new Segment[count];
            for (int s = 0; s < count; s++) {
                int size = in.readUnsignedShort(); if (size < 150 || size > MAX_FRAMES) return null;
                Frame[] frames = new Frame[size];
                for (int i = 0; i < size; i++) frames[i] = new Frame(in.readInt(), in.readInt(), in.readInt(), in.readInt());
                segments[s] = new Segment(frames);
            }
            return in.available() == 0 ? new Decoded(duration, segments) : null;
        } catch (java.io.IOException | IllegalArgumentException malformed) { return null; }
    }
    public static Match compare(String first, String second) {
        Decoded a = decode(first), b = decode(second);
        if (a == null || b == null) return new Match(false, 0, 0, "unavailable or unsupported signature");
        if (a.segments.length != b.segments.length)
            return new Match(false, 0, 0, "different sample layout");
        int totalFrames = 0; double sum = 0;
        for (int i = 0; i < a.segments.length; i++) {
            Match window = compareWindow(a.segments[i], b.segments[i], a.segments.length>=3);
            totalFrames += window.comparedFrames; sum += window.similarity;
            if (!window.sameRecording) return new Match(false, sum / (i + 1), totalFrames, "spectral sequence differs");
        }
        return new Match(true, sum / a.segments.length, totalFrames, "consistent high-confidence acoustic match");
    }
    private static Match compareWindow(Segment first, Segment second, boolean multiWindow) {
        double best = 0; int bestFrames = 0; boolean same = false;
        // A bounded time alignment absorbs codec priming and container padding;
        // it never stretches tempo or searches arbitrary excerpts of a track.
        // Larger offsets are allowed only with three independent matching
        // windows. One shared excerpt cannot establish a full recording.
        int limit = multiWindow ? 5000 * RATE / (1000 * HOP) : 20;
        for (int shift = -limit; shift <= limit; shift++) {
            int start = Math.max(0, -shift), end = Math.min(first.frames.length, second.frames.length - shift);
            int frames = 0, shapeErrors = 0, shapeBits = 0, changeErrors = 0, changeBits = 0, closeFrames = 0;
            for (int i = start; i < end; i++) {
                Frame a = first.frames[i], b = second.frames[i + shift];
                int common = a.reliable & b.reliable;
                int shapeCommon = a.shapeReliable & b.shapeReliable;
                if (Integer.bitCount(common) < 4 || Integer.bitCount(shapeCommon) < 10) continue;
                int shapeError = Integer.bitCount((a.shape ^ b.shape) & shapeCommon);
                shapeBits += Integer.bitCount(shapeCommon);
                shapeErrors += shapeError; changeErrors += Integer.bitCount((a.change ^ b.change) & common);
                changeBits += Integer.bitCount(common); frames++;
                if (shapeError <= Integer.bitCount(shapeCommon) * 0.16) closeFrames++;
            }
            boolean extended = Math.abs(shift)>20;
            int coverage = Math.max(first.frames.length, second.frames.length);
            if (frames < (extended ? 96 : 125) || frames < coverage * (extended ? .51 : .70)
                    || changeBits < frames * 5) continue;
            double shape = 1 - shapeErrors / (double)shapeBits, change = 1 - changeErrors / (double)changeBits;
            double score = shape * 0.5 + change * 0.5;
            if (score > best) { best = score; bestFrames = frames; }
            if (shape >= (extended ? .95 : .93) && change >= (extended ? .90 : .86)
                    && closeFrames >= frames * .90) same = true;
        }
        return new Match(same, best, bestFrames, same ? "matching window" : "different window");
    }

    private static void transform(double[] real, double[] imaginary) {
        int n=real.length;
        for(int i=1;i<n;i++){
            int j=REVERSE[i];
            if(i<j){double t=real[i];real[i]=real[j];real[j]=t;t=imaginary[i];imaginary[i]=imaginary[j];imaginary[j]=t;}
        }
        for(int length=2;length<=n;length<<=1){
            int half=length/2,offset=half-1;
            for(int start=0;start<n;start+=length){
                for(int j=0;j<half;j++){
                    int a=start+j,b=a+half;
                    double wr=TWIDDLE_R[offset+j],wi=TWIDDLE_I[offset+j];
                    double br=real[b]*wr-imaginary[b]*wi,bi=real[b]*wi+imaginary[b]*wr;
                    real[b]=real[a]-br;imaginary[b]=imaginary[a]-bi;real[a]+=br;imaginary[a]+=bi;
                }
            }
        }
    }
    private interface SampleSink { void sample(double value); }
    private static final class Resampler {
        private final double step;
        private final SampleSink sink;
        private final LowPass first, second;
        private long index;
        private double next, previous;
        Resampler(int rate, SampleSink sink) {
            if (rate < 8000 || rate > 192000) throw new IllegalArgumentException("unsupported sample rate");
            this.step = rate / (double)RATE; this.sink = sink;
            first = new LowPass(rate, 0.5411961); second = new LowPass(rate, 1.3065630);
        }
        void add(double value) {
            double filtered = second.apply(first.apply(value));
            if (index == 0) { sink.sample(filtered); next += step; }
            else while (next <= index) {
                double fraction = next - (index - 1);
                sink.sample(previous + fraction * (filtered - previous)); next += step;
            }
            previous = filtered; index++;
        }
    }
    /** Fourth-order anti-alias filtering precedes the fixed-rate resampler. */
    private static final class LowPass {
        private final double b0, b1, b2, a1, a2;
        private double x1, x2, y1, y2;
        LowPass(int rate, double q) {
            double omega = 2 * Math.PI * 3300 / rate, c = Math.cos(omega), alpha = Math.sin(omega) / (2 * q), a0 = 1 + alpha;
            b0 = (1 - c) / (2 * a0); b1 = (1 - c) / a0; b2 = b0; a1 = -2 * c / a0; a2 = (1 - alpha) / a0;
        }
        double apply(double x) { double y = b0*x + b1*x1 + b2*x2 - a1*y1 - a2*y2; x2=x1; x1=x; y2=y1; y1=y; return y; }
    }
}
