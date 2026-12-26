package com.musicupdater.app;

import android.media.MediaExtractor;
import android.media.MediaFormat;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/** Validate all container tracks; finding one audio track does not make a video file acceptable. */
public final class AudioContent {
    private AudioContent() { }
    public static void validate(File file) throws IOException {
        MediaExtractor extractor = new MediaExtractor();
        try (java.io.FileInputStream input = new java.io.FileInputStream(file)) {
            long offset=AudioHasher.extractorOffset(input.getChannel());
            extractor.setDataSource(input.getFD(),offset,input.getChannel().size()-offset);
            List<Integer> audio = new ArrayList<>();
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat format = extractor.getTrackFormat(i);
                String mime = format.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/"))
                    throw new UserMessage.Technical("media_type", AppText.audio_content_validate);
                if (mime != null && mime.startsWith("audio/")) audio.add(i);
            }
            for (int track : audio) {
                extractor.selectTrack(track);
                if (extractor.readSampleData(ByteBuffer.allocate(256 * 1024), 0) > 0) return;
                extractor.unselectTrack(track);
            }
            throw new UserMessage.Technical("audio_content", AppText.audio_content_validate_2);
        } catch (DownloadFailurePolicy.TechnicalException expected) { throw expected; }
        catch (IOException | RuntimeException invalidMedia) {
            throw new UserMessage.Technical("audio_content", AppText.audio_content_validate_3, invalidMedia);
        } finally { extractor.release(); }
    }
}
