package com.musicupdater.app;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Catalog discovery only: each provider fails independently and never invents release dates. */
public final class SourceRepository {
    private static final String NIGUN = "https://nigun.pages.dev/";
    private static final String NEWS = "https://newsmusic.blogspot.com/";
    private static final String BOT = "https://shir-bot.ze-kal.top/assets/data/";
    private static final String FOLDER_MIME = "application/vnd.google-apps.folder";
    private static final int HTML_LIMIT = 6 * 1024 * 1024;
    private static final int JSON_LIMIT = 12 * 1024 * 1024;
    private static final int MAX_HISTORY_PAGES = 16;
    private static final int MAX_SOURCE_ITEMS = 5000;
    private static final int MAX_DRIVE_REQUESTS = 64;
    private static final int MAX_DRIVE_FOLDERS = 100;
    private static final Pattern DRIVE_ID = Pattern.compile("[A-Za-z0-9_-]{10,200}");
    private static final Pattern DRIVE_DATA = Pattern.compile("_DRIVE_ivd(?:['\"]\\])?\\s*=\\s*'");
    private static final Pattern AUDIO_FILE = Pattern.compile("(?i)\\.(mp3|m4a|aac|flac|ogg|opus|wav)(?:[?#].*)?$");

    private final AppSettings settings;
    private final BooleanSupplier cancelled;
    private final SharedPreferences history;

    public static final class Result {
        public final List<Song> songs = new ArrayList<>();
        public final JSONArray statuses = new JSONArray();
    }

    private static final class Batch {
        final LinkedHashMap<String, Song> songs = new LinkedHashMap<>();
        boolean partial;
        String note = "";
        void add(Song song) {
            if (songs.size() >= MAX_SOURCE_ITEMS) { partial = true; return; }
            songs.putIfAbsent(song.id, song);
        }
        void warn(String message) { partial = true; note = message; }
    }

    private interface Loader { void load(Batch batch) throws Exception; }

    public SourceRepository(Context context, AppSettings settings, BooleanSupplier cancelled) {
        this.settings = settings;
        this.cancelled = cancelled;
        history = context.getApplicationContext().getSharedPreferences("source_status", Context.MODE_PRIVATE);
    }

    public Result load() throws Exception {
        Result result = new Result();
        loadOne(result, "nigun", "שיר חדש", settings.sourceNigun, this::loadNigun);
        loadOne(result, "news", "חדשות המוזיקה", settings.sourceNews, this::loadNews);
        loadOne(result, "bot", "שיר בוט", settings.sourceBot, this::loadBot);
        loadOne(result, "drive", "תיקיית Google Drive", settings.driveEnabled, this::loadDrive);
        return result;
    }

    private void loadOne(Result result, String id, String label, boolean enabled, Loader loader) throws Exception {
        NetClient.checkCancelled(cancelled);
        Batch batch = new Batch();
        String status = enabled ? "ok" : "disabled";
        String message = enabled ? "המקור זמין" : "המקור כבוי";
        long lastSuccess = history.getLong(id, 0);
        if (enabled) {
            try {
                loader.load(batch);
                lastSuccess = System.currentTimeMillis();
                history.edit().putLong(id, lastSuccess).apply();
                status = batch.partial ? "partial" : "ok";
                if (!batch.note.isEmpty()) message = batch.note;
            } catch (InterruptedIOException interrupted) {
                NetClient.checkCancelled(cancelled);
                status = batch.songs.isEmpty() ? "error" : "partial";
                message = "המקור לא ענה בזמן. ננסה שוב בעדכון הבא";
            } catch (Exception error) {
                status = batch.songs.isEmpty() ? "error" : "partial";
                message = friendlyError(error);
            }
        }
        if (batch.songs.size() >= MAX_SOURCE_ITEMS) {
            status = "partial";
            message = "הגענו ל־5,000 שירים במקור הזה. אפשר לבחור טווח תאריכים קצר יותר";
        }
        result.songs.addAll(batch.songs.values());
        JSONObject state = new JSONObject();
        state.put("id", id).put("label", label).put("status", status).put("message", message)
                .put("count", batch.songs.size()).put("lastSuccess", lastSuccess);
        result.statuses.put(state);
    }

    private String fetch(String url, int limit) throws IOException {
        return NetClient.getText(url, Collections.emptyMap(), limit, cancelled);
    }

    private void loadNigun(Batch batch) throws Exception {
        String next = NIGUN;
        Set<String> pages = new HashSet<>();
        long earliestSeen = Long.MAX_VALUE;
        while (!next.isEmpty() && pages.size() < MAX_HISTORY_PAGES && pages.add(next)) {
            NetClient.checkCancelled(cancelled);
            Document page = Jsoup.parse(fetch(next, HTML_LIMIT), next);
            List<Song> songs = parseNigun(page.outerHtml(), next);
            if (songs.isEmpty() && page.select("article.song, button.pp").isEmpty()) {
                throw new IOException("רשימת השירים באתר שיר חדש השתנתה, ואי אפשר לקרוא אותה כרגע");
            }
            for (Song song : songs) {
                batch.add(song);
                if (song.date > 0) earliestSeen = Math.min(earliestSeen, song.date);
            }
            // Follow only pagination actually advertised by the source; do not guess private APIs.
            next = nextPage(page, "a[rel=next], a.next[href], .pagination a[aria-label*=Next]", "nigun.pages.dev");
            if (earliestSeen <= settings.earliestDate()) break;
        }
        if (earliestSeen > settings.earliestDate() && settings.earliestDate() < System.currentTimeMillis() - 86_400_000L) {
            batch.warn("האתר מציג רק את השירים האחרונים. ייתכן ששירים ישנים יותר בטווח שבחרת חסרים ברשימה");
        }
        if (!next.isEmpty() && pages.size() >= MAX_HISTORY_PAGES) batch.warn("חלק מהעמודים הישנים לא נסרקו. אפשר לבחור טווח תאריכים קצר יותר");
    }

    public static List<Song> parseNigun(String html, String baseUrl) {
        Document document = Jsoup.parse(html, baseUrl);
        LinkedHashMap<String, Song> output = new LinkedHashMap<>();
        for (Element button : document.select("button.pp[data-pid]")) {
            Element card = button.closest("article.song");
            if (card == null) card = button.closest("article");
            if (card == null) card = button.parent() == null ? button : button.parent().parent();
            if (card == null) continue;
            String url = "";
            for (Element link : card.select("a[href]")) {
                String candidate = link.absUrl("href");
                if (AUDIO_FILE.matcher(candidate).find() && publicHttps(candidate)) { url = candidate; break; }
            }
            if (url.isEmpty()) continue;
            Song song = new Song();
            song.id = "n:" + button.attr("data-pid"); song.source = "nigun";
            song.title = button.attr("data-title").trim();
            if (song.title.isEmpty()) song.title = card.attr("data-title").trim();
            if (song.title.isEmpty()) continue;
            song.artist = card.attr("data-artist").trim();
            song.url = url; song.mime = guessMime(url, "audio/mpeg");
            Element date = card.selectFirst(".d-greg");
            song.date = date == null ? parseDate(card.attr("data-date")) : parseDate(date.text());
            song.dateKind = song.date > 0 ? "publication" : "unknown";
            String cover = button.attr("data-cover");
            if (!cover.isEmpty()) {
                try { String resolved = new URL(new URL(baseUrl), cover).toString(); if (publicHttps(resolved)) song.cover = resolved; }
                catch (Exception ignored) { /* artwork is optional */ }
            }
            fillArtist(song);
            output.putIfAbsent(song.id, song);
        }
        return new ArrayList<>(output.values());
    }

    private void loadNews(Batch batch) throws Exception {
        long latest = Math.min(System.currentTimeMillis(), settings.latestDate());
        if (latest <= 0) latest = System.currentTimeMillis();
        YearMonth month = YearMonth.from(Instant.ofEpochMilli(latest).atZone(ZoneId.of("Asia/Jerusalem")));
        String next = NEWS + month.getYear() + "/" + String.format(Locale.ROOT, "%02d", month.getMonthValue()) + "/";
        Set<String> pages = new HashSet<>();
        boolean reachedStart = false;
        while (!next.isEmpty() && pages.size() < MAX_HISTORY_PAGES && pages.add(next)) {
            NetClient.checkCancelled(cancelled);
            Document page = Jsoup.parse(fetch(next, HTML_LIMIT), next);
            Elements posts = page.select(".post-outer");
            if (posts.isEmpty()) posts = page.select(".post");
            if (posts.isEmpty() && !page.select(".blog-posts, #Blog1").isEmpty()) {
                // A valid empty month: its previous-month link is still useful.
            } else if (posts.isEmpty()) {
                throw new IOException("רשימת השירים באתר חדשות המוזיקה השתנתה, ואי אפשר לקרוא אותה כרגע");
            }
            for (Song song : parseNews(page.outerHtml(), next)) batch.add(song);
            long earliest = Long.MAX_VALUE;
            for (Element post : posts) {
                long date = postDate(post);
                if (date > 0) earliest = Math.min(earliest, date);
            }
            if (earliest <= settings.earliestDate()) { reachedStart = true; break; }
            next = nextPage(page, "a.blog-pager-older-link[href], a[rel=next]", "newsmusic.blogspot.com");
            if (batch.songs.size() >= MAX_SOURCE_ITEMS) break;
        }
        if (!next.isEmpty() && !reachedStart) batch.warn("נסרק רק חלק מהארכיון. אפשר לבחור טווח תאריכים קצר יותר");
    }

    public static List<Song> parseNews(String html, String baseUrl) {
        Document document = Jsoup.parse(html, baseUrl);
        Elements posts = document.select(".post-outer");
        if (posts.isEmpty()) posts = document.select(".post");
        LinkedHashMap<String, Song> output = new LinkedHashMap<>();
        for (Element post : posts) {
            Element titleElement = post.selectFirst(".post-title, h3.entry-title, h2.entry-title");
            if (titleElement == null) continue;
            String postTitle = titleElement.text().trim();
            LinkedHashMap<String, Element> audio = new LinkedHashMap<>();
            LinkedHashMap<String, Element> drive = new LinkedHashMap<>();
            for (Element link : post.select("a[href], audio[src], source[src]")) {
                String url = link.absUrl(link.hasAttr("href") ? "href" : "src");
                if (!publicHttps(url)) continue;
                if (host(url).equals("archive.org") && AUDIO_FILE.matcher(url).find()) audio.putIfAbsent(url, link);
                else if (!driveFileId(url).isEmpty()) drive.putIfAbsent(url, link);
            }
            if (audio.isEmpty()) audio.putAll(drive);
            for (Map.Entry<String, Element> entry : audio.entrySet()) {
                Song song = new Song();
                song.source = "news"; song.title = postTitle; song.url = entry.getKey();
                song.driveId = driveFileId(song.url);
                if (!song.driveId.isEmpty()) {
                    song.resourceKey = queryValue(song.url, "resourcekey");
                    song.url = driveDownloadUrl(song.driveId, song.resourceKey);
                } else if (audio.size() > 1) {
                    String filename = audioFilename(entry.getKey());
                    if (!filename.isEmpty()) song.title = filename;
                }
                song.id = "h:" + shortHash(song.driveId.isEmpty() ? song.url : "drive:" + song.driveId);
                song.mime = guessMime(entry.getKey(), "audio/mpeg");
                song.date = postDate(post); song.dateKind = song.date > 0 ? "publication" : "unknown";
                Element image = post.selectFirst(".post-body img[src]");
                if (image != null && publicHttps(image.absUrl("src"))) song.cover = image.absUrl("src");
                fillArtist(song);
                output.putIfAbsent(song.id, song);
            }
        }
        return new ArrayList<>(output.values());
    }

    private void loadBot(Batch batch) throws Exception {
        JSONArray recent = new JSONArray(fetch(BOT + "new_songs.json", JSON_LIMIT));
        List<Song> fresh = parseBot(recent);
        for (int index = fresh.size() - 1; index >= 0; index--) batch.add(fresh.get(index));
        if (settings.includeUndated && batch.songs.size() < MAX_SOURCE_ITEMS) {
            JSONArray catalog = new JSONArray(fetch(BOT + "all_songs.json", JSON_LIMIT));
            List<Song> all = parseBot(catalog);
            for (int index = all.size() - 1; index >= 0; index--) batch.add(all.get(index));
        }
        if (recent.length() > 0 && fresh.isEmpty()) throw new IOException("הרשימה של שיר בוט השתנתה, ואי אפשר לקרוא אותה כרגע");
        batch.note = settings.includeUndated
                ? "לרוב השירים במקור הזה אין תאריך. הם ייכללו בעדכון כי בחרת להוריד גם שירים בלי תאריך"
                : "שירים בלי תאריך לא יירדו. אפשר לאפשר אותם בהגדרות";
    }

    public static List<Song> parseBot(JSONArray array) {
        LinkedHashMap<String, Song> output = new LinkedHashMap<>();
        for (int index = 0; index < array.length(); index++) {
            JSONObject value = array.optJSONObject(index);
            if (value == null) continue;
            String driveId = value.optString("driveId", "");
            if (!DRIVE_ID.matcher(driveId).matches()) continue;
            String name = value.optString("name", "").trim();
            if (name.isEmpty()) continue;
            Song song = new Song();
            song.source = "bot"; song.driveId = driveId;
            song.id = "s:" + value.optString("serial", driveId);
            song.artist = value.optString("singer", "").trim(); song.album = value.optString("album", "").trim();
            song.title = name.contains(" - ") || song.artist.isEmpty() ? name : song.artist + " - " + name;
            song.resourceKey = value.optString("resourceKey", "");
            song.url = driveDownloadUrl(driveId, song.resourceKey);
            song.date = parseDate(value.optString("releaseDate", value.optString("publishedAt", "")));
            song.dateKind = song.date > 0 ? "publication" : "unknown";
            output.putIfAbsent(driveId, song);
        }
        return new ArrayList<>(output.values());
    }

    private void loadDrive(Batch batch) throws Exception {
        Folder root = parseFolderUrl(settings.driveFolderUrl);
        if (settings.driveApiKey == null || settings.driveApiKey.trim().isEmpty()) loadPublicDrive(root, batch);
        else loadDriveApi(root, batch);
    }

    private static final class Folder {
        final String id, key;
        Folder(String id, String key) { this.id = id; this.key = key; }
    }

    static Folder parseFolderUrl(String value) throws IOException {
        String address = value == null ? "" : value.trim();
        if (DRIVE_ID.matcher(address).matches()) return new Folder(address, "");
        URL url = NetClient.validatedUrl(address);
        if (!"drive.google.com".equalsIgnoreCase(url.getHost())) throw new IOException("צריך להדביק קישור שמתחיל ב־https:// לתיקייה ב־Google Drive");
        Matcher match = Pattern.compile("/folders/([A-Za-z0-9_-]{10,200})(?:/|$)").matcher(url.getPath());
        if (!match.find()) throw new IOException("זה לא קישור לתיקייה ב־Drive. צריך להעתיק את קישור התיקייה");
        String key = queryValue(address, "resourcekey");
        if (!key.isEmpty() && !DRIVE_ID.matcher(key).matches()) throw new IOException("קישור השיתוף של Drive לא תקין. צריך להעתיק אותו שוב");
        return new Folder(match.group(1), key);
    }

    private void loadDriveApi(Folder root, Batch batch) throws Exception {
        ArrayDeque<Folder> folders = new ArrayDeque<>();
        folders.add(root);
        Set<String> visited = new HashSet<>();
        int requests = 0;
        while (!folders.isEmpty() && visited.size() < MAX_DRIVE_FOLDERS && requests < MAX_DRIVE_REQUESTS) {
            Folder folder = folders.removeFirst();
            if (!visited.add(folder.id)) continue;
            String token = "";
            Set<String> tokens = new HashSet<>();
            do {
                NetClient.checkCancelled(cancelled);
                if (++requests > MAX_DRIVE_REQUESTS) { batch.warn("תיקיית Drive גדולה מדי לסריקה אחת. אפשר לבחור תיקייה קטנה יותר"); break; }
                Map<String, String> headers = new HashMap<>();
                headers.put("X-Goog-Api-Key", settings.driveApiKey.trim());
                if (!folder.key.isEmpty()) headers.put("X-Goog-Drive-Resource-Keys", folder.id + "/" + folder.key);
                String query = "'" + folder.id + "' in parents and trashed = false";
                String url = "https://www.googleapis.com/drive/v3/files?q=" + encode(query)
                        + "&supportsAllDrives=true&includeItemsFromAllDrives=true&pageSize=1000&orderBy=createdTime%20desc"
                        + "&fields=" + encode("nextPageToken,incompleteSearch,files(id,name,mimeType,size,md5Checksum,createdTime,modifiedTime,resourceKey,capabilities(canDownload))")
                        + (token.isEmpty() ? "" : "&pageToken=" + encode(token));
                JSONObject response = new JSONObject(NetClient.getText(url, headers, JSON_LIMIT, cancelled));
                JSONArray files = response.optJSONArray("files");
                if (files == null) throw new IOException("אי אפשר לקרוא את הרשימה שהתקבלה מ־Drive");
                for (int index = 0; index < files.length(); index++) {
                    JSONObject file = files.optJSONObject(index);
                    if (file == null || !DRIVE_ID.matcher(file.optString("id")).matches()) continue;
                    String mime = file.optString("mimeType", "");
                    if (FOLDER_MIME.equals(mime)) {
                        if (settings.driveRecursive) folders.addLast(new Folder(file.optString("id"), file.optString("resourceKey", "")));
                    } else {
                        Song song = driveSong(file);
                        if (song != null) batch.add(song);
                    }
                }
                if (response.optBoolean("incompleteSearch")) batch.warn("Drive החזיר רק חלק מהקבצים. ייתכן שחסרים שירים ברשימה");
                token = response.optString("nextPageToken", "");
                if (!token.isEmpty() && !tokens.add(token)) throw new IOException("Drive החזיר שוב את אותו עמוד, ולכן הסריקה לא הושלמה");
                if (batch.songs.size() >= MAX_SOURCE_ITEMS) break;
            } while (!token.isEmpty());
            if (batch.songs.size() >= MAX_SOURCE_ITEMS) break;
        }
        if (!folders.isEmpty()) batch.warn("חלק מתיקיית Drive לא נסרק. אפשר לבחור תיקייה קטנה יותר");
        if (batch.note.isEmpty()) batch.note = "התיקייה נסרקה. התאריכים הם תאריכי העדכון של הקבצים ב־Drive";
    }

    public static Song driveSong(JSONObject value) {
        String id = value.optString("id", ""), name = value.optString("name", "").trim();
        String mime = value.optString("mimeType", "");
        if (!DRIVE_ID.matcher(id).matches() || name.isEmpty() || !isAudio(name, mime)) return null;
        JSONObject capabilities = value.optJSONObject("capabilities");
        if (capabilities != null && capabilities.has("canDownload") && !capabilities.optBoolean("canDownload")) return null;
        Song song = new Song();
        song.source = "drive"; song.driveId = id; song.title = stripExtension(name);
        song.resourceKey = value.optString("resourceKey", "");
        String md5 = value.optString("md5Checksum", "").toLowerCase(Locale.ROOT);
        if (md5.matches("[a-f0-9]{32}")) song.md5 = md5;
        String modified = value.optString("modifiedTime", "");
        song.revision = !song.md5.isEmpty() ? song.md5 : modified.isEmpty() ? "" : shortHash(modified);
        song.id = "g:" + id + (song.revision.isEmpty() ? "" : ":" + song.revision);
        song.mime = guessMime(name, mime.startsWith("audio/") ? mime : "audio/mpeg");
        song.date = parseDate(modified);
        song.dateKind = song.date > 0 ? "drive-modified" : "unknown";
        if (song.date == 0) {
            song.date = parseDate(value.optString("createdTime", ""));
            if (song.date > 0) song.dateKind = "drive-created";
        }
        song.size = Math.max(0, value.optLong("size", 0));
        song.url = driveDownloadUrl(id, song.resourceKey);
        fillArtist(song);
        return song;
    }

    private void loadPublicDrive(Folder root, Batch batch) throws Exception {
        ArrayDeque<Folder> folders = new ArrayDeque<>(); folders.add(root);
        Set<String> visited = new HashSet<>();
        boolean truncated = false;
        while (!folders.isEmpty() && visited.size() < MAX_DRIVE_REQUESTS) {
            NetClient.checkCancelled(cancelled);
            Folder folder = folders.removeFirst();
            if (!visited.add(folder.id)) continue;
            String url = "https://drive.google.com/drive/folders/" + folder.id
                    + (folder.key.isEmpty() ? "" : "?resourcekey=" + encode(folder.key));
            JSONArray data = parsePublicDriveFolder(fetch(url, HTML_LIMIT));
            JSONArray rows = data.optJSONArray(0);
            if (rows == null) throw new IOException("אי אפשר לקרוא את התיקייה. צריך לבדוק שהיא פתוחה לכל מי שיש לו קישור. לתיקייה ציבורית אפשר גם להוסיף מפתח Drive API");
            // Public HTML is not a stable API and may contain just one page.
            if (rows.length() >= 50 || (data.length() > 1 && !data.isNull(1))) truncated = true;
            for (int index = 0; index < rows.length(); index++) {
                JSONArray row = rows.optJSONArray(index);
                if (row == null || row.length() < 4) continue;
                String id = row.optString(0, ""), name = row.optString(2, ""), mime = row.optString(3, "");
                if (!DRIVE_ID.matcher(id).matches()) continue;
                if (FOLDER_MIME.equals(mime)) {
                    if (settings.driveRecursive) folders.addLast(new Folder(id, ""));
                    continue;
                }
                JSONObject file = new JSONObject();
                file.put("id", id).put("name", name).put("mimeType", mime);
                // These are Drive's public created/modified millisecond fields, never release dates.
                long created = plausibleTimestamp(row.optLong(9, 0));
                long modified = plausibleTimestamp(row.optLong(10, 0));
                if (created > 0) file.put("createdTime", Instant.ofEpochMilli(created).toString());
                if (modified > 0) file.put("modifiedTime", Instant.ofEpochMilli(modified).toString());
                file.put("size", Math.max(0, row.optLong(13, 0)));
                Song song = driveSong(file);
                if (song != null) batch.add(song);
            }
            if (batch.songs.size() >= MAX_SOURCE_ITEMS) break;
        }
        if (!folders.isEmpty()) truncated = true;
        batch.warn(truncated
                ? "הרשימה עשויה לכלול רק חלק מהקבצים. לסריקה של תיקייה גדולה אפשר להוסיף מפתח Drive API"
                : "התאריכים הם תאריכי העדכון ב־Drive. הרשימה הציבורית עשויה להיות חלקית; מפתח API מאפשר לעבור גם לעמודים הבאים");
    }

    /** Parses a public Drive page's data, without executing its scripts or accessing private folders. */
    public static JSONArray parsePublicDriveFolder(String html) throws Exception {
        Matcher match = DRIVE_DATA.matcher(html);
        if (!match.find()) throw new IOException("אי אפשר לראות את הקבצים בתיקייה. צריך לבדוק את השיתוף, או להוסיף מפתח Drive API לתיקייה ציבורית");
        int start = match.end();
        // A character scanner avoids regex recursion/stack overflows on real multi-kilobyte Drive payloads.
        for (int index = start; index < html.length(); index++) {
            char value = html.charAt(index);
            if (value == '\\') { index++; continue; }
            if (value == '\'') return new JSONArray(unescapeJavascriptString(html.substring(start, index)));
        }
        throw new IOException("הרשימה מ־Drive נקטעה. אפשר לנסות שוב או להוסיף מפתח API");
    }

    static String unescapeJavascriptString(String value) throws IOException {
        StringBuilder output = new StringBuilder(value.length());
        for (int index = 0; index < value.length(); index++) {
            char current = value.charAt(index);
            if (current != '\\') { output.append(current); continue; }
            if (++index >= value.length()) throw new IOException("Invalid public folder data");
            char escape = value.charAt(index);
            switch (escape) {
                case 'x': case 'u':
                    int length = escape == 'x' ? 2 : 4;
                    if (index + length >= value.length()) throw new IOException("Invalid public folder escape");
                    try { output.append((char) Integer.parseInt(value.substring(index + 1, index + 1 + length), 16)); }
                    catch (NumberFormatException invalid) { throw new IOException("Invalid public folder escape"); }
                    index += length;
                    break;
                case 'n': output.append('\n'); break;
                case 'r': output.append('\r'); break;
                case 't': output.append('\t'); break;
                case 'b': output.append('\b'); break;
                case 'f': output.append('\f'); break;
                case '\\': case '/': case '\'': case '"': output.append(escape); break;
                default: throw new IOException("Unsupported public folder escape");
            }
        }
        return output.toString();
    }

    private static long plausibleTimestamp(long timestamp) {
        return timestamp >= 631_152_000_000L && timestamp <= System.currentTimeMillis() + 86_400_000L ? timestamp : 0;
    }

    public static String driveDownloadUrl(String id, String key) {
        return "https://drive.usercontent.google.com/download?id=" + encode(id) + "&export=download&confirm=t"
                + (key == null || key.isEmpty() ? "" : "&resourcekey=" + encode(key));
    }

    public static String driveFileId(String address) {
        try {
            URL url = new URL(address);
            if (!"drive.google.com".equalsIgnoreCase(url.getHost()) && !"drive.usercontent.google.com".equalsIgnoreCase(url.getHost())) return "";
            Matcher match = Pattern.compile("/file/d/([A-Za-z0-9_-]{10,200})(?:/|$)").matcher(url.getPath());
            if (match.find()) return match.group(1);
            if (url.getPath().equals("/uc") || url.getPath().equals("/open") || url.getPath().equals("/download")) {
                String id = queryValue(address, "id");
                return DRIVE_ID.matcher(id).matches() ? id : "";
            }
        } catch (Exception ignored) { /* not a Drive file URL */ }
        return "";
    }

    private static long postDate(Element post) {
        Element date = post.selectFirst("[itemprop=datePublished], time[datetime], .published[title]");
        if (date == null) return 0;
        return parseDate(date.hasAttr("datetime") ? date.attr("datetime") : date.hasAttr("title") ? date.attr("title") : date.attr("content"));
    }

    public static long parseDate(String value) {
        if (value == null || value.trim().isEmpty()) return 0;
        String text = value.trim();
        try { return Instant.parse(text).toEpochMilli(); } catch (DateTimeParseException ignored) {}
        try { return OffsetDateTime.parse(text).toInstant().toEpochMilli(); } catch (DateTimeParseException ignored) {}
        try { return LocalDateTime.parse(text).atZone(ZoneId.of("Asia/Jerusalem")).toInstant().toEpochMilli(); } catch (DateTimeParseException ignored) {}
        try { return LocalDate.parse(text).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli(); } catch (DateTimeParseException ignored) {}
        try { return LocalDate.parse(text, DateTimeFormatter.ofPattern("d/M/uuuu").withResolverStyle(java.time.format.ResolverStyle.STRICT))
                .atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli(); } catch (DateTimeParseException ignored) {}
        return 0;
    }

    private static String nextPage(Document document, String selector, String allowedHost) {
        for (Element link : document.select(selector)) {
            String url = link.absUrl("href");
            if (publicHttps(url) && host(url).equals(allowedHost)) return url;
        }
        return "";
    }

    private static boolean publicHttps(String address) {
        try { NetClient.validatedUrl(address); return true; } catch (Exception ignored) { return false; }
    }

    private static String host(String address) {
        try { return new URL(address).getHost().toLowerCase(Locale.ROOT); } catch (Exception ignored) { return ""; }
    }

    static String queryValue(String address, String key) {
        try {
            String query = new URL(address).getQuery();
            if (query == null) return "";
            for (String part : query.split("&")) {
                String[] entry = part.split("=", 2);
                if (URLDecoder.decode(entry[0], "UTF-8").equalsIgnoreCase(key)) return entry.length == 2 ? URLDecoder.decode(entry[1], "UTF-8") : "";
            }
        } catch (Exception ignored) { /* malformed input never becomes a credential */ }
        return "";
    }

    private static String audioFilename(String address) {
        try {
            String path = new URL(address).getPath();
            return stripExtension(URLDecoder.decode(path.substring(path.lastIndexOf('/') + 1).replace("+", "%2B"), "UTF-8"));
        } catch (Exception ignored) { return ""; }
    }

    private static String stripExtension(String name) { return name.replaceFirst("(?i)\\.(mp3|m4a|aac|flac|ogg|opus|wav)$", "").trim(); }

    private static void fillArtist(Song song) {
        int separator = song.title.indexOf(" - ");
        if (song.artist.isEmpty() && separator > 0) song.artist = song.title.substring(0, separator).trim();
    }

    private static boolean isAudio(String name, String mime) {
        return mime.startsWith("audio/") || (AUDIO_FILE.matcher(name).find()
                && (mime.isEmpty() || mime.equals("application/octet-stream") || mime.equals("application/ogg")));
    }

    private static String guessMime(String name, String fallback) {
        String value = name.toLowerCase(Locale.ROOT).split("[?#]", 2)[0];
        if (value.endsWith(".mp3")) return "audio/mpeg";
        if (value.endsWith(".m4a")) return "audio/mp4";
        if (value.endsWith(".aac")) return "audio/aac";
        if (value.endsWith(".flac")) return "audio/flac";
        if (value.endsWith(".ogg")) return "audio/ogg";
        if (value.endsWith(".opus")) return "audio/opus";
        if (value.endsWith(".wav")) return "audio/wav";
        return fallback;
    }

    private static String encode(String value) {
        try { return URLEncoder.encode(value, "UTF-8"); } catch (Exception impossible) { throw new IllegalStateException(impossible); }
    }

    private static String shortHash(String value) {
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(24);
            for (int index = 0; index < 12; index++) result.append(String.format(Locale.ROOT, "%02x", bytes[index] & 0xff));
            return result.toString();
        } catch (Exception impossible) { throw new IllegalStateException(impossible); }
    }

    private static String friendlyError(Exception error) {
        if (error instanceof NetClient.HttpFailure) {
            int code = ((NetClient.HttpFailure) error).status;
            if (code == 401 || code == 403) return "המקור חסם את הגישה. צריך לבדוק את השיתוף ואת מפתח ה־API, אם הוגדר";
            if (code == 404) return "המקור או התיקייה לא נמצאו. צריך לבדוק את הקישור";
            if (code == 429) return "המקור מגביל כרגע את הגישה. ננסה שוב בעדכון הבא";
            return "המקור לא זמין כרגע (שגיאה " + code + ")";
        }
        if (error instanceof JSONException) return "אי אפשר לקרוא את הרשימה שהמקור החזיר";
        String message = error.getMessage();
        // Only our Hebrew actionable messages are exposed. Transport errors may contain URLs or credentials.
        if (message != null && message.matches("(?s).*[֐-׿].*") && !message.contains("http")) return message;
        return "אי אפשר לקרוא את המקור כרגע. צריך לבדוק שהאינטרנט עובד ולנסות שוב";
    }
}
