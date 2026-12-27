package com.musicupdater.app;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/** Folder routing depends only on source inventory and the active download selection. */
final class AlbumGrouping {
    private static final Set<String> GENERIC = normalizedSet(
            "", "unknown", "unknown album", "untitled", "album", "music", "audio", "songs", "tracks", "singles", "single",
            "downloads", "new music", "new songs", "artists", "albums", "ללא אלבום", "אלבום לא ידוע", "לא ידוע", "לא ידועה",
            "מוזיקה", "שירים", "סינגלים", "סינגל", "הורדות", "שירים חדשים", "מוזיקה חדשה", "אמנים", "אלבומים");
    private static final String MONTHS = String.join("|", normalizedSet("ינואר", "פברואר", "מרץ", "אפריל", "מאי", "יוני", "יולי", "אוגוסט", "ספטמבר", "אוקטובר", "נובמבר", "דצמבר",
            "תשרי", "חשוון", "כסלו", "טבת", "שבט", "אדר", "אדר א", "אדר ב", "ניסן", "אייר", "סיוון", "תמוז", "אב", "אלול"));
    static final class Group {
        final String key, name;
        Group(String key, String name) { this.key = key; this.name = name; }
        boolean present() { return !key.isEmpty(); }
    }
    private AlbumGrouping() { }

    static boolean dedicatedFolder(String name){
        String normalized=MusicIdentity.normalize(name);
        return meaningfulAlbum(name)&&!dateContainer(name)&&!MONTH_NAMES.contains(normalized)
            &&!normalized.matches("(?:ה?אוספ(?:ימ)?|ה?מקבצ|ה?שירימ|ה?סינגלימ|ה?מוזיקה|מוסיקה|הורדות|כל השירימ|collection|collections|my collection|my music|various|mix|playlist|singles|songs|music|downloads)(?: .*|$)");
    }
    private static final Set<String> MONTH_NAMES=new HashSet<>(java.util.Arrays.asList(MONTHS.split("[|]")));

    static final class Plan {
        private final java.util.Map<String,Set<String>> included=new java.util.HashMap<>();
        void include(Song song){
            if(song.releaseTracks>1&&!song.releaseId.isEmpty()&&!song.id.isEmpty()&&!CompressedFile.is(song))
                included.computeIfAbsent(song.releaseId,k->new HashSet<>()).add(song.id);
        }
        boolean protectTrack(AppSettings settings,Song song){
            return settings.driveAlbums&&settings.completeAlbums&&identify(song).present();
        }
        Group identify(Song song){
            if(song==null||CompressedFile.is(song))return new Group("","");
            if("drive".equals(song.source)){
                if(!song.multiTrackFolder||song.parentFolderDepth<1||song.parentFolderId.isEmpty()
                        ||!dedicatedFolder(song.parentFolderName))return new Group("","");
                return new Group("source-folder:"+song.parentFolderId,label(song.parentFolderName,165));
            }
            Set<String> ids=included.get(song.releaseId);
            if(ids==null||song.releaseTracks<2||ids.size()!=song.releaseTracks||!ids.contains(song.id)
                    ||song.releaseTitle.trim().isEmpty())return new Group("","");
            return new Group("source-release:"+song.releaseId,label(song.releaseTitle,165));
        }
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
    private static Set<String> normalizedSet(String... values) {
        Set<String> set = new HashSet<>();
        for (String value : values) set.add(MusicIdentity.normalize(value));
        return set;
    }
}
