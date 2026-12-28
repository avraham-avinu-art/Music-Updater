package com.musicupdater.app;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;

import java.io.IOException;
import java.net.URL;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.Locale;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The site's public HTML embeds its complete catalog; its page buttons only slice that array. */
final class MusicShmil {
    static final String URL = "https://music.newsupdates.click/";
    private static final int MAX_HTML_CHARS = 6 * 1024 * 1024;
    private static final Pattern DECLARATION = Pattern.compile("(?m)^[\\t ]*(?:let|const|var)\\s+songsData\\s*=\\s*");
    private static final Pattern DATE_ONLY=Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}");
    private static final Pattern DISPLAY_GAPS=Pattern.compile("[_\\s]+");
    private static final Pattern ID = Pattern.compile("[0-9]{1,20}");
    private static final DateTimeFormatter TIMESTAMP = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss", Locale.ROOT)
            .withResolverStyle(ResolverStyle.STRICT);

    private MusicShmil() {}

    /** Read the server's JSON literal only. Never run JavaScript or use its later demo-song fallback. */
    static JSONArray parseCatalog(String html, BooleanSupplier cancelled) throws IOException {
        return parseCatalog(html,cancelled,null);
    }
    static JSONArray parseCatalog(String html,BooleanSupplier cancelled,int[] rejected) throws IOException {
        NetClient.checkCancelled(cancelled);
        if (html == null || html.length() > MAX_HTML_CHARS) throw schemaError(null);
        JSONArray result = null;
        for (Element script : Jsoup.parse(html, URL).select("script:not([src])")) {
            String source = script.data();
            Matcher declaration = DECLARATION.matcher(source);
            while (declaration.find()) {
                if (result != null) throw schemaError(null);
                int start = declaration.end();
                if (start >= source.length() || source.charAt(start) != '[') throw schemaError(null);
                int end = arrayEnd(source, start, cancelled);
                int next = end;
                while (next < source.length() && Character.isWhitespace(source.charAt(next))) next++;
                // Expressions such as [].concat(...) are not the advertised JSON catalog.
                if (next >= source.length() || source.charAt(next) != ';') throw schemaError(null);
                try { result = new JSONArray(source.substring(start, end)); }
                catch (JSONException invalid) { throw schemaError(invalid); }
            }
        }
        if (result == null) throw schemaError(null);
        for (int index = 0; index < result.length(); index++) {
            if ((index & 63) == 0) NetClient.checkCancelled(cancelled);
            JSONObject item = result.optJSONObject(index);
            if (item == null || !item.has("id") || !item.has("title")
                    || (!item.has("download_url") && !item.has("play_url"))) {
                if(rejected==null)throw schemaError(null);
                rejected[0]++;
            }
        }
        NetClient.checkCancelled(cancelled);
        return result;
    }

    private static int arrayEnd(String source, int start, BooleanSupplier cancelled) throws IOException {
        int depth = 0;
        boolean quoted = false, escaped = false;
        for (int position = start; position < source.length(); position++) {
            if ((position & 16383) == 0) NetClient.checkCancelled(cancelled);
            char c = source.charAt(position);
            if (quoted) {
                if (escaped) escaped = false;
                else if (c == '\\') escaped = true;
                else if (c == '"') quoted = false;
            } else if (c == '"') quoted = true;
            else if (c == '[' || c == '{') {
                if (++depth > 16) throw schemaError(null);
            } else if (c == ']' || c == '}') {
                if (--depth == 0) return position + 1;
                if (depth < 0) throw schemaError(null);
            }
        }
        throw schemaError(null);
    }

    static boolean alreadySearched(Song song, JSONObject row) {
        return row!=null && song.id.equals(row.optString("id"))
                && song.url.equals(row.optString("url")) && song.cover.equals(row.optString("cover"))
                && song.driveId.equals(row.optString("driveId"))
                && samePublishedDay(song,row)
                && (song.size<=0 || song.size==row.optLong("size"))
                && (song.sizeEstimate<=0 || song.sizeEstimate==row.optLong("sizeEstimate"))
                && (song.durationMs<=0 || song.durationMs==row.optLong("durationMs"))
                && sameCredit(song,row);
    }

    private static boolean sameCredit(Song song,JSONObject row){
        if(song.title.equals(row.optString("title"))&&song.artist.equals(row.optString("artist")))return true;
        if(!song.title.equals(row.optString("sourceTitle")))return false;
        Song normalized=Song.fromJson(song.toJson());
        CatalogRecordPolicy.normalize(normalized);
        return SongSearch.sameDocumentInputs(normalized,row);
    }

    private static boolean samePublishedDay(Song song,JSONObject row){
        long start=row.optLong("date"),end=row.optLong("dateEnd");
        if(song.date==start&&song.dateEnd==end)return true;
        // The site supplies a calendar date, never an instant. Catalog rows
        // use Israel time, while live name-search rows use the device zone.
        if(start<=0||song.date<=0||!"source-upload".equals(song.dateKind)
                ||!"source-upload".equals(row.optString("dateKind")))return false;
        ZoneId zone=ZoneId.of("Asia/Jerusalem");
        LocalDate day=java.time.Instant.ofEpochMilli(song.date).atZone(ZoneId.systemDefault()).toLocalDate();
        return start==day.atStartOfDay(zone).toInstant().toEpochMilli()
                && end==day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()-1;
    }

    static Song song(JSONObject value) {
        return song(value,ZoneId.systemDefault());
    }
    static Song song(JSONObject value,ZoneId zone) {
        if (value == null) return null;
        String id = text(value, "id"), title = displayText(text(value, "title"));
        if (!ID.matcher(id).matches() || title.isEmpty() || SourceRepository.explicitVideo(title, "")) return null;
        AudioLink link = audioUrl(text(value, "download_url"), title);
        if (link==null) link = audioUrl(text(value, "play_url"), title);
        if (link==null) return null;
        String url=link.url;

        Song song = new Song();
        song.size = Math.max(0, value.optLong("size", value.optLong("sizeBytes", 0)));
        song.durationMs=SourceRepository.sourceDuration(value);
        song.id = "shmil:" + id; song.source = "shmil";
        song.title = title; song.artist = displayText(text(value, "artist"));
        song.sizeEstimate=CatalogAnalysis.publishedSize(text(value,"file_size"));
        if(song.sizeEstimate==0)song.sizeEstimate=CatalogAnalysis.estimate(song.artist);
        if(song.sizeEstimate==0 && song.size<=0 && value.optLong("sizeEstimate",0)>0){
            song.sizeEstimate=value.optLong("sizeEstimate");
            song.calculatedSize=true;
        }
        // Legacy Drive entries put the Hebrew file-size label in the artist column.
        if (song.artist.startsWith("גודל הקובץ:")) song.artist = "";
        if (song.artist.isEmpty()) {
            int separator = title.indexOf(" - ");
            if (separator > 0) song.artist = title.substring(0, separator).trim();
        }
        song.url = url; song.driveId = link.driveId;
        if (!song.driveId.isEmpty()) {
            song.resourceKey = SourceRepository.queryValue(url, "resourcekey");
            song.url = SourceRepository.driveDownloadUrl(song.driveId, song.resourceKey);
        }
        song.mime = SourceRepository.guessMime(url, SourceRepository.guessMime(title,"audio/mpeg"));
        if(CompressedFile.is(song)){song.fileName=title;song.durationMs=0;}
        song.cover = publicUrl(text(value, "image_url"));
        // The site displays created_at || update_date. Those values have no timezone;
        // preserve the advertised calendar day instead of inventing an exact UTC instant.
        String created = text(value, "created_at");
        LocalDate date = uploadDay(created);
        if(date==null)date=uploadDay(text(value,"update_date"));
        if (date != null) {
            song.date = date.atStartOfDay(zone).toInstant().toEpochMilli();
            song.dateEnd = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() - 1;
            song.dateKind = "source-upload";
        }
        // The published size is complete catalog metadata; the transfer still counts its actual bytes.
        return song;
    }

    static String fileIdentity(Song song) {
        return song.driveId.isEmpty() ? CoreRules.canonicalUrl(song.url) : "drive:" + song.driveId;
    }

    private record AudioLink(String url,String driveId) {}

    private static AudioLink audioUrl(String value, String title) {
        String url = publicUrl(value);
        if (url.isEmpty() || SourceRepository.explicitVideo(url, "")) return null;
        // Only an advertised audio file or a Drive file is accepted. YouTube/video pages
        // and malformed extensions never become audio through a guessed download route.
        // The source's legacy Drive titles include their real filename extension:
        // it has MP3, MP4, and even PDF rows in the same array.
        String driveId=SourceRepository.driveFileId(url);
        if (!driveId.isEmpty()) return (SourceRepository.isAudio(title, "") || CompressedFile.is(title,"")) ? new AudioLink(url,driveId) : null;
        try {
            return new URL(url).getHost().equalsIgnoreCase("music.newsupdates.click")
                    && (SourceRepository.isAudio(url, "") || CompressedFile.is(url,"")) ? new AudioLink(url,driveId) : null;
        } catch (Exception invalid) { return null; }
    }

    private static String publicUrl(String value) {
        if (value.isEmpty()) return "";
        try { return NetClient.validatedUrl(new URL(new URL(URL), value).toString()).toString(); }
        catch (Exception invalid) { return ""; }
    }

    private static LocalDate uploadDay(String value) {
        try {
            if (DATE_ONLY.matcher(value).matches()) return LocalDate.parse(value);
            return LocalDateTime.parse(value, TIMESTAMP).toLocalDate();
        } catch (DateTimeParseException invalid) { return null; }
    }

    private static String text(JSONObject value, String key) {
        return value.isNull(key) ? "" : value.optString(key, "").trim();
    }
    private static String displayText(String value) { return DISPLAY_GAPS.matcher(value).replaceAll(" ").trim(); }
    private static IOException schemaError(Exception cause) {
        return new UserMessage.Io(AppText.music_shmil_ioexception, cause);
    }
}
