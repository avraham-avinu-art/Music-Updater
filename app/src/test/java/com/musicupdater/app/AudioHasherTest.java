package com.musicupdater.app;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/** Synthetic frame/tag fixtures only: no music recordings or network services. */
public class AudioHasherTest {
    @Rule public TemporaryFolder files = new TemporaryFolder();

    @Test public void extractorSkipsLargeArtworkOnlyBeforeVerifiedMpegFrames() throws Exception {
        byte[] tag=id3v2(3,2*1024*1024,(byte)0x31,false);
        File audio=write("tagged.part",concat(tag,mpegFrames(6,0x11)));
        try(java.io.FileInputStream in=new java.io.FileInputStream(audio)){
            assertEquals(tag.length,AudioHasher.extractorOffset(in.getChannel()));
        }
        File bad=write("invalid.part",concat(tag,new byte[500]));
        try(java.io.FileInputStream in=new java.io.FileInputStream(bad)){
            AudioHasher.extractorOffset(in.getChannel());
            fail("Invalid tagged response");
        }catch(java.io.IOException expected){assertNotNull(expected.getMessage());}
    }

    @Test public void exactIdentitySurvivesAnyFilenameChange() throws Exception {
        byte[] data = mpegFrames(8, 0x25);
        AudioHasher.Hashes first = hash("original.mp3", data);
        AudioHasher.Hashes renamed = hash("שם-אחר.mp3", data);
        assertEquals(first.fullSha256, renamed.fullSha256);
        assertEquals(first.audioSha256, renamed.audioSha256);
        assertEquals(first.md5, renamed.md5);
        assertEquals(data.length, first.size);
        assertEquals("audio/mpeg", first.mime);
        assertEquals(".mp3", first.extension);
        assertEquals(hex(MessageDigest.getInstance("SHA-256").digest(data)), first.audioSha256);
    }

    @Test public void fullAndAudioHashesRemainExactAcrossBufferBoundaries() throws Exception {
        byte[] audio = mpegFrames(512, 0x38);
        byte[] tagged = concat(id3v2(3, 65510, (byte)0x33, false), audio, id3v1((byte)0x31));
        AudioHasher.Hashes plain = hash("large-plain.mp3", audio);
        AudioHasher.Hashes withTags = hash("large-tagged.mp3", tagged);
        String expectedAudio = hex(MessageDigest.getInstance("SHA-256").digest(audio));
        assertEquals(expectedAudio, plain.fullSha256);
        assertEquals(expectedAudio, plain.audioSha256);
        assertEquals(expectedAudio, withTags.audioSha256);
        assertEquals(hex(MessageDigest.getInstance("SHA-256").digest(tagged)), withTags.fullSha256);
        assertEquals(hex(MessageDigest.getInstance("MD5").digest(tagged)), withTags.md5);
        assertEquals(tagged.length, withTags.size);
    }

    @Test public void nonMpegKeepsExactIdentityWithoutClaimingAudioPayloadIdentity() throws Exception {
        byte[] flac = new byte[131077];
        System.arraycopy("fLaC".getBytes(StandardCharsets.US_ASCII), 0, flac, 0, 4);
        AudioHasher.Hashes result = hash("fixture.flac", flac);
        assertEquals(hex(MessageDigest.getInstance("SHA-256").digest(flac)), result.fullSha256);
        assertEquals(hex(MessageDigest.getInstance("MD5").digest(flac)), result.md5);
        assertEquals("", result.audioSha256);
        assertEquals("audio/flac", result.mime);
        assertEquals(flac.length, result.size);
    }

    @Test public void differentId3v2MetadataStillIdentifiesTheSameAudio() throws Exception {
        byte[] audio = mpegFrames(5, 0x31);
        AudioHasher.Hashes plain = hash("plain.mp3", audio);
        AudioHasher.Hashes a = hash("tagged-a.mp3", concat(id3v2(3, 45, (byte)0x61, false), audio));
        AudioHasher.Hashes b = hash("tagged-b.mp3", concat(id3v2(4, 190, (byte)0x62, false), audio));
        assertNotEquals(a.fullSha256, b.fullSha256);
        assertEquals(plain.audioSha256, a.audioSha256);
        assertEquals(a.audioSha256, b.audioSha256);
    }

    @Test public void id3v24FooterIsExcludedFromAudioHash() throws Exception {
        byte[] audio = mpegFrames(5, 0x21);
        assertEquals(hash("plain.mp3", audio).audioSha256,
                hash("footer.mp3", concat(id3v2(4, 20, (byte)0x63, true), audio)).audioSha256);
    }

    @Test public void id3v1MetadataIsExcluded() throws Exception {
        byte[] audio = mpegFrames(5, 0x42);
        assertEquals(hash("plain.mp3", audio).audioSha256,
                hash("id3v1.mp3", concat(audio, id3v1((byte)0x41))).audioSha256);
    }

    @Test public void apeFooterAndOptionalHeaderAreExcluded() throws Exception {
        byte[] audio = mpegFrames(5, 0x43);
        String expected = hash("plain.mp3", audio).audioSha256;
        assertEquals(expected, hash("ape-footer.mp3", concat(audio, ape(false))).audioSha256);
        assertEquals(expected, hash("ape-header.mp3", concat(audio, ape(true))).audioSha256);
    }

    @Test public void trailingTagOrderDoesNotChangeIdentity() throws Exception {
        byte[] audio = mpegFrames(5, 0x44);
        String expected = hash("plain.mp3", audio).audioSha256;
        assertEquals(expected, hash("id3-then-ape.mp3", concat(audio, id3v1((byte)0x55), ape(true))).audioSha256);
        assertEquals(expected, hash("ape-then-id3.mp3", concat(audio, ape(true), id3v1((byte)0x56))).audioSha256);
    }

    @Test public void differentAudioPayloadsNeverCollapseByNameOrTags() throws Exception {
        AudioHasher.Hashes a = hash("one.mp3", concat(id3v2(3, 20, (byte)0x21, false), mpegFrames(5, 0x11)));
        AudioHasher.Hashes b = hash("two.mp3", concat(id3v2(3, 20, (byte)0x21, false), mpegFrames(5, 0x12)));
        assertNotEquals(a.fullSha256, b.fullSha256);
        assertNotEquals(a.audioSha256, b.audioSha256);
    }

    @Test public void htmlAndJsonErrorResponsesAreRejected() throws Exception {
        IOException html = assertThrows(IOException.class, () -> hash("html.mp3", "<!doctype html><title>Permission required</title>".getBytes(StandardCharsets.UTF_8)));
        IOException json = assertThrows(IOException.class, () -> hash("json.mp3", "{\"error\": {\"code\": 403, \"message\": \"denied\"}}".getBytes(StandardCharsets.UTF_8)));
        for (IOException error : new IOException[]{html, json}) {
            assertTrue(DownloadFailurePolicy.isTechnical(error));
            assertFalse(DownloadFailurePolicy.isNetwork(error));
            assertEquals("audio_content", DownloadFailurePolicy.kind(error));
        }
    }

    @Test public void truncatedOrTagOnlyId3FilesAreRejected() throws Exception {
        assertThrows(IOException.class, () -> hash("short.mp3", "ID3\u0003\u0000\u0000".getBytes(StandardCharsets.ISO_8859_1)));
        assertThrows(IOException.class, () -> hash("only-tag.mp3", id3v2(3, 40, (byte)0x61, false)));
        byte[] truncated = Arrays.copyOf(id3v2(3, 300, (byte)0x61, false), 32);
        assertThrows(IOException.class, () -> hash("truncated.mp3", truncated));
    }

    @Test public void isolatedMpegHeaderWithoutCompleteFrameIsRejected() throws Exception {
        byte[] truncated = Arrays.copyOf(mpegFrames(3, 0x12), 20);
        IOException error = assertThrows(IOException.class, () -> hash("short-frame.mp3", truncated));
        assertEquals("audio_content", DownloadFailurePolicy.kind(error));
    }

    @Test public void malformedSynchsafeLengthAndVersionAreRejected() throws Exception {
        byte[] invalidLength = concat(id3v2(3, 20, (byte)0x22, false), mpegFrames(3, 0x12));
        invalidLength[6] = (byte)0x80;
        assertThrows(IOException.class, () -> hash("invalid-size.mp3", invalidLength));
        byte[] invalidVersion = concat(id3v2(3, 20, (byte)0x22, false), mpegFrames(3, 0x12));
        invalidVersion[3] = 5;
        assertThrows(IOException.class, () -> hash("invalid-version.mp3", invalidVersion));
    }

    @Test public void apeLengthCannotConsumeBytesBeforeAudio() throws Exception {
        byte[] body = concat(mpegFrames(3, 0x11), ape(false));
        int footer = body.length - 32;
        putLe32(body, footer + 12, Integer.MAX_VALUE);
        assertThrows(IOException.class, () -> hash("invalid-ape.mp3", body));
    }

    @Test public void hashingStopsWhenCancellationIsRequestedMidStream() throws Exception {
        File file = write("large.mp3", mpegFrames(800, 0x12));
        AtomicInteger checks = new AtomicInteger();
        assertThrows(InterruptedException.class, () -> AudioHasher.hash(file, () -> checks.incrementAndGet() >= 2));
        assertEquals(2, checks.get());
    }

    @Test public void alreadyCancelledHashingDoesNotReturnACompletedIdentity() throws Exception {
        File file = write("cancel.mp3", mpegFrames(3, 0x21));
        assertThrows(InterruptedException.class, () -> AudioHasher.hash(file, () -> true));
    }

    @Test public void nonSeekableStreamStillGetsExactHashAndHonorsCancellation() throws Exception {
        byte[] bytes = mpegFrames(300, 0x22);
        AudioHasher.Hashes result = AudioHasher.hashStream(new ByteArrayInputStream(bytes), () -> false);
        assertEquals(hex(MessageDigest.getInstance("SHA-256").digest(bytes)), result.fullSha256);
        assertEquals(bytes.length, result.size);
        assertEquals("", result.audioSha256);
        AtomicInteger checks = new AtomicInteger();
        assertThrows(InterruptedException.class, () -> AudioHasher.hashStream(new ByteArrayInputStream(bytes), () -> checks.incrementAndGet() >= 2));
    }

    private AudioHasher.Hashes hash(String name, byte[] contents) throws Exception {
        return AudioHasher.hash(write(name, contents), () -> false);
    }
    private File write(String name, byte[] contents) throws IOException {
        File file = files.newFile(name); Files.write(file.toPath(), contents); return file;
    }
    private static byte[] mpegFrames(int count, int fill) {
        // MPEG-1 Layer III, 128 kbps, 44.1 kHz: each frame is 417 bytes.
        byte[] data = new byte[count * 417]; Arrays.fill(data, (byte)fill);
        for (int p = 0; p < data.length; p += 417) {
            data[p] = (byte)0xff; data[p + 1] = (byte)0xfb;
            data[p + 2] = (byte)0x90; data[p + 3] = (byte)0x00;
        }
        return data;
    }
    private static byte[] id3v2(int version, int size, byte value, boolean footer) {
        byte[] tag = new byte[10 + size + (footer ? 10 : 0)];
        Arrays.fill(tag, 10, 10 + size, value);
        tag[0] = 'I'; tag[1] = 'D'; tag[2] = '3'; tag[3] = (byte)version;
        tag[5] = (byte)(footer ? 0x10 : 0);
        tag[6] = (byte)((size >>> 21) & 127); tag[7] = (byte)((size >>> 14) & 127);
        tag[8] = (byte)((size >>> 7) & 127); tag[9] = (byte)(size & 127);
        if (footer) {
            System.arraycopy(tag, 0, tag, 10 + size, 10);
            tag[10 + size] = '3'; tag[11 + size] = 'D'; tag[12 + size] = 'I';
        }
        return tag;
    }
    private static byte[] id3v1(byte value) {
        byte[] tag = new byte[128]; Arrays.fill(tag, value);
        tag[0] = 'T'; tag[1] = 'A'; tag[2] = 'G'; return tag;
    }
    private static byte[] ape(boolean withHeader) {
        byte[] payload = "Artist\u0000synthetic metadata".getBytes(StandardCharsets.US_ASCII);
        byte[] footer = new byte[32];
        System.arraycopy("APETAGEX".getBytes(StandardCharsets.US_ASCII), 0, footer, 0, 8);
        putLe32(footer, 8, 2000); putLe32(footer, 12, payload.length + 32); putLe32(footer, 16, 1);
        if (!withHeader) return concat(payload, footer);
        putLe32(footer, 20, 0x80000000);
        byte[] header = footer.clone(); putLe32(header, 20, 0xa0000000);
        return concat(header, payload, footer);
    }
    private static void putLe32(byte[] bytes, int p, int value) {
        for (int i = 0; i < 4; i++) bytes[p + i] = (byte)(value >>> (8 * i));
    }
    private static byte[] concat(byte[]... arrays) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] a : arrays) out.write(a, 0, a.length);
        return out.toByteArray();
    }
    private static String hex(byte[] data) {
        StringBuilder out = new StringBuilder();
        for (byte value : data) out.append(String.format(java.util.Locale.ROOT, "%02x", value & 255));
        return out.toString();
    }
}
