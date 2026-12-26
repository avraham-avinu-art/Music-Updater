package com.musicupdater.app;

import android.content.Context;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.os.SystemClock;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import static org.junit.Assert.*;

/** Real AAC/AVC codecs and container tracks; all signals and frames are generated locally. */
@RunWith(AndroidJUnit4.class)
public final class AudioContentInstrumentedTest {
    @Test public void audioOnlyM4aIsAcceptedButVideoIsRejectedEvenAfterTheFirstAudioTrack() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        File directory = new File(context.getCacheDir(), "audio-content-" + UUID.randomUUID());
        assertTrue(directory.mkdirs());
        try {
            File audio = AcousticFingerprintInstrumentedTest.aac(directory, "audio-only.m4a", 2, 64000,
                    t -> AcousticFingerprintInstrumentedTest.sound(t, 47));
            File video = encodeVideo(directory);
            File mixed = muxAudioFirst(directory, audio, video);
            AudioContent.validate(audio);
            // Direct downloads have a .part suffix. Exercise a large ID3 prefix
            // and real MPEG-1 Layer III silent frames without relying on the network.
            File tagged=new File(directory,"large-tag.part");
            try(FileOutputStream output=new FileOutputStream(tagged)){
                output.write(new byte[]{'I','D','3',3,0,0,1,0,0,0});
                output.write(new byte[2*1024*1024]);
                byte[] frame=new byte[417];
                frame[0]=(byte)0xff;frame[1]=(byte)0xfb;frame[2]=(byte)0x90;
                for(int n=0;n<48;n++)output.write(frame);
            }
            AudioContent.validate(tagged);
            assertEquals("audio/mpeg",AudioHasher.hash(tagged,()->false).mime);
            MediaExtractor inspected = new MediaExtractor();
            try {
                inspected.setDataSource(mixed.getAbsolutePath()); assertEquals(2, inspected.getTrackCount());
                assertTrue("Fixture must put audio first to catch an early-return validator",
                        inspected.getTrackFormat(0).getString(MediaFormat.KEY_MIME).startsWith("audio/"));
                assertTrue(inspected.getTrackFormat(1).getString(MediaFormat.KEY_MIME).startsWith("video/"));
            } finally { inspected.release(); }
            rejectVideo(mixed); rejectVideo(video);
            JSONObject result = new JSONObject().put("status", "PASS").put("sdk", android.os.Build.VERSION.SDK_INT)
                    .put("audioOnlyM4aAccepted", true).put("audioFirstVideoSecondMp4Rejected", true)
                    .put("videoOnlyMp4Rejected", true).put("rejectionKind", "media_type")
                    .put("audioBytes", audio.length()).put("videoBytes", video.length()).put("mixedBytes", mixed.length());
            File evidence = new File(context.getFilesDir(), "native-qa"); assertTrue(evidence.isDirectory() || evidence.mkdirs());
            try (FileOutputStream out = new FileOutputStream(new File(evidence, "audio-content-tracks.json"))) {
                out.write(result.toString(2).getBytes(StandardCharsets.UTF_8)); out.getFD().sync();
            }
        } finally { delete(directory); }
    }

    private static void rejectVideo(File file) throws Exception {
        try { AudioContent.validate(file); fail("Any video track must be rejected: " + file.getName()); }
        catch (DownloadFailurePolicy.TechnicalException expected) {
            assertEquals("media_type", expected.kind); assertTrue(DownloadFailurePolicy.isTechnical(expected));
        }
    }

    private static File encodeVideo(File directory) throws Exception {
        final int width = 160, height = 128, frames = 8, rate = 4;
        File outputFile = new File(directory, "video-only.mp4");
        MediaCodec codec = null; MediaMuxer muxer = null; boolean started = false, muxing = false;
        try {
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            int color = chooseColor(codec.getCodecInfo().getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).colorFormats);
            MediaFormat format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, color); format.setInteger(MediaFormat.KEY_BIT_RATE, 64000);
            format.setInteger(MediaFormat.KEY_FRAME_RATE, rate); format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE); codec.start(); started = true;
            muxer = new MediaMuxer(outputFile.getPath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int frame = 0, track = -1; boolean sentEnd = false, ended = false;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo(); long deadline = SystemClock.elapsedRealtime() + 20000;
            while (!ended) {
                assertTrue("Synthetic native video encoding is bounded", SystemClock.elapsedRealtime() < deadline);
                if (!sentEnd) {
                    int index = codec.dequeueInputBuffer(0);
                    if (index >= 0) {
                        if (frame == frames) {
                            codec.queueInputBuffer(index, 0, 0, frame * 1000000L / rate, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            sentEnd = true;
                        } else {
                            if (color == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible) {
                                Image image = codec.getInputImage(index); assertNotNull("Flexible YUV input image", image);
                                fillImage(image, width, height, frame);
                            } else {
                                ByteBuffer input = codec.getInputBuffer(index); assertNotNull(input); input.clear();
                                for (int i = 0; i < width * height; i++) input.put((byte) (60 + frame * 12));
                                int chroma = width * height / 4;
                                if (color == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar) {
                                    for (int i = 0; i < chroma; i++) input.put((byte) 90);
                                    for (int i = 0; i < chroma; i++) input.put((byte) 170);
                                } else for (int i = 0; i < chroma; i++) { input.put((byte) 90); input.put((byte) 170); }
                            }
                            codec.queueInputBuffer(index, 0, width * height * 3 / 2, frame * 1000000L / rate, 0); frame++;
                        }
                    }
                }
                int index = codec.dequeueOutputBuffer(info, 10000);
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    assertFalse(muxing); track = muxer.addTrack(codec.getOutputFormat()); muxer.start(); muxing = true;
                } else if (index >= 0) {
                    try {
                        if (info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            assertTrue(muxing); ByteBuffer output = codec.getOutputBuffer(index); assertNotNull(output);
                            output.position(info.offset); output.limit(info.offset + info.size); muxer.writeSampleData(track, output, info);
                        }
                        ended = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    } finally { codec.releaseOutputBuffer(index, false); }
                }
            }
        } finally {
            if (codec != null) { if (started) try { codec.stop(); } catch (RuntimeException ignored) { } codec.release(); }
            if (muxer != null) { try { if (muxing) muxer.stop(); } finally { muxer.release(); } }
        }
        assertTrue(outputFile.length() > 100); return outputFile;
    }

    private static int chooseColor(int[] supported) {
        for (int desired : new int[]{MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible})
            for (int color : supported) if (color == desired) return desired;
        throw new AssertionError("The CI AVC encoder must expose YUV420 input for the real media fixture");
    }
    private static void fillImage(Image image, int width, int height, int frame) {
        Image.Plane[] planes = image.getPlanes(); assertEquals(3, planes.length);
        for (int plane = 0; plane < 3; plane++) {
            ByteBuffer buffer = planes[plane].getBuffer(); int base = buffer.position();
            int w = plane == 0 ? width : width / 2, h = plane == 0 ? height : height / 2;
            byte value = (byte) (plane == 0 ? 60 + frame * 12 : plane == 1 ? 90 : 170);
            for (int y = 0; y < h; y++) for (int x = 0; x < w; x++)
                buffer.put(base + y * planes[plane].getRowStride() + x * planes[plane].getPixelStride(), value);
        }
    }
    private static File muxAudioFirst(File directory, File audioFile, File videoFile) throws Exception {
        File result = new File(directory, "audio-first-then-video.mp4");
        MediaExtractor audio = new MediaExtractor(), video = new MediaExtractor(); MediaMuxer muxer = null; boolean started = false;
        try {
            audio.setDataSource(audioFile.getPath()); video.setDataSource(videoFile.getPath());
            assertEquals(1, audio.getTrackCount()); assertEquals(1, video.getTrackCount());
            muxer = new MediaMuxer(result.getPath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int audioTrack = muxer.addTrack(audio.getTrackFormat(0)); int videoTrack = muxer.addTrack(video.getTrackFormat(0));
            assertEquals(0, audioTrack); assertEquals(1, videoTrack); muxer.start(); started = true;
            copy(audio, muxer, audioTrack); copy(video, muxer, videoTrack);
        } finally {
            audio.release(); video.release();
            if (muxer != null) { try { if (started) muxer.stop(); } finally { muxer.release(); } }
        }
        return result;
    }
    private static void copy(MediaExtractor source, MediaMuxer destination, int track) {
        source.selectTrack(0); ByteBuffer data = ByteBuffer.allocate(256 * 1024); MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        int samples = 0;
        while (true) {
            data.clear(); int size = source.readSampleData(data, 0); if (size < 0) break;
            assertTrue("Generated two-second track has a bounded sample count", ++samples < 1000);
            info.set(0, size, source.getSampleTime(), source.getSampleFlags()); destination.writeSampleData(track, data, info);
            if (!source.advance()) break;
        }
        assertTrue(samples > 0);
    }
    private static void delete(File file) {
        File[] children = file.listFiles(); if (children != null) for (File child : children) delete(child);
        if (file.exists()) assertTrue(file.delete());
    }
}
