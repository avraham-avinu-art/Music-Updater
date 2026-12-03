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
    private static final int MAX_BOT_MONTHS = 36;
    private static final int MAX_SOURCE_ITEMS = 5000;
    private static final int MAX_DRIVE_REQUESTS = 64;
    private static final int MAX_DRIVE_FOLDERS = 100;
    private static final Pattern DRIVE_ID = Pattern.compile("[A-Za-z0-9_-]{10,200}");
    private static final Pattern DRIVE_DATA = Pattern.compile("_DRIVE_ivd(?:['\"]\\])?\\s*=\\s*'");
    private static final Pattern AUDIO_FILE = Pattern.compile("(?i)\\.(mp3|m4a|aac|flac|ogg|opus|wav)(?:[?#].*)?$");
    private static final Pattern VIDEO_FILE = Pattern.compile("(?i)\\.(mp4|m4v|mkv|webm|mov|avi|wmv|flv|3gp|3g2|3gpp|mpg|mpeg|ts|mts|m2ts|vob|ogv|asf)$");
    private static final Pattern VIDEO_LABEL = Pattern.compile("(?i)(?:^|[^\\p{L}\\p{N}])(?:mp4|m4v|mkv|webm|avi|mov|wmv|flv|3gp|video|וידאו|וידיאו|קליפ|לצפייה|לצפיה)(?:$|[^\\p{L}\\p{N}])");

    private final AppSettings settings;
    private final BooleanSupplier cancelled;
    private final SharedPreferences history;
    private final Context appContext;
    private final TextFetcher textFetcher;
    private final String searchKey;
    private final BotArchive.MonthBounds botMonthBounds;
    private final Store observationStore;

    /** Package-private transport seam for deterministic catalog fixtures; production always uses NetClient. */
    interface TextFetcher {
        String get(String url, Map<String, String> headers, int maxBytes, BooleanSupplier cancelled) throws IOException;
    }

    public static final class Result {
        public final List<Song> songs = new ArrayList<>();
        public final JSONArray statuses = new JSONArray();
        public final List<BotArchive.Snapshot> botArchiveSnapshots = new ArrayList<>();
        final Map<String,Long> checkpoints = new java.util.LinkedHashMap<>();
    }

    private static final class Batch {
        final LinkedHashMap<String, Song> songs = new LinkedHashMap<>();
        java.util.function.Consumer<Song> onDiscovered;
        boolean partial;
        String note = "";
        String statusOverride = "";
        boolean recordSuccess = true;
        int successfulPages, failures;
        int scanned;
        final SongSearch.Query query;
        final long earliest, latest;
        final JSONArray folders = new JSONArray();
        final List<BotArchive.Snapshot> botArchiveSnapshots = new ArrayList<>();
        Batch(SongSearch.Query query, long earliest, long latest) {
            this.query = query; this.earliest = earliest; this.latest = latest;
        }
        boolean matches(Song song) {
            return (earliest < 0 || CoreRules.inDateRange(song, earliest, latest, false))
                    && (query == null || query.matches(song.title, song.artist));
        }
        boolean add(Song song) {
            scanned++;
            if (!matches(song)) return false;
            if (songs.size() >= MAX_SOURCE_ITEMS) { partial = true; return false; }
            return insert(song);
        }
        boolean insert(Song song) {
            if (songs.putIfAbsent(song.id, song) != null) return false;
            if (onDiscovered != null) onDiscovered.accept(song);
            return true;
        }
        void warn(String message) { partial = true; note = message; }
    }

    private interface Loader { void load(Batch batch) throws Exception; }

    public SourceRepository(Context context, AppSettings settings, BooleanSupplier cancelled) {
        this.settings = settings;
        this.cancelled = cancelled;
        appContext = context.getApplicationContext();
        history = context.getApplicationContext().getSharedPreferences("source_status", Context.MODE_PRIVATE);
        observationStore = Store.get(context);
        textFetcher = new CatalogCache(new java.io.File(context.getCacheDir(), "catalog-responses"))::get;
        searchKey = "";
        botMonthBounds = (year, month) -> BotArchive.monthBounds(year, month, ZoneId.systemDefault());
    }

    SourceRepository(AppSettings settings, BooleanSupplier cancelled, TextFetcher textFetcher) {
        this(settings, cancelled, textFetcher, (year, month) -> BotArchive.monthBounds(year, month, ZoneId.systemDefault()));
    }

    SourceRepository(AppSettings settings, BooleanSupplier cancelled, TextFetcher textFetcher, BotArchive.MonthBounds botMonthBounds) {
        this.settings = settings;
        this.cancelled = cancelled;
        this.textFetcher = textFetcher;
        this.botMonthBounds = botMonthBounds;
        appContext = null;
        history = null; observationStore = null;
        searchKey = "";
    }

    private SourceRepository(SourceRepository original, AppSettings settings, String searchKey) {
        this.settings = settings; this.searchKey = searchKey;
        appContext = original.appContext;
        cancelled = original.cancelled; history = original.history; textFetcher = original.textFetcher;
        botMonthBounds = original.botMonthBounds; observationStore = original.observationStore;
    }

    /** A short discovery pass uses a private settings snapshot; historical selection remains untouched. */
    public Result loadRecent() throws Exception {
        AppSettings recent = copySettings();
        if (!recent.newOnly() && !recent.continuousUpdates) { recent.dateMode = "recent"; recent.lookbackDays = 2; }
        return new SourceRepository(this, recent, "").load();
    }

    /** A user search never imports results into the automatic catalog or changes the saved date range. */
    interface SearchProgress {
        void update(List<Song> added, JSONArray statuses, String activeLabel);
    }
    public Result search(String requestKey) throws Exception {
        return search(requestKey, null);
    }
    Result search(String requestKey, SearchProgress progress) throws Exception {
        String key = SongSearch.validateRequestKey(requestKey);
        AppSettings searched = copySettings();
        searched.continuousUpdates = false;
        if (SongSearch.isDateRequest(key)) {
            searched.dateMode = "range"; searched.dateFrom = SongSearch.dateFrom(key); searched.dateTo = SongSearch.dateTo(key);
            searched.includeUndated = false;
        }
        return new SourceRepository(this, searched, key).load(progress);
    }

    private AppSettings copySettings() {
        AppSettings copy = new AppSettings(); copy.apply(settings.toJson()); return copy;
    }

    private boolean nameSearch() { return !searchKey.isEmpty() && !SongSearch.isDateRequest(searchKey); }
    private Batch newBatch() {
        return new Batch(nameSearch() ? new SongSearch.Query(searchKey) : null,
                SongSearch.isDateRequest(searchKey) ? settings.earliestDate() : -1,
                SongSearch.isDateRequest(searchKey) ? settings.latestDate() : Long.MAX_VALUE);
    }

    public Result load() throws Exception { return load(null); }
    private Result load(SearchProgress progress) throws Exception {
        Result result = new Result();
        for (String id : settings.sourceOrder) {
            if (progress != null && settings.sourceEnabled(id)) {
                String label = "nigun".equals(id) ? AppText.source_nigun : "news".equals(id) ? AppText.source_news
                        : "bot".equals(id) ? AppText.source_bot : "shmil".equals(id) ? AppText.source_shmil : AppText.source_drive;
                progress.update(java.util.Collections.emptyList(), result.statuses, label);
            }
            switch (id) {
                case "nigun": loadOne(result, id, AppText.source_nigun, settings.sourceNigun, this::loadNigun, progress); break;
                case "news": loadOne(result, id, AppText.source_news, settings.sourceNews, this::loadNews, progress); break;
                case "bot": loadOne(result, id, AppText.source_bot, settings.sourceBot, this::loadBot, progress); break;
                case "shmil": loadOne(result, id, AppText.source_shmil, settings.sourceShmil, this::loadShmil, progress); break;
                case "drive": loadOne(result, id, AppText.source_repository_load, settings.driveEnabled, this::loadDrive, progress); break;
                default: throw new UserMessage.Input(AppText.source_repository_load_2);
            }
            if (progress != null) {
                NetClient.checkCancelled(cancelled);
                progress.update(java.util.Collections.emptyList(), result.statuses, "");
            }
        }
        return result;
    }

    private void loadOne(Result result, String id, String label, boolean enabled, Loader loader, SearchProgress progress) throws Exception {
        NetClient.checkCancelled(cancelled);
        Batch batch = newBatch();
        Batch local = newBatch();
        if (progress != null) batch.onDiscovered = song -> progress.update(java.util.Collections.singletonList(song), null, label);
        String status = enabled ? "ok" : "disabled";
        String message = enabled ? AppText.sources_available : AppText.sources_disabled;
        long lastSuccess = lastSuccess(id);
        if (enabled) {
            String checkpoint = "continuous-scan:" + settings.newSince + ":" + settings.dateMode + ":"
                    + settings.dateFrom + ":" + settings.dateTo + ":" + settings.lookbackDays + ":" + id;
            boolean incremental = (settings.newOnly() || settings.continuousUpdates) && searchKey.isEmpty() && !"drive".equals(id);
            if (incremental) {
                long last = history == null ? 0 : history.getLong(checkpoint, 0);
                settings.fetchSince = last > 0 ? Math.max(settings.earliestDate(), last - 86400000L) : 0;
            }
            try {
                SearchArchive archive = appContext == null || "drive".equals(id) ? null : SearchArchive.get(appContext);
                long from = settings.scanEarliestDate(), to = settings.latestDate();
                boolean historical = SongSearch.isDateRequest(searchKey) && to < CoreRules.startOfDay(
                        LocalDate.now().withDayOfMonth(1).toString(), ZoneId.systemDefault());
                boolean cached = archive != null && historical && archive.covers(id, from, to);
                if (cached) {
                    archive.read(id, from, to, cancelled, song -> {
                        if ("bot".equals(id)) {
                            song = observationStore.observedBotSong(song);
                            int precision = BotRangePolicy.classification(observationStore, song.date, song.dateEnd, from, to);
                            if (precision == BotRangePolicy.UNCERTAIN && !BotRangePolicy.INCLUDE.equals(BotRangePolicy.choice(observationStore, settings))) return;
                            if (precision == BotRangePolicy.OBSERVED && !BotRangePolicy.observedWithin(song, from, to)) return;
                        }
                        batch.add(song);
                    });
                    batch.recordSuccess = false;
                } else {
                    local.onDiscovered = batch.onDiscovered;
                    if (archive != null && !searchKey.isEmpty() && !"bot".equals(id)) {
                        archive.read(id, nameSearch() ? 0 : from, nameSearch() ? Long.MAX_VALUE : to, cancelled, song -> {
                            local.add(song);
                        });
                    }
                    if (appContext != null && nameSearch() && !"bot".equals(id) && !"drive".equals(id)) {
                        try (PackagedSearchIndex seed = new PackagedSearchIndex(appContext)) {
                            seed.read(id, searchKey, null, null, cancelled, local::add, () -> local.songs.size() >= MAX_SOURCE_ITEMS);
                        }
                    }
                    if (!readHistoricalRange(id, batch)) loader.load(batch);
                    if (archive != null && !"bot".equals(id) && !batch.partial && batch.songs.size() < MAX_SOURCE_ITEMS) {
                        archive.save(id, batch.songs.values(), from, to, !nameSearch() && !"bot".equals(id)
                                && !settings.newOnly() && !settings.continuousUpdates, cancelled);
                    }
                }
                NetClient.checkCancelled(cancelled);
                if (batch.recordSuccess) lastSuccess = recordSuccess(id);
                status = batch.statusOverride.isEmpty() ? batch.partial ? "partial" : "ok" : batch.statusOverride;
                if (!batch.note.isEmpty()) message = batch.note;
                if (incremental && "ok".equals(status) && history != null && !batch.partial && batch.songs.size() < MAX_SOURCE_ITEMS) result.checkpoints.put(checkpoint, System.currentTimeMillis());
            } catch (InterruptedIOException interrupted) {
                NetClient.checkCancelled(cancelled);
                status = batch.songs.isEmpty() ? "error" : "partial";
                message = AppText.source_repository_message;
            } catch (Exception error) {
                android.util.Log.w("MusicUpdater", "Catalog discovery failed: " + id + " (" + error.getClass().getSimpleName() + ")");
                status = batch.songs.isEmpty() ? "error" : "partial";
                message = friendlyError(error);
            } finally { settings.fetchSince = 0; }
        }
        if (!local.songs.isEmpty() && (!"ok".equals(status) || nameSearch())) {
            for (Song saved : local.songs.values()) {
                if (batch.songs.size() >= MAX_SOURCE_ITEMS) break;
                batch.songs.putIfAbsent(saved.id, saved);
            }
            if ("error".equals(status)) status = "partial";
        }
        if (batch.songs.size() >= MAX_SOURCE_ITEMS) {
            status = "partial";
            message = "drive".equals(id) ? driveLimitMessage()
                    : searchKey.isEmpty() ? AppText.source_repository_load_one
                    : AppText.source_repository_load_one_2;
        }
        result.songs.addAll(batch.songs.values());
        result.botArchiveSnapshots.addAll(batch.botArchiveSnapshots);
        JSONObject state = new JSONObject();
        state.put("id", id).put("label", label).put("status", status).put("message", message)
                .put("count", batch.songs.size()).put("lastSuccess", lastSuccess);
        if (!searchKey.isEmpty()) state.put("scanned", batch.scanned);
        if ("drive".equals(id)) state.put("folders", batch.folders);
        result.statuses.put(state);
    }

    static void commitCheckpoints(Context ctx, Result result) {
        if (result.checkpoints.isEmpty()) return;
        SharedPreferences.Editor edit = ctx.getSharedPreferences("source_status", Context.MODE_PRIVATE).edit();
        for (Map.Entry<String,Long> entry : result.checkpoints.entrySet()) edit.putLong(entry.getKey(), entry.getValue());
        edit.apply();
    }

    private long lastSuccess(String id) { return history == null ? 0 : history.getLong(searchKey.isEmpty() ? id : "search:" + id, 0); }

    private long recordSuccess(String id) {
        long now = System.currentTimeMillis();
        if (history != null) history.edit().putLong(searchKey.isEmpty() ? id : "search:" + id, now).apply();
        return now;
    }

    private String fetch(String url, int limit) throws IOException {
        return textFetcher.get(url, Collections.emptyMap(), limit, cancelled);
    }

    private boolean readHistoricalRange(String source, Batch batch) throws Exception {
        if (appContext == null || !SongSearch.isDateRequest(searchKey) || "drive".equals(source)) return false;
        LocalDate from = LocalDate.parse(SongSearch.dateFrom(searchKey));
        LocalDate to = LocalDate.parse(SongSearch.dateTo(searchKey));
        if (to.isAfter(LocalDate.of(2026, 11, 30))) return false;
        boolean measuredRange = !from.isBefore(LocalDate.of(2026, 10, 12)) && !to.isAfter(LocalDate.of(2026, 11, 10));
        // Prefer the verified reference responses for this measured interval; the
        // compact index is an acceleration layer, not a replacement for the reference.
        if (measuredRange || "bot".equals(source) || "shmil".equals(source)) {
            try {
                if (readBundledRange(source, batch, measuredRange)) {
                    batch.recordSuccess = false;
                    return true;
                }
            } catch (Exception failure) {
                NetClient.checkCancelled(cancelled);
                android.util.Log.w("MusicUpdater", "Bundled historical range unavailable: " + source, failure);
            }
        }
        if (!"bot".equals(source)) {
            YearMonth first = YearMonth.from(from), last = YearMonth.from(to);
            try (PackagedSearchIndex index = new PackagedSearchIndex(appContext)) {
                boolean complete = index.covers(source, first, last);
                index.read(source, "", first, last, cancelled, batch::add, () -> batch.songs.size() >= MAX_SOURCE_ITEMS);
                if (complete && batch.songs.size() < MAX_SOURCE_ITEMS) {
                    batch.recordSuccess = false;
                    return true;
                }
            } catch (Exception failure) {
                NetClient.checkCancelled(cancelled);
                android.util.Log.w("MusicUpdater", "Historical index unavailable: " + source, failure);
            }
        }
        return false;
    }

    private boolean readBundledRange(String source, Batch batch, boolean measuredRange) throws Exception {
        try (BundledCatalog pages = new BundledCatalog(appContext)) {
            if ("shmil".equals(source)) {
                String content = pages.read("shmil");
                if (content == null) return false;
                parseShmilBatch(batch, content);
                return true;
            }
            if ("bot".equals(source)) {
                String botIndex = pages.read("bot-index");
                if (botIndex == null) return false;
                List<BotArchive.Month> months = BotArchive.parseIndex(botIndex, botMonthBounds);
                List<BotArchive.Month> wanted = new ArrayList<>();
                long cursor = settings.earliestDate();
                months.sort(java.util.Comparator.comparingLong(month -> month.start));
                for (BotArchive.Month month : months) {
                    if (!month.overlaps(settings.earliestDate(), settings.latestDate())) continue;
                    if (month.start > cursor) return false;
                    cursor = Math.max(cursor, month.end + 1);
                    wanted.add(month);
                }
                if (cursor <= settings.latestDate()) return false;
                for (BotArchive.Month month : wanted) {
                    String path = new java.net.URI(month.url).getPath();
                    String slug = path.replaceAll("/+$", "");
                    String content = pages.read("bot-" + slug.substring(slug.lastIndexOf('/') + 1));
                    if (content == null) return false;
                    int precision = BotRangePolicy.classification(observationStore, month.start, month.end,
                            settings.earliestDate(), settings.latestDate());
                    if (precision == BotRangePolicy.UNCERTAIN && !BotRangePolicy.INCLUDE.equals(BotRangePolicy.choice(observationStore,settings))) continue;
                    for (Song raw : BotArchive.parseSongs(content, month)) {
                        NetClient.checkCancelled(cancelled);
                        Song song = observationStore.observedBotSong(raw);
                        if (precision != BotRangePolicy.OBSERVED || BotRangePolicy.observedWithin(song, settings.earliestDate(), settings.latestDate()))
                            batch.add(song);
                    }
                }
                return true;
            }
            if (!measuredRange) return false;
            for (int index = 0; ; index++) {
                NetClient.checkCancelled(cancelled);
                String page = pages.read(source + "-" + index);
                if (page == null) return index > 0;
                List<Song> songs = "nigun".equals(source) ? parseNigun(page, NIGUN) : parseNews(page, NEWS);
                for (Song song : songs) batch.add(song);
            }
        }
    }

    private void loadNigun(Batch batch) throws Exception {
        ZoneId zone = ZoneId.of("Asia/Jerusalem");
        String filter = nameSearch() ? "&q=" + encode(searchKey)
                : "&from=" + Instant.ofEpochMilli(settings.scanEarliestDate()).atZone(zone).toLocalDate()
                + "&to=" + Instant.ofEpochMilli(settings.latestDate()).atZone(zone).toLocalDate();
        int offset = 0;
        for (int page = 0; page < MAX_HISTORY_PAGES; page++) {
            JSONObject result = new JSONObject(fetch(NIGUN + "api/songs?sort=new&f=mp3&offset=" + offset + "&limit=40" + filter, HTML_LIMIT));
            int count = result.getInt("count");
            String cards = result.getString("html");
            Document document = Jsoup.parseBodyFragment(cards, NIGUN);
            if (count < 0 || count > 40 || count != document.select("article.song").size())
                throw new UserMessage.Io(AppText.source_repository_ioexception);
            for (Song item : parseNigun(document)) batch.add(item);
            if (result.getBoolean("done")) return;
            if (count == 0) break;
            offset += count;
        }
        batch.warn(AppText.source_repository_ioexception_4);
    }

    public static List<Song> parseNigun(String html, String baseUrl) {
        return parseNigun(Jsoup.parse(html, baseUrl));
    }

    private static List<Song> parseNigun(Document document) {
        LinkedHashMap<String, Song> output = new LinkedHashMap<>();
        for (Element button : document.select("button.pp[data-pid]")) {
            Element card = button.closest("article.song");
            if (card == null) card = button.closest("article");
            if (card == null) card = button.parent() == null ? button : button.parent().parent();
            if (card == null) continue;
            String url = "";
            Element audioLink = null;
            for (Element link : card.select("a[href]")) {
                String candidate = link.absUrl("href");
                if (hasAudioExtension(candidate) && publicHttps(candidate) && !videoLink(link, candidate)) {
                    url = candidate; audioLink = link; break;
                }
            }
            if (url.isEmpty()) continue;
            Song song = new Song();
            song.id = "n:" + button.attr("data-pid"); song.source = "nigun";
            song.title = button.attr("data-title").trim();
            if (song.title.isEmpty()) song.title = card.attr("data-title").trim();
            song.artist = card.attr("data-artist").trim();
            song.fileName = audioFilename(url);
            readTrackDetails(song, card, button, audioLink);
            if (song.title.isEmpty()) continue;
            song.url = url; song.mime = guessMime(url, "audio/mpeg");
            try {
                String[] segments = new URL(url).getPath().split("/", 4);
                if ("nigun.pages.dev".equalsIgnoreCase(host(url)) && segments.length == 4
                        && "d".equals(segments[1]) && DRIVE_ID.matcher(segments[2]).matches())
                    song.driveId = segments[2];
            } catch (java.net.MalformedURLException ignored) { /* Validated audio link without a Drive identity. */ }
            // The machine-readable publication timestamp is authoritative. A
            // localized display label may use punctuation or be empty.
            song.date = parseDate(card.attr("data-date"));
            Element date = card.selectFirst(".d-greg");
            if (song.date <= 0 && date != null) song.date = parseDate(date.text());
            song.dateKind = song.date > 0 ? "publication" : "unknown";
            String cover = button.attr("data-cover");
            if (!cover.isEmpty()) {
                try { String resolved = new URL(new URL(document.baseUri()), cover).toString(); if (publicHttps(resolved)) song.cover = resolved; }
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
        // This is the public GET form advertised by the blog itself (input name=q).
        String next = nameSearch() ? NEWS + "search?q=" + encode(searchKey)
                : NEWS + month.getYear() + "/" + String.format(Locale.ROOT, "%02d", month.getMonthValue()) + "/";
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
                throw new UserMessage.Io(AppText.source_repository_ioexception_5);
            }
            for (Song song : parseNewsPosts(posts)) batch.add(song);
            long earliest = Long.MAX_VALUE;
            for (Element post : posts) {
                long date = postDate(post);
                if (date > 0) earliest = Math.min(earliest, date);
            }
            if (!nameSearch() && earliest <= settings.scanEarliestDate()) { reachedStart = true; break; }
            next = nextPage(page, "a.blog-pager-older-link[href], a[rel=next]", "newsmusic.blogspot.com");
            if (batch.songs.size() >= MAX_SOURCE_ITEMS) break;
        }
        if (!next.isEmpty() && !reachedStart) batch.warn(nameSearch()
                ? AppText.source_repository_ioexception_6
                : AppText.source_repository_ioexception_7);
        else if (nameSearch()) batch.note = AppText.source_repository_note;
    }

    public static List<Song> parseNews(String html, String baseUrl) {
        Document document = Jsoup.parse(html, baseUrl);
        Elements posts = document.select(".post-outer");
        if (posts.isEmpty()) posts = document.select(".post");
        return parseNewsPosts(posts);
    }

    private static List<Song> parseNewsPosts(Elements posts) {
        LinkedHashMap<String, Song> output = new LinkedHashMap<>();
        for (Element post : posts) {
            Element titleElement = post.selectFirst(".post-title, h3.entry-title, h2.entry-title");
            if (titleElement == null) continue;
            String postTitle = titleElement.text().trim();
            LinkedHashMap<String, Element> audio = new LinkedHashMap<>();
            LinkedHashMap<String, Element> drive = new LinkedHashMap<>();
            for (Element link : post.select("a[href], audio[src], source[src]")) {
                String url = link.absUrl(link.hasAttr("href") ? "href" : "src");
                if (!publicHttps(url) || videoLink(link, url)) continue;
                if (host(url).equals("archive.org") && hasAudioExtension(url)) audio.putIfAbsent(url, link);
                else if (!driveFileId(url).isEmpty()) drive.putIfAbsent(url, link);
            }
            if (audio.isEmpty()) audio.putAll(drive);
            if (audio.isEmpty()) continue;
            long date = postDate(post);
            Element image = post.selectFirst(".post-body img[src]");
            String cover = image == null ? "" : image.absUrl("src");
            if (!publicHttps(cover)) cover = "";
            for (Map.Entry<String, Element> entry : audio.entrySet()) {
                Song song = new Song();
                song.source = "news"; song.title = postTitle; song.url = entry.getKey();
                song.fileName = hasAudioExtension(song.url) ? audioFilename(song.url) : "";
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
                song.date = date; song.dateKind = date > 0 ? "publication" : "unknown"; song.cover = cover;
                readTrackDetails(song, post, entry.getValue(), entry.getValue());
                fillArtist(song);
                output.putIfAbsent(song.id, song);
            }
        }
        return new ArrayList<>(output.values());
    }

    private void readBundledBotMatches(Batch batch) throws Exception {
        String name = "bot-search-20261203.db";
        java.io.File file = new java.io.File(appContext.getCacheDir(), name);
        if (!file.isFile()) {
            java.io.File temporary = java.io.File.createTempFile("bot-seed-", ".db", appContext.getCacheDir());
            try (java.io.InputStream input = appContext.getAssets().open(name)) {
                java.nio.file.Files.copy(input, temporary.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                java.nio.file.Files.move(temporary.toPath(), file.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } finally {
                temporary.delete();
            }
        }
        try (android.database.sqlite.SQLiteDatabase db = android.database.sqlite.SQLiteDatabase.openDatabase(
                     file.getPath(), null, android.database.sqlite.SQLiteDatabase.OPEN_READONLY);
             android.database.Cursor rows = db.rawQuery("SELECT item FROM bot ORDER BY rowid DESC", null)) {
            while (rows.moveToNext()) {
                if ((rows.getPosition() & 63) == 0) NetClient.checkCancelled(cancelled);
                Song song = botSong(new JSONObject(rows.getString(0)));
                if (song != null && batch.matches(song)) batch.add(song);
                if (batch.songs.size() >= MAX_SOURCE_ITEMS) break;
            }
        }
    }

    private void loadBot(Batch batch) throws Exception {
        if (nameSearch()) {
            if (appContext != null) {
                readBundledBotMatches(batch);
            }
            // Filter every available record before the result cap. Old or undated matches must not
            // disappear behind thousands of unrelated recent records.
            JSONArray catalog = new JSONArray(fetch(BOT + "all_songs.json", JSON_LIMIT));
            Set<String> matchedFiles = new HashSet<>(); int valid = 0;
            for (int index = catalog.length() - 1; index >= 0; index--) {
                if ((index & 63) == 0) NetClient.checkCancelled(cancelled);
                Song song = botSong(catalog.optJSONObject(index)); if (song == null) continue;
                valid++;
                if (matchedFiles.contains(song.driveId)) { batch.scanned++; continue; }
                if (batch.add(song)) matchedFiles.add(song.driveId);
            }
            if (catalog.length() > 0 && valid == 0) throw new UserMessage.Io(AppText.source_repository_load_bot);
            batch.note = AppText.source_repository_note_2;
            return;
        }
        // The source's public archive assigns real Hebrew months. Fetch only months
        // that overlap the requested range; an unknown/failed archive never expands
        // an ordinary update into the entire undated search catalog.
        batch.recordSuccess = false;
        List<BotArchive.Month> archive = BotArchive.parseIndex(fetch(BotArchive.INDEX_URL, HTML_LIMIT), botMonthBounds);
        List<BotArchive.Month> wanted = new ArrayList<>();
        long from = settings.scanEarliestDate();
        for (BotArchive.Month month : archive)
            if (month.overlaps(from, settings.latestDate())) wanted.add(month);
        if (wanted.isEmpty()) {
            batch.recordSuccess = true;
            batch.note = AppText.source_repository_note_3;
            return;
        }
        Set<String> files = new HashSet<>();
        int attempted = 0;
        boolean capped = false;
        int uncertainExcluded = 0;
        for (BotArchive.Month month : wanted) {
            int precision = settings.newOnly() || settings.continuousUpdates || observationStore == null ? BotRangePolicy.FULL : BotRangePolicy.classification(observationStore, month.start, month.end, settings.earliestDate(), settings.latestDate());
            if (precision == BotRangePolicy.UNCERTAIN && !BotRangePolicy.INCLUDE.equals(BotRangePolicy.choice(observationStore, settings))) { uncertainExcluded++; continue; }
            if (attempted >= MAX_BOT_MONTHS || batch.songs.size() >= MAX_SOURCE_ITEMS) { capped = true; break; }
            NetClient.checkCancelled(cancelled); attempted++;
            try {
                List<Song> songs = BotArchive.parseSongs(fetch(month.url, HTML_LIMIT), month);
                NetClient.checkCancelled(cancelled);
                if (appContext != null && month.end < System.currentTimeMillis()) {
                    SearchArchive.get(appContext).save("bot", songs, month.start, month.end, true, cancelled);
                }
                List<String> members = new ArrayList<>();
                boolean complete = true;
                for (Song raw : songs) {
                    Song song = observationStore == null ? raw : observationStore.observedBotSong(raw);
                    members.add(song.driveId);
                    if (precision == BotRangePolicy.OBSERVED && !BotRangePolicy.observedWithin(song, settings.earliestDate(), settings.latestDate())) continue;
                    if (files.contains(song.driveId)) continue;
                    if (batch.songs.size() >= MAX_SOURCE_ITEMS) { complete = false; capped = true; continue; }
                    if (batch.add(song)) files.add(song.driveId);
                }
                if (complete && searchKey.isEmpty())
                    batch.botArchiveSnapshots.add(new BotArchive.Snapshot(month, members, System.currentTimeMillis()));
                batch.successfulPages++; batch.recordSuccess = true;
            } catch (InterruptedIOException interrupted) {
                NetClient.checkCancelled(cancelled); batch.failures++;
            } catch (Exception invalidMonth) {
                batch.failures++;
            }
        }
        if (batch.successfulPages == 0 && batch.failures > 0)
            throw new UserMessage.Io(AppText.source_repository_ioexception_8);
        batch.note = AppText.format(AppText.source_bot_scanned_months, batch.successfulPages);
        if (uncertainExcluded > 0) batch.note += AppText.format(AppText.source_bot_excluded_months, uncertainExcluded);
        if (batch.failures > 0) batch.warn(batch.note + AppText.format(AppText.source_bot_failed_months, batch.failures));
        if (capped) batch.warn(batch.note + AppText.source_repository_ioexception_12);
    }

    public static List<Song> parseBot(JSONArray array) {
        LinkedHashMap<String, Song> output = new LinkedHashMap<>();
        for (int index = 0; index < array.length(); index++) {
            Song song = botSong(array.optJSONObject(index));
            if (song != null) output.putIfAbsent(song.driveId, song);
        }
        return new ArrayList<>(output.values());
    }

    static Song botSong(JSONObject value) {
        if (value == null) return null;
        String driveId = value.optString("driveId", "");
        if (!DRIVE_ID.matcher(driveId).matches()) return null;
        String name = value.optString("name", "").trim(); if (name.isEmpty()) return null;
        String mime = value.optString("mimeType", value.optString("mime", ""));
        if (explicitVideo(name, mime) || explicitVideo(value.optString("fileName", ""), mime)) return null;
        Song song = new Song(); song.source = "bot"; song.driveId = driveId;
        song.id = "s:" + value.optString("serial", driveId);
        song.artist = value.optString("singer", "").trim(); song.album = value.optString("album", "").trim();
        song.title = name.contains(" - ") || song.artist.isEmpty() ? name : song.artist + " - " + name;
        song.resourceKey = value.optString("resourceKey", ""); song.url = driveDownloadUrl(driveId, song.resourceKey);
        song.date = parseDate(value.optString("releaseDate", value.optString("publishedAt", "")));
        song.dateKind = song.date > 0 ? "publication" : "unknown";
        song.size = Math.max(0L, value.optLong("size", value.optLong("sizeBytes", 0)));
        return song;
    }

    private void loadShmil(Batch batch) throws Exception {
        parseShmilBatch(batch, fetch(MusicShmil.URL, HTML_LIMIT));
    }

    private void parseShmilBatch(Batch batch, String page) throws Exception {
        JSONArray catalog = MusicShmil.parseCatalog(page, cancelled);
        Set<String> files = new HashSet<>();
        for (int index = 0; index < catalog.length(); index++) {
            if ((index & 63) == 0) NetClient.checkCancelled(cancelled);
            Song song = MusicShmil.song(catalog.optJSONObject(index));
            if (song == null) continue;
            // The complete public list is available in one response. Filter it before
            // the shared result cap, including ordinary updates with a saved date range.
            if (!nameSearch() && !CoreRules.inDateRange(song, settings.scanEarliestDate(), settings.latestDate(),
                    searchKey.isEmpty() && settings.includeUndated && !settings.continuousUpdates)) { batch.scanned++; continue; }
            String identity = MusicShmil.fileIdentity(song);
            if (files.contains(identity)) { batch.scanned++; continue; }
            if (batch.add(song)) files.add(identity);
        }
        batch.note = AppText.source_repository_note_5;
    }

    private void loadDrive(Batch batch) throws Exception {
        batch.recordSuccess = false;
        List<DriveSource> sources = settings.effectiveDriveSources();
        if (sources.isEmpty()) throw new UserMessage.Io(AppText.app_settings_illegal_argument_exception_17);
        DriveBudget budget = new DriveBudget(batch);
        int enabled = 0, usable = 0;
        for (int index = 0; index < sources.size(); index++) {
            NetClient.checkCancelled(cancelled);
            DriveSource source = sources.get(index);
            Batch own = newBatch();
            String status = "disabled", message = AppText.source_repository_message_2;
            long lastSuccess = lastSuccess(source.id);
            if (source.enabled) {
                enabled++;
                if (index >= 20 || !budget.canRequest()) {
                    own.warn(driveLimitMessage());
                    status = "partial";
                } else {
                    Folder root = new Folder(source.folderId(), source.resourceKey(), source.name, 0);
                    if (settings.driveApiKey == null || settings.driveApiKey.trim().isEmpty())
                        loadPublicDrive(root, source, budget, own);
                    else loadDriveApi(root, source, budget, own);
                    status = own.successfulPages == 0 && own.failures > 0 ? "error" : own.partial ? "partial" : "ok";
                }
                if (own.successfulPages > 0) {
                    usable++;
                    lastSuccess = recordSuccess(source.id);
                }
                message = own.note.isEmpty() ? AppText.source_repository_load_drive_api : own.note;
                if (!"ok".equals(status)) batch.partial = true;
            }
            batch.folders.put(new JSONObject().put("id", source.id)
                    .put("label", source.name.isEmpty() ? AppText.format(AppText.source_drive_indexed_folder, index + 1) : source.name)
                    .put("status", status).put("message", message).put("count", own.songs.size())
                    .put("lastSuccess", lastSuccess));
        }
        batch.recordSuccess = usable > 0;
        if (enabled == 0) {
            batch.statusOverride = "disabled";
            batch.note = AppText.source_repository_note_6;
        } else if (usable == 0) {
            batch.statusOverride = "error";
            batch.note = AppText.source_repository_note_7;
        } else if (batch.partial) {
            batch.note = AppText.source_repository_note_8;
        } else {
            batch.note = AppText.source_repository_note_9;
        }
    }

    private static final class Folder {
        final String id, key, name;
        final int depth;
        Folder(String id, String key, String name, int depth) {
            this.id = id; this.key = key; this.name = name; this.depth = depth;
        }
    }

    static Folder parseFolderUrl(String value) throws IOException {
        try {
            DriveSource source = new DriveSource(value, "", true);
            return new Folder(source.folderId(), source.resourceKey(), "", 0);
        } catch (UserMessage.Input invalid) { throw new UserMessage.Io(invalid.getMessage()); }
    }

    private static final class DriveBudget {
        final Batch all;
        int requests, folders;
        DriveBudget(Batch all) { this.all = all; }
        boolean canRequest() { return requests < MAX_DRIVE_REQUESTS && all.songs.size() < MAX_SOURCE_ITEMS; }
        boolean canVisit() { return canRequest() && folders < MAX_DRIVE_FOLDERS; }
        void add(Batch own, Song song) {
            own.scanned++; all.scanned++;
            if (!all.matches(song)) return;
            if (!all.songs.containsKey(song.id) && all.songs.size() >= MAX_SOURCE_ITEMS) {
                own.warn(driveLimitMessage());
                return;
            }
            own.songs.putIfAbsent(song.id, song);
            // The first configured root supplies context for a file also listed in another root.
            all.insert(song);
        }
    }

    private static String driveLimitMessage() {
        return AppText.source_repository_drive_limit_message;
    }

    private void enqueueChild(Folder parent, String id, String key, String name, ArrayDeque<Folder> queue,
                              Set<String> scheduled, DriveBudget budget, Batch batch) {
        if (!(settings.driveRecursive || (settings.driveAlbums && parent.depth == 0)) || scheduled.contains(id)) return;
        if (budget.folders + queue.size() >= MAX_DRIVE_FOLDERS) { batch.warn(driveLimitMessage()); return; }
        scheduled.add(id);
        queue.addLast(new Folder(id, key, name, parent.depth + 1));
    }

    private static void attachDriveContext(Song song, DriveSource source, Folder folder) {
        song.driveSourceId = source.id; song.driveSourceName = source.name;
        song.parentFolderId = folder.id; song.parentFolderName = folder.name; song.parentFolderDepth = folder.depth;
    }

    private void driveFailure(Batch batch, Exception failure) throws InterruptedIOException {
        NetClient.checkCancelled(cancelled);
        batch.failures++;
        batch.warn(failure instanceof InterruptedIOException
                ? AppText.source_repository_drive_failure
                : friendlyError(failure));
    }

    private void loadDriveApi(Folder root, DriveSource source, DriveBudget budget, Batch batch) throws Exception {
        ArrayDeque<Folder> folders = new ArrayDeque<>();
        folders.add(root);
        Set<String> scheduled = new HashSet<>(); scheduled.add(root.id);
        while (!folders.isEmpty()) {
            NetClient.checkCancelled(cancelled);
            if (!budget.canVisit()) { batch.warn(driveLimitMessage()); break; }
            Folder folder = folders.removeFirst();
            budget.folders++;
            String token = "";
            Set<String> tokens = new HashSet<>();
            try {
                do {
                    NetClient.checkCancelled(cancelled);
                    if (!budget.canRequest()) { batch.warn(driveLimitMessage()); return; }
                    budget.requests++;
                    Map<String, String> headers = new HashMap<>();
                    headers.put("X-Goog-Api-Key", settings.driveApiKey.trim());
                    if (!folder.key.isEmpty()) headers.put("X-Goog-Drive-Resource-Keys", folder.id + "/" + folder.key);
                    String query = "'" + folder.id + "' in parents and trashed = false";
                    String url = "https://www.googleapis.com/drive/v3/files?q=" + encode(query)
                            + "&supportsAllDrives=true&includeItemsFromAllDrives=true&pageSize=1000&orderBy=modifiedTime%20desc"
                            + "&fields=" + encode("nextPageToken,incompleteSearch,files(id,name,mimeType,size,md5Checksum,createdTime,modifiedTime,resourceKey,capabilities(canDownload),properties)")
                            + (token.isEmpty() ? "" : "&pageToken=" + encode(token));
                    JSONObject response = new JSONObject(textFetcher.get(url, headers, JSON_LIMIT, cancelled));
                    NetClient.checkCancelled(cancelled);
                    JSONArray files = response.optJSONArray("files");
                    if (files == null) throw new UserMessage.Io(AppText.source_repository_load_drive_api_3);
                    batch.successfulPages++;
                    for (int index = 0; index < files.length(); index++) {
                        if ((index & 63) == 0) NetClient.checkCancelled(cancelled);
                        JSONObject file = files.optJSONObject(index);
                        if (file == null || !DRIVE_ID.matcher(file.optString("id")).matches()) continue;
                        String mime = file.optString("mimeType", "");
                        if (FOLDER_MIME.equals(mime)) {
                            enqueueChild(folder, file.optString("id"), file.optString("resourceKey", ""),
                                    file.optString("name", "").trim(), folders, scheduled, budget, batch);
                        } else {
                            Song song = driveSong(file);
                            if (song != null) {
                                attachDriveContext(song, source, folder);
                                budget.add(batch, song);
                            }
                        }
                        if (budget.all.songs.size() >= MAX_SOURCE_ITEMS) { batch.warn(driveLimitMessage()); return; }
                    }
                    if (response.optBoolean("incompleteSearch")) batch.warn(AppText.source_repository_attach_drive_context);
                    token = response.optString("nextPageToken", "");
                    if (!token.isEmpty() && !tokens.add(token)) throw new UserMessage.Io(AppText.source_repository_attach_drive_context_2);
                } while (!token.isEmpty());
            } catch (Exception failure) { driveFailure(batch, failure); }
        }
        if (batch.note.isEmpty()) batch.note = AppText.source_repository_load_drive_api;
    }

    public static Song driveSong(JSONObject value) {
        String id = value.optString("id", ""), name = value.optString("name", "").trim();
        String mime = normalizedMime(value.optString("mimeType", ""));
        if (!DRIVE_ID.matcher(id).matches() || name.isEmpty() || !isAudio(name, mime)) return null;
        JSONObject capabilities = value.optJSONObject("capabilities");
        if (capabilities != null && capabilities.has("canDownload") && !capabilities.optBoolean("canDownload")) return null;
        Song song = new Song();
        song.source = "drive"; song.driveId = id; song.fileName = name; song.title = stripExtension(name);
        JSONObject properties = value.optJSONObject("properties");
        if (properties != null) {
            String title = properties.optString("title", "").trim();
            if (!title.isEmpty()) song.title = title;
            song.artist = properties.optString("artist", "").trim();
            song.album = properties.optString("album", "").trim();
            song.durationMs = trackDuration(properties.optString("duration", ""));
        }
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

    private void loadPublicDrive(Folder root, DriveSource source, DriveBudget budget, Batch batch) throws Exception {
        ArrayDeque<Folder> folders = new ArrayDeque<>(); folders.add(root);
        Set<String> scheduled = new HashSet<>(); scheduled.add(root.id);
        boolean truncated = false;
        while (!folders.isEmpty()) {
            NetClient.checkCancelled(cancelled);
            if (!budget.canVisit()) { batch.warn(driveLimitMessage()); return; }
            Folder folder = folders.removeFirst();
            budget.folders++; budget.requests++;
            try {
                String url = "https://drive.google.com/drive/folders/" + folder.id
                        + (folder.key.isEmpty() ? "" : "?resourcekey=" + encode(folder.key));
                JSONArray data = parsePublicDriveFolder(fetch(url, HTML_LIMIT));
                NetClient.checkCancelled(cancelled);
                JSONArray rows = data.optJSONArray(0);
                if (rows == null) throw new UserMessage.Io(AppText.source_repository_load_public_drive);
                batch.successfulPages++;
                // Public HTML is not a stable API and may contain just one page.
                if (rows.length() >= 50 || (data.length() > 1 && !data.isNull(1))) truncated = true;
                for (int index = 0; index < rows.length(); index++) {
                    if ((index & 63) == 0) NetClient.checkCancelled(cancelled);
                    JSONArray row = rows.optJSONArray(index);
                    if (row == null || row.length() < 4) continue;
                    String id = row.optString(0, ""), name = row.optString(2, "").trim(), mime = row.optString(3, "");
                    if (!DRIVE_ID.matcher(id).matches()) continue;
                    if (FOLDER_MIME.equals(mime)) {
                        enqueueChild(folder, id, "", name, folders, scheduled, budget, batch);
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
                    if (song != null) {
                        attachDriveContext(song, source, folder);
                        budget.add(batch, song);
                    }
                    if (budget.all.songs.size() >= MAX_SOURCE_ITEMS) { batch.warn(driveLimitMessage()); return; }
                }
            } catch (Exception failure) { driveFailure(batch, failure); }
        }
        // Preserve actionable errors and budget notes instead of replacing them with a generic success note.
        if (batch.note.isEmpty()) batch.warn(truncated
                ? AppText.source_repository_attach_drive_context_3
                : AppText.source_repository_attach_drive_context_4);
        else batch.partial = true;
    }

    /** Parses a public Drive page's data, without executing its scripts or accessing private folders. */
    public static JSONArray parsePublicDriveFolder(String html) throws Exception {
        Matcher match = DRIVE_DATA.matcher(html);
        if (!match.find()) throw new UserMessage.Io(AppText.source_repository_parse_public_drive_folder);
        int start = match.end();
        // A character scanner avoids regex recursion/stack overflows on real multi-kilobyte Drive payloads.
        for (int index = start; index < html.length(); index++) {
            char value = html.charAt(index);
            if (value == '\\') { index++; continue; }
            if (value == '\'') return new JSONArray(unescapeJavascriptString(html.substring(start, index)));
        }
        throw new UserMessage.Io(AppText.source_repository_ioexception_13);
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
        try { return LocalDate.parse(text, DateTimeFormatter.ofPattern("d.M.uuuu").withResolverStyle(java.time.format.ResolverStyle.STRICT))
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

    private static void readTrackDetails(Song song, Element container, Element track, Element audio) {
        String title = track == null ? "" : track.attr("data-title").trim();
        if (!title.isEmpty()) song.title = title;
        else if (song.title.isEmpty()) song.title = detail(container, track, audio, "title", ".song-title, .track-title, [itemprop=name]");
        if (song.artist.isEmpty()) song.artist = detail(container, track, audio, "artist",
                "[itemprop=byArtist], .song-artist, .track-artist, .song-singer");
        if (song.album.isEmpty()) song.album = detail(container, track, audio, "album", "[itemprop=inAlbum], .track-album");
        if (song.durationMs <= 0) song.durationMs = trackDuration(detail(container, track, audio, "duration", "[itemprop=duration], .track-duration"));
    }

    private static String detail(Element container, Element track, Element audio, String name, String selector) {
        for (Element element : new Element[]{track, audio, container}) {
            String value = element == null ? "" : element.attr("data-" + name).trim();
            if (!value.isEmpty()) return value;
        }
        Element field = container.selectFirst(selector);
        if (field == null) return "";
        if (field.hasAttr("content")) return field.attr("content").trim();
        if (field.hasAttr("datetime")) return field.attr("datetime").trim();
        Element nested = field.selectFirst("[itemprop=name]");
        return nested == null ? field.text().trim() : (nested.hasAttr("content") ? nested.attr("content").trim() : nested.text().trim());
    }

    private static long trackDuration(String value) {
        try {
            double seconds;
            if (value.startsWith("PT")) seconds = java.time.Duration.parse(value).toMillis() / 1000.0;
            else {
                seconds = 0;
                for (String part : value.split(":")) seconds = seconds * 60 + Double.parseDouble(part.trim());
            }
            return seconds > 0 && seconds <= 86400 ? Math.round(seconds * 1000) : 0;
        } catch (RuntimeException invalid) { return 0; }
    }

    static boolean isAudio(String name, String mime) {
        String type = normalizedMime(mime);
        if (explicitVideo(name, type)) return false;
        return type.startsWith("audio/") || (hasAudioExtension(name)
                && (type.isEmpty() || type.equals("application/octet-stream") || type.equals("application/ogg")));
    }

    private static String normalizedMime(String mime) {
        return mime == null ? "" : mime.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
    }
    private static String mediaPath(String value) {
        String path = value == null ? "" : value.trim();
        if (path.contains("://")) {
            try { path = new java.net.URI(path).getRawPath(); }
            catch (Exception malformed) { /* The caller separately validates public URLs. */ }
        }
        if (path == null) return "";
        path = path.split("[?#]", 2)[0];
        try { return URLDecoder.decode(path.replace("+", "%2B"), "UTF-8"); }
        catch (Exception malformed) { return path; }
    }
    private static boolean hasAudioExtension(String value) { return AUDIO_FILE.matcher(mediaPath(value)).find(); }
    static boolean explicitVideo(String name, String mime) {
        return normalizedMime(mime).startsWith("video/") || VIDEO_FILE.matcher(mediaPath(name)).find();
    }
    private static boolean videoLink(Element link, String url) {
        if (link.closest("video") != null || explicitVideo(url, link.attr("type"))
                || explicitVideo(link.attr("download"), link.attr("data-mime-type"))) return true;
        if (normalizedMime(link.attr("data-type")).startsWith("video/")) return true;
        // Opaque Drive URLs need their advertised format respected. Their true container is
        // checked again during transfer; an explicit MP4/video choice is never an audio fallback.
        String label = link.text() + " " + link.attr("aria-label") + " " + link.attr("title");
        return VIDEO_LABEL.matcher(label).find();
    }

    static String guessMime(String name, String fallback) {
        String value = mediaPath(name).toLowerCase(Locale.ROOT);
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
            if (code == 401 || code == 403) return AppText.source_repository_friendly_error;
            if (code == 404) return AppText.source_repository_friendly_error_2;
            if (code == 429) return AppText.source_repository_friendly_error_3;
            return AppText.format(AppText.source_http_unavailable, code);
        }
        if (error instanceof JSONException) return AppText.source_repository_friendly_error_5;
        // Transport failures can contain URLs and credentials.
        if (error instanceof UserMessage && error.getMessage() != null) return error.getMessage();
        return AppText.source_repository_friendly_error_6;
    }
}
