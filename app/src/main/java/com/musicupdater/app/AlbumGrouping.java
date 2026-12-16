package com.musicupdater.app;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/** Album placement uses tags and actual Drive folder context; a track title is never an album name. */
final class AlbumGrouping {
    private static final Set<String> GENERIC = normalizedSet(
            "", "unknown", "unknown album", "untitled", "album", "music", "audio", "songs", "tracks", "singles", "single",
            "downloads", "new music", "new songs", "artists", "albums", "ללא אלבום", "אלבום לא ידוע", "לא ידוע", "לא ידועה",
            "מוזיקה", "שירים", "סינגלים", "סינגל", "הורדות", "שירים חדשים", "מוזיקה חדשה", "אמנים", "אלבומים");
    private static final Set<String> UNKNOWN_ARTIST = normalizedSet(
            "", "unknown", "unknown artist", "artist", "לא ידוע", "לא ידועה", "אמן לא ידוע", "ללא אמן");
    private static final String MONTHS = String.join("|", normalizedSet("ינואר", "פברואר", "מרץ", "אפריל", "מאי", "יוני", "יולי", "אוגוסט", "ספטמבר", "אוקטובר", "נובמבר", "דצמבר",
            "תשרי", "חשוון", "כסלו", "טבת", "שבט", "אדר", "אדר א", "אדר ב", "ניסן", "אייר", "סיוון", "תמוז", "אב", "אלול"));
    static final class Group {
        final String key, name;
        Group(String key, String name) { this.key = key; this.name = name; }
        boolean present() { return !key.isEmpty(); }
    }
    private AlbumGrouping() { }

    static Group identify(Song song, AudioMetadata.Value tags) {
        if (song == null) return new Group("", "");
        AudioMetadata.Value value = tags == null ? AudioMetadata.empty().fallback(song) : tags.fallback(song);
        String album = meaningfulAlbum(value.album) ? value.album.trim() : "";
        String artist = meaningfulArtist(value.albumArtist) ? value.albumArtist.trim()
                : meaningfulArtist(song.albumArtist) ? song.albumArtist.trim() : "";
        String trackArtist = meaningfulArtist(value.artist) ? value.artist.trim() : "";
        String parent = song.parentFolderName.trim();
        boolean folderAlbum = "drive".equals(song.source) && song.parentFolderDepth > 0 && !song.parentFolderId.isEmpty()
                && meaningfulAlbum(parent) && !dateContainer(parent);
        if (folderAlbum) {
            // Prefer the folder's album artist to a featured performer on an individual track.
            String[] parts = parent.split("\\s+[-–—]\\s+", 2);
            if (parts.length == 2 && !same(album, parent) && meaningfulAlbum(parts[0]) && meaningfulAlbum(parts[1])) {
                String left = parts[0].trim(), right = parts[1].trim();
                String knownArtist = artist.isEmpty() ? trackArtist : artist;
                boolean reversed = same(album, left) || (!knownArtist.isEmpty() && same(knownArtist, right));
                String folderArtist = reversed ? right : left, folderTitle = reversed ? left : right;
                if (artist.isEmpty() && meaningfulArtist(folderArtist)) artist = folderArtist;
                if (album.isEmpty()) album = folderTitle;
            }
            if (album.isEmpty()) album = parent;
        }
        if (album.isEmpty()) return new Group("", "");
        if (artist.isEmpty()) artist = trackArtist;
        if (artist.isEmpty()) {
            MusicIdentity.Profile profile = MusicIdentity.profile(value.title, value.artist, value.album, song.title);
            if (profile.meaningfulArtist) artist = profile.displayArtist;
        }
        if (artist.isEmpty()) artist = AppText.album_unknown_artist;
        String key = folderAlbum ? "drive-folder:" + song.parentFolderId
                : ("drive".equals(song.source) ? "drive-tags:" : "album-tags:") + song.driveSourceId + ":" + song.parentFolderId + ":"
                    + MusicIdentity.normalize(artist) + ":" + MusicIdentity.normalize(album);
        return new Group(key, CoreRules.safeName(label(artist, 70) + " - " + label(album, 95)));
    }

    /** Destination-scoped stable mapping keeps later tracks in the already created album, including across months. */
    static String stateKey(String destination, Group group) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest((destination + "\u0000" + group.key).getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : digest) hex.append(String.format(Locale.ROOT, "%02x", b & 255));
            return "album:" + hex;
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    static boolean safePart(String value, boolean emptyAllowed) {
        return value != null && ((emptyAllowed && value.isEmpty()) || (!value.isEmpty() && value.equals(CoreRules.safeName(value))));
    }
    private static boolean meaningfulAlbum(String value) {
        String normalized = MusicIdentity.normalize(Song.albumLabel(value));
        return !GENERIC.contains(normalized);
    }
    private static boolean dateContainer(String value) {
        String normalized = MusicIdentity.normalize(value);
        return normalized.matches("\\d{4}|\\d{1,2} \\d{4}|\\d{4} \\d{1,2}")
                || normalized.matches("(?:" + MONTHS + ") (?:\\d{4}|ת[א-ת ]{2,8})");
    }
    private static String label(String value, int byteLimit) {
        String result = CoreRules.safeName(value);
        while (result.getBytes(StandardCharsets.UTF_8).length > byteLimit)
            result = result.substring(0, result.offsetByCodePoints(result.length(), -1));
        return result.trim();
    }
    private static boolean meaningfulArtist(String value) { return !UNKNOWN_ARTIST.contains(MusicIdentity.normalize(value)); }
    private static Set<String> normalizedSet(String... values) {
        Set<String> set = new HashSet<>();
        for (String value : values) set.add(MusicIdentity.normalize(value));
        return set;
    }
    private static boolean same(String left, String right) {
        return !left.isEmpty() && MusicIdentity.normalize(left).equals(MusicIdentity.normalize(right));
    }
}
