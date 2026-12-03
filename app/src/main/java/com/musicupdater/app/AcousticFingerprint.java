package com.musicupdater.app;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.os.SystemClock;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

/** Bounded, streaming, local-only audio analysis. Unavailable analysis never means duplicate. */
public final class AcousticFingerprint {
    public static final int ANALYSIS_VERSION = AcousticSignature.VERSION;
    private static final long MAX_WALL_MS = 12000, MAX_INPUT_BYTES = 64 * 1024 * 1024L;
    private AcousticFingerprint() { }

    public static final class Result {
        public final String signature;
        public final long durationMs;
        public final boolean usable;
        public final String reason;
        private Result(String signature, long durationMs, String reason) {
            this.signature = signature; this.durationMs = durationMs; this.usable = !signature.isEmpty(); this.reason = reason;
        }
    }
    public static Result read(File file, BooleanSupplier cancelled) throws InterruptedException {
        checkCancelled(cancelled);
        if (file == null || !file.isFile()) return new Result("", 0, "local audio file unavailable");
        Budget budget = new Budget(cancelled); MediaExtractor extractor = null;
        try (FileInputStream input = new FileInputStream(file)) {
            budget.check(); extractor = new MediaExtractor(); extractor.setDataSource(input.getFD());
            return analyze(extractor, budget);
        } catch (InterruptedException cancelledRun) { throw cancelledRun; }
        catch (Exception | LinkageError unsupported) { return unavailable(unsupported); }
        finally { if (extractor != null) try { extractor.release(); } catch (RuntimeException ignored) { } }
    }
    /** Only file/content URIs are accepted; this class never opens HTTP sources. */
    public static Result read(Context context, Uri uri, BooleanSupplier cancelled) throws InterruptedException {
        checkCancelled(cancelled);
        if (uri == null) return new Result("", 0, "missing local URI");
        if ("file".equals(uri.getScheme())) return uri.getPath() == null ? new Result("", 0, "missing file path") : read(new File(uri.getPath()), cancelled);
        if (!"content".equals(uri.getScheme())) return new Result("", 0, "not a local content URI");
        Budget budget = new Budget(cancelled); MediaExtractor extractor = null;
        try (AssetFileDescriptor descriptor = context.getContentResolver().openAssetFileDescriptor(uri, "r")) {
            budget.check();
            if (descriptor == null) return new Result("", 0, "content descriptor unavailable");
            extractor = new MediaExtractor(); extractor.setDataSource(descriptor);
            return analyze(extractor, budget);
        } catch (InterruptedException cancelledRun) { throw cancelledRun; }
        catch (Exception | LinkageError unsupported) { return unavailable(unsupported); }
        finally { if (extractor != null) try { extractor.release(); } catch (RuntimeException ignored) { } }
    }
    private static Result unavailable(Throwable error) {
        return new Result("", 0, error instanceof BudgetExceeded ? "analysis budget exceeded: "+error.getMessage() : "audio decoding unavailable: " + error.getClass().getSimpleName());
    }
    private static void checkCancelled(BooleanSupplier cancelled) throws InterruptedException {
        if (Thread.currentThread().isInterrupted() || (cancelled != null && cancelled.getAsBoolean()))
            throw new InterruptedException("Audio analysis cancelled");
    }
    private static Result analyze(MediaExtractor extractor, Budget budget) throws Exception {
        budget.check(); int track = -1; MediaFormat format = null;
        for (int i = 0; i < Math.min(64, extractor.getTrackCount()); i++) {
            MediaFormat candidate = extractor.getTrackFormat(i); String mime = candidate.getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith("audio/")) { track = i; format = candidate; break; }
        }
        if (track < 0 || format == null) return new Result("", 0, "no audio track");
        long durationMs = format.containsKey(MediaFormat.KEY_DURATION) ? format.getLong(MediaFormat.KEY_DURATION) / 1000 : 0;
        if (durationMs < AcousticSignature.MIN_DURATION_MS || durationMs > 24 * 60 * 60 * 1000L)
            return new Result("", durationMs, "short or unknown audio duration");
        extractor.selectTrack(track); String mime = format.getString(MediaFormat.KEY_MIME);
        List<AcousticSignature.Segment> segments = new ArrayList<>();
        for (long startMs : AcousticSignature.windowStarts(durationMs)) {
            budget.check();
            long startUs = startMs * 1000, endUs = (startMs + AcousticSignature.windowLength(durationMs)) * 1000;
            extractor.seekTo(Math.max(0, startUs - 300000), MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
            PcmWindow pcm = new PcmWindow(startUs, endUs, budget);
            if (MediaFormat.MIMETYPE_AUDIO_RAW.equals(mime)) readRaw(extractor, format, pcm, budget);
            else decode(extractor, format, pcm, budget);
            AcousticSignature.Segment segment = pcm.finish();
            if (segment == null) return new Result("", durationMs, "insufficient informative audio in sampled windows");
            segments.add(segment);
        }
        budget.check(); String signature = AcousticSignature.encode(durationMs, segments);
        return new Result(signature, durationMs, signature.isEmpty() ? "insufficient acoustic evidence" : "local spectral fingerprint");
    }
    private static void readRaw(MediaExtractor extractor, MediaFormat format, PcmWindow pcm, Budget budget) throws Exception {
        pcm.format(format); ByteBuffer buffer = ByteBuffer.allocateDirect(1024 * 1024);
        while (!pcm.complete) {
            budget.check(); long time = extractor.getSampleTime(); if (time < 0 || time >= pcm.endUs) break;
            if ((extractor.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_ENCRYPTED) != 0) throw new IOException("encrypted audio");
            buffer.clear(); int size = extractor.readSampleData(buffer, 0);
            if (size < 0) break;
            budget.bytes(size); buffer.position(0); buffer.limit(size); pcm.accept(buffer, time);
            if (!extractor.advance()) break;
        }
    }
    private static void decode(MediaExtractor extractor, MediaFormat format, PcmWindow pcm, Budget budget) throws Exception {
        MediaCodec codec = null; boolean started = false;
        try {
            format.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT);
            codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME));
            codec.configure(format, null, null, 0); codec.start(); started = true;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo(); boolean inputDone = false, outputDone = false;
            long lastProgress = SystemClock.elapsedRealtime();
            while (!outputDone && !pcm.complete) {
                budget.check();
                if (SystemClock.elapsedRealtime() - lastProgress > 3000) throw new BudgetExceeded("decoder stalled");
                // Feed a bounded batch of immediately available input packets. A
                // synchronous 10 ms output wait after EVERY AAC packet can consume
                // the entire analysis budget on a slower Android 11 codec.
                boolean fedInput = false;
                for (int batch = 0; batch < 8 && !inputDone; batch++) {
                    budget.check();
                    int index = codec.dequeueInputBuffer(0);
                    if (index < 0) break;
                    ByteBuffer buffer = codec.getInputBuffer(index);
                    if (buffer == null) throw new IOException("decoder input unavailable");
                    buffer.clear(); long time = extractor.getSampleTime();
                    int size = time < 0 || time >= pcm.endUs + 500000 ? -1 : extractor.readSampleData(buffer, 0);
                    if (size < 0) { codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true; }
                    else {
                        int flags = extractor.getSampleFlags();
                        if ((flags & MediaExtractor.SAMPLE_FLAG_ENCRYPTED) != 0) throw new IOException("encrypted audio");
                        budget.bytes(size);
                        codec.queueInputBuffer(index, 0, size, time,
                                (flags & MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME) != 0 ? MediaCodec.BUFFER_FLAG_PARTIAL_FRAME : 0);
                        extractor.advance();
                    }
                    fedInput = true;
                    lastProgress = SystemClock.elapsedRealtime();
                }
                // Drain output without sleeping when input made progress. Block
                // briefly only when the decoder cannot accept any more input;
                // the existing stall, cancellation, byte and wall-clock guards
                // remain in force for every sampled window.
                int index = codec.dequeueOutputBuffer(info, fedInput ? 0 : 10000);
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { pcm.format(codec.getOutputFormat()); lastProgress = SystemClock.elapsedRealtime(); }
                else if (index >= 0) {
                    try {
                        if (info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            // The codec announces a new PCM format through
                            // INFO_OUTPUT_FORMAT_CHANGED. Avoid allocating a
                            // MediaFormat / native call for every audio packet.
                            if(pcm.collector==null)pcm.format(codec.getOutputFormat(index));
                            ByteBuffer output = codec.getOutputBuffer(index);
                            if (output == null || info.offset < 0 || info.size > output.capacity() - info.offset) throw new IOException("invalid decoded buffer");
                            output.limit(info.offset + info.size); output.position(info.offset); pcm.accept(output, info.presentationTimeUs);
                        }
                        outputDone = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    } finally { codec.releaseOutputBuffer(index, false); }
                    lastProgress = SystemClock.elapsedRealtime();
                }
            }
        } finally {
            if (codec != null) {
                if (started) try { codec.stop(); } catch (RuntimeException ignored) { }
                try { codec.release(); } catch (RuntimeException ignored) { }
            }
        }
    }
    private static final class PcmWindow {
        final long startUs, endUs;
        final Budget budget;
        int rate, channels, encoding, sampleBytes;
        long inputFrames;
        boolean complete;
        AcousticSignature.Collector collector;
        PcmWindow(long startUs, long endUs, Budget budget) { this.startUs = startUs; this.endUs = endUs; this.budget = budget; }
        void format(MediaFormat format) throws IOException {
            int newRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE), newChannels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
            int newEncoding = format.containsKey(MediaFormat.KEY_PCM_ENCODING) ? format.getInteger(MediaFormat.KEY_PCM_ENCODING) : AudioFormat.ENCODING_PCM_16BIT;
            if (collector != null) {
                if (rate != newRate || channels != newChannels || encoding != newEncoding) throw new IOException("changing PCM format");
                return;
            }
            if (newRate < 8000 || newRate > 192000 || newChannels < 1 || newChannels > 8) throw new IOException("unsupported PCM format");
            rate = newRate; channels = newChannels; encoding = newEncoding;
            if (encoding == AudioFormat.ENCODING_PCM_16BIT) sampleBytes = 2;
            else if (encoding == AudioFormat.ENCODING_PCM_FLOAT) sampleBytes = 4;
            else if (encoding == AudioFormat.ENCODING_PCM_8BIT) sampleBytes = 1;
            else throw new IOException("unsupported decoded sample encoding");
            collector = new AcousticSignature.Collector(rate);
        }
        void accept(ByteBuffer buffer, long timeUs) throws Exception {
            budget.check(); if (collector == null) throw new IOException("missing output format");
            if (timeUs < -5000000L || timeUs > 24 * 60 * 60 * 1000000L) throw new IOException("invalid audio timestamp");
            buffer.order(ByteOrder.nativeOrder()); int frameBytes = sampleBytes * channels;
            if (buffer.remaining() % frameBytes != 0) throw new IOException("partial PCM frame");
            int frames = buffer.remaining() / frameBytes;
            long skip = Math.max(0, ((startUs - timeUs) * rate + 999999) / 1000000);
            int first = (int)Math.min(frames, skip);
            long until = Math.max(0, (endUs - timeUs) * rate / 1000000);
            int end = (int)Math.min(frames, until);
            buffer.position(buffer.position() + first * frameBytes);
            for (int i = first; i < end; i++) {
                if ((inputFrames++ & 1023) == 0) budget.check();
                if (inputFrames > (endUs - startUs + 1000000L) * rate / 1000000L)
                    throw new IOException("decoded frame budget exceeded");
                double mono = 0;
                for (int channel = 0; channel < channels; channel++) {
                    double value = encoding == AudioFormat.ENCODING_PCM_FLOAT ? buffer.getFloat()
                            : encoding == AudioFormat.ENCODING_PCM_16BIT ? buffer.getShort() / 32768.0 : ((buffer.get() & 255) - 128) / 128.0;
                    mono += Double.isFinite(value) ? value : 0;
                }
                collector.add(mono / channels);
            }
            if (until <= frames) complete = true;
        }
        AcousticSignature.Segment finish() {
            // A misleading container duration or truncated last window must
            // not turn an incomplete local file into proof of a complete copy.
            long expected = (endUs - startUs) * rate / 1000000L;
            return collector == null || inputFrames < expected * 0.96 ? null : collector.finish();
        }
    }
    private static final class Budget {
        private final BooleanSupplier cancelled;
        private final long deadline = SystemClock.elapsedRealtime() + MAX_WALL_MS;
        private long bytes;
        Budget(BooleanSupplier cancelled) { this.cancelled = cancelled; }
        void check() throws InterruptedException, BudgetExceeded {
            checkCancelled(cancelled);
            if (SystemClock.elapsedRealtime() > deadline) throw new BudgetExceeded("wall clock");
        }
        void bytes(int count) throws BudgetExceeded { bytes += count; if (bytes > MAX_INPUT_BYTES) throw new BudgetExceeded("input bytes"); }
    }
    private static final class BudgetExceeded extends IOException {
        BudgetExceeded(String reason){super(reason);}
    }
}
