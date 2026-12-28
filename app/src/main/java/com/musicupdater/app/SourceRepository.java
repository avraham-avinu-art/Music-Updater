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
import java.util.Collection;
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
    private static final Pattern BOT_SERIAL = Pattern.compile("[0-9]{1,12}");
    private static final Pattern BOT_REVISION = Pattern.compile("[a-zA-Z0-9_-]{1,100}");
    private static final Pattern BOT_ID = Pattern.compile("s:[0-9]{1,12}");
    private static final Pattern HEX_32 = Pattern.compile("[a-f0-9]{32}");
    private static final Pattern DRIVE_ID = Pattern.compile("[A-Za-z0-9_-]{10,200}");
    private static final Pattern DRIVE_DATA = Pattern.compile("_DRIVE_ivd(?:['\"]\\])?\\s*=\\s*'");
    private static final Pattern AUDIO_FILE = Pattern.compile("(?i)\\.(mp3|m4a|aac|flac|ogg|opus|wav)(?:[?#].*)?$");
    private static final Pattern VIDEO_FILE = Pattern.compile("(?i)\\.(mp4|m4v|mkv|webm|mov|avi|wmv|flv|3gp|3g2|3gpp|mpg|mpeg|ts|mts|m2ts|vob|ogv|asf)$");
    private static final Pattern VIDEO_LABEL = Pattern.compile("(?i)(?:^|[^\\p{L}\\p{N}])(?:mp4|m4v|mkv|webm|avi|mov|wmv|flv|3gp|video|וידאו|וידיאו|קליפ|לצפייה|לצפיה)(?:$|[^\\p{L}\\p{N}])");

    private final AppSettings settings;
    private final BooleanSupplier cancelled;
    private boolean boundNameTransfers;
    // Each request owns its clock. Parsing, queuing and SQLite writes between
    // requests must never consume the next request's network idle allowance.
    static final class TransferProgress implements NetClient.CatalogProgress {
        final BooleanSupplier stop;
        final java.util.function.LongSupplier clock;
        private long deadline;
        TransferProgress(BooleanSupplier stop,java.util.function.LongSupplier clock){
            this.stop=stop;this.clock=clock;
            if(clock!=null)deadline=clock.getAsLong()+25_000_000_000L;
        }
        @Override public boolean getAsBoolean(){
            return stop.getAsBoolean()||(clock!=null&&clock.getAsLong()-deadline>=0);
        }
        @Override public void receivedBytes(){
            if(clock!=null)deadline=clock.getAsLong()+12_000_000_000L;
        }
    }
    private final SharedPreferences history;
    private final Context appContext;
    private final TextFetcher textFetcher;
    private final String searchKey;
    private static final ZoneId PUBLIC_CALENDAR_ZONE = ZoneId.of("Asia/Jerusalem");
    private long activeSearchFrom;
    private long nameDeltaFrom,nameDeltaTo;
    private boolean recentPass;
    private boolean retainSearchSongs=true;
    private java.util.function.Supplier<NetClient.Budget> scanBudgets;
    private LocalCatalogReady liveReady;
    private LocalCatalogReady earlyPageReady;
    private long nextSearchNetworkCheck;
    private String searchNetworkBlock = "";
    // Once blocked, this repository run stays local. An explicit later run
    // may observe a restored connection, but no retry loop runs offline.
    private String terminalNetworkBlock = "";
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
        String networkBlockedReason = "";
        boolean networkAttempted;
        final Set<String> liveIds=new HashSet<>();
    }

    private static final class Batch {
        final LinkedHashMap<String, Song> songs = new LinkedHashMap<>();
        final Set<String> fileIdentities = new HashSet<>();
        Map<String, Song> knownBotDates = Collections.emptyMap();
        Set<String> streamedIds;
        int count(){return streamedIds==null?songs.size():streamedIds.size();}
        java.util.function.Consumer<Song> onDiscovered;
        boolean partial;
        String note = "";
        String statusOverride = "";
        boolean recordSuccess = true;
        boolean canUseShmilIndex;
        boolean canUseBotIndex;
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
                    && (query == null || query.matches(song));
        }
        boolean add(Song song) {
            scanned++;
            if(CatalogRecordPolicy.excluded(song))return false;
            // Prepared offline rows have already been verified on archive read.
            // Avoid re-hashing them or repeating name analysis during a search.
            if(song.duplicateStamp.isEmpty())CatalogRecordPolicy.normalize(song);
            if (!matches(song)) return false;
            return insertPrepared(song,true);
        }
        boolean insert(Song song) { return insert(song,true); }
        boolean insert(Song song, boolean publish) {
            if(CatalogRecordPolicy.excluded(song))return false;
            if(song.duplicateStamp.isEmpty())CatalogRecordPolicy.normalize(song);
            return insertPrepared(song,publish);
        }
        private boolean insertPrepared(Song song,boolean publish){
            if(streamedIds==null&&songs.containsKey(song.id)){
                Song earlier=songs.get(song.id);
                if(song.sameFile(earlier)&&(song.size<=0||earlier.size<=0||song.size==earlier.size)
                        &&(song.observedMd5.isEmpty()||earlier.observedMd5.isEmpty()||song.observedMd5.equalsIgnoreCase(earlier.observedMd5))){
                    song.preferMeasuredDuration(earlier);
                    song.retainDriveDate(earlier);
                    if(song.size<=0)song.size=earlier.size;
                    song.inheritSizeEstimate(earlier);
                    if(song.durationMs<=0)song.durationMs=earlier.durationMs;
                    song.retainEvidence(earlier.fileEvidence);PreparedDuplicates.retain(song,earlier);
                    if((earlier.durationMs<=0&&song.durationMs>0)||(song.durationCheckedAt>earlier.durationCheckedAt&&song.durationMs>0)||(earlier.size<=0&&song.size>0)||(earlier.catalogSize()<=0&&song.catalogSize()>0)||(earlier.calculatedSize&&!song.calculatedSize&&song.sizeEstimate>0)||song.canonicalDateRank()>earlier.canonicalDateRank()){
                        songs.put(song.id,song);
                        if(publish&&onDiscovered!=null)onDiscovered.accept(song);
                    }
                }
                return false;
            }
            if(streamedIds!=null&&streamedIds.contains(song.id)){
                if(publish&&onDiscovered!=null&&(song.durationMs>0||song.catalogSize()>0||song.date>0))onDiscovered.accept(song);
                return false;
            }
            String identity = "bot".equals(song.source) && !song.botKey().isEmpty() ? "bot:" + song.botKey()
                    : "shmil".equals(song.source) ? "shmil:" + MusicShmil.fileIdentity(song) : "";
            if (!identity.isEmpty() && !fileIdentities.add(identity)) return false;
            if(query!=null && song.catalogAnalysis==null&&song.duplicateStamp.isEmpty())CatalogAnalysis.prepare(song);
            if(streamedIds==null)songs.put(song.id, song);else streamedIds.add(song.id);
            if (publish && onDiscovered != null) onDiscovered.accept(song);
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
        scanBudgets=original.scanBudgets;
    }

    /** Each concurrent provider requires an independent quota reservation handle. */
    SourceRepository parallelUpdates(java.util.function.Supplier<NetClient.Budget> budgets) {
        scanBudgets=java.util.Objects.requireNonNull(budgets);return this;
    }

    /** A short discovery pass uses a private settings snapshot; historical selection remains untouched. */
    public Result loadRecent() throws Exception {
        AppSettings recent = copySettings();
        if (!recent.newOnly() && !recent.continuousUpdates) { recent.dateMode = "recent"; recent.lookbackDays = 2; }
        SourceRepository repository=new SourceRepository(this,recent,"");
        repository.recentPass=true;
        return repository.load();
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
        AppSettings searched = searchSettings(key);
        return new SourceRepository(this, searched, key).load(progress);
    }

    /** UI searches stream into SQLite without retaining a second aggregate list. */
    Result searchStreamed(String requestKey,SearchProgress progress) throws Exception {
        String key=SongSearch.validateRequestKey(requestKey);
        AppSettings searched=searchSettings(key);
        SourceRepository repository=new SourceRepository(this,searched,key);
        repository.retainSearchSongs=false;
        try{return repository.load(progress);}
        finally{if(appContext!=null)SearchArchive.get(appContext).resumeIndexing();}
    }

    AppSettings searchSettings(String key) {
        AppSettings searched=copySettings();
        searched.manualNetwork=true;
        searched.continuousUpdates=false;
        if(SongSearch.isDateRequest(key)){
            searched.dateMode="range";
            searched.dateFrom=SongSearch.dateFrom(key);
            searched.dateTo=SongSearch.dateTo(key);
            searched.includeUndated=false;
        }
        return searched;
    }

    AppSettings copySettings() {
        AppSettings copy = new AppSettings();
        copy.apply(settings.toJson());
        // Request origin belongs to this session and is never persisted.
        copy.manualNetwork=settings.manualNetwork;
        return copy;
    }

    private boolean nameSearch() { return !searchKey.isEmpty() && !SongSearch.isDateRequest(searchKey); }
    static final String DATE_LIMIT=AppText.search_device_date_limit;
    private boolean publicDateSearch(String source) {
        return (appContext != null || source.startsWith("site:")) && !"drive".equals(source) && SongSearch.isDateRequest(searchKey);
    }
    private long queryStart(String source,boolean scan) {
        if(nameDeltaFrom>0)return nameDeltaFrom;
        if(publicDateSearch(source)) {
            long from=CoreRules.startOfDay(SongSearch.dateFrom(searchKey),PUBLIC_CALENDAR_ZONE);
            return scan?Math.max(from,activeSearchFrom):from;
        }
        long start=scan?settings.scanEarliestDate():settings.earliestDate();
        if("news".equals(source)||"nigun".equals(source))start=AppSettings.publicationBoundary(start,false);
        return scan?Math.max(start,activeSearchFrom):start;
    }
    private long queryEnd(String source) {
        if(nameDeltaTo>0)return nameDeltaTo;
        if(publicDateSearch(source))return CoreRules.endOfDay(SongSearch.dateTo(searchKey),PUBLIC_CALENDAR_ZONE);
        long end=settings.latestDate();
        return "news".equals(source)||"nigun".equals(source)?AppSettings.publicationBoundary(end,true):end;
    }
    private Batch newBatch(String source) {
        return new Batch(nameSearch() ? new SongSearch.Query(searchKey) : null,
                SongSearch.isDateRequest(searchKey) ? queryStart(source,false) : -1,
                SongSearch.isDateRequest(searchKey) ? queryEnd(source) : Long.MAX_VALUE);
    }

    interface LocalCatalogReady { void publish(List<Song> songs) throws Exception; }
    public Result load() throws Exception { return load(null,null); }
    Result loadForUpdate(LocalCatalogReady localReady) throws Exception { return load(null,localReady); }
    Result loadForUpdate(LocalCatalogReady localReady,LocalCatalogReady liveReady) throws Exception {
        this.liveReady=liveReady;
        try{return load(null,localReady);}finally{this.liveReady=null;}
    }
    private Result load(SearchProgress progress) throws Exception { return load(progress,null); }
    private Result load(SearchProgress progress,LocalCatalogReady localReady) throws Exception {
        String initialBlock=searchNetworkBlockedReason();
        if(!retainSearchSongs && appContext!=null && !searchKey.isEmpty() && progress!=null && !initialBlock.isEmpty())
            return loadOfflineStreamed(progress,initialBlock);
        Result result = new Result();
        Map<String,Batch> local = new HashMap<>();
        boolean updating=searchKey.isEmpty();
        // All enabled public sources are read before initial network requests.
        // A periodic fresh-items poll already has the local backlog in Store.
        if (appContext != null && !recentPass) {
            for (String id : settings.scanOrder()) {
                if (!settings.sourceEnabled(id) || "drive".equals(id)) continue;
                NetClient.checkCancelled(cancelled);
                Batch batch = newBatch(id);
                if (!retainSearchSongs && progress != null && !"bot".equals(id)) batch.streamedIds = new HashSet<>();
                String label = id.startsWith("site:")?settings.siteLabel(id):"nigun".equals(id) ? AppText.source_nigun : "news".equals(id) ? AppText.source_news
                        : "bot".equals(id) ? AppText.source_bot : AppText.source_shmil;
                if (progress != null) batch.onDiscovered = song -> progress.update(Collections.singletonList(song), null, label);
                try { readLocal(id,batch,queryStart(id,false),queryEnd(id),updating); }
                catch (Exception failure) {
                    NetClient.checkCancelled(cancelled);
                    batch.warn(AppText.search_local_archive_unavailable);
                    android.util.Log.w("MusicUpdater","Local catalog unavailable: "+id,failure);
                }
                local.put(id,batch);
            }
            if(localReady!=null) {
                List<Song> ready=new ArrayList<>();
                for(String id:settings.scanOrder())if(local.containsKey(id))ready.addAll(local.get(id).songs.values());
                NetClient.checkCancelled(cancelled);
                localReady.publish(ready);
            }
        }
        boolean interactiveSearch=!searchKey.isEmpty() && !retainSearchSongs && progress!=null && appContext!=null;
        if((updating && progress==null || interactiveSearch) && scanBudgets!=null && initialBlock.isEmpty()) {
            if(progress!=null)progress.update(Collections.emptyList(),result.statuses,"");
            loadParallel(result,local,progress);
        }else for (String id : settings.scanOrder()) {
            if (progress != null && settings.sourceEnabled(id)) {
                String label = id.startsWith("site:")?settings.siteLabel(id):"nigun".equals(id) ? AppText.source_nigun : "news".equals(id) ? AppText.source_news
                        : "bot".equals(id) ? AppText.source_bot : "shmil".equals(id) ? AppText.source_shmil : AppText.source_drive;
                progress.update(java.util.Collections.emptyList(), result.statuses, label);
            }
            loadSource(result,id,progress,local.remove(id));
            if (progress != null) {
                NetClient.checkCancelled(cancelled);
                progress.update(java.util.Collections.emptyList(), result.statuses, "");
            }
        }
        if(appContext!=null){nextSearchNetworkCheck=0;String blocked=searchNetworkBlockedReason();if(!blocked.isEmpty())result.networkBlockedReason=blocked;}
        return result;
    }

    private void loadSource(Result result,String id,SearchProgress progress,Batch localRows) throws Exception {
        PersonalSite custom=settings.site(id);
        if(custom!=null){
            loadOne(result,id,custom.name,custom.enabled,batch->loadPersonalSite(custom,batch),progress,localRows);
            return;
        }
        if(BuildConfig.PERSONAL_EDITION){
            if(!"drive".equals(id))throw new UserMessage.Input(AppText.source_repository_load_2);
            loadOne(result,id,AppText.source_repository_load,settings.driveEnabled,this::loadDrive,progress,localRows);
            return;
        }
        switch (id) {
            case "nigun": loadOne(result, id, AppText.source_nigun, settings.sourceNigun, this::loadNigun, progress, localRows); break;
            case "news": loadOne(result, id, AppText.source_news, settings.sourceNews, this::loadNews, progress, localRows); break;
            case "bot": loadOne(result, id, AppText.source_bot, settings.sourceBot, this::loadBot, progress, localRows); break;
            case "shmil": loadOne(result, id, AppText.source_shmil, settings.sourceShmil, this::loadShmil, progress, localRows); break;
            case "drive": loadOne(result, id, AppText.source_repository_load, settings.driveEnabled, this::loadDrive, progress, localRows); break;
            default: throw new UserMessage.Input(AppText.source_repository_load_2);
        }
    }

    /** A private repository and settings snapshot per source prevent cross-talk
     * between date windows, checkpoints and provider state. Only the caller
     * combines results, in configured priority order. No UI callback runs on
     * a provider thread. With little remaining quota, keep the serial path. */
    private void loadParallel(Result result,Map<String,Batch> local,SearchProgress search) throws Exception {
        List<String> order=new ArrayList<>(settings.scanOrder());
        List<OrderedSourceScan.StreamTask<Result,List<Song>>> work=new ArrayList<>();
        for(String id:order) {
            final Batch rows=local.remove(id);
            final AppSettings snapshot=copySettings();
            snapshot.botChoice=settings.botChoice;
            snapshot.botMonthPolicy.putAll(settings.botMonthPolicy);
            final SourceRepository worker=new SourceRepository(this,snapshot,searchKey);
            worker.recentPass=recentPass;
            worker.retainSearchSongs=retainSearchSongs;
            work.add(emit->{
                worker.earlyPageReady=liveReady==null?null:emit::accept;
                NetClient.setBudget(scanBudgets.get());
                try {
                    Result one=new Result();
                    // Live hits follow the already published local catalog. Only the
                    // caller writes search results, preserving configured source order.
                    List<Song> page=new ArrayList<>(32);
                    SearchProgress stream=search==null?null:(hits,ignored,label)->{
                        page.addAll(hits);
                        if(page.size()<32)return;
                        try{emit.accept(new ArrayList<>(page));page.clear();}
                        catch(Exception stopped){
                            Thread.currentThread().interrupt();
                            throw new java.util.concurrent.CancellationException();
                        }
                    };
                    worker.loadSource(one,id,stream,rows);
                    if(!page.isEmpty())emit.accept(page);
                    NetClient.checkCancelled(cancelled);
                    if(appContext!=null)one.networkBlockedReason=worker.searchNetworkBlockedReason();
                    return one;
                }finally{NetClient.setBudget(null);}
            });
        }
        OrderedSourceScan.runStreaming(work,()->appContext==null || observationStore.remainingGeneralBytes(settings)>4L*TransferReader.BLOCK_BYTES,
                cancelled,NetClient::cancelActive,page->{
                    if(search!=null)search.update(page,null,"");
                    else if(liveReady!=null)liveReady.publish(page);
                },one->{
                    result.songs.addAll(one.songs);
                    for(int i=0;i<one.statuses.length();i++)result.statuses.put(one.statuses.get(i));
                    if(search!=null)search.update(Collections.emptyList(),result.statuses,"");
                    result.botArchiveSnapshots.addAll(one.botArchiveSnapshots);
                    result.checkpoints.putAll(one.checkpoints);
                    result.liveIds.addAll(one.liveIds);
                    result.networkAttempted|=one.networkAttempted;
                    if(result.networkBlockedReason.isEmpty())result.networkBlockedReason=one.networkBlockedReason;
                    if(liveReady!=null&&!one.liveIds.isEmpty()){
                        List<Song> preview=new ArrayList<>();
                        for(Song song:one.songs)if(one.liveIds.contains(song.id)
                                &&!"bot".equals(song.source)&&!"drive".equals(song.source))preview.add(song);
                        // Bot month snapshots and Drive-version deactivation
                        // remain atomic in the final authoritative merge.
                        if(!preview.isEmpty())liveReady.publish(preview);
                    }
                });
    }

    /** Offline UI searches persist each result immediately, keeping only identity sets
     * for one source at a time. No retained Song lists, copies or network retries. */
    private Result loadOfflineStreamed(SearchProgress progress,String blocked) throws Exception {
        Result result=new Result();
        result.networkBlockedReason=blocked;
        for(String id:settings.scanOrder()) {
            NetClient.checkCancelled(cancelled);
            String label;
            switch(id) {
                case "nigun": label=AppText.source_nigun;break;
                case "news": label=AppText.source_news;break;
                case "bot": label=AppText.source_bot;break;
                case "shmil": label=AppText.source_shmil;break;
                case "drive": label=AppText.source_drive;break;
                default:
                    if(settings.site(id)==null)throw new UserMessage.Input(AppText.source_repository_load_2);
                    label=settings.siteLabel(id);break;
            }
            Batch batch=newBatch(id);batch.streamedIds=new HashSet<>();
            String status="disabled",message=AppText.sources_disabled;
            if(settings.sourceEnabled(id)) {
                progress.update(Collections.emptyList(),result.statuses,label);
                if("drive".equals(id)) {
                    status="error";message=AppText.format(AppText.search_online_skipped,blocked);
                } else {
                    batch.onDiscovered=song->progress.update(Collections.singletonList(song),null,label);
                    try {
                        readLocal(id,batch,queryStart(id,false),queryEnd(id),false);
                        SearchArchive archive=archive(id);
                        boolean covered=!batch.partial&&(nameSearch()?archive.coversName(id,searchKey,false)
                                :archive.covers(id,queryStart(id,true),queryEnd(id),false));
                        boolean localDates=publicDateSearch(id)&&!batch.partial;
                        status=covered||localDates?"ok":"partial";
                        message=batch.partial?(batch.note.isEmpty()?AppText.search_local_archive_unavailable:batch.note)
                                :covered?AppText.search_local_archive:localDates?DATE_LIMIT:AppText.format(AppText.search_local_archive_only,blocked);
                    } catch(Exception unavailable) {
                        NetClient.checkCancelled(cancelled);
                        status="partial";message=AppText.search_local_archive_unavailable;
                        android.util.Log.w("MusicUpdater","Offline catalog unavailable: "+id,unavailable);
                    }
                }
            }
            JSONObject state=new JSONObject().put("id",id).put("label",label).put("status",status)
                    .put("message",message).put("count",batch.count()).put("lastSuccess",lastSuccess(id)).put("scanned",batch.scanned);
            if("drive".equals(id))state.put("folders",batch.folders);
            result.statuses.put(state);
            NetClient.checkCancelled(cancelled);
            progress.update(Collections.emptyList(),result.statuses,"");
        }
        return result;
    }

    static boolean requiresRecentNameObservation(String source){
        // A complete historical name index is not an observation of today's releases.
        return "bot".equals(source)||"nigun".equals(source);
    }
    private void loadOne(Result result, String id, String label, boolean enabled, Loader loader, SearchProgress progress, Batch localRows) throws Exception {
        long sourceStarted=System.nanoTime();
        NetClient.checkCancelled(cancelled);
        Batch batch = newBatch(id);
        if (!retainSearchSongs && progress != null) batch.streamedIds = new HashSet<>();
        Batch local = localRows == null ? newBatch(id) : localRows;
        if ("bot".equals(id) && !local.songs.isEmpty()) {
            batch.knownBotDates = new HashMap<>();
            for (Song saved : local.songs.values()){
                batch.knownBotDates.put(saved.id,saved);
                if (saved.date > 0 && saved.dateEnd <= saved.date) batch.knownBotDates.put(saved.botKey(), saved);
            }
        }
        if (progress != null) batch.onDiscovered = song -> progress.update(java.util.Collections.singletonList(song), null, label);
        String status = enabled ? "ok" : "disabled";
        String message = enabled ? AppText.sources_available : AppText.sources_disabled;
        long lastSuccess = lastSuccess(id);
        boolean attemptedLive=false;
        if (enabled) {
            String checkpoint = "continuous-scan:" + settings.newSince + ":" + settings.dateMode + ":"
                    + settings.dateFrom + ":" + settings.dateTo + ":" + settings.lookbackDays + ":" + id;
            boolean incremental = (settings.newOnly() || settings.continuousUpdates) && searchKey.isEmpty() && !"drive".equals(id);
            if (incremental) {
                long last = history == null ? 0 : history.getLong(checkpoint, 0);
                settings.fetchSince = last > 0 ? Math.max(settings.earliestDate(), last - 86400000L) : 0;
            }
            try {
                SearchArchive archive = archive(id);
                long from = queryStart(id,true), to = queryEnd(id);
                boolean search = !searchKey.isEmpty();
                // Recheck before a new provider only while a live route is still allowed.
                nextSearchNetworkCheck=0;
                String onlineBlock = searchNetworkBlockedReason();
                boolean offline = appContext != null && !onlineBlock.isEmpty();
                boolean name = nameSearch();
                batch.canUseShmilIndex=name&&!local.partial&&"shmil".equals(id)&&!offline&&!retainSearchSongs;
                batch.canUseBotIndex=name&&!local.partial&&"bot".equals(id)&&!offline;
                boolean localHistory = archive != null && !search && !recentPass;
                boolean covered = archive != null && (search || localHistory) && !local.partial
                        && (name ? archive.coversNameSince(id,searchKey,offline?0:System.currentTimeMillis()-settings.scanIntervalMillis())
                        : archive.covers(id, from, to, false));
                // Historical coverage is not a live observation of a changing feed.
                if(name&&requiresRecentNameObservation(id)&&!offline)covered=false;
                long recentStart = LocalDate.now(PUBLIC_CALENDAR_ZONE).minusDays(3)
                        .atStartOfDay(PUBLIC_CALENDAR_ZONE).toInstant().toEpochMilli();
                boolean checkRecent = !name && archive != null && !offline && to >= recentStart;
                if (checkRecent) covered = false;
                // A name-only/undated feed cannot establish a complete update range.
                // Retain the existing online policy for new-only and undated updates.
                if(!search && (settings.newOnly() || settings.includeUndated && !settings.continuousUpdates))
                    covered=false;
                long observationTime=System.currentTimeMillis();
                boolean recentName=name&&archive!=null&&!offline&&!covered&&!local.partial
                        &&(!"nigun".equals(id)||archive.coversName(id,searchKey,false))
                        &&archive.recentNameObservation(id,searchKey,observationTime,settings.scanIntervalMillis());
                if (offline && archive == null) {
                    // Private Drive sources have no packaged public catalog.
                    // Report that this source was not checked; never cancel other sources.
                    batch.recordSuccess = false;
                    batch.statusOverride = "error";
                    batch.note = AppText.format(AppText.search_online_skipped,onlineBlock);
                } else if ((search || localHistory) && (covered || offline || recentName) && archive != null) {
                    // Local rows are already visible and merged once below.
                    batch.recordSuccess = false;
                    boolean localDates=offline&&publicDateSearch(id)&&!local.partial;
                    if ((!covered&&!recentName&&!localDates) || local.partial) batch.partial = true;
                    if(local.partial) batch.note = local.note.isEmpty()?AppText.search_local_archive_unavailable:local.note;
                    else if(localDates&&!covered)batch.note=DATE_LIMIT;
                    else if(offline && (!covered || !search)) batch.note = AppText.format(AppText.search_local_archive_only,onlineBlock);
                    else if(recentName)batch.note=AppText.search_recent_observation;
                    else batch.note = AppText.search_local_archive;
                    if(offline&&!search)batch.partial=true;
                } else {
                    if(name&&archive!=null&&!local.partial){
                        nameDeltaFrom=archive.nameDeltaStart(id,observationTime);
                        if(nameDeltaFrom>0){
                            nameDeltaTo=CoreRules.endOfDay(LocalDate.now(PUBLIC_CALENDAR_ZONE).toString(),PUBLIC_CALENDAR_ZONE);
                            from=nameDeltaFrom;to=nameDeltaTo;
                        }
                    }
                    if(archive!=null && (publicDateSearch(id) || (localHistory && !settings.newOnly()
                            && (!settings.includeUndated || settings.continuousUpdates)))) {
                        // Only request the uncovered suffix. The previously read local
                        // rows still represent the user's entire selected date range.
                        activeSearchFrom=archive.firstMissing(id,from,to);
                        if (checkRecent) activeSearchFrom=Math.min(activeSearchFrom,Math.max(from,recentStart));
                        from=queryStart(id,true);
                    }
                    result.networkAttempted=true;attemptedLive=true;
                    // Limit only foreground public name lookups. Preserve the complete
                    // local set and never mark an interrupted live pass as coverage.
                    boolean bounded=name && !retainSearchSongs && appContext!=null
                            && !"drive".equals(id) && !id.startsWith("site:");
                    // Allow the first connection to finish DNS, TLS and response headers.
                    // Subsequent transfers renew the shorter idle timer as data arrives.
                    boundNameTransfers=bounded;
                    try{
                        loader.load(batch);
                        NetClient.checkCancelled(cancelled);
                    }finally{boundNameTransfers=false;}
                    if (archive != null) {
                        boolean complete = (search || localHistory) && (!name||nameDeltaFrom>0) && !batch.partial
                                && batch.successfulPages > 0 && !"bot".equals(id);
                        long closedTo=CoreRules.startOfDay(LocalDate.now(PUBLIC_CALENDAR_ZONE).toString(),PUBLIC_CALENDAR_ZONE)-1;
                        // Every public provider already saves its unfiltered
                        // pages. Commit only the coverage here, never re-parse
                        // all matching observations a second time.
                        archive.save(id,Collections.emptyList(),from,Math.min(to,closedTo),complete,cancelled);
                        if (name && !batch.partial) {
                            if(nameDeltaFrom>0){
                                if(complete)archive.markNameObservation(id,"",observationTime);
                                if(complete&&archive.coversName(id,searchKey,false))batch.note=AppText.search_recent_observation;
                                else batch.warn(AppText.search_recent_observation);
                            }else if("bot".equals(id)||"shmil".equals(id)||id.startsWith("site:"))archive.markName(id,searchKey);
                            else{
                                archive.markNameObservation(id,searchKey,observationTime);
                                batch.warn(AppText.search_live_spelling_partial);
                            }
                        }
                    }
                }
                NetClient.checkCancelled(cancelled);
                if (batch.recordSuccess) lastSuccess = recordSuccess(id);
                status = batch.statusOverride.isEmpty() ? batch.partial ? "partial" : "ok" : batch.statusOverride;
                if (!batch.note.isEmpty()) message = batch.note;
                if (incremental && batch.recordSuccess && "ok".equals(status) && history != null && !batch.partial) result.checkpoints.put(checkpoint, System.currentTimeMillis());
            } catch (InterruptedIOException interrupted) {
                NetClient.checkCancelled(cancelled);
                status = batch.count() == 0 ? "error" : "partial";
                String blocked = searchNetworkBlockedReason();
                message = blocked.isEmpty() ? (searchKey.isEmpty()?AppText.source_repository_message:AppText.search_source_timeout)
                        : AppText.format(AppText.search_online_skipped,blocked);
            } catch (Exception error) {
                if (appContext != null) android.util.Log.w("MusicUpdater", "Catalog discovery failed: " + id + " (" + error.getClass().getSimpleName()
                        + (error instanceof NetClient.HttpFailure ? " " + ((NetClient.HttpFailure)error).status : "") + ")");
                status = batch.count() == 0 ? "error" : "partial";
                message = friendlyError(error,"drive".equals(id));
            } finally { settings.fetchSince = 0; activeSearchFrom=0;nameDeltaFrom=nameDeltaTo=0; }
        }
        if(attemptedLive&&searchKey.isEmpty())result.liveIds.addAll(batch.songs.keySet());
        // Preserve visible history on a refresh, including when a link or
        // provider is currently unavailable. Live observations win by identity.
        if (local.streamedIds != null && batch.streamedIds != null) {
            batch.streamedIds.addAll(local.streamedIds);
            if (local.count() > 0 && "error".equals(status)) status = "partial";
        }
        if (!local.songs.isEmpty()) {
            for (Song saved : local.songs.values()) {
                batch.insert(saved,false);
            }
            if ("error".equals(status)) status = "partial";
        }
        if (batch.partial && "ok".equals(status)) status = "partial";
        if(retainSearchSongs)result.songs.addAll(batch.songs.values());
        result.botArchiveSnapshots.addAll(batch.botArchiveSnapshots);
        JSONObject state = new JSONObject();
        state.put("id", id).put("label", label).put("status", status).put("message", message)
                .put("count", batch.count()).put("lastSuccess", lastSuccess);
        if (!searchKey.isEmpty()) state.put("scanned", batch.scanned);
        if ("drive".equals(id)) state.put("folders", batch.folders);
        long elapsedMs=java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-sourceStarted);
        state.put("elapsedMs",elapsedMs);
        if(appContext!=null&&enabled)android.util.Log.i("CatalogQA","SOURCE_SCAN source="+id+" elapsedMs="+elapsedMs
                +" scanned="+batch.scanned+" matched="+batch.count()+" live="+attemptedLive+" status="+status);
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

    /**
     * The search session has a separate lifetime from its optional network work.
     * Cache policy checks briefly to avoid repeatedly reading the battery/quota
     * state while consuming a response. No policy checks run per local row.
     */
    private String searchNetworkBlockedReason() {
        if(appContext==null)return "";
        if(!terminalNetworkBlock.isEmpty())return terminalNetworkBlock;
        long now=android.os.SystemClock.elapsedRealtime();
        if(nextSearchNetworkCheck==0 || now>=nextSearchNetworkCheck) {
            nextSearchNetworkCheck=now+2000;
            searchNetworkBlock=UpdateConditions.blockedReason(appContext,settings,false);
            if(searchNetworkBlock.isEmpty() && observationStore.remainingGeneralBytes(settings)<=0)
                searchNetworkBlock=AppText.sync_session_state_6;
            if(!searchNetworkBlock.isEmpty())terminalNetworkBlock=searchNetworkBlock;
        }
        return searchNetworkBlock;
    }

    private String getText(String url, Map<String,String> headers, int limit) throws IOException {
        if(appContext==null)return textFetcher.get(url,headers,limit,cancelled);
        NetClient.checkCancelled(cancelled);
        String blocked=searchNetworkBlockedReason();
        if(!blocked.isEmpty())throw new InterruptedIOException(blocked);
        try{
            NetClient.CatalogProgress stop=new TransferProgress(
                    ()->cancelled.getAsBoolean()||!searchNetworkBlockedReason().isEmpty(),
                    boundNameTransfers?System::nanoTime:null);
            String response=headers.containsKey("Cookie")||headers.containsKey("Authorization")
                    ?NetClient.getText(url,headers,limit,stop):textFetcher.get(url,headers,limit,stop);
            return response;
        }catch(IOException failure){
            nextSearchNetworkCheck=0;searchNetworkBlockedReason();
            throw failure;
        }
    }

    private String fetch(String url, int limit) throws IOException {
        return getText(url,Collections.emptyMap(),limit);
    }

    private SearchArchive archive(String source) {
        return appContext == null || "drive".equals(source) ? null : SearchArchive.get(appContext);
    }


    private void readLocal(String source,Batch batch) throws Exception {
        readLocal(source,batch,queryStart(source,false),queryEnd(source),false);
    }
    private void readLocal(String source,Batch batch,long from,long to,boolean update) throws Exception {
        SearchArchive archive=archive(source);
        if(archive==null) return;
        try { if(!source.startsWith("site:"))archive.ensureSeed(source,cancelled); }
        catch(Exception unavailable) {
            NetClient.checkCancelled(cancelled);
            android.util.Log.w("MusicUpdater","Packaged catalog unavailable: "+source,unavailable);
        }
        boolean includeUndated=!source.startsWith("site:")&&update&&settings.includeUndated&&!settings.newOnly()&&!settings.continuousUpdates&&!"bot".equals(source);
        archive.read(source,from,to,nameSearch()?searchKey:"",includeUndated,cancelled,song->{
            if("bot".equals(source) && !nameSearch()) {
                song=observationStore.observedBotSong(song);
                if(!update&&"archive-month".equals(song.dateKind)) {
                    int precision=BotRangePolicy.classificationForDateSearch(observationStore,song.date,song.dateEnd,from,to,PUBLIC_CALENDAR_ZONE);
                    if(precision==BotRangePolicy.UNCERTAIN && !BotRangePolicy.INCLUDE.equals(BotRangePolicy.manualChoice(observationStore,settings))) return;
                    if(precision==BotRangePolicy.OBSERVED && !BotRangePolicy.observedWithin(song,from,to)) return;
                }
            }
            if(update && !observationStore.matchesSettingsDate(settings,song)) return;
            if(nameSearch()) {
                // The archive already matched this record. Avoid recomputing its name profile.
                batch.scanned++;
                if(!retainSearchSongs)CatalogAnalysis.trimForSearch(song);
                batch.insert(song);
            } else {
                if(!retainSearchSongs)CatalogAnalysis.trimForSearch(song);
                batch.add(song);
            }
        },()->false);
    }

    /** Deliver the unmodified, discovered provider identities before an
     * optional metadata request can block. The consumer is the ordered
     * caller-thread merge, which performs duplicate and visibility checks.
     * Deep copies isolate the preview from concurrent provider enrichment. */
    private void previewDiscoveryPage(List<Song> songs,Batch batch) throws Exception {
        if(earlyPageReady==null||songs.isEmpty())return;
        List<Song> preview=new ArrayList<>();
        for(Song song:songs){
            NetClient.checkCancelled(cancelled);
            if(CatalogRecordPolicy.excluded(song)||!batch.matches(song)||!settings.matchesUpdate(song))continue;
            Song snapshot=Song.fromJson(new JSONObject(song.toJson().toString()));
            if(snapshot.duplicateStamp.isEmpty())CatalogRecordPolicy.normalize(snapshot);
            preview.add(snapshot);
            if(preview.size()==64){earlyPageReady.publish(preview);preview=new ArrayList<>();}
        }
        if(!preview.isEmpty())earlyPageReady.publish(preview);
    }
    private void rememberPage(String source,List<Song> songs) throws Exception {
        SearchArchive archive=archive(source);
        if(archive==null)return;
        if(!retainSearchSongs&&("nigun".equals(source)||"news".equals(source)))
            archive.saveDiscovery(source,songs,newBatch(source)::matches,cancelled);
        else archive.save(source,songs,0,0,false,cancelled);
    }

    /** Do not spend network quota on rows that cannot appear in this update.
     * Historical catalog records are still saved, without per-file network work. */
    private boolean needsDiscoveryMetadata(Song song,Batch batch){
        return batch.matches(song)&&(!searchKey.isEmpty()||settings.matchesUpdate(song));
    }

    /** The indexed feed and the public HTML page may expose different fields.
     * Fetch the public page at most once per live source pass, only when a
     * matching audio item needs duration or size. Do not read audio to obtain
     * metadata already published by the provider. */
    private final class NigunPublishedPage {
        private boolean attempted;
        private List<Song> published=Collections.emptyList();
        NigunPublishedPage(ZoneId zone){
            // The page may also carry older tracks matching a manual date range.
        }
        void enrich(List<Song> rows,Batch batch) throws IOException {
            if(appContext!=null&&(retainSearchSongs||settings.lookupSearchSizes)){
                boolean needed=false;
                SearchArchive saved=archive("nigun");
                for(Song s:rows){
                    if(!needsDiscoveryMetadata(s,batch)||CompressedFile.is(s))continue;
                    if(s.durationMs>0&&s.catalogSize()>0)continue;
                    if(saved!=null)saved.restoreKnownFileInfo(s);
                    if(s.durationMs<=0||s.catalogSize()<=0)needed=true;
                }
                if(!attempted&&needed){
                    attempted=true;
                    try{published=parseNigun(fetch(NIGUN,HTML_LIMIT),NIGUN);}
                    catch(Exception unavailable){
                        NetClient.checkCancelled(cancelled);
                        android.util.Log.w("MusicUpdater","Nigun public page metadata unavailable: "+unavailable.getClass().getSimpleName());
                    }
                }
            }
            mergeNigunPublishedDetails(rows,published);
        }
    }

    /** Enrich only the identical source record and exact audio URL/revision.
     * A title match is never a license to copy another recording's duration. */
    static int mergeNigunPublishedDetails(List<Song> rows,List<Song> page){
        if(rows.isEmpty()||page.isEmpty())return 0;
        Map<String,Song> published=new HashMap<>();
        for(Song s:page)if("nigun".equals(s.source)&&!CompressedFile.is(s))published.put(s.id,s);
        int recovered=0;
        for(Song song:rows){
            Song observation=published.get(song.id);
            if(!"nigun".equals(song.source)||CompressedFile.is(song)||observation==null
                    ||!song.sameFile(observation)||(song.size>0&&observation.size>0&&song.size!=observation.size)
                    ||(!song.observedMd5.isEmpty()&&!observation.observedMd5.isEmpty()&&!song.observedMd5.equalsIgnoreCase(observation.observedMd5)))continue;
            long now=System.currentTimeMillis();
            if(song.durationMs<=0&&observation.durationMs>0){
                song.durationMs=observation.durationMs;
                song.recordEvidence("durationMs",song.durationMs,"provider-catalog-metadata",now);
                recovered++;
            }
            if(song.size<=0&&observation.size>0){
                song.size=observation.size;
                song.recordEvidence("size",song.size,"provider-catalog-metadata",now);
            }
            song.inheritSizeEstimate(observation);
        }
        return recovered;
    }

    private void loadNigun(Batch batch) throws Exception {
        ZoneId zone = ZoneId.of("Asia/Jerusalem");
        NigunPublishedPage publishedPage=new NigunPublishedPage(zone);
        String filter = nameSearch()&&nameDeltaFrom==0 ? "&q=" + encode(searchKey)
                : "&from=" + Instant.ofEpochMilli(queryStart("nigun",true)).atZone(zone).toLocalDate()
                + "&to=" + Instant.ofEpochMilli(queryEnd("nigun")).atZone(zone).toLocalDate();
        // A newly published item can be absent from an indexed date/name query.
        // Check the current feed as well, without relying on its date filter.
        long recentStart=LocalDate.now(zone).minusDays(3).atStartOfDay(zone).toInstant().toEpochMilli();
        if((nameSearch()&&nameDeltaFrom>0)||(appContext!=null&&(nameSearch()||(SongSearch.isDateRequest(searchKey)&&queryEnd("nigun")>=recentStart)))){
            try{
            NetClient.checkCancelled(cancelled);
            JSONObject latest=new JSONObject(fetch(NIGUN+"api/songs?sort=new&f=mp3&offset=0&limit=40",HTML_LIMIT));
            Document fresh=Jsoup.parseBodyFragment(latest.getString("html"),NIGUN);
            int count=latest.getInt("count");
            if(count<0||count>40||count!=fresh.select("article.song").size())throw new UserMessage.Io(AppText.source_repository_ioexception);
            List<Song> recent=parseNigun(fresh);
            previewDiscoveryPage(recent,batch);
            publishedPage.enrich(recent,batch);
            rememberPage("nigun",recent);
            for(Song item:recent)batch.add(item);
            }catch(Exception unavailable){
                NetClient.checkCancelled(cancelled);
                batch.warn(AppText.search_recent_observation);
            }
        }
        int offset = 0;
        Set<String> pages = new HashSet<>();
        while (true) {
            NetClient.checkCancelled(cancelled);
            JSONObject result = new JSONObject(fetch(NIGUN + "api/songs?sort=new&f=mp3&offset=" + offset + "&limit=40" + filter, HTML_LIMIT));
            int count = result.getInt("count");
            String cards = result.getString("html");
            if (!pages.add(shortHash(cards))) break;
            Document document = Jsoup.parseBodyFragment(cards, NIGUN);
            if (count < 0 || count > 40 || count != document.select("article.song").size())
                throw new UserMessage.Io(AppText.source_repository_ioexception);
            List<Song> songs=parseNigun(document);
            previewDiscoveryPage(songs,batch);
            publishedPage.enrich(songs,batch);
            rememberPage("nigun",songs);
            for (Song item : songs) batch.add(item);
            if (result.getBoolean("done")) { batch.successfulPages++; return; }
            if (count == 0) break;
            offset += count;
        }
        batch.warn(AppText.source_repository_ioexception_4);
    }

    public static List<Song> parseNigun(String html, String baseUrl) {
        return parseNigun(Jsoup.parse(html, baseUrl));
    }

    // Only the publisher can declare an album. Never inspect file names,
    // embedded tags, or track titles to establish release membership.
    private static final Pattern RELEASE_LABEL=Pattern.compile(
            "(?iu)(?<![\\p{L}\\p{N}])(?:אלבום|האלבום|album|ep)(?![\\p{L}\\p{N}])");
    private static void markRelease(Element publication,String heading,List<Song> tracks){
        if(tracks.size()<2)return;
        String title=publication.attr("data-album").trim();
        if(title.isEmpty())title=heading.trim();
        if(title.isEmpty())return;
        boolean declared=!publication.attr("data-album-id").trim().isEmpty()||!publication.attr("data-album").trim().isEmpty()
                ||publication.attr("itemtype").endsWith("/MusicAlbum")
                ||RELEASE_LABEL.matcher(heading).find();
        if(!declared||Song.albumLabel(title).isEmpty()||heading.matches("(?iu).*(?:מתוך (?:ה)?אלבום|טעימה מ|דוגמיות|album sampler|album preview).*"))return;
        java.util.SortedSet<String> ids=new java.util.TreeSet<>();
        for(Song song:tracks)if(!CompressedFile.is(song))ids.add(song.id);
        int count=ids.size();
        if(count<2)return;
        if(publication.hasAttr("data-track-count")&&!Integer.toString(count).equals(publication.attr("data-track-count").trim()))return;
        String key=shortHash(tracks.get(0).source+"\n"+title+"\n"+String.join("\n",ids));
        for(Song song:tracks){
            song.releaseId=key;song.releaseTitle=title;song.releaseTracks=count;
        }
    }

    private static List<Song> parseNigun(Document document) {
        Map<Element,List<Song>> releases=new java.util.IdentityHashMap<>();
        LinkedHashMap<String, Song> output = new LinkedHashMap<>();
        for (Element button : document.select("button.pp[data-pid]")) {
            Element card = button.closest("article.song");
            if (card == null) card = button.closest("article");
            if (card == null) card = button.parent() == null ? button : button.parent().parent();
            if (card == null) continue;
            LinkedHashMap<String,Element> links=new LinkedHashMap<>();
            // The site's MP3 feed also contains Drive-backed audio marked has-mp3=0.
            // Keep those when the player and the download identify the same file.
            String mp3Flag=button.hasAttr("data-has-mp3")?button.attr("data-has-mp3"):card.attr("data-has-mp3");
            boolean noMp3="0".equals(mp3Flag)||"false".equalsIgnoreCase(mp3Flag);
            String player=button.absUrl("data-src");
            for(Element link:card.select("a[href]")){
                String candidate=link.absUrl("href");
                if(noMp3 && "audio/mpeg".equals(guessMime(candidate,""))
                        && !(publicHttps(player)&&!explicitVideo(player,"")
                        && (candidate.equals(player)||candidate.startsWith(player+"/")))
                        && !normalizedMime(link.attr("type")).startsWith("audio/"))continue;
                if((hasAudioExtension(candidate)||CompressedFile.is(candidate,link.attr("type")))
                        && publicHttps(candidate)&&!videoLink(link,candidate))links.putIfAbsent(candidate,link);
            }
            Elements buttons=card.select("button.pp[data-pid]");
            boolean multipleButtons=buttons.size()>1;
            int buttonIndex=multipleButtons?buttons.indexOf(button):0;
            int index=0;
            for(java.util.Map.Entry<String,Element> entry:links.entrySet()){
            String url=entry.getKey();
            Element audioLink=entry.getValue();
            int ordinal=index++;
            String pid=button.attr("data-pid");
            String linkedPid=audioLink.attr("data-pid");
            if(multipleButtons && (linkedPid.isEmpty()?ordinal!=buttonIndex:!pid.equals(linkedPid)))continue;
            boolean extra=!multipleButtons && ordinal>0;
            Song song = new Song();
            song.id = "n:" + pid; song.source = "nigun";
            if(extra)song.id+=":"+ResumePolicy.digestString(url);
            song.title = extra?audioLink.attr("data-title").trim():button.attr("data-title").trim();
            if (song.title.isEmpty()&&!extra) song.title = card.attr("data-title").trim();
            song.artist = card.attr("data-artist").trim();
            song.fileName = audioFilename(url);
            if(extra && song.title.isEmpty())song.title=song.fileName.replaceFirst("[.][^.]+$","");
            readTrackDetails(song,links.size()==1?card:audioLink,extra?audioLink:button,audioLink);
            if (song.title.isEmpty()) continue;
            song.url = url; song.mime = guessMime(url, "audio/mpeg");
            if (CompressedFile.is(song)) song.durationMs=0;
            rememberPublishedFields(song);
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
            if(!CatalogRecordPolicy.excluded(song))output.putIfAbsent(song.id, song);
            if(links.size()>1)releases.computeIfAbsent(card,k->new ArrayList<>()).add(song);
            }
        }
        releases.forEach((card,tracks)->markRelease(card,card.attr("data-title"),tracks));
        return new ArrayList<>(output.values());
    }

    private void loadNews(Batch batch) throws Exception {
        long latest = Math.min(System.currentTimeMillis(), queryEnd("news"));
        if (latest <= 0) latest = System.currentTimeMillis();
        YearMonth month = YearMonth.from(Instant.ofEpochMilli(latest).atZone(ZoneId.of("Asia/Jerusalem")));
        // This is the public GET form advertised by the blog itself (input name=q).
        boolean literalName=nameSearch()&&nameDeltaFrom==0;
        String next = literalName ? NEWS + "search?q=" + encode(searchKey)
                : NEWS + month.getYear() + "/" + String.format(Locale.ROOT, "%02d", month.getMonthValue()) + "/";
        Set<String> pages = new HashSet<>();
        boolean reachedStart = false;
        NewsPublishedFiles publishedFiles=new NewsPublishedFiles();
        while (!next.isEmpty() && pages.add(next)) {
            NetClient.checkCancelled(cancelled);
            Document page = Jsoup.parse(fetch(next, HTML_LIMIT), next);
            Elements posts = page.select(".post-outer");
            if (posts.isEmpty()) posts = page.select(".post");
            if (posts.isEmpty() && !page.select(".blog-posts, #Blog1").isEmpty()) {
                // A valid empty month: its previous-month link is still useful.
            } else if (posts.isEmpty()) {
                throw new UserMessage.Io(AppText.source_repository_ioexception_5);
            }
            // Monthly pages frequently contain many already covered days. Read dates
            // once, before decoding links and metadata. Keep undated posts.
            long lower=nameDeltaFrom>0?nameDeltaFrom:publicDateSearch("news")?queryStart("news",true):0;
            long upper=publicDateSearch("news")?queryEnd("news"):Long.MAX_VALUE;
            NewsWindow window=new NewsWindow(posts,lower,upper);
            List<Song> songs=parseNewsPosts(window.posts,window.dates);
            previewDiscoveryPage(songs,batch);
            publishedFiles.enrich(songs,batch);
            rememberPage("news",songs);
            for (Song song : songs) batch.add(song);
            if (!literalName && window.earliest < queryStart("news",true)) { reachedStart = true; break; }
            next = nextPage(page, "a.blog-pager-older-link[href], a[rel=next]", "newsmusic.blogspot.com");
        }
        if (!next.isEmpty() && !reachedStart) batch.warn(literalName
                ? AppText.source_repository_ioexception_6
                : AppText.source_repository_ioexception_7);
        else if (literalName) batch.note = AppText.source_repository_note;
        else if (reachedStart) batch.successfulPages++;
    }

    /** The blog's [audio:...] shortcode points at a public audio file.
     * Prefer its published file metadata to downloading any audio bytes.
     * Bound source-pass work and reuse persisted exact-file observations. */
    private final class NewsPublishedFiles {
        private int requests;
        private long deadline;
        private boolean rateLimited;
        void enrich(List<Song> songs,Batch batch) throws IOException {
            // Interactive searches use the fields on the page and the local archive.
            // SearchSizeResolver handles user-enabled probes after results appear.
            if(!retainSearchSongs||!NetClient.metadataBudgetAvailable())return;
            SearchArchive saved=archive("news");
            NetClient.SizeProbeScope scope=new NetClient.SizeProbeScope();
            try{
                for(Song song:songs){
                    NetClient.checkCancelled(cancelled);
                    if(!needsDiscoveryMetadata(song,batch))continue;
                    if(!song.needsSizeProbe()&&(song.durationMs>0||CompressedFile.is(song)))continue;
                    if(saved!=null)saved.restoreKnownFileInfo(song);
                    if(!song.needsSizeProbe()&&(song.durationMs>0||CompressedFile.is(song)))continue;
                    ArchivePublishedMetadata.Address file=ArchivePublishedMetadata.address(song.url);
                    if(file==null)continue;
                    // Album tracks reuse the same exact-file inventory even
                    // after the request/time budget is exhausted.
                    NetClient.HeaderDetails cached=scope.cachedArchiveDetails(file);
                    if(cached==null&&(rateLimited||!searchNetworkBlockedReason().isEmpty()))continue;
                    if(deadline==0)deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(15);
                    long left=java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(deadline-System.nanoTime());
                    if(cached==null&&(requests>=24||left<=0))continue;
                    if(cached==null)requests++;
                    try{
                        NetClient.HeaderDetails details=cached!=null?cached:NetClient.probeArchivePublishedDetails(song.url,
                                ()->cancelled.getAsBoolean()||!searchNetworkBlockedReason().isEmpty(),scope,Math.min(left,3000));
                        if(details.size<=0 && song.durationMs<=0 && details.duration>0 && !CompressedFile.is(song)){
                            song.durationMs=details.duration;
                            song.recordEvidence("durationMs",details.duration,"provider-catalog-metadata",System.currentTimeMillis());
                        }
                        if(details.size>0&&(song.size<=0||song.size==details.size)){
                            long now=System.currentTimeMillis();
                            song.size=details.size;song.sizeCheckedAt=now;
                            song.fileInfoMethod="provider-catalog-metadata";
                            song.recordEvidence("size",details.size,song.fileInfoMethod,now);
                            if(song.durationMs<=0&&details.duration>0&&!CompressedFile.is(song)){
                                song.durationMs=details.duration;
                                song.recordEvidence("durationMs",details.duration,song.fileInfoMethod,now);
                            }
                        }
                    }catch(IOException unavailable){NetClient.checkCancelled(cancelled);}
                    finally{rateLimited|=scope.limited("archive.org");}
                }
            }finally{scope.close();}
        }
    }

    /** Metadata on an album page belongs to one particular file. Do not
     * read an unrelated track's first duration or the total album size. */
    private static Element newsMetadataScope(Element post,Element link,Collection<Element> media){
        Element best=link;
        for(Element parent=link.parent();parent!=null;parent=parent.parent()){
            if(parent==post||parent.hasClass("post-body")){
                int contained=0;
                for(Element other:media)if(parent==other||other.parents().contains(parent))contained++;
                if(contained==1)best=parent;
                break;
            }
            int contained=0;
            for(Element other:media)if(parent==other||other.parents().contains(parent))contained++;
            if(contained!=1)break;
            best=parent;
        }
        return best;
    }

    public static List<Song> parseNews(String html, String baseUrl) {
        Document document = Jsoup.parse(html, baseUrl);
        Elements posts = document.select(".post-outer");
        if (posts.isEmpty()) posts = document.select(".post");
        return parseNewsPosts(posts);
    }

    static final class NewsWindow {
        final Elements posts=new Elements();
        final Map<Element,Long> dates=new java.util.IdentityHashMap<>();
        long earliest=Long.MAX_VALUE;
        NewsWindow(Elements all,long lower,long upper){
            for(Element post:all){
                long stamp=postDate(post);
                if(stamp>0){
                    earliest=Math.min(earliest,stamp);
                    if(stamp<lower||stamp>upper)continue;
                }
                posts.add(post);
                dates.put(post,stamp);
            }
        }
    }
    private static List<Song> parseNewsPosts(Elements posts) {
        return parseNewsPosts(posts,null);
    }
    private static List<Song> parseNewsPosts(Elements posts,Map<Element,Long> dates) {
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
                boolean file=(host(url).equals("archive.org") && hasAudioExtension(url)) || CompressedFile.is(url, link.attr("type"));
                if (!file && driveFileId(url).isEmpty()) continue;
                if (!videoLink(link, url)) (file?audio:drive).putIfAbsent(url, link);
            }
            if (audio.isEmpty()) audio.putAll(drive);
            if (audio.isEmpty()) continue;
            long date = dates==null?postDate(post):dates.get(post);
            Element image = post.selectFirst(".post-body img[src]");
            String cover = image == null ? "" : image.absUrl("src");
            if (!publicHttps(cover)) cover = "";
            List<Song> release=new ArrayList<>();
            for (Map.Entry<String, Element> entry : audio.entrySet()) {
                Song song = new Song();
                song.source = "news"; song.title = postTitle; song.url = entry.getKey();
                song.fileName = (hasAudioExtension(song.url) || CompressedFile.is(song.url, entry.getValue().attr("type"))) ? audioFilename(song.url) : "";
                song.driveId = driveFileId(song.url);
                if (!song.driveId.isEmpty()) {
                    song.resourceKey = queryValue(song.url, "resourcekey");
                    song.url = driveDownloadUrl(song.driveId, song.resourceKey);
                } else if (audio.size() > 1) {
                    String filename = audioFilename(entry.getKey());
                    if (!filename.isEmpty()) song.title = filename;
                }
                song.id = "h:" + shortHash(song.driveId.isEmpty() ? song.url : "drive:" + song.driveId);
                // The archived posts encoded spaces as literal plus signs in these filenames.
                // Keep their original catalog IDs so download history survives the link repair.
                if (song.url.startsWith("https://archive.org/download/") && (song.url.contains("+") || song.url.contains("%20"))) {
                    String originalId = "h:" + shortHash(song.url.replace("%20", "+"));
                    switch (originalId) {
                        case "h:3ca3bbe7000a680b658930d6":
                        case "h:88f4042d7d5a7edad780cd0b":
                        case "h:9d988e98950c3238d375a723":
                        case "h:bc731f0fccad7258b938c381":
                        case "h:dbc055fd512332fd0f15010d":
                            song.id = originalId;
                            song.url = song.url.replace("+", "%20");
                            break;
                    }
                }
                song.mime = guessMime(entry.getKey(), guessMime(postTitle, "audio/mpeg"));
                if (CompressedFile.is(song) && song.fileName.isEmpty()) song.fileName=postTitle;
                song.date = date; song.dateKind = date > 0 ? "publication" : "unknown"; song.cover = cover;
                Element scope=newsMetadataScope(post,entry.getValue(),audio.values());
                readTrackDetails(song,scope,entry.getValue(),entry.getValue());
                // An inline link can contain the complete size label even when
                // adjacent elements join without whitespace in the parent text.
                // Keep the label attached to that exact file, before a scope-wide fallback.
                if(song.catalogSize()==0)song.sizeEstimate=CatalogAnalysis.publishedSize(entry.getValue().text());
                if(song.catalogSize()==0)song.sizeEstimate=CatalogAnalysis.publishedSize(scope.text());
                if(CompressedFile.is(song))song.durationMs=0;
                rememberPublishedFields(song);
                song.recoverNewsTitle();
                fillArtist(song);
                // Multi-file posts retain their explicit release artist even
                // when the track's filename contains only its track title.
                if(song.artist.isEmpty()&&audio.size()>1){
                    int split=postTitle.indexOf(" - ");
                    if(split>0){
                        String credit=postTitle.substring(0,split).trim();
                        if(!MusicIdentity.websiteCredit(credit))song.artist=credit;
                    }
                }
                output.putIfAbsent(song.id, song);
                release.add(song);
            }
            markRelease(post,postTitle,release);
        }
        return new ArrayList<>(output.values());
    }

    private boolean loadBotChanges(Batch batch) throws Exception {
        SearchArchive saved=archive("bot");
        if(!batch.canUseBotIndex||saved==null||retainSearchSongs||!saved.coversName("bot",searchKey,false))return false;
        BotSearchDelta delta=saved.botChanges(null,settings.scanIntervalMillis(),cancelled);
        if(delta==null){
            String text=fetch(BOT+"search-index.json",JSON_LIMIT);
            try{delta=saved.botChanges(text,settings.scanIntervalMillis(),cancelled);}
            catch(org.json.JSONException|IllegalArgumentException invalid){return false;}
        }
        if(delta==null)return false;
        android.util.Log.i("CatalogQA","BOT_INDEX entries="+delta.total+" candidates="+delta.size());
        Map<String,Song> matched=new HashMap<>();
        List<Song> page=new ArrayList<>();
        for(JSONArray row:delta.rows()){
            NetClient.checkCancelled(cancelled);
            JSONObject item=delta.item(row);
            // Preserve exclusion rules for previously reviewed serials as well as identities.
            String identity=item.getString("botIdentity");
            item.remove("botIdentity");
            Song song=botSong(item);
            if(song==null)continue;
            song.botIdentity=identity;
            if(CatalogRecordPolicy.excluded(song))continue;
            if(delta.dated(row))BotArchive.attachFeedMonth(song,item,botMonthBounds);
            page.add(song);
            if(page.size()==256){publishBotPage(batch,matched,page);page.clear();}
        }
        if(!page.isEmpty())publishBotPage(batch,matched,page);
        batch.successfulPages++;
        if(!batch.partial)saved.markNameObservation("bot",searchKey,System.currentTimeMillis());
        batch.recordSuccess=true;
        batch.note=AppText.source_repository_note_2;
        return true;
    }

    private void loadBot(Batch batch) throws Exception {
        if (nameSearch()) {
            if(loadBotChanges(batch))return;
            // Filter every available record before the result cap. Old or undated matches must not
            // disappear behind thousands of unrelated recent records.
            batch.recordSuccess=false;
            Map<String,Song> matchedFiles = new HashMap<>();
            // The two site feeds are complementary, not duplicate snapshots:
            // new_songs.json is the dated recent archive; all_songs.json
            // contains older tracks. Read the recent feed first.
            BotFeedIndex publicIndex=null;
            for(String feed:new String[]{"new_songs.json","all_songs.json"}){
                JSONArray catalog=new JSONArray(fetch(BOT+feed,JSON_LIMIT));
                if(catalog.length()==0)throw new UserMessage.Io(AppText.source_repository_load_bot);
                if(catalog.getJSONObject(0).optString("driveId").isEmpty()){
                    if(publicIndex==null)publicIndex=new BotFeedIndex(new JSONObject(fetch(BOT+"search-index.json",JSON_LIMIT)));
                    catalog=publicIndex.match(catalog);
                }
                int valid=0;List<Song> page=new ArrayList<>();
                for(int index=catalog.length()-1;index>=0;index--){
                    if((index&63)==0)NetClient.checkCancelled(cancelled);
                    JSONObject item=catalog.optJSONObject(index);
                    Song song=botSong(item);if(song==null)continue;
                    if("new_songs.json".equals(feed))
                        BotArchive.attachFeedMonth(song,item,botMonthBounds);
                    valid++;page.add(song);
                    if(page.size()>=256){publishBotPage(batch,matchedFiles,page);page.clear();}
                }
                if(valid==0)throw new UserMessage.Io(AppText.source_repository_load_bot);
                publishBotPage(batch,matchedFiles,page);
                batch.successfulPages++;
            }
            if(archive("bot")!=null){
                // Only matching observations were indexed; a different query
                // must still be able to discover new files from either feed.
                archive("bot").markNameObservation("bot",searchKey,System.currentTimeMillis());
            }
            batch.recordSuccess=true;
            batch.note = AppText.source_repository_note_2;
            return;
        }
        // The source's public archive assigns real Hebrew months. Fetch only months
        // that overlap the requested range; an unknown/failed archive never expands
        // an ordinary update into the entire undated search catalog.
        batch.recordSuccess = false;
        BotArchive.MonthBounds bounds=publicDateSearch("bot")?
                (year,month)->BotArchive.monthBounds(year,month,PUBLIC_CALENDAR_ZONE):botMonthBounds;
        List<BotArchive.Month> archive = BotArchive.parseIndex(fetch(BotArchive.INDEX_URL, HTML_LIMIT), bounds);
        List<BotArchive.Month> wanted = new ArrayList<>();
        long from = queryStart("bot",true), to=queryEnd("bot");
        for (BotArchive.Month month : archive)
            if (month.overlaps(from, to)) wanted.add(month);
        if (wanted.isEmpty()) {
            batch.recordSuccess = true;
            batch.note = AppText.source_repository_note_3;
            return;
        }
        Set<String> files = new HashSet<>();
        int uncertainExcluded = 0;
        for (BotArchive.Month month : wanted) {
            boolean manualDate=publicDateSearch("bot");
            int precision = settings.newOnly() || settings.continuousUpdates || observationStore == null ? BotRangePolicy.FULL
                    : manualDate ? BotRangePolicy.classificationForDateSearch(observationStore,month.start,month.end,queryStart("bot",false),to,PUBLIC_CALENDAR_ZONE)
                    : BotRangePolicy.classification(observationStore,month.start,month.end,queryStart("bot",false),to,ZoneId.systemDefault());
            boolean excludeMonthDates = precision == BotRangePolicy.UNCERTAIN && !BotRangePolicy.INCLUDE.equals(manualDate
                    ? BotRangePolicy.manualChoice(observationStore,settings) : BotRangePolicy.choice(observationStore,settings));
            if (excludeMonthDates) uncertainExcluded++;
            NetClient.checkCancelled(cancelled);
            try {
                List<Song> songs = BotArchive.parseSongs(fetch(month.url, HTML_LIMIT), month);
                NetClient.checkCancelled(cancelled);
                if (appContext != null) {
                    SearchArchive.get(appContext).save("bot", songs, month.start, month.end,
                            month.end < System.currentTimeMillis(), cancelled);
                }
                List<String> members = new ArrayList<>();
                for (Song raw : songs) {
                    Song song = observationStore == null ? raw : observationStore.observedBotSong(raw);
                    members.add(song.botKey());
                    song.restoreBotDetails(batch.knownBotDates.get(song.id));
                    song.retainDriveDate(batch.knownBotDates.get(song.botKey()));
                    // Updates need the raw memberships even when the month's
                    // imprecise rows are excluded from the visible results.
                    if (manualDate && "archive-month".equals(song.dateKind)
                            && (excludeMonthDates || precision == BotRangePolicy.OBSERVED
                            && !BotRangePolicy.observedWithin(song, queryStart("bot",false), to))) continue;
                    if (files.contains(song.botKey())) continue;
                    if (batch.add(song)) files.add(song.botKey());
                }
                if (searchKey.isEmpty())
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
    }

    private void publishBotPage(Batch batch,Map<String,Song> matchedFiles,List<Song> page) throws Exception {
        List<Song> changed=new ArrayList<>();
        SearchArchive saved=archive("bot");
        Map<String,String> documents=Collections.emptyMap();
        if(saved!=null&&batch.query!=null&&!retainSearchSongs){
            for(Song item:page)CatalogRecordPolicy.normalize(item);
            documents=saved.botDocuments(page,cancelled);
        }
        for(Song song:page) {
            NetClient.checkCancelled(cancelled);

            song.restoreBotDetails(batch.knownBotDates.get(song.id));
            song.retainDriveDate(batch.knownBotDates.get(song.botKey()));
            Song previous=matchedFiles.get(song.botKey());
            if(previous!=null){
                batch.scanned++;
                if(mergeBotFile(previous,song)){
                    changed.add(previous);
                    if(batch.onDiscovered!=null)batch.onDiscovered.accept(previous);
                }
            }else if(documents.containsKey(song.id)&&!batch.query.matchesDocument(documents.get(song.id))){
                batch.scanned++;
            }else if(batch.add(song)){
                matchedFiles.put(song.botKey(),song);
                changed.add(song);
            }
        }
        // Do not classify thousands of unrelated archive entries while the
        // search UI waits. Daily full snapshots remain the host's responsibility.
        if(!changed.isEmpty())rememberPage("bot",changed);
    }

    // Keep the selected alias and URL. Only file evidence can cross serials.
    private static boolean mergeBotFile(Song selected,Song observation){
        if(selected.botKey().isEmpty()||!selected.botKey().equals(observation.botKey())
                ||!selected.revision.equals(observation.revision)
                ||!selected.botRevision.equals(observation.botRevision)
                ||selected.size>0&&observation.size>0&&selected.size!=observation.size
                ||!selected.observedMd5.isEmpty()&&!observation.observedMd5.isEmpty()
                    &&!selected.observedMd5.equalsIgnoreCase(observation.observedMd5))return false;
        long duration=selected.durationMs,size=selected.size,date=selected.date;
        if(selected.size<=0&&observation.size>0)selected.size=observation.size;
        if(selected.durationMs<=0&&observation.durationMs>0&&!CompressedFile.is(selected))
            selected.durationMs=observation.durationMs;
        if(selected.sameFile(observation))selected.retainDriveDate(observation);
        boolean changed=duration!=selected.durationMs||size!=selected.size||date!=selected.date;
        if(changed){selected.duplicateStamp="";selected.catalogAnalysis=null;}
        return changed;
    }

    public static List<Song> parseBot(JSONArray array) {
        LinkedHashMap<String, Song> output = new LinkedHashMap<>();
        for (int index = 0; index < array.length(); index++) {
            Song song = botSong(array.optJSONObject(index));
            if(song!=null){
                Song previous=output.putIfAbsent(song.botKey(),song);
                if(previous!=null)mergeBotFile(previous,song);
            }
        }
        return new ArrayList<>(output.values());
    }

    // Validate name and artist against the same revision used by the site's search UI.
    static JSONArray indexedFeed(JSONObject index,JSONArray feed) throws Exception {
        return new BotFeedIndex(index).match(feed);
    }

    // Share only within one scan. The next scan may see a different revision.
    static final class BotFeedIndex {
        private final String revision;
        private final JSONArray artists;
        private final Map<String,JSONArray> rows=new HashMap<>();

        BotFeedIndex(JSONObject index) throws Exception {
            revision=index.getString("revision");
            if(!BOT_REVISION.matcher(revision).matches())throw new IOException("Invalid ShirBot revision");
            artists=index.getJSONArray("artists");
            JSONArray songs=index.getJSONArray("songs");
            for(int i=0;i<songs.length();i++){
                JSONArray row=songs.getJSONArray(i);
                rows.put(row.getString(0),row);
            }
        }

        JSONArray match(JSONArray feed) throws Exception {
            JSONArray result=new JSONArray();
            for(int i=0;i<feed.length();i++){
                JSONObject item=feed.getJSONObject(i);
                String serial=item.optString("serial");
                JSONArray row=rows.get(serial);
                if(row==null||!BOT_SERIAL.matcher(serial).matches()||!item.optString("name").equals(row.getString(1))
                        ||!item.optString("singer").equals(artists.getJSONArray(row.getInt(3)).getString(0)))continue;
                result.put(item.put("botRevision",revision).put("botArchiveKey","shirbot_row_"+serial));
            }
            return result;
        }
    }

    static Song botSong(JSONObject value) {
        if (value == null) return null;
        String driveId = value.optString("driveId", "");
        String identity=value.optString("botIdentity","");
        String serial=value.optString("serial","");
        if(!DRIVE_ID.matcher(driveId).matches()){
            if(!BOT_SERIAL.matcher(serial).matches()||(!HEX_32.matcher(identity).matches()
                    &&!BOT_REVISION.matcher(value.optString("botRevision")).matches()))return null;
            driveId="";
        }
        String name = value.optString("name", "").trim(); if (name.isEmpty()) return null;
        String mime = value.optString("mimeType", value.optString("mime", ""));
        if (explicitVideo(name, mime) || explicitVideo(value.optString("fileName", ""), mime)
                ||CatalogRecordPolicy.explicitNonAudioBot(name,value.optString("fileName",""),mime)) return null;
        Song song = new Song(); song.source = "bot"; song.driveId = driveId;
        song.id = "s:" + value.optString("serial", driveId);
        song.artist = value.optString("singer", "").trim(); song.album = Song.albumLabel(value.optString("album", ""));
        song.title = name;
        CatalogRecordPolicy.cleanBotCredit(song);
        if(song.title.equals(name)&&!name.contains(" - ")&&!song.artist.isEmpty())song.title=song.artist+" - "+name;
        song.resourceKey = value.optString("resourceKey", "");
        song.url=driveId.isEmpty()?botPage(song.id):driveDownloadUrl(driveId, song.resourceKey);
        if(HEX_32.matcher(identity).matches())song.botIdentity=identity;
        if(driveId.isEmpty()&&song.botIdentity.isEmpty())song.botArchiveKey="shirbot_row_"+serial;
        song.botRevision=value.optString("botRevision");
        if(HEX_32.matcher(driveId).matches())song.botIdentity=driveId;
        if(!song.botIdentity.isEmpty()||!song.botRevision.isEmpty())song.url=botPage(song.id);
        song.normalizeBotLink();
        song.date = parseDate(value.optString("releaseDate", value.optString("publishedAt", "")));
        song.dateKind = song.date > 0 ? "publication" : "unknown";
        song.size = Math.max(0L, value.optLong("size", value.optLong("sizeBytes", 0)));
        song.durationMs=sourceDuration(value);
        String suppliedName=value.optString("fileName",name);
        String compressedMime=CompressedFile.guessedMime(suppliedName,mime);
        if(!compressedMime.isEmpty()){song.fileName=suppliedName;song.mime=compressedMime;song.durationMs=0;}
        return CatalogRecordPolicy.excluded(song)?null:song;
    }

    private static final Set<String> activeSites=java.util.concurrent.ConcurrentHashMap.newKeySet();
    private void loadPersonalSite(PersonalSite site,Batch batch) throws Exception {
        if(!activeSites.add(site.id)){batch.warn(AppText.personal_catalog_busy);return;}
        try{scanSite(site,batch,null);}finally{activeSites.remove(site.id);}
    }
    String buildPersonalCatalog(PersonalSite site,java.util.function.IntConsumer progress)throws Exception{
        if(!activeSites.add(site.id))return AppText.personal_catalog_busy;
        try{
            Batch batch=newBatch(site.id);
            scanSite(site,batch,progress);
            return batch.partial?batch.note:AppText.personal_catalog_finished;
        }finally{activeSites.remove(site.id);}
    }
    private void scanSite(PersonalSite site,Batch batch,java.util.function.IntConsumer progress) throws Exception {
        // Fetch a bounded slice, preserving the queue for the next scan. Always check the
        // entry page, so a deep backlog never hides new releases.
        String key="web-progress-"+site.id;
        java.util.LinkedHashMap<String,Boolean> pending=new java.util.LinkedHashMap<>();
        Set<String> seen=new HashSet<>();
        pending.put(site.url,true);
        if(history!=null&&!recentPass){
            try{
                JSONObject state=new JSONObject(history.getString(key,"{}"));
                JSONArray todo=state.optJSONArray("todo"),done=state.optJSONArray("done");
                if(todo!=null)for(int i=0;i<todo.length();i++){
                    JSONObject entry=todo.getJSONObject(i);
                    PersonalSite saved=new PersonalSite(entry.getString("url"),true);
                    if(site.host.equals(saved.host))pending.put(saved.url,entry.optBoolean("follow"));
                }
                if(done!=null)for(int i=0;i<done.length();i++)seen.add(done.getString(i));
            }catch(org.json.JSONException|UserMessage.Input ignored){pending.clear();pending.put(site.url,true);seen.clear();}
        }
        int discovered=0;
        long start=System.nanoTime();
        java.util.LinkedHashMap<String,Boolean> retry=new java.util.LinkedHashMap<>();
        int limit=progress!=null?5000:recentPass?1:24;
        int completed=0;
        String current=null;
        boolean currentFollow=false;
        try{
        for(int count=0;count<limit&&!pending.isEmpty();count++){
            NetClient.checkCancelled(cancelled);
            if(progress==null&&count>0&&System.nanoTime()-start>java.util.concurrent.TimeUnit.SECONDS.toNanos(15))break;
            String address=pending.keySet().iterator().next();
            boolean follow=pending.remove(address);
            current=address;currentFollow=follow;
            seen.add(address);
            String content;
            try{content=getText(address,SiteAccount.headers(appContext,site.id,address),2*1024*1024);}
            catch(InterruptedIOException stop){throw stop;}
            catch(IOException failure){
                if(address.equals(site.url))throw failure;
                retry.put(address,follow);current=null;
                if(failure instanceof NetClient.HttpFailure)break;
                continue;
            }
            PersonalSite.Page page=site.parsePage(address,content,PUBLIC_CALENDAR_ZONE,follow);
            if(!page.tracks.isEmpty())rememberPage(site.id,page.tracks);
            discovered+=page.tracks.size();
            if(progress==null)for(Song track:page.tracks){
                NetClient.checkCancelled(cancelled);
                if(!nameSearch()&&!CoreRules.inDateRange(track,queryStart(site.id,true),queryEnd(site.id),false)){
                    batch.scanned++;
                    continue;
                }
                batch.add(track);
            }
            for(String next:page.pages)if(!seen.contains(next))pending.put(next,true);
            for(String post:page.posts)if(!seen.contains(post))pending.putIfAbsent(post,false);
            current=null;
            if(progress!=null){
                progress.accept(++completed);
                if(history!=null&&completed%24==0)checkpointSite(key,pending,retry,seen);
            }
            if(seen.size()+pending.size()>5000)break;
        }
        }catch(Exception failure){
            if(progress!=null&&history!=null){
                if(current!=null){pending.put(current,currentFollow);seen.remove(current);}
                checkpointSite(key,pending,retry,seen);
            }
            throw failure;
        }
        if(recentPass)return;
        pending.putAll(retry);
        if(seen.size()+pending.size()>5000){
            if(history!=null)history.edit().remove(key).apply();
            batch.warn(AppText.personal_site_limit);
            return;
        }
        if(!pending.isEmpty()){
            batch.warn(AppText.personal_site_partial);
            if(history!=null)checkpointSite(key,pending,retry,seen);
        }else{
            if(history!=null)history.edit().remove(key).apply();
            if(discovered==0 && seen.size()==1)throw new UserMessage.Technical("media_type",AppText.personal_site_empty);
        }
    }

    private void checkpointSite(String key,Map<String,Boolean> pending,Map<String,Boolean> retry,Set<String> seen)throws Exception{
        Map<String,Boolean> remaining=new java.util.LinkedHashMap<>(pending);
        remaining.putAll(retry);
        JSONArray todo=new JSONArray();
        for(Map.Entry<String,Boolean> entry:remaining.entrySet())
            todo.put(new JSONObject().put("url",entry.getKey()).put("follow",entry.getValue()));
        history.edit().putString(key,new JSONObject().put("todo",todo).put("done",new JSONArray(seen)).toString()).apply();
    }

    private void loadShmil(Batch batch) throws Exception {
        parseShmilBatch(batch, fetch(MusicShmil.URL, HTML_LIMIT));
    }

    private void parseShmilBatch(Batch batch, String page) throws Exception {
        int[] rejected={0};
        SearchArchive saved=archive("shmil");
        java.util.Map<String,JSONObject> prepared=batch.canUseShmilIndex && saved!=null
                && saved.coversName("shmil",searchKey,false) ? saved.preparedShmil(cancelled) : java.util.Collections.emptyMap();
        JSONArray catalog = MusicShmil.parseCatalog(page, cancelled,rejected);
        if(rejected[0]>0){
            if(rejected[0]==catalog.length())throw new IOException("No valid catalog records");
            batch.warn(AppText.format(AppText.source_invalid_rows,rejected[0]));
        }
        Set<String> files = new HashSet<>();
        List<Song> observations = new ArrayList<>();
        for (int index = 0; index < catalog.length(); index++) {
            if ((index & 63) == 0) NetClient.checkCancelled(cancelled);
            Song song = MusicShmil.song(catalog.optJSONObject(index),publicDateSearch("shmil")?PUBLIC_CALENDAR_ZONE:ZoneId.systemDefault());
            if (song == null) continue;
            if(MusicShmil.alreadySearched(song,prepared.get(song.id)))continue;
            observations.add(song);
            if(observations.size()>=256){publishShmilPage(batch,files,observations);observations.clear();}
        }
        publishShmilPage(batch,files,observations);
        if(!batch.partial){
            if(archive("shmil")!=null) archive("shmil").markFull("shmil",true);
            batch.note = AppText.source_repository_note_5;
        }
    }

    private void publishShmilPage(Batch batch,Set<String> files,List<Song> observations) throws Exception {
        // Shmil publishes its fields directly; keep its file-identity
        // reconciliation intact before exposing the completed source.
        if(observations.isEmpty())return;
        rememberPage("shmil",observations);
        for(Song song:observations) {
            NetClient.checkCancelled(cancelled);
            if (!nameSearch() && !CoreRules.inDateRange(song, queryStart("shmil",true), queryEnd("shmil"),
                    searchKey.isEmpty() && settings.includeUndated && !settings.continuousUpdates)) { batch.scanned++; continue; }
            String identity = MusicShmil.fileIdentity(song);
            if (files.contains(identity)) { batch.scanned++; continue; }
            if (batch.add(song)) files.add(identity);
        }
    }

    private void loadDrive(Batch batch) throws Exception {
        batch.recordSuccess = false;
        List<DriveSource> sources = settings.effectiveDriveSources();
        if (sources.isEmpty()) throw new UserMessage.Io(AppText.app_settings_illegal_argument_exception_17);
        DriveResults driveResults = new DriveResults(batch);
        int enabled = 0, usable = 0;
        for (int index = 0; index < sources.size(); index++) {
            NetClient.checkCancelled(cancelled);
            DriveSource source = sources.get(index);
            Batch own = newBatch("drive");
            String status = "disabled", message = AppText.source_repository_message_2;
            long lastSuccess = lastSuccess(source.id);
            if (source.enabled) {
                enabled++;
                own.streamedIds = new HashSet<>();
                Folder root = new Folder(source.folderId(), source.resourceKey(), source.name, 0);
                if (!DriveAccess.account(appContext,source.id).isEmpty())
                    loadDriveApi(root, source, driveResults, own,true);
                else if (!settings.useDriveKey || settings.driveApiKey == null || settings.driveApiKey.trim().isEmpty())
                    loadPublicDrive(root, source, driveResults, own);
                else {
                    loadDriveApi(root, source, driveResults, own,false);
                    if(own.successfulPages==0 && own.failures>0 && own.count()==0){
                        NetClient.checkCancelled(cancelled);
                        Batch fallback=newBatch("drive");
                        fallback.streamedIds=new HashSet<>();
                        loadPublicDrive(root,source,driveResults,fallback);
                        if(fallback.successfulPages>0)own=fallback;
                    }
                }
                status = own.successfulPages == 0 && own.failures > 0 ? "error" : own.partial ? "partial" : "ok";
                if (own.successfulPages > 0) {
                    usable++;
                    lastSuccess = recordSuccess(source.id);
                }
                message = own.note.isEmpty() ? AppText.source_repository_load_drive_api : own.note;
                if (!"ok".equals(status)) batch.partial = true;
            }
            batch.folders.put(new JSONObject().put("id", source.id)
                    .put("label", source.name.isEmpty() ? AppText.format(AppText.source_drive_indexed_folder, index + 1) : source.name)
                    .put("status", status).put("message", message).put("count", own.count())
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

    private static final class DriveResults {
        final Batch all;
        DriveResults(Batch all) { this.all = all; }
        private Song first;
        private boolean multiple;
        // Keep the first track until a second distinct track confirms the
        // subfolder. Count before filtering, across pagination and previews.
        void add(Batch own, Song song) {
            if(song.parentFolderDepth>0&&!CompressedFile.is(song)){
                if(!multiple){
                    if(first==null){first=song;return;}
                    if(first.id.equals(song.id))return;
                    multiple=true;first.multiTrackFolder=true;
                    emit(own,first);first=null;
                }
                song.multiTrackFolder=true;
            }
            emit(own,song);
        }
        void finishFolder(Batch own){
            if(first!=null)emit(own,first);
            first=null;multiple=false;
        }
        private void emit(Batch own,Song song){
            own.scanned++; all.scanned++;
            if (!all.matches(song)) return;
            own.streamedIds.add(song.id);
            // The first configured root supplies context for a file also listed in another root.
            all.insert(song);
        }
    }

    private void enqueueChild(Folder parent, String id, String key, String name, ArrayDeque<Folder> queue,
                              Set<String> scheduled) {
        if (!(settings.driveRecursive || parent.depth == 0) || scheduled.contains(id)) return;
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
                : friendlyError(failure,true));
    }

    private void loadDriveApi(Folder root, DriveSource source, DriveResults driveResults, Batch batch,boolean privateFolder) throws Exception {
        ArrayDeque<Folder> folders = new ArrayDeque<>();
        folders.add(root);
        Set<String> scheduled = new HashSet<>(); scheduled.add(root.id);
        while (!folders.isEmpty()) {
            NetClient.checkCancelled(cancelled);
            Folder folder = folders.removeFirst();
            String token = "";
            Set<String> tokens = new HashSet<>();
            try {
                do {
                    NetClient.checkCancelled(cancelled);
                    Map<String, String> headers = new HashMap<>();
                    if(privateFolder)headers.put("Authorization",DriveOAuth.authorization(appContext,source.id));
                    else headers.put("X-Goog-Api-Key", settings.driveApiKey.trim());
                    if (!folder.key.isEmpty()) headers.put("X-Goog-Drive-Resource-Keys", folder.id + "/" + folder.key);
                    String query = "'" + folder.id + "' in parents and trashed = false and not mimeType contains 'video/'";
                    String url = "https://www.googleapis.com/drive/v3/files?q=" + encode(query)
                            + "&supportsAllDrives=true&includeItemsFromAllDrives=true&pageSize=1000&orderBy=modifiedTime%20desc"
                            + "&fields=" + encode("nextPageToken,incompleteSearch,files(id,name,mimeType,size,md5Checksum,createdTime,modifiedTime,resourceKey,capabilities(canDownload),properties)")
                            + (token.isEmpty() ? "" : "&pageToken=" + encode(token));
                    JSONObject response = new JSONObject(getText(url,headers,JSON_LIMIT));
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
                                    file.optString("name", "").trim(), folders, scheduled);
                        } else {
                            Song song = driveSong(file);
                            if (song != null) {
                                attachDriveContext(song, source, folder);
                                driveResults.add(batch, song);
                            }
                        }
                    }
                    if (response.optBoolean("incompleteSearch")) batch.warn(AppText.source_repository_attach_drive_context);
                    token = response.optString("nextPageToken", "");
                    if (!token.isEmpty() && !tokens.add(token)) throw new UserMessage.Io(AppText.source_repository_attach_drive_context_2);
                } while (!token.isEmpty());
            } catch (Exception failure) { driveFailure(batch, failure); }
            finally { driveResults.finishFolder(batch); }
        }
        if (batch.note.isEmpty()) batch.note = AppText.source_repository_load_drive_api;
    }

    public static Song driveSong(JSONObject value) {
        String id = value.optString("id", ""), name = value.optString("name", "").trim();
        String mime = normalizedMime(value.optString("mimeType", ""));
        if (!DRIVE_ID.matcher(id).matches() || name.isEmpty() || !(isAudio(name, mime) || CompressedFile.is(name,mime))) return null;
        JSONObject capabilities = value.optJSONObject("capabilities");
        if (capabilities != null && capabilities.has("canDownload") && !capabilities.optBoolean("canDownload")) return null;
        Song song = new Song();
        song.source = "drive"; song.driveId = id; song.fileName = name; song.title = stripExtension(name);
        JSONObject properties = value.optJSONObject("properties");
        if (properties != null) {
            String title = properties.optString("title", "").trim();
            if (!title.isEmpty()) song.title = title;
            song.artist = properties.optString("artist", "").trim();
            song.album = Song.albumLabel(properties.optString("album", ""));
            song.durationMs = sourceDuration(properties);
        }
        song.resourceKey = value.optString("resourceKey", "");
        String md5 = value.optString("md5Checksum", "").toLowerCase(Locale.ROOT);
        if (HEX_32.matcher(md5).matches()) song.md5 = md5;
        String modified = value.optString("modifiedTime", "");
        song.revision = !song.md5.isEmpty() ? song.md5 : modified.isEmpty() ? "" : shortHash(modified);
        song.id = "g:" + id + (song.revision.isEmpty() ? "" : ":" + song.revision);
        song.mime = guessMime(name, mime.startsWith("audio/") ? mime : "audio/mpeg");
        if(CompressedFile.is(name,mime)){song.mime=CompressedFile.guessedMime(name,mime);song.durationMs=0;}
        song.applyDriveDate(parseDate(value.optString("createdTime", "")));
        long changed = plausibleTimestamp(parseDate(modified));
        if (changed > 0 && changed <= System.currentTimeMillis() + 300000L) {
            song.driveModifiedDate = changed;
            if (song.date <= 0) {
                song.date = changed;
                song.dateKind = "drive-modified";
            }
        }
        song.size = Math.max(0, value.optLong("size", 0));
        song.url = driveDownloadUrl(id, song.resourceKey);
        fillArtist(song);
        return song;
    }

    private void loadPublicDrive(Folder root, DriveSource source, DriveResults driveResults, Batch batch) throws Exception {
        ArrayDeque<Folder> folders = new ArrayDeque<>(); folders.add(root);
        Set<String> scheduled = new HashSet<>(); scheduled.add(root.id);
        boolean extended = false;
        while (!folders.isEmpty()) {
            NetClient.checkCancelled(cancelled);
            Folder folder = folders.removeFirst();
            try {
                String url = "https://drive.google.com/drive/folders/" + folder.id
                        + (folder.key.isEmpty() ? "" : "?resourcekey=" + encode(folder.key));
                JSONArray data = parsePublicDriveFolder(fetch(url, HTML_LIMIT));
                NetClient.checkCancelled(cancelled);
                JSONArray rows = data.optJSONArray(0);
                if (rows == null) throw new UserMessage.Io(AppText.source_repository_load_public_drive);
                batch.successfulPages++;
                // Public HTML is not a stable API and may contain just one page.
                boolean truncated = rows.length() >= 50 || (data.length() > 1 && !data.isNull(1));
                Set<String> seen = new HashSet<>();
                for (int index = 0; index < rows.length(); index++) {
                    if ((index & 63) == 0) NetClient.checkCancelled(cancelled);
                    JSONArray row = rows.optJSONArray(index);
                    if (row == null || row.length() < 4) continue;
                    String id = row.optString(0, ""), name = row.optString(2, "").trim(), mime = row.optString(3, "");
                    if (!DRIVE_ID.matcher(id).matches() || !seen.add(id)) continue;
                    if (FOLDER_MIME.equals(mime)) {
                        enqueueChild(folder, id, "", name, folders, scheduled);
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
                        driveResults.add(batch, song);
                    }
                }
                if (truncated) {
                    extended = true;
                    extendPublicFolder(folder, source, driveResults, batch, folders, scheduled, seen);
                }
            } catch (Exception failure) { driveFailure(batch, failure); }
            finally { driveResults.finishFolder(batch); }
        }
        if (!extended && batch.note.isEmpty()) batch.warn(AppText.source_repository_attach_drive_context_4);
    }

    // The ordinary folder page is a name-sorted preview. The public embedded list
    // also exposes rows outside that preview, but only with day-level dates.
    private void extendPublicFolder(Folder folder, DriveSource source, DriveResults driveResults, Batch batch,
                                    ArrayDeque<Folder> folders, Set<String> scheduled, Set<String> seen) throws Exception {
        String url = "https://drive.google.com/embeddedfolderview?id=" + encode(folder.id) + "&hl=en"
                + (folder.key.isEmpty() ? "" : "&resourcekey=" + encode(folder.key));
        Set<String> missing = new HashSet<>(seen);
        NetClient.CatalogReader scan = input -> {
            try (org.jsoup.parser.StreamParser parser = new org.jsoup.parser.StreamParser(
                    org.jsoup.parser.Parser.htmlParser()).parse(input, url)) {
                Element entry;
                while ((entry = parser.selectNext(".flip-entry[id^=entry-]")) != null) {
                    NetClient.checkCancelled(cancelled);
                    entry.remove();
                    String id = entry.id().substring(6);
                    if (!DRIVE_ID.matcher(id).matches()) continue;
                    missing.remove(id);
                    if (!seen.add(id)) continue; // retain exact timestamps and sizes from the preview
                    Element link = entry.selectFirst("a[href]"), title = entry.selectFirst(".flip-entry-title");
                    if (link == null || title == null) { batch.warn(AppText.source_repository_attach_drive_context_3); continue; }
                    String href = link.attr("href"), name = title.text(), key = queryValue(href, "resourcekey");
                    if (href.contains("/folders/" + id)) {
                        enqueueChild(folder, id, key, name, folders, scheduled);
                        continue;
                    }
                    Element icon = entry.selectFirst("img[src*=/type/]");
                    String type = icon == null ? "" : icon.attr("src");
                    String mime = type.contains("/type/") ? type.substring(type.indexOf("/type/") + 6) : "";
                    Song song = driveSong(new JSONObject().put("id", id).put("name", name)
                            .put("mimeType", mime).put("resourceKey", key));
                    if (song == null) continue;
                    Element label = entry.selectFirst(".flip-entry-last-modified");
                    if (label != null) applyEmbeddedDay(song, label.text());
                    if (song.date <= 0) batch.warn(AppText.source_repository_attach_drive_context_3);
                    attachDriveContext(song, source, folder);
                    driveResults.add(batch, song);
                }
            }
        };
        if (appContext == null) scan.read(new java.io.StringReader(fetch(url, Integer.MAX_VALUE)));
        else NetClient.streamCatalog(url, () -> cancelled.getAsBoolean() || !searchNetworkBlockedReason().isEmpty(), scan);
        if (!missing.isEmpty()) batch.warn(AppText.source_repository_attach_drive_context_3);
    }

    // Anonymous English Drive lists use Pacific calendar days. Preserve the
    // interval instead of claiming an exact instant or a creation timestamp.
    static void applyEmbeddedDay(Song song, String text) {
        ZoneId zone = ZoneId.of("America/Los_Angeles");
        LocalDate today = LocalDate.now(zone);
        String value = text.replace('\u202f', ' ').replace('\u00a0', ' ').trim();
        if (value.matches("(?i)[0-9]{1,2}:[0-5][0-9] [ap]m")) value = today.toString();
        if (value.matches("[A-Za-z]{3} [0-9]{1,2}")) value += ", " + today.getYear();
        try {
            LocalDate day = value.equals(today.toString()) ? today : LocalDate.parse(value,
                    DateTimeFormatter.ofPattern("MMM d, uuuu", Locale.US)
                            .withResolverStyle(java.time.format.ResolverStyle.STRICT));
            if (day.isAfter(today)) return;
            song.date = day.atStartOfDay(zone).toInstant().toEpochMilli();
            song.dateEnd = Math.min(System.currentTimeMillis(), day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() - 1);
            song.dateKind = "drive-modified-day";
        } catch (DateTimeParseException ignored) { /* Unknown labels remain undated. */ }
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

    /** Use ShirBot's currently advertised public download entry point.
     * Keep the stored identity URL unchanged for inventory/metadata joins. */
    static String publicTransfer(Song song,BooleanSupplier cancelled) throws IOException {
        if(BuildConfig.PERSONAL_EDITION || !"bot".equals(song.source))return transferAddress(song);
        song.normalizeBotLink();
        if(song.botIdentity.isEmpty()&&song.botRevision.isEmpty()&&!song.url.equals(botPage(song.id))
                &&driveFileId(song.url).isEmpty())return transferAddress(song);
        if(botPage(song.id).isEmpty())throw new IOException("Invalid ShirBot serial");
        long bucket=Long.parseLong(song.id.substring(2))%64;
        String data=NetClient.getText(BOT+"r2/"+bucket+".json",Collections.emptyMap(),512*1024,cancelled);
        try{
            JSONObject part=new JSONObject(data);
            if(song.botIdentity.isEmpty()&&(song.botRevision.isEmpty()||!song.botRevision.equals(part.optString("revision")))){
                // The site may reassign a serial. Refresh the revision only after
                // rechecking its title and artist against the current public index.
                JSONObject index=new JSONObject(NetClient.getText(BOT+"search-index.json",Collections.emptyMap(),JSON_LIMIT,cancelled));
                return publicEntry(revalidateBot(song,index),part);
            }
            return publicEntry(song,part);
        }
        catch(org.json.JSONException invalid){throw new DownloadFailurePolicy.TechnicalException("source","Invalid ShirBot data",invalid);}
    }
    static Song revalidateBot(Song saved,JSONObject index) throws org.json.JSONException,IOException{
        JSONArray rows=index.getJSONArray("songs"),artists=index.getJSONArray("artists");
        for(int i=0;i<rows.length();i++){
            JSONArray row=rows.getJSONArray(i);
            if(!saved.id.equals("s:"+row.getString(0)))continue;
            Song current=botSong(new JSONObject().put("serial",row.getString(0)).put("name",row.getString(1))
                    .put("singer",artists.getJSONArray(row.getInt(3)).getString(0))
                    .put("botArchiveKey","shirbot_row_"+row.getString(0)).put("botRevision",index.getString("revision")));
            if(current!=null&&!saved.recordingKey().isEmpty()&&saved.recordingKey().equals(current.recordingKey()))return current;
            break;
        }
        throw new DownloadFailurePolicy.TechnicalException("source","ShirBot serial reassigned or removed");
    }
    static String publicEntry(Song song,JSONObject shard) throws IOException {
        if(botPage(song.id).isEmpty())throw new IOException("Invalid ShirBot serial");
        JSONArray row=shard.optJSONArray(song.id.substring(2));
        if(row==null||!row.optString(0).matches("[0-9a-f]{32}")
                ||(song.botIdentity.isEmpty()?song.botRevision.isEmpty()||!song.botRevision.equals(shard.optString("revision"))
                :!song.botIdentity.equals(row.optString(0))))throw new DownloadFailurePolicy.TechnicalException("source","ShirBot entry changed");
        if(row.length()>=2&&row.optString(1).matches("[0-9a-f]{32}"))
            return "https://media.shir-bot.ze-kal.top/download/"+row.optString(1)+".mp3";
        if(row.length()==3&&row.isNull(1)&&DRIVE_ID.matcher(row.optString(2)).matches())
            return "https://drive.google.com/uc?export=download&id="+encode(row.optString(2));
        throw new DownloadFailurePolicy.TechnicalException("source","No published ShirBot transfer");
    }
    static String transferAddress(Song song) {
        if(!"bot".equals(song.source))return song.url;
        String id=driveFileId(song.url);
        if(id.isEmpty())return song.url;
        if(!song.driveId.isEmpty()&&!id.equals(song.driveId))
            throw new IllegalArgumentException("ShirBot Drive identity mismatch");
        String key=song.resourceKey.isEmpty()?queryValue(song.url,"resourcekey"):song.resourceKey;
        return "https://drive.google.com/uc?export=download&id="+encode(id)
                +(key.isEmpty()?"":"&resourcekey="+encode(key));
    }

    static String botPage(String id) {
        if(BuildConfig.PERSONAL_EDITION)return "";
        if(id==null||!BOT_ID.matcher(id).matches())return "";
        return "https://shir-bot.ze-kal.top/song/"+id.substring(2)+"/";
    }

    static String driveViewer(String address) {
        String id=driveFileId(address);
        if(id.isEmpty())return "";
        String key=queryValue(address,"resourcekey");
        if(!key.isEmpty()&&!key.matches("[A-Za-z0-9_-]{1,200}"))return "";
        return "https://drive.google.com/file/d/"+id+"/view"+(key.isEmpty()?"":"?resourcekey="+key);
    }

    public static String driveFileId(String address) {
        try {
            URL url = new URL(address);
            if (!"drive.google.com".equalsIgnoreCase(url.getHost()) && !"drive.usercontent.google.com".equalsIgnoreCase(url.getHost())) return "";
            Matcher match = DRIVE_FILE_PATH.matcher(url.getPath());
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
        try { return LocalDate.parse(text).atStartOfDay(PUBLIC_CALENDAR_ZONE).toInstant().toEpochMilli(); } catch (DateTimeParseException ignored) {}
        try { return LocalDate.parse(text, DateTimeFormatter.ofPattern("d/M/uuuu").withResolverStyle(java.time.format.ResolverStyle.STRICT))
                .atStartOfDay(PUBLIC_CALENDAR_ZONE).toInstant().toEpochMilli(); } catch (DateTimeParseException ignored) {}
        try { return LocalDate.parse(text, DateTimeFormatter.ofPattern("d.M.uuuu").withResolverStyle(java.time.format.ResolverStyle.STRICT))
                .atStartOfDay(PUBLIC_CALENDAR_ZONE).toInstant().toEpochMilli(); } catch (DateTimeParseException ignored) {}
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
            String name=URLDecoder.decode(path.substring(path.lastIndexOf('/') + 1).replace("+", "%2B"), "UTF-8");
            return CompressedFile.is(name,"")?name:stripExtension(name);
        } catch (Exception ignored) { return ""; }
    }

    private static String stripExtension(String name) { if(CompressedFile.is(name,""))return CompressedFile.strip(name); return name.replaceFirst("(?i)\\.(mp3|m4a|aac|flac|ogg|opus|wav)$", "").trim(); }

    private static void fillArtist(Song song) {
        int separator = song.title.indexOf(" - ");
        if (song.artist.isEmpty() && separator > 0) song.artist = song.title.substring(0, separator).trim();
    }

    private static void rememberPublishedFields(Song song){
        long now=System.currentTimeMillis();
        if(song.durationMs>0)song.recordEvidence("durationMs",song.durationMs,"provider-catalog-metadata",now);
        if(song.size>0){
            song.sizeCheckedAt=now;song.fileInfoMethod="provider-catalog-metadata";
            song.recordEvidence("size",song.size,song.fileInfoMethod,now);
        }
    }

    private static void readTrackDetails(Song song, Element container, Element track, Element audio) {
        String title = track == null ? "" : track.attr("data-title").trim();
        if (!title.isEmpty()) song.title = title;
        else if (song.title.isEmpty()) song.title = detail(container, track, audio, "title", ".song-title, .track-title, [itemprop=name]");
        if (song.artist.isEmpty()) song.artist = detail(container, track, audio, "artist",
                "[itemprop=byArtist], .song-artist, .track-artist, .song-singer");
        if (song.album.isEmpty()) song.album = Song.albumLabel(detail(container, track, audio, "album", "[itemprop=inAlbum], .track-album"));
        if (song.durationMs <= 0) {
            for(Element element:new Element[]{track,audio,container}){
                if(element==null)continue;
                String ms=element.attr("data-duration-ms").trim();
                if(!ms.isEmpty())try{long n=Long.parseLong(ms);if(n>0&&n<=86400000L){song.durationMs=n;break;}}catch(NumberFormatException ignored){}
                long declared=trackDuration(element.attr("data-duration-seconds").trim());
                if(declared>0){song.durationMs=declared;break;}
            }
            if(song.durationMs<=0)song.durationMs=trackDuration(detail(container, track, audio, "duration", "[itemprop=duration], .track-duration"));
            if(song.durationMs<=0 && ("nigun".equals(song.source)||"news".equals(song.source)))song.durationMs=nigunPublishedDuration(container);
        }
        // Only explicitly byte-valued fields can supply an exact file length.
        for(Element element:new Element[]{track,audio,container}) {
            if(element==null)continue;
            for(String attr:new String[]{"data-size-bytes","data-file-size-bytes"}) {
                String size=element.attr(attr).trim();
                if(song.size==0&&!size.isEmpty()&&size.matches("[0-9]{1,15}"))try{song.size=Long.parseLong(size);}catch(NumberFormatException ignored){}
            }
        }
        // Nigun uses one audio item per card. Explicit byte counts may be
        // attached to a nested metadata span rather than the play button.
        if(song.size==0&&("nigun".equals(song.source)||"news".equals(song.source))){
            Set<Long> exactBytes=new HashSet<>();
            for(Element field:container.select("[data-size-bytes],[data-file-size-bytes]")){
                for(String attribute:new String[]{"data-size-bytes","data-file-size-bytes"}){
                    String value=field.attr(attribute).trim();
                    if(value.matches("[0-9]{1,15}"))try{
                        long bytes=Long.parseLong(value);if(bytes>0)exactBytes.add(bytes);
                    }catch(NumberFormatException ignored){}
                }
            }
            if(exactBytes.size()==1)song.size=exactBytes.iterator().next();
        }
        if(song.sizeEstimate==0)song.sizeEstimate=CatalogAnalysis.publishedSize(detail(container,track,audio,"file-size","[itemprop=contentSize], .file-size"));
        if(song.catalogSize()==0&&"nigun".equals(song.source))song.sizeEstimate=CatalogAnalysis.publishedSize(container.text());
    }

    private static final Pattern FRACTIONAL_TIME=Pattern.compile("^(\\d{1,4}):([0-5]\\d)[:.](\\d{3})$");
    private static final Pattern CLOCK_TIME=Pattern.compile("^(?:(\\d{1,2}):)?(\\d{1,4}):([0-5]\\d)$");
    private static final Pattern DURATION_TEXT=Pattern.compile("(?:⏱|משך(?: השמע)?\\s*[:：]?|אורך(?: השמע)?\\s*[:：]?)\\s*(\\d{1,4}:\\d{2}(?:[:.]\\d{3}|:\\d{2})?)(?![:.\\d])");
    private static final Pattern DRIVE_FILE_PATH=Pattern.compile("/file/d/([A-Za-z0-9_-]{10,200})(?:/|$)");
    private static final Pattern TIME_MARKS=Pattern.compile("[\\u200e\\u200f\\u061c\\u202a-\\u202e\\u2066-\\u2069\\ufe0f\\u200b]");
    private static final Pattern TIME_SPACES=Pattern.compile("\\s*([:.])\\s*");
    private static String durationLabel(String value){
        if(value.isEmpty())return "";
        String clean=TIME_MARKS.matcher(value).replaceAll("").replace('\u00a0',' ').trim();
        return TIME_SPACES.matcher(clean).replaceAll("$1");
    }
    // Scope to the exact audio card. Only explicit duration attributes,
    // duration-labelled elements and labelled visible clock values qualify.
    static long nigunPublishedDuration(Element card){
        Set<Long> machine=new HashSet<>(),visible=new HashSet<>();
        for(Element e:card.select("[data-duration-ms],[data-duration-seconds],[data-duration],[itemprop=duration],.track-duration,.song-duration,.duration,.durchip,.mdur")){
            if(e.hasAttr("data-duration-ms"))try{
                long ms=Long.parseLong(e.attr("data-duration-ms").trim());
                if(ms>0&&ms<=86400000L)machine.add(ms);
            }catch(NumberFormatException ignored){}
            for(String field:new String[]{"data-duration-seconds","data-duration"}){
                long n=trackDuration(durationLabel(e.attr(field)));if(n>0)machine.add(n);
            }
            if(e.is("[itemprop=duration],.track-duration,.song-duration,.duration,.durchip,.mdur")){
                String value=e.hasAttr("content")?e.attr("content"):e.hasAttr("datetime")?e.attr("datetime"):e.text();
                long n=trackDuration(durationLabel(value));if(n>0)visible.add(n);
            }
        }
        Matcher m=DURATION_TEXT.matcher(durationLabel(card.text()));
        Pattern labelled=m.pattern();
        while(m.find()){long n=trackDuration(m.group(1));if(n>0)visible.add(n);}
        for(Element field:card.select("[title],[aria-label]")){
            for(String attribute:new String[]{"title","aria-label"}){
                String text=field.attr(attribute);
                if(text.indexOf(':')<0)continue;
                Matcher label=labelled.matcher(durationLabel(text));
                while(label.find()){long n=trackDuration(label.group(1));if(n>0)visible.add(n);}
            }
        }
        Set<Long> selected=machine.isEmpty()?visible:machine;
        if(selected.isEmpty())return 0;
        long lo=java.util.Collections.min(selected),hi=java.util.Collections.max(selected);
        return hi-lo<=1000?hi:0;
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

    static long sourceDuration(JSONObject value) {
        long millis=value.optLong("durationMs",value.optLong("duration_ms",0));
        if(millis>0&&millis<=86400000L)return millis;
        long seconds=trackDuration(value.optString("durationSeconds",value.optString("duration_seconds","")));
        return seconds>0?seconds:trackDuration(value.optString("duration",""));
    }

    private static long trackDuration(String value) {
        if(value==null||value.isEmpty())return 0;
        try {
            value=value.trim();
            double seconds;
            if(value.startsWith("PT"))seconds=java.time.Duration.parse(value).toMillis()/1000.0;
            else {
                Matcher fractional=FRACTIONAL_TIME.matcher(value);
                Matcher clock=CLOCK_TIME.matcher(value);
                if(fractional.matches())seconds=Long.parseLong(fractional.group(1))*60+Long.parseLong(fractional.group(2))+Long.parseLong(fractional.group(3))/1000.0;
                else if(clock.matches()&&(clock.group(1)==null||Long.parseLong(clock.group(2))<60))
                    seconds=(clock.group(1)==null?0:Long.parseLong(clock.group(1))*3600)+Long.parseLong(clock.group(2))*60+Long.parseLong(clock.group(3));
                else if(value.matches("[0-9]+(?:\\.[0-9]+)?"))seconds=Double.parseDouble(value);
                else return 0;
            }
            return seconds>0&&seconds<=86400?Math.round(seconds*1000):0;
        }catch(RuntimeException invalid){return 0;}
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
        String archive=CompressedFile.guessedMime(name,fallback);if(!archive.isEmpty())return archive;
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

    static String shortHash(String value) {
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(24);
            for (int index = 0; index < 12; index++) result.append(String.format(Locale.ROOT, "%02x", bytes[index] & 0xff));
            return result.toString();
        } catch (Exception impossible) { throw new IllegalStateException(impossible); }
    }

    static String friendlyError(Exception error,boolean drive) {
        if (error instanceof NetClient.HttpFailure) {
            int code = ((NetClient.HttpFailure) error).status;
            if (drive && (code == 401 || code == 403)) return AppText.source_repository_friendly_error;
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
