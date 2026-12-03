package com.musicupdater.app;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import org.json.JSONObject;
import java.io.File;
import java.io.FileInputStream;
import java.util.function.BooleanSupplier;

/** Optional local tags. Missing/unsupported metadata is never evidence of a duplicate. */
public final class AudioMetadata {
    public static final int VERSION = 1;
    private AudioMetadata() { }
    public static final class Value {
        public final String title, artist, album, albumArtist;
        public final long durationMs;
        public Value(String title, String artist, String album, long durationMs) {
            this(title, artist, album, "", durationMs);
        }
        public Value(String title, String artist, String album, String albumArtist, long durationMs) {
            this.title = clean(title); this.artist = clean(artist); this.album = Song.albumLabel(clean(album));
            this.albumArtist = clean(albumArtist);
            this.durationMs = durationMs > 0 && durationMs <= 86400000L ? durationMs : 0;
        }
        public Value fallback(Song song) {
            if (song == null) return this;
            return new Value(title.isEmpty() ? song.title : title, artist.isEmpty() ? song.artist : artist,
                    album.isEmpty() ? song.album : album, albumArtist.isEmpty() ? song.albumArtist : albumArtist,
                    durationMs > 0 ? durationMs : song.durationMs);
        }
        public Value duration(long duration) { return new Value(title, artist, album, albumArtist, duration > 0 ? duration : durationMs); }
        public JSONObject toJson() {
            try { return new JSONObject().put("title", title).put("artist", artist).put("album", album)
                    .put("albumArtist", albumArtist).put("durationMs", durationMs); }
            catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
        }
    }
    public static Value empty() { return new Value("", "", "", 0); }
    public static Value fromJson(String json) {
        try {
            JSONObject value = new JSONObject(json);
            return new Value(value.optString("title"), value.optString("artist"), value.optString("album"),
                    value.optString("albumArtist"), value.optLong("durationMs"));
        } catch (Exception malformed) { return empty(); }
    }
    private static String clean(String value) {
        if (value == null) return "";
        String safe = value.replaceAll("[\\p{Cc}\\p{Cf}]", " ").trim();
        return safe.length() > 1024 ? safe.substring(0, 1024) : safe;
    }
    private static void check(BooleanSupplier cancelled) throws InterruptedException {
        if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean()) throw new InterruptedException(AppText.audio_metadata_check);
    }
    private static Value extract(MediaMetadataRetriever reader, BooleanSupplier cancelled) throws InterruptedException {
        check(cancelled);
        String title = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE);
        String artist = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST);
        String album = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM);
        String albumArtist = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST);
        long duration = 0;
        try { duration = Long.parseLong(reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)); }
        catch (Exception unavailable) { /* Unknown duration does not become a match. */ }
        check(cancelled); return new Value(title, artist, album, albumArtist, duration);
    }
    public static Value read(File file, BooleanSupplier cancelled) throws InterruptedException {
        MediaMetadataRetriever reader = null;
        try (FileInputStream stream = new FileInputStream(file)) {
            check(cancelled); reader = new MediaMetadataRetriever(); reader.setDataSource(stream.getFD());
            return extract(reader, cancelled);
        } catch (InterruptedException stopped) { throw stopped; }
        catch (Exception | LinkageError unsupported) { return empty(); }
        finally { if (reader != null) try { reader.release(); } catch (Exception | LinkageError ignored) { } }
    }
    /** Caller validates the destination before passing a local/content URI. No remote URI is accepted. */
    public static Value read(Context context, Uri uri, BooleanSupplier cancelled) throws InterruptedException {
        check(cancelled);
        if (uri == null) return empty();
        if ("file".equals(uri.getScheme())) return read(new File(uri.getPath()), cancelled);
        if (!"content".equals(uri.getScheme())) return empty();
        MediaMetadataRetriever reader = null;
        try (AssetFileDescriptor descriptor = context.getContentResolver().openAssetFileDescriptor(uri, "r")) {
            check(cancelled); if (descriptor == null) return empty();
            reader = new MediaMetadataRetriever();
            if (descriptor.getDeclaredLength() < 0) reader.setDataSource(descriptor.getFileDescriptor());
            else reader.setDataSource(descriptor.getFileDescriptor(), descriptor.getStartOffset(), descriptor.getDeclaredLength());
            return extract(reader, cancelled);
        } catch (InterruptedException stopped) { throw stopped; }
        catch (Exception | LinkageError unsupported) { return empty(); }
        finally { if (reader != null) try { reader.release(); } catch (Exception | LinkageError ignored) { } }
    }
}
