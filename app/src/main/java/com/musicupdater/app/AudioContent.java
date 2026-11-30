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
        try {
            extractor.setDataSource(file.getAbsolutePath());
            List<Integer> audio = new ArrayList<>();
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat format = extractor.getTrackFormat(i);
                String mime = format.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/"))
                    throw new DownloadFailurePolicy.TechnicalException("media_type", "המקור שלח קובץ וידאו. האפליקציה שומרת קובצי שמע בלבד");
                if (mime != null && mime.startsWith("audio/")) audio.add(i);
            }
            for (int track : audio) {
                extractor.selectTrack(track);
                if (extractor.readSampleData(ByteBuffer.allocate(256 * 1024), 0) > 0) return;
                extractor.unselectTrack(track);
            }
            throw new DownloadFailurePolicy.TechnicalException("audio_content", "הקובץ שהתקבל לא מכיל שמע שאפשר לנגן");
        } catch (DownloadFailurePolicy.TechnicalException expected) { throw expected; }
        catch (IOException | RuntimeException invalidMedia) {
            throw new DownloadFailurePolicy.TechnicalException("audio_content", "הקובץ שהתקבל אינו קובץ שמע תקין שאפשר לקרוא", invalidMedia);
        } finally { extractor.release(); }
    }
}
