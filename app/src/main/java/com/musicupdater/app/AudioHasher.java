package com.musicupdater.app;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.function.BooleanSupplier;

/** Exact byte identity, plus MPEG audio identity with ID3/APE metadata removed. */
public final class AudioHasher {
    public static final class Hashes {
        public String fullSha256 = "", audioSha256 = "", md5 = "", mime = "", extension = "";
        public long size;
    }
    private AudioHasher() {}
    public static Hashes hash(File file, BooleanSupplier cancelled) throws Exception {
        try (FileInputStream in = new FileInputStream(file)) { return hash(in.getChannel(), cancelled); }
    }
    public static Hashes hash(FileChannel channel, BooleanSupplier cancelled) throws Exception {
        long length = channel.size();
        if (length < 16) throw malformed(AppText.audio_hasher_hash);
        byte[] first = readAt(channel, 0, (int)Math.min(32, length));
        long start = 0, end = length;
        boolean mp3 = false;
        Hashes hashes = new Hashes(); hashes.size = length;
        if (matches(first, 0, "ID3")) {
            start = taggedMpegStart(channel,first,end);
            mp3 = true;
        } else if (mp3Offset(first) == 0) mp3 = true;
        if (mp3) {
            // Tags can appear in either order. APE size includes its footer, but not its optional header.
            for (int pass = 0; pass < 4; pass++) {
                if (end - start >= 128 && matches(readAt(channel, end - 128, 3), 0, "TAG")) { end -= 128; continue; }
                if (end - start >= 32) {
                    byte[] footer = readAt(channel, end - 32, 32);
                    if (matches(footer, 0, "APETAGEX")) {
                        long size = le32(footer, 12);
                        if (size < 32 || size > end - start) throw malformed(AppText.audio_hasher_hash_6);
                        end -= size;
                        if (end - start >= 32 && matches(readAt(channel, end - 32, 8), 0, "APETAGEX")) end -= 32;
                        continue;
                    }
                }
                break;
            }
            if (end <= start + 4) throw malformed(AppText.audio_hasher_hash_7);
            verifyMpegFrames(channel, start, end);
            hashes.mime = "audio/mpeg"; hashes.extension = ".mp3";
        } else if (matches(first, 0, "fLaC")) { hashes.mime = "audio/flac"; hashes.extension = ".flac"; }
        else if (matches(first, 0, "OggS")) { hashes.mime = "audio/ogg"; hashes.extension = ".ogg"; }
        else if (matches(first, 0, "RIFF") && matches(first, 8, "WAVE")) { hashes.mime = "audio/wav"; hashes.extension = ".wav"; }
        else if (matches(first, 4, "ftyp")) { hashes.mime = "audio/mp4"; hashes.extension = ".m4a"; }
        else if (first.length > 2 && (first[0] & 255) == 255 && (first[1] & 246) == 240) { hashes.mime = "audio/aac"; hashes.extension = ".aac"; }
        else throw malformed(AppText.audio_hasher_malformed);

        MessageDigest full = MessageDigest.getInstance("SHA-256"), md5 = MessageDigest.getInstance("MD5");
        // The exact and audio identities are identical for a tag-free MP3.
        // Keep an independent digest only when the verified audio byte range
        // actually differs from the whole file. All format checks remain above.
        boolean wholeFileAudio = mp3 && start == 0 && end == length;
        MessageDigest audio = mp3 && !wholeFileAudio ? MessageDigest.getInstance("SHA-256") : null;
        channel.position(0); ByteBuffer buffer = ByteBuffer.allocate(64 * 1024); long offset = 0;
        while (channel.read(buffer) != -1) {
            if (cancelled.getAsBoolean()) throw new InterruptedException(AppText.audio_hasher_malformed_2);
            int n = buffer.position(); if (n == 0) continue;
            byte[] bytes = buffer.array(); full.update(bytes, 0, n); md5.update(bytes, 0, n);
            if (audio != null) {
                long a = Math.max(0L, start - offset), b = Math.min((long)n, end - offset);
                if (a < b) audio.update(bytes, (int)a, (int)(b - a));
            }
            offset += n; buffer.clear();
        }
        if (offset != length) throw malformed(AppText.audio_hasher_malformed_3);
        hashes.fullSha256 = hex(full.digest()); hashes.md5 = hex(md5.digest());
        hashes.audioSha256 = wholeFileAudio ? hashes.fullSha256 : audio != null ? hex(audio.digest()) : "";
        return hashes;
    }
    /** Non-seekable providers still get exact whole-file rename detection. */
    public static Hashes hashStream(InputStream in, BooleanSupplier cancelled) throws Exception {
        MessageDigest full = MessageDigest.getInstance("SHA-256"), md5 = MessageDigest.getInstance("MD5");
        Hashes out = new Hashes(); byte[] bytes = new byte[65536]; int n;
        while ((n = in.read(bytes)) != -1) {
            if (cancelled.getAsBoolean()) throw new InterruptedException(AppText.audio_hasher_malformed_2);
            full.update(bytes, 0, n); md5.update(bytes, 0, n); out.size += n;
        }
        out.fullSha256 = hex(full.digest()); out.md5 = hex(md5.digest()); return out;
    }
    // Give Android a verified audio range even when the embedded picture
    // exceeds the extractor's initial sniff window. Keep the original bytes on disk.
    static long extractorOffset(FileChannel channel) throws IOException {
        long end=channel.size();
        if(end<10)return 0;
        byte[] header=readAt(channel,0,10);
        if(!matches(header,0,"ID3"))return 0;
        long start=taggedMpegStart(channel,header,end);
        verifyMpegFrames(channel,start,end);
        return start;
    }
    private static long taggedMpegStart(FileChannel channel,byte[] first,long end) throws IOException {
        if (first.length < 10 || first[3] < 2 || first[3] > 4) throw malformed(AppText.audio_hasher_hash_2);
        for (int n = 6; n < 10; n++) if ((first[n] & 128) != 0) throw malformed(AppText.audio_hasher_hash_3);
        long start = 10L + ((first[6] & 127L) << 21) + ((first[7] & 127L) << 14) + ((first[8] & 127L) << 7) + (first[9] & 127L);
        if (first[3] == 4 && (first[5] & 16) != 0) start += 10;
        if (start >= end) throw malformed(AppText.audio_hasher_hash_4);
        byte[] probe = readAt(channel, start, (int)Math.min(8192, end - start));
        int offset = mp3Offset(probe);
        if (offset < 0) throw malformed(AppText.audio_hasher_hash_5);
        return start + offset;
    }
    private static int mp3Offset(byte[] b) {
        for (int i = 0; i + 3 < b.length; i++) {
            int a = b[i] & 255, c = b[i+1] & 255, d = b[i+2] & 255;
            if (a == 255 && (c & 224) == 224 && ((c >>> 3) & 3) != 1 && ((c >>> 1) & 3) != 0
                    && (d >>> 4) > 0 && (d >>> 4) < 15 && ((d >>> 2) & 3) < 3) return i;
        }
        return -1;
    }
    private static void verifyMpegFrames(FileChannel channel, long start, long end) throws IOException {
        byte[] first = readAt(channel, start, 4); int frame = frameLength(first);
        if (frame <= 4 || start + frame + 4 > end) throw malformed(AppText.audio_hasher_verify_mpeg_frames);
        byte[] second = readAt(channel, start + frame, 4); int secondLength = frameLength(second);
        if (secondLength <= 4 || start + frame + secondLength > end
                || (first[1] & 30) != (second[1] & 30) || (first[2] & 12) != (second[2] & 12))
            throw malformed(AppText.audio_hasher_malformed_4);
    }
    private static int frameLength(byte[] header) {
        if (mp3Offset(header) != 0) return -1;
        int version = (header[1] >>> 3) & 3, layer = (header[1] >>> 1) & 3;
        int index = (header[2] >>> 4) & 15, padding = (header[2] >>> 1) & 1;
        int[] rates;
        if (layer == 3) rates = version == 3
                ? new int[]{0,32,64,96,128,160,192,224,256,288,320,352,384,416,448}
                : new int[]{0,32,48,56,64,80,96,112,128,144,160,176,192,224,256};
        else if (version != 3) rates = new int[]{0,8,16,24,32,40,48,56,64,80,96,112,128,144,160};
        else if (layer == 2) rates = new int[]{0,32,48,56,64,80,96,112,128,160,192,224,256,320,384};
        else rates = new int[]{0,32,40,48,56,64,80,96,112,128,160,192,224,256,320};
        int sampleRate = new int[]{44100,48000,32000}[(header[2] >>> 2) & 3];
        if (version == 2) sampleRate /= 2; else if (version == 0) sampleRate /= 4;
        int bitrate = rates[index] * 1000;
        return layer == 3 ? (12 * bitrate / sampleRate + padding) * 4
                : ((layer == 1 && version != 3 ? 72 : 144) * bitrate / sampleRate + padding);
    }
    private static byte[] readAt(FileChannel c, long offset, int count) throws IOException {
        ByteBuffer b = ByteBuffer.allocate(count); c.position(offset);
        while (b.hasRemaining()) { int n = c.read(b); if (n < 0) throw malformed(AppText.audio_hasher_read_at); }
        return b.array();
    }
    private static DownloadFailurePolicy.TechnicalException malformed(String message) {
        return new UserMessage.Technical("audio_content", message);
    }
    private static boolean matches(byte[] b, int offset, String text) {
        byte[] expected = text.getBytes(StandardCharsets.US_ASCII);
        if (offset + expected.length > b.length) return false;
        for (int i = 0; i < expected.length; i++) if (b[offset+i] != expected[i]) return false;
        return true;
    }
    private static long le32(byte[] b, int p) { return (b[p]&255L) | ((b[p+1]&255L)<<8) | ((b[p+2]&255L)<<16) | ((b[p+3]&255L)<<24); }
    private static String hex(byte[] bytes) {
        final String digits = "0123456789abcdef";
        char[] chars = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int value = bytes[i] & 255;
            chars[2 * i] = digits.charAt(value >>> 4);
            chars[2 * i + 1] = digits.charAt(value & 15);
        }
        return new String(chars);
    }
}
