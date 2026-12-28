package com.musicupdater.app;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/** Derived naming metadata is versioned and tied to the original source fields.
 * A naming match is not proof that two files contain the same recording. */
final class CatalogAnalysis {
    static final String SNAPSHOT_FORMAT=CatalogDeliveryPackage.SCHEMA;
    private static final int VERSION=10;
    static final String CREATE="CREATE TABLE IF NOT EXISTS catalog_analysis(source TEXT NOT NULL,id TEXT NOT NULL,match_key TEXT NOT NULL,analysis TEXT NOT NULL,PRIMARY KEY(source,id))";
    static final String INDEX="CREATE INDEX IF NOT EXISTS catalog_match_key ON catalog_analysis(match_key,source,id)";
    static final String FILES="CREATE TABLE IF NOT EXISTS catalog_file_info(source TEXT NOT NULL,id TEXT NOT NULL,url TEXT NOT NULL,revision TEXT NOT NULL,size INTEGER NOT NULL,estimate INTEGER NOT NULL,checked_at INTEGER NOT NULL,duration_ms INTEGER NOT NULL DEFAULT 0,observed_md5 TEXT NOT NULL DEFAULT '',method TEXT NOT NULL DEFAULT '',PRIMARY KEY(source,id)) WITHOUT ROWID";
    static final String CHECKSUM_INDEX="CREATE INDEX IF NOT EXISTS catalog_observed_md5 ON catalog_file_info(observed_md5) WHERE observed_md5<>''";
    private static final Pattern ESTIMATE=Pattern.compile("(?iu)^\\s*(?:גודל\\s+הקובץ\\s*:\\s*)?([0-9]+(?:[.,][0-9]+)?)\\s*(B|KB|MB|GB|KiB|MiB|GiB|ק\\s*[\"״']?\\s*ב|מ\\s*[\"״']?\\s*ב|ג\\s*[\"״']?\\s*ב)\\s*$");
    private CatalogAnalysis(){}
    /** The archive is a compact transport/storage representation. The
     * complete Song JSON contract remains unchanged for the app and history. */
    static JSONObject archiveItem(Song song) {
        JSONObject item=song.toJson();
        java.util.ArrayList<String> remove=new java.util.ArrayList<>();
        java.util.Iterator<String> keys=item.keys();
        while(keys.hasNext()){
            String key=keys.next();Object value=item.opt(key);
            if("catalogAnalysis".equals(key)||"duplicateStamp".equals(key)||"".equals(value)||Boolean.FALSE.equals(value)
                    ||value instanceof Number&&((Number)value).longValue()==0
                    ||"mime".equals(key)&&"audio/mpeg".equals(value)
                    ||"dateKind".equals(key)&&"unknown".equals(value))remove.add(key);
        }
        for(String key:remove)item.remove(key);
        return item;
    }
    static boolean publicSource(String s) {
        return "bot".equals(s)||"news".equals(s)||"nigun".equals(s)||"shmil".equals(s);
    }
    private static String digest(String value) {
        try {
            byte[] hash=MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(java.util.Arrays.copyOf(hash,16));
        } catch(java.security.NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}
    }
    private static String basis(Song s) {
        return digest(new JSONArray().put(s.title).put(s.artist).put(Song.albumLabel(s.album)).put(s.identityFilename()).toString());
    }
    static JSONObject cached(Song s) {
        JSONObject a=s.catalogAnalysis;
        return a!=null&&a.optInt("version")==VERSION&&basis(s).equals(a.optString("basis"))?a:null;
    }
    // The original fields and prepared profile already carry these values.
    static String encode(JSONObject analysis) {
        try {
            JSONObject stored=new JSONObject(analysis.toString());
            stored.remove("words");
            stored.remove("normalizedTitle");
            stored.remove("normalizedArtist");
            return stored.toString();
        } catch(org.json.JSONException invalid){throw new IllegalStateException(invalid);}
    }
    static void attach(Song song,String encoded) {
        if(encoded==null||encoded.isEmpty())return;
        try {song.catalogAnalysis=new JSONObject(encoded);if(cached(song)==null)song.catalogAnalysis=null;}
        catch(org.json.JSONException invalid){song.catalogAnalysis=null;}
    }
    static JSONObject prepare(Song s) {
        JSONObject previous=cached(s);if(previous!=null)return previous;
        String artist=MusicIdentity.websiteCredit(s.artist)?"":s.artist;
        MusicIdentity.Profile profile=MusicIdentity.profile(s.title,artist,s.album,s.identityFilename());
        String exact=MusicIdentity.preparedPrimaryKey(profile);
        String group=artist.trim().isEmpty()||exact.isEmpty()?"":"meta:"+exact;
        boolean safeDisplay=!artist.trim().isEmpty()&&!profile.displayTitle.isEmpty()&&profile.versions.isEmpty()
                && MusicIdentity.normalize(artist).equals(MusicIdentity.normalize(profile.displayArtist));
        try {
            JSONObject a=new JSONObject().put("version",VERSION).put("basis",basis(s))
                    .put("words",SongSearch.normalize(s.title+" "+s.artist))
                    .put("title",safeDisplay?profile.displayTitle:"").put("artist",safeDisplay?profile.displayArtist:"")
                    .put("normalizedTitle",profile.normalizedTitle).put("normalizedArtist",profile.normalizedArtist)
                    .put("titleAliases",new JSONArray(profile.titleAliases)).put("artistAliases",new JSONArray(profile.artistAliases))
                    .put("group",group).put("profile",MusicIdentity.encodePrepared(profile));
            s.catalogAnalysis=a;
            return a;
        } catch(org.json.JSONException impossible){throw new IllegalStateException(impossible);}
    }
    static void trimForSearch(Song s) {
        JSONObject full=s.catalogAnalysis;if(full==null)return;
        try {s.catalogAnalysis=new JSONObject().put("title",full.optString("title")).put("artist",full.optString("artist")).put("group",full.optString("group"));}
        catch(org.json.JSONException impossible){throw new IllegalStateException(impossible);}
    }
    static MusicIdentity.Profile profile(Song s) {
        JSONObject a=cached(s);
        if(a!=null) {
            try {return MusicIdentity.decodePrepared(a.getJSONObject("profile"));}
            catch(org.json.JSONException|IllegalArgumentException malformed){/* Recompute if invalid. */}
        }
        return MusicIdentity.profile(s.title,MusicIdentity.websiteCredit(s.artist)?"":s.artist,s.album,s.identityFilename());
    }
    static String words(Song s) {
        JSONObject a=cached(s);
        return a!=null && a.has("words") ? a.optString("words") : SongSearch.normalize(s.title+" "+s.artist);
    }
    /** Accept the source-published size at its advertised precision. */
    /** Read a single unambiguous published file size embedded in a provider card. */
    static long publishedSize(String text) {
        if(text==null)return 0;
        long direct=estimate(text);if(direct>0)return direct;
        Matcher m=Pattern.compile("(?iu)(?<![\\p{L}\\d])([0-9]+(?:[.,][0-9]+)?)\\s*(?:KiB|MiB|GiB|KB|MB|GB|ק\\s*[\"״']?\\s*ב|מ\\s*[\"״']?\\s*ב|ג\\s*[\"״']?\\s*ב)(?![\\p{L}\\d])").matcher(text);
        long found=0;
        while(m.find()){
            long value=estimate(m.group());
            if(value<=0)continue;
            if(found>0&&value!=found)return 0;
            found=value;
        }
        return found;
    }
    static long estimate(String label) {
        if(label==null)return 0;
        Matcher m=ESTIMATE.matcher(label);if(!m.matches())return 0;
        try {
            double value=Double.parseDouble(m.group(1).replace(',','.'));
            String unit=m.group(2).toLowerCase(Locale.ROOT).replaceAll("[\\s\"״']","");
            long factor=unit.startsWith("g")||unit.startsWith("ג")?1073741824L:
                    unit.startsWith("m")||unit.startsWith("מ")?1048576L:
                    unit.startsWith("k")||unit.startsWith("ק")?1024L:1L;
            double bytes=value*factor;
            return bytes>0&&bytes<=1_099_511_627_776L?Math.round(bytes):0;
        } catch(NumberFormatException invalid){return 0;}
    }
}
