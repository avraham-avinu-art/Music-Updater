package com.musicupdater.app;

import android.content.Context;
import org.json.JSONObject;
import java.io.File;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** One update pipeline shared by immediate foreground actions and scheduled work. */
public final class SyncSession {
    public enum Outcome { SUCCESS, RETRY, FAILURE }
    public interface Progress { void update(String message, int progress); }
    private final Context ctx;
    private final Store store;
    private volatile String mode;
    private final String songId;
    private volatile boolean preparedMetadata,preparedDownload;
    synchronized boolean requestPreparedDownload(){if(!preparedMetadata||!"refresh".equals(mode)||aborted)return false;preparedDownload=true;return true;}
    boolean isPreparedMetadata(){return preparedMetadata;}
    boolean preparedDownloadQueued(){return preparedMetadata&&preparedDownload;}
    private final List<String> selectedIds;
    private final BooleanSupplier externalCancelled;
    private final Progress observer;
    private final long generation;
    private final Object lifecycle = new Object();
    private volatile long nextConditionsCheck;
    private long nextFreshCheck;
    private static final long PREPARED_CATALOG_MAX_AGE_MS = TimeUnit.MINUTES.toMillis(10);
    private static final long NOTIFICATION_INTERVAL_MS = TimeUnit.SECONDS.toMillis(5);
    private long lastNotificationAt = -1;
    private String lastNotificationMessage = "";
    private int lastNotificationProgress = -1;
    private volatile DownloadEngine engine;
    private volatile PrefetchedDownload prefetched;
    private volatile SearchSizeResolver searchSizes;
    private volatile boolean ownsLock, aborted, localCatalogPhase;
    private String originalPreparationKey;
    private volatile String conditionReason = "";
    private AppSettings settings;
    private String origin = "sync";
    private long duplicateRetryId, failureRetryId, filteredRetryId;
    private int done, total;
    private String driveViewer="",botId="";

    public SyncSession(Context context, String mode, String songId,
                       BooleanSupplier externalCancelled, Progress observer) {
        this(context, mode, songId, Collections.emptyList(), externalCancelled, observer);
    }
    public SyncSession(Context context, String mode, String songId, List<String> selectedIds,
                       BooleanSupplier externalCancelled, Progress observer) {
        String requestedMode = mode == null ? "auto" : mode;
        if (!java.util.Arrays.asList("auto", "sync", "refresh", "download", "selected", "index", "referenceIndex", "search", "searchSelected",
                "duplicateRetry", "failureRetry", "filteredRetry").contains(requestedMode))
            throw new UserMessage.Input(AppText.sync_invalid_action);
        if ("searchSelected".equals(requestedMode)) this.selectedIds=DownloadSelection.validateCatalogSelection(selectedIds);
        else if ("selected".equals(requestedMode)) this.selectedIds = DownloadSelection.validate(selectedIds);
        else {
            if (selectedIds != null && !selectedIds.isEmpty())
                throw new UserMessage.Input(AppText.sync_session_illegal_argument_exception);
            this.selectedIds = "download".equals(requestedMode)
                    ? DownloadSelection.validate(Collections.singletonList(songId)) : Collections.emptyList();
        }
        ctx = context.getApplicationContext(); store = Store.get(ctx);
        this.mode = requestedMode;
        this.songId = ("search".equals(requestedMode) || "searchSelected".equals(requestedMode))
                ? SongSearch.validateRequestKey(songId) : songId == null ? "" : songId;
        this.externalCancelled = externalCancelled;
        this.observer = observer;
        generation = App.CANCEL_GENERATION.get();
    }
    private boolean cancelled() {
        if (aborted || externalCancelled.getAsBoolean() || Thread.currentThread().isInterrupted()
                || generation != App.CANCEL_GENERATION.get()) return true;
        // A search is a local database operation, optionally enriched online.
        // Network/charging/quota conditions may stop enrichment, never the search
        // session itself. Explicit stop, interruption and generation still cancel.
        if ("search".equals(mode)||localCatalogPhase) return false;
        // Catalog fetches, file hashing and indexing use the same cancellation
        // boundary. A changed user condition stops them with its actual reason.
        long now = android.os.SystemClock.elapsedRealtime();
        if (settings != null && now >= nextConditionsCheck) {
            nextConditionsCheck = now + 2_000;
            conditionReason = "auto".equals(mode) && !settings.automaticAllowed(java.time.LocalDateTime.now())
                    ? AppText.sync_session_cancelled
                    : UpdateConditions.blockedReason(ctx, settings, "index".equals(mode)||"referenceIndex".equals(mode));
        }
        return !conditionReason.isEmpty();
    }
    private void check() throws InterruptedException {
        if (cancelled()) throw new InterruptedException(AppText.sync_stopped);
    }
    public void abort() {
        synchronized (lifecycle) {
            aborted = true;
            SearchSizeResolver sizes = searchSizes;
            if (sizes != null) sizes.cancel();
            UpdatePause.wakeWaiters();
            // Keep the ownership check atomic with releasing SYNC_LOCK. An old
            // service's late cleanup must never cancel a newer HTTPS session.
            if (ownsLock) NetClient.cancelActive();
            DownloadEngine active = engine;
            if (active != null) active.abort();
            PrefetchedDownload queued=prefetched;if(queued!=null)queued.stop();
        }
    }
    static String initialMessage(String mode) {
        if ("search".equals(mode)) return AppText.sync_session_initial_message;
        if ("refresh".equals(mode)) return AppText.sync_session_initial_message_2;
        if ("referenceIndex".equals(mode)) return AppText.reference_scan_title;
        if ("index".equals(mode)) return AppText.sync_session_initial_message_3;
        if (java.util.Arrays.asList("download", "selected", "searchSelected", "duplicateRetry", "failureRetry", "filteredRetry").contains(mode))
            return AppText.sync_session_initial_message_4;
        return AppText.sync_start;
    }
    public Outcome run() {
        boolean scheduled = "auto".equals(mode);
        synchronized (App.SETTINGS_LOCK) {
            // A late task from a stopped service must not take the lock or
            // overwrite state belonging to a newly accepted request.
            if (aborted || externalCancelled.getAsBoolean() || Thread.currentThread().isInterrupted()
                    || generation != App.CANCEL_GENERATION.get()) return Outcome.SUCCESS;
            settings = AppSettings.load(ctx);
            if(scheduled)BotRangePolicy.enforceVerifiedDates(store,settings);
            // Capture the saved policy before converting Hebrew-month/recent ranges
            // into the fixed range used by this individual session.
            originalPreparationKey=preparationKey(store,settings);
            settings.manualNetwork=!scheduled;
            localCatalogPhase="refresh".equals(mode)||"sync".equals(mode);
            if (!settings.newOnly() && !"range".equals(settings.dateMode) && !"recent".equals(settings.dateMode)) {
                // Keep this session's inclusive range stable even if a fresh-items poll crosses midnight.
                java.time.LocalDate today = java.time.LocalDate.now();
                settings.dateFrom = settings.rangeStart(today, java.time.ZoneId.systemDefault()).toString();
                settings.dateTo = today.toString(); settings.dateMode = "range";
                if(scheduled)BotRangePolicy.enforceVerifiedDates(store,settings);
            }
            if (scheduled && (!settings.autoEnabled || !settings.automaticAllowed(java.time.LocalDateTime.now())
                    || !UpdateConditions.blockedReason(ctx, settings, false).isEmpty())) return Outcome.SUCCESS;
            App.prepareData(ctx);
            // A reserved manual request has priority until its service acquires
            // the session lock; it must not silently lose a dispatch race.
            if (scheduled && ManualUpdateService.isRequested()) return Outcome.RETRY;
            if (!App.SYNC_LOCK.tryLock()) return Outcome.RETRY;
            ownsLock = true;
            App.running = true;
            UpdatePause.begin(mode);
        }
        boolean quota = false, failed = false, completed = false;
        int added = 0, duplicates = 0, errors = 0, sourceErrors = 0;
        try {
            if ("search".equals(mode)) {
                synchronized(store) {
                    if(cancelled())return Outcome.SUCCESS;
                    if (!store.searchRunning(songId)) store.beginSearch(songId);
                }
                store.state("lastSearchAttempt", Long.toString(System.currentTimeMillis()));
                SearchSizeResolver.cancelCurrent();
                if (settings.lookupSearchSizes) searchSizes = SearchSizeResolver.begin(ctx, store, settings, songId);
            } else if(!localIndexMode(mode))store.state("searchSelected".equals(mode)?"lastSearchDownloadAttempt":"lastAttempt", Long.toString(System.currentTimeMillis()));
            state("starting", initialMessage(mode), 0, true);
            check();
            if(localCatalogPhase){
                String blocked=UpdateConditions.blockedReason(ctx,settings,false);
                if(blocked.isEmpty()&&store.remainingGeneralBytes(settings)<=0)blocked=AppText.sync_session_state_6;
                if(!blocked.isEmpty()&&preparedCatalogMatches(store,originalPreparationKey)){
                    int count=store.catalogSummary(settings).optInt("eligibleCount");
                    String message=AppText.format(AppText.sync_local_catalog_waiting,count,blocked);
                    state("waiting",message,100,false,message);completed=true;return Outcome.SUCCESS;
                }
            }
            origin = "auto".equals(mode) ? "auto" : "searchSelected".equals(mode)
                    ? SongSearch.isDateRequest(songId) ? "dateSearch" : "nameSearch" : "sync";
            Song journalSong = null;
            if ("duplicateRetry".equals(mode)) {
                duplicateRetryId = Long.parseLong(songId);
                DuplicateLog event = store.duplicateEvent(duplicateRetryId);
                if (event == null) throw new UserMessage.Input(AppText.main_activity_publish_2);
                String blocked = event.retryBlockedReason(settings);
                if (!blocked.isEmpty()) throw new IllegalArgumentException(blocked);
                journalSong = event.snapshotSong(); origin = event.origin;
            } else if ("failureRetry".equals(mode)) {
                failureRetryId = Long.parseLong(songId);
                FailureLog event = store.failureEvent(failureRetryId);
                if (event == null) throw new UserMessage.Input(AppText.main_activity_publish_2);
                String blocked = event.retryBlockedReason(settings);
                if (!blocked.isEmpty()) throw new IllegalArgumentException(blocked);
                journalSong = event.snapshotSong(); origin = event.origin;
            } else if ("filteredRetry".equals(mode)) {
                filteredRetryId = Long.parseLong(songId);
                FilteredLog event = store.filteredEvent(filteredRetryId);
                if (event == null) throw new UserMessage.Input(AppText.main_activity_publish_2);
                String blocked = event.retryBlockedReason(settings);
                if (!blocked.isEmpty()) throw new IllegalArgumentException(blocked);
                journalSong = event.snapshotSong(); origin = event.origin;
            }
            if(journalSong!=null&&!settings.acceptsFile(journalSong))throw new UserMessage.Input(AppText.archives_disabled);
            if (journalSong != null) { store.ensureRetrySong(journalSong); store.resetTechnicalFailures(journalSong.id); }
            boolean nameSearchDownload = "nameSearch".equals(origin);
            Storage storage = new Storage(ctx, store, settings, nameSearchDownload);
            List<String> acceptedSelection = new ArrayList<>();
            // Freeze the admitted IDs in small chunks, rather than keeping a
            // full second catalog of Song objects in RAM for a large selection.
            for(int from=0;from<selectedIds.size();from+=256){
                check();
                for(Song song:selectionCandidates(selectedIds.subList(from,Math.min(from+256,selectedIds.size())))){
                    storage.albums.include(song);
                    acceptedSelection.add(song.id);store.resetTechnicalFailures(song.id);
                }
            }
            // Recover old sessions only after freezing which explicit ids were eligible.
            // A queued/downloading row must not enter this request merely because recovery reset it.
            store.recoverInterrupted();
            DownloadEngine.cleanInterrupted(ctx);
            if ("referenceIndex".equals(mode)) {
                state("indexing",AppText.reference_scan_title,0,true);
                Storage.IndexResult result=storage.indexReference(store.readState("referenceTreeUri",""),this::cancelled,
                        message->state("indexing",message,0,true));
                String summary=AppText.format(AppText.reference_scan_complete,result.accepted,result.failed);
                if(result.incomplete)summary+=AppText.sync_session_state_5;
                store.state("referenceLastScan",Long.toString(System.currentTimeMillis()));
                store.state("referenceLastCount",Integer.toString(result.accepted));
                store.state("referenceLastResult",summary);
                store.prepareDuplicateLookup(this::cancelled);
                store.updateCatalog(()->precheckDuplicates(storage,new DuplicateDetector(store,storage,settings,this::cancelled),store.candidates(settings,"","auto".equals(mode))));
                state(result.incomplete || result.failed > 0 ? "partial" : "done",summary,100,false);completed=true;return Outcome.SUCCESS;
            }
            if (!"refresh".equals(mode) && !"search".equals(mode)) storage.cleanPending();
            if (mode.equals("index")) {
                state("indexing", AppText.sync_session_state, 0, true);
                Storage.IndexResult result = storage.index(this::cancelled, message -> state("indexing", message, 0, true), true);
                store.prepareDuplicateLookup(this::cancelled);
                store.state("preparedCatalogAt", "0");
                // A folder failure is reported only in libraryIndexSync.
                store.state("indexWarning","");
                // Reapply the saved local index to the current catalog, offline.
                store.updateCatalog(() -> precheckDuplicates(storage,
                        new DuplicateDetector(store, storage, settings, this::cancelled), store.candidates(settings, "","auto".equals(mode))));
                state("done", AppText.format(AppText.sync_index_complete, result.accepted, store.visibleLibrarySavedCount()) + (result.failed > 0 ? AppText.format(AppText.sync_index_unreadable, result.failed) : "") + (result.incomplete ? AppText.sync_session_state_5 : ""), 100, false);
                completed = true; return Outcome.SUCCESS;
            }
            if (!"search".equals(mode) && !localCatalogPhase && store.remainingGeneralBytes(settings) <= 0) {
                state("quota", AppText.sync_session_state_6, 0, false);
                completed = true; return Outcome.SUCCESS;
            }
            String catalogPurpose = "search".equals(mode) ? NetworkUsage.SEARCH : NetworkUsage.SCAN;
            java.util.function.Supplier<NetClient.Budget> catalogBudgets=()->new NetClient.Budget() {
                private Store.Reservation reservation;
                @Override public int reserve(int requested) {
                    reservation = store.reserve(requested, settings, catalogPurpose, "");
                    return reservation.amount;
                }
                @Override public void refund(int unused) { store.refund(reservation, unused); }
            };
            NetClient.setBudget(catalogBudgets.get());
            if ("search".equals(mode)) {
                state("searching", AppText.sync_search_active, 0, true);
                List<Song> pendingSearchRows=new ArrayList<>();
                long[] lastPublication={0};
                boolean[] hasPublishedRows={false};
                SourceRepository.Result search = new SourceRepository(ctx, settings, this::cancelled).parallelUpdates(catalogBudgets).searchStreamed(songId,
                        (sourceRows, statuses, activeLabel) -> {
                            if (cancelled()) return;
                            String message = activeLabel.isEmpty() ? AppText.sync_search_active
                                    : AppText.format(AppText.search_scanning_source, activeLabel);
                            pendingSearchRows.addAll(sourceRows);
                            long now=android.os.SystemClock.elapsedRealtime();
                            if(statuses!=null || pendingSearchRows.size()>=128 || (!hasPublishedRows[0]&&!pendingSearchRows.isEmpty()) || now-lastPublication[0]>=250) {
                                hasPublishedRows[0]|=!pendingSearchRows.isEmpty();
                                store.appendSearchResults(songId,pendingSearchRows,statuses,message);
                                if(searchSizes!=null)searchSizes.published(pendingSearchRows);
                                // Time spent waiting for Store or writing this batch must not
                                // force the very next result into a transaction of its own.
                                if(BuildConfig.DEBUG)android.util.Log.i("CatalogQA","SEARCH_WRITE rows="+pendingSearchRows.size()
                                        +" elapsedMs="+(android.os.SystemClock.elapsedRealtime()-now));
                                pendingSearchRows.clear();
                                lastPublication[0]=android.os.SystemClock.elapsedRealtime();
                            }
                            if (statuses != null) state("searching", message, 0, true);
                        });
                // A producer normally flushes on each terminal source status.
                // Keep any final partial batch even if no status callback follows.
                check();
                if(!pendingSearchRows.isEmpty()){
                    store.appendSearchResults(songId,pendingSearchRows,null,AppText.sync_search_active);
                    if(searchSizes!=null)searchSizes.published(pendingSearchRows);
                    pendingSearchRows.clear();
                }
                // Newest missing fields first, after online source discovery.
                if(searchSizes!=null)for(String id:store.searchMissingMetadataIds(songId,256))searchSizes.offer(id);
                int enabled = 0, usable = 0;
                for (int i = 0; i < search.statuses.length(); i++) {
                    String status = search.statuses.getJSONObject(i).optString("status");
                    if (!"disabled".equals(status)) enabled++;
                    if ("ok".equals(status) || "partial".equals(status)) usable++;
                    if ("error".equals(status) || "partial".equals(status)) sourceErrors++;
                }
                check();
                if (usable == 0 && store.remainingGeneralBytes(settings) <= 0) {
                    state("quota", AppText.sync_session_state_7, 0, false);
                    completed = true; return Outcome.SUCCESS;
                }
                if (enabled == 0) throw new UserMessage.Io(AppText.sync_session_state_8);
                if (usable == 0) throw new UserMessage.Io(AppText.sync_session_state_9);
                int found = store.visibleSearchCount(settings,songId);
                String summary = found > 0 ? AppText.format(AppText.sync_search_found, found)
                        : AppText.sync_session_state_12;
                if (sourceErrors > 0) summary += AppText.sync_session_state_13;
                state(sourceErrors > 0 ? "partial" : "done", summary, 100, false);
                completed = true; return Outcome.SUCCESS;
            }
            // Only a user-requested library scan traverses the destination.
            if (!"refresh".equals(mode)&&!"sync".equals(mode)) storage.root();
            store.prepareDuplicateLookup(this::cancelled);
            DuplicateDetector detector = new DuplicateDetector(store, storage, settings, this::cancelled);
            // A completed explicit scan already prepared the current catalog.
            // Reuse it for an immediate manual update instead of requesting every
            // source twice. A policy change or a stale/failed scan invalidates it.
            boolean reusePrepared = "sync".equals(mode) && preparedCatalogMatches(store, originalPreparationKey)
                    && store.catalogSummary(settings).optInt("eligibleCount")>0;
            if (reusePrepared) {
                // A user choosing to download the already displayed list must
                // not trigger another provider scan, even after a partial scan.
                nextFreshCheck = android.os.SystemClock.elapsedRealtime() + settings.scanIntervalMillis();
            }
            // Explicit selections never refresh providers.
            if (selectedIds.isEmpty() && journalSong == null && !reusePrepared) {
                store.state("preparedCatalogAt", "0");
                store.state("preparedCatalogLiveAt", "0");
                state("catalog", AppText.sync_session_state_14, 0, true);
                SourceRepository repository=new SourceRepository(ctx,settings,this::cancelled).parallelUpdates(catalogBudgets);
                boolean[] localPublished={false};
                SourceRepository.Result catalog = localCatalogPhase?repository.loadForUpdate(rows->{
                    check();
                    if(!rows.isEmpty()) {
                        store.updateCatalog(()->{
                            store.mergeLocalCatalog(rows);
                            precheckDuplicates(storage,detector,store.candidates(settings,"","auto".equals(mode)));
                        });
                        int count=store.catalogSummary(settings).optInt("eligibleCount");
                        state("catalog",AppText.format(AppText.sync_check_updates,count),0,true);
                        localPublished[0]=true;
                    }
                },rows->{
                    check();
                    // Display verified newly discovered rows as sources finish;
                    // do not deactivate old rows or change Bot/Drive observations
                    // until the complete authoritative source result is merged.
                    java.util.Set<String> newIds=new java.util.HashSet<>();
                    store.updateCatalog(()->{
                        List<Song> additions=new ArrayList<>();
                        for(Song song:rows){
                            check();
                            if(store.song(song.id)==null&&settings.matchesUpdate(song)){additions.add(song);newIds.add(song.id);}
                        }
                        if(!additions.isEmpty()){
                            store.mergeLocalCatalog(additions);
                            List<Song> eligible=store.candidates(settings,"","auto".equals(mode));
                            eligible.removeIf(song->!newIds.contains(song.id));
                            precheckDuplicates(storage,detector,eligible);
                        }
                    });
                    if(!newIds.isEmpty()){
                        int count=store.catalogSummary(settings).optInt("eligibleCount");
                        state("catalog",AppText.format(AppText.sync_check_sources,count),0,true);
                    }
                }):repository.load();
                store.updateCatalog(() -> {
                    check();
                    if(localPublished[0]&&!catalog.networkAttempted) {
                        // Local rows and duplicate preflight were already committed.
                        store.state("sources",catalog.statuses.toString());
                        return;
                    }
                    if(!catalog.networkBlockedReason.isEmpty())store.mergeLocalCatalog(catalog.songs);
                    else if (settings.newOnly() || settings.continuousUpdates) store.mergeIncremental(catalog.songs, catalog.botArchiveSnapshots, settings.newSince);
                    else store.mergeCatalog(catalog.songs, catalog.statuses, catalog.botArchiveSnapshots);
                    precheckDuplicates(storage, detector, store.candidates(settings, "","auto".equals(mode)));
                    store.state("sources", catalog.statuses.toString());
                });
                SourceRepository.commitCheckpoints(ctx, catalog);
                String blocked=catalog.networkBlockedReason;
                if(localCatalogPhase&&!blocked.isEmpty()) {
                    int count=store.catalogSummary(settings).optInt("eligibleCount");
                    // A completed offline preparation, including an empty result, is reusable.
                    markPreparedCatalog(false);
                    String message=AppText.format(AppText.sync_local_catalog_waiting,count,blocked);
                    state("waiting",message,100,false,message);completed=true;return Outcome.SUCCESS;
                }
                int usable = 0, enabled = 0;
                for (int i = 0; i < catalog.statuses.length(); i++) {
                    String status = catalog.statuses.getJSONObject(i).optString("status");
                    if (!"disabled".equals(status)) enabled++;
                    if ("ok".equals(status) || "partial".equals(status)) usable++;
                    if ("error".equals(status) || "partial".equals(status)) sourceErrors++;
                }
                if (store.remainingGeneralBytes(settings) <= 0) {
                    if("refresh".equals(mode)&&store.catalogSummary(settings).optInt("eligibleCount")>0)markPreparedCatalog(false);
                    state("quota", AppText.sync_session_state_15, 0, false);
                    completed = true; return Outcome.SUCCESS;
                }
                if (enabled == 0) throw new UserMessage.Io(AppText.sync_session_state_8);
                if (usable == 0) {
                    if("refresh".equals(mode)&&store.catalogSummary(settings).optInt("eligibleCount")>0)markPreparedCatalog(false);
                    throw new UserMessage.Io(AppText.sync_session_state_16);
                }
                store.state("lastRefresh", Long.toString(System.currentTimeMillis()));
                nextFreshCheck = android.os.SystemClock.elapsedRealtime() + settings.scanIntervalMillis();
                // Enrich newly observed live candidates, not the whole historical archive.
                // Bounds protect scan latency and the user\u2019s data quota.
                if("refresh".equals(mode)){
                    int discovered=store.catalogSummary(settings).optInt("eligibleCount");
                    preparedMetadata=discovered>0;
                    // The list is ready independently of optional probes.
                    // A policy requiring exact lengths still runs below before
                    // the transfer queue can be selected.
                    if(discovered>0&&!needsFileLengths(settings))markPreparedCatalog(catalog.networkAttempted&&sourceErrors==0);
                    state("sizes",AppText.format(AppText.sync_fill_details,discovered),0,true);
                }
                if(settings.lookupUpdateDetails&&!preparedDownload)resolveLiveMetadata(catalog.liveIds,storage,detector);
                if ("refresh".equals(mode)) {
                    if(needsFileLengths(settings)&&store.remainingGeneralBytes(settings)>0&&UpdateConditions.blockedReason(ctx,settings,false).isEmpty())
                        resolveSizes(store.candidates(settings,"","auto".equals(mode)),"catalog");
                    if (!settings.excludedTitleWords.isEmpty() || settings.maxFileMb > 0) store.recordFilteredSkips(settings, origin);
                    check();
                    int matching = store.catalogSummary(settings).optInt("eligibleCount");
                    if(matching>0)markPreparedCatalog(catalog.networkAttempted&&sourceErrors==0);
                    String result = matching==0?AppText.sync_refresh_empty:AppText.format(AppText.sync_refresh_done,matching);
                    synchronized(this){preparedMetadata=false;if(preparedDownload&&matching>0){mode="sync";reusePrepared=true;}}
                    if(!"sync".equals(mode)){
                        state(sourceErrors > 0 ? "partial" : "done", result
                                + (sourceErrors > 0 ? AppText.sync_sources_partial : ""), 100, false,
                                result + (sourceErrors > 0 ? AppText.sync_home_sources_partial : ""));
                        completed = true; return Outcome.SUCCESS;
                    }
                }
            }
            if("sync".equals(mode)) {
                String blocked=UpdateConditions.blockedReason(ctx,settings,false);
                if(blocked.isEmpty()&&store.remainingGeneralBytes(settings)<=0)blocked=AppText.sync_session_state_6;
                if(!blocked.isEmpty()) {
                    String message=AppText.format(AppText.sync_local_catalog_waiting,store.catalogSummary(settings).optInt("eligibleCount"),blocked);
                    state("waiting",message,100,false,message);completed=true;return Outcome.SUCCESS;
                }
                localCatalogPhase=false;nextConditionsCheck=0;check();storage.root();
            }
            if (selectedIds.isEmpty() && journalSong == null) {
                if (!reusePrepared && needsFileLengths(settings)) resolveSizes(store.candidates(settings, "","auto".equals(mode)), "catalog");
            }
            if (("auto".equals(mode) || "sync".equals(mode)) && (!settings.excludedTitleWords.isEmpty() || settings.maxFileMb > 0)) {
                check(); store.recordFilteredSkips(settings, origin); check();
            }
            List<Song> queue = journalSong != null ? Collections.singletonList(journalSong)
                    : selectedIds.isEmpty() ? store.candidates(settings, songId,scheduled) : Collections.emptyList();
            total = selectedIds.isEmpty()?queue.size():acceptedSelection.size();
            UpdateQueue updates = selectedIds.isEmpty() && journalSong == null ? new UpdateQueue(queue, settings) : null;
            if(updates!=null)updates.includeAlbums(storage.albums);
            java.util.Iterator<Song> selection = queue.iterator();
            java.util.ListIterator<String> selectedIterator=acceptedSelection.listIterator();
            boolean checkFresh = scheduled && updates != null && !reusePrepared
                    && "newFirst".equals(settings.freshUpdatesPolicy);
            if (nextFreshCheck == 0) nextFreshCheck = android.os.SystemClock.elapsedRealtime() + settings.scanIntervalMillis();
            engine = new DownloadEngine(ctx, store, settings, this::cancelled, scheduled);
            String singleFailure = "";
            java.util.ArrayDeque<Song> later=new java.util.ArrayDeque<>();
            java.util.Set<String> retried=new java.util.HashSet<>();
            while (true) {
                UpdatePause.await(this::cancelled);
                check();
                if (scheduled && !settings.automaticAllowed(java.time.LocalDateTime.now())) throw new DownloadEngine.WindowException();
                if (prefetched==null && checkFresh && android.os.SystemClock.elapsedRealtime() >= nextFreshCheck) {
                    if (store.remainingBytes(settings) <= 0) { quota = true; break; }
                    state("catalog", AppText.sync_session_state_17, 0, true);
                    SourceRepository.Result recent = new SourceRepository(ctx, settings, this::cancelled).parallelUpdates(catalogBudgets).loadRecent();
                    java.util.Set<String> recentIds = new java.util.HashSet<>();
                    for (Song item : recent.songs) recentIds.add(item.id);
                    List<Song> arrivals = new ArrayList<>();
                    store.updateCatalog(() -> {
                        check();
                        store.mergeIncremental(recent.songs, recent.botArchiveSnapshots, (settings.newOnly() || settings.continuousUpdates) ? settings.newSince : 0);
                        for (Song item : store.candidates(settings, "","auto".equals(mode))) if (recentIds.contains(item.id)) arrivals.add(item);
                        precheckDuplicates(storage, detector, arrivals);
                        arrivals.removeIf(item -> "duplicate".equals(store.statusForSong(item.id)));
                        store.state("sources", recent.statuses.toString());
                    });
                    SourceRepository.commitCheckpoints(ctx, recent);
                    if(settings.lookupUpdateDetails)resolveLiveMetadata(recent.liveIds,storage,detector);
                    if (needsFileLengths(settings)) resolveSizes(arrivals, "catalog");
                    synchronized (store) {
                        check();
                        if (!settings.excludedTitleWords.isEmpty() || settings.maxFileMb > 0) store.recordFilteredSkips(settings, origin);
                        updates.refresh(store.candidates(settings, "","auto".equals(mode)));
                        updates.includeAlbums(storage.albums);
                    }
                    for (int i = 0; i < recent.statuses.length(); i++) {
                        String status = recent.statuses.getJSONObject(i).optString("status");
                        if ("error".equals(status) || "partial".equals(status)) sourceErrors++;
                    }
                    nextFreshCheck = android.os.SystemClock.elapsedRealtime() + settings.scanIntervalMillis();
                    total = done + updates.size()+later.size();
                    if (store.remainingBytes(settings) <= 0) { quota = true; break; }
                }
                Song song;
                boolean primaryRemaining=!selectedIds.isEmpty()?selectedIterator.hasNext():
                        updates!=null?updates.peek()!=null:selection.hasNext();
                if(!primaryRemaining&&!later.isEmpty()){
                    song=later.removeFirst();
                    if(store.remainingBytes(settings)<=0){quota=true;break;}
                    state("retrying",AppText.format(AppText.sync_retry_last,song.title),0,true);
                }else if (!selectedIds.isEmpty()) {
                    if(!selectedIterator.hasNext())break;
                    List<Song> current = selectionCandidates(Collections.singletonList(selectedIterator.next()));
                    if (current.isEmpty()) { discardPrefetched(NetworkUsage.INTERRUPTED); if(total==1){singleFailure=AppText.main_activity_illegal_argument_exception_4;errors++;} done++; continue; }
                    song = current.get(0);
                } else {
                    Song queued=updates!=null?updates.take():selection.hasNext()?selection.next():null;
                    if(queued==null)break;
                    song=queued;
                }
                if (scheduled && !settings.automaticAllowed(java.time.LocalDateTime.now())) throw new DownloadEngine.WindowException();
                Song requested=song;
                SourceFallback chain=new SourceFallback();
                chain.tried(song);
                String previousStatus = store.statusForSong(song.id);
                boolean[] approved = {duplicateRetryId > 0 || !settings.filterDuplicates || storage.albums.protectTrack(settings,song)};
                while (true) {
                    try {
                        Song next=null;
                        if(settings.parallelDownloads==2 && prefetched==null && (!settings.filterDuplicates||!approved[0])){
                            if(updates!=null)next=updates.peek();
                            else if(!selectedIds.isEmpty()&&selectedIterator.hasNext()){
                                List<Song> candidates=selectionCandidates(Collections.singletonList(acceptedSelection.get(selectedIterator.nextIndex())));
                                if(!candidates.isEmpty())next=candidates.get(0);
                            }
                        }
                        TransferResult result = transfer(song, storage, detector, approved,next,scheduled);
                        if (result.saved) added++; else duplicates++;
                        if ("searchSelected".equals(mode)) {
                            store.markSearchHandled(song.id);
                            if(song!=requested)store.markSearchHandled(requested.id);
                        }
                        if (duplicateRetryId > 0) store.markDuplicateRetryDownloaded(duplicateRetryId, result.uri);
                        if (failureRetryId > 0) {
                            if (result.saved) store.markFailureRetryDownloaded(failureRetryId, result.uri);
                            else store.markFailureRetryExisting(failureRetryId, result.uri);
                        }
                        if (filteredRetryId > 0) {
                            if (result.saved) store.markFilteredRetryDownloaded(filteredRetryId, result.uri);
                            else store.markFilteredRetryExisting(filteredRetryId, result.uri);
                        }
                        done++; break;
                    } catch (DownloadEngine.PausedTransferException suspended) {
                        unfinished(song, previousStatus, "new", "");
                        UpdatePause.await(this::cancelled); check(); continue;
                    } catch (DownloadEngine.SizeBlockedException blockedSize) {
                        if (blockedSize.exact) song.size = blockedSize.size; else song.sizeLowerBound = Math.max(song.sizeLowerBound, blockedSize.size);
                        unfinished(song, previousStatus, "new", "");
                        store.recordSizeFiltered(song, settings, origin);
                        done++; break;
                    } catch (DownloadEngine.ConditionsException e) {
                        unfinished(song, previousStatus, "new", ""); throw e;
                    } catch (DownloadEngine.QuotaException e) {
                        unfinished(song, previousStatus, "deferred_quota", e.getMessage()); quota = true; done++; break;
                    } catch (DownloadEngine.WindowException e) {
                        unfinished(song, previousStatus, "new", ""); throw e;
                    } catch (InterruptedException e) {
                        unfinished(song, previousStatus, "new", ""); throw e;
                    } catch (Exception e) {
                        if (cancelled()) {
                            unfinished(song, previousStatus, "new", ""); throw new InterruptedException(AppText.sync_stopped);
                        }
                        if(total>1 && DownloadFailurePolicy.timedOut(e)
                                && UpdateConditions.blockedReason(ctx,settings,false).isEmpty()){
                            unfinished(song,previousStatus,"new","");
                            if(retried.add(requested.id))later.addLast(requested);
                            else {errors++;done++;}
                            break;
                        }
                        if (DownloadFailurePolicy.isNetwork(e)) {
                            unfinished(song, previousStatus, "new", "");
                            throw new DownloadEngine.ConditionsException(AppText.sync_session_unfinished);
                        }
                        if (DownloadFailurePolicy.isTechnical(e)) {
                            if((settings.fallbackDownload||chain.hasBackupProof()) && journalSong==null && (!approved[0]||!settings.filterDuplicates) && store.remainingBytes(settings)>0){
                                Song other=updates!=null?updates.takeAlternative(requested,chain)
                                        :"searchSelected".equals(mode)?store.fallbackSearchSong(settings,songId,requested.id,chain,true)
                                        :store.fallbackCatalogSong(settings,requested,chain,true);
                                if(other!=null){
                                    unfinished(song,previousStatus,"new","");
                                    if(updates!=null&&!chain.backup(other))total--;
                                    song=other;
                                    chain.tried(song);
                                    previousStatus=store.statusForSong(song.id);
                                    state("retrying",AppText.format(AppText.sync_try_alternate,song.title),0,true);
                                    continue;
                                }
                            }
                            boolean unavailable = e instanceof NetClient.HttpFailure && ((NetClient.HttpFailure)e).status == 404;
                            boolean deferred = "drive_quota".equals(DownloadFailurePolicy.kind(e));
                            if (deferred || unavailable) {
                                String reason = deferred ? AppText.drive_quota_later : AppText.link_not_found;
                                if(total==1){
                                    singleFailure=reason;
                                    driveViewer=SourceRepository.driveViewer(song.url);
                                    if("bot".equals(song.source))botId=song.id;
                                }
                                store.recordTechnicalFailure(song, reason, deferred ? "drive_quota" : "http_404", origin);
                                unfinished(song, previousStatus, deferred ? "new" : "error", reason);
                                errors++; done++; break;
                            }
                            boolean retry=DownloadFailurePolicy.retryableResponse(e)&&retried.add(requested.id)
                                    &&store.technicalFailures(song.id)<FailureLog.MAX_ATTEMPTS-1;
                            String kind=e instanceof NetClient.HttpFailure?"http_"+((NetClient.HttpFailure)e).status:DownloadFailurePolicy.kind(e);
                            store.recordTechnicalFailure(song,friendly(e),kind,origin,!retry);
                            if(retry){
                                unfinished(song,previousStatus,"new","");
                                if(total>1){later.addLast(requested);break;}
                                state("retrying",AppText.format(AppText.sync_retry_progress,song.title,2),0,true);
                                retryPause(1);
                                continue;
                            }
                            unfinished(song,previousStatus,"error",friendly(e));
                        } else unfinished(song, previousStatus, "error", friendly(e));
                        if(total==1){singleFailure=friendly(e);driveViewer=SourceRepository.driveViewer(song.url);if("bot".equals(song.source))botId=song.id;}
                        errors++; done++; break;
                    }
                }
            }
            if(!"searchSelected".equals(mode))store.state("lastSync", Long.toString(System.currentTimeMillis()));
            String saved = AppText.format(AppText.sync_downloads_saved, added);
            String summary = saved + (duplicates > 0 ? AppText.format(AppText.sync_duplicates_skipped, duplicates) : "")
                    + (errors > 0 ? AppText.format(AppText.sync_download_failures, errors) : "")
                    + (quota ? AppText.sync_session_unfinished_7 : "");
            if (total == 0) {
                saved = selectedIds.isEmpty() ? AppText.sync_session_unfinished_9
                        : AppText.sync_session_unfinished_10;
                summary = saved + (selectedIds.isEmpty() ? AppText.sync_session_unfinished_11 : "");
            }
            if (("auto".equals(mode) || "sync".equals(mode)) && store.catalogSummary(settings).optInt("wordFilteredCount") > 0)
                summary += AppText.sync_session_unfinished_12;
            if (sourceErrors > 0) summary += AppText.sync_sources_partial;
            String homeMessage = saved + (quota ? AppText.sync_home_quota
                    : errors > 0 ? AppText.sync_home_failures
                    : sourceErrors > 0 ? AppText.sync_home_sources_partial : "");
            if(total==1 && !singleFailure.isEmpty())summary=homeMessage=singleFailure;
            state(quota ? "quota" : errors > 0 || sourceErrors > 0 ? "partial" : "done", summary, 100, false, homeMessage);
            completed = true; return Outcome.SUCCESS;
        } catch (DownloadEngine.ConditionsException e) {
            state("waiting", e.getMessage(), 0, false); completed = true; return Outcome.RETRY;
        } catch (DownloadEngine.WindowException e) {
            state("waiting", e.getMessage(), 0, false); completed = true; return Outcome.SUCCESS;
        } catch (InterruptedException e) {
            if (generation == App.CANCEL_GENERATION.get() && !conditionReason.isEmpty()) {
                state("waiting", conditionReason, 0, false); completed = true; return Outcome.RETRY;
            }
            state("stopped", AppText.sync_session_state_21, 0, false); return Outcome.SUCCESS;
        } catch (Exception e) {
            failed = true;
            if (cancelled()) {
                if (generation == App.CANCEL_GENERATION.get() && !conditionReason.isEmpty()) {
                    state("waiting", conditionReason, 0, false); completed = true; return Outcome.RETRY;
                }
                state("stopped", AppText.sync_stopped, 0, false); return Outcome.SUCCESS;
            }
            state("error", friendly(e), 0, false);
            return Outcome.FAILURE;
        } finally {
            preparedMetadata=false;
            try {
                discardPrefetched(NetworkUsage.INTERRUPTED);
                NetClient.setBudget(null);
                SearchSizeResolver sizes = searchSizes;
                if (sizes != null) sizes.finishInput();
                DownloadEngine current = engine; engine = null; if (current != null) current.abort();
                store.recoverInterrupted();
                if("1".equals(store.readState("clearSearchAfterWork","0")))store.clearSearch();
                if (!completed && !failed && externalCancelled.getAsBoolean()) state("stopped", AppText.sync_session_state_22, 0, false);
            } finally {
                synchronized (lifecycle) {
                    UpdatePause.finish(); App.running = false; ownsLock = false; App.SYNC_LOCK.unlock(); Store.uiChanged();
                }
                Store.trimIdleMemory("search".equals(mode)||localCatalogPhase);
            }
        }
    }
    private void state(String phase, String message, int progress, boolean running) {
        state(phase, message, progress, running, null);
    }
    private void state(String phase, String message, int progress, boolean running, String homeMessage) {
        if ("search".equals(mode)) {
            if (running) store.updateSearchMessage(songId, message);
            else {
                String status = "done".equals(phase) ? "complete" : "partial".equals(phase) ? "partial"
                        : "stopped".equals(phase) || "waiting".equals(phase) ? "cancelled" : "error";
                store.finishSearch(songId, status, "cancelled".equals(status) ? AppText.search_cancelled : message);
            }
        } else synchronized(store){
            if(!localIndexMode(mode)&&generation<App.DISMISSED_WAIT_GENERATION.get())return;
            if(localIndexMode(mode)&&running&&(aborted||externalCancelled.getAsBoolean()))return;
            if("searchSelected".equals(mode))writeSearchDownloadState(ctx,songId,phase,message,progress,running,done,total,driveViewer,botId);
            else if(localIndexMode(mode))writeIndexState(store,mode,phase,message,running);
            else writeState(ctx, phase, message, progress, running, done, total, homeMessage,driveViewer,botId);
        }
        long now = android.os.SystemClock.elapsedRealtime();
        if (running && observer != null && (lastNotificationAt < 0 || now - lastNotificationAt >= NOTIFICATION_INTERVAL_MS)
                && (!message.equals(lastNotificationMessage) || progress != lastNotificationProgress)) {
            lastNotificationAt = now; lastNotificationMessage = message; lastNotificationProgress = progress;
            try { observer.update(message, progress); }
            catch (RuntimeException notificationUnavailable) {
                android.util.Log.w("MusicUpdater", "Progress notification unavailable", notificationUnavailable);
            }
        }
    }
    private List<Song> selectionCandidates(List<String> ids) {
        if ("searchSelected".equals(mode) && !songId.equals(store.searchQuery()))
            throw new UserMessage.Input(AppText.main_activity_illegal_argument_exception);
        return "searchSelected".equals(mode) ? store.searchReviewCandidates(settings, ids)
                : store.selectedCandidates(settings, ids);
    }
    static boolean localIndexMode(String mode){return "index".equals(mode)||"referenceIndex".equals(mode);}
    static String indexStateKey(String mode){return "referenceIndex".equals(mode)?"referenceIndexSync":"libraryIndexSync";}
    static void writeIndexState(Store store,String mode,String phase,String message,boolean running){
        if(!localIndexMode(mode))throw new IllegalArgumentException("Not a folder scan");
        try{store.state(indexStateKey(mode),new JSONObject().put("phase",phase).put("message",message).put("running",running).toString());}
        catch(org.json.JSONException impossible){throw new IllegalStateException(impossible);}
    }
    static void writeSearchDownloadState(Context context,String requestKey,String phase,String message,int progress,boolean running,int done,int total){
        writeSearchDownloadState(context,requestKey,phase,message,progress,running,done,total,"","");
    }
    private static void writeSearchDownloadState(Context context,String requestKey,String phase,String message,int progress,boolean running,int done,int total,String viewer,String botId){
        try{Store.get(context).state("searchDownloadSync",new JSONObject().put("driveViewer",viewer).put("botId",botId).put("requestKey",requestKey).put("phase",phase).put("message",message).put("progress",progress).put("running",running).put("done",done).put("total",total).toString());}catch(org.json.JSONException impossible){throw new IllegalStateException(impossible);}
    }
    static void writeState(Context context, String phase, String message, int progress,
                           boolean running, int done, int total) {
        writeState(context, phase, message, progress, running, done, total, null,"","");
    }
    private static void writeState(Context context, String phase, String message, int progress,
                                   boolean running, int done, int total, String homeMessage,String viewer,String botId) {
        Store store = Store.get(context);
        try {
            JSONObject value = new JSONObject().put("running", running).put("phase", phase)
                    .put("message", message).put("progress", progress).put("done", done).put("total", total)
                    .put("lastSync", Long.parseLong(store.readState("lastSync", "0")))
                    .put("lastAttempt", Long.parseLong(store.readState("lastAttempt", "0")));
            if(!viewer.isEmpty())value.put("driveViewer",viewer).put("botId",botId);
            if (homeMessage != null) value.put("homeMessage", homeMessage);
            store.state("sync", value.toString());
        } catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
    }
    public static void startupError(Context context, String message) {
        writeState(context, "error", message, 0, false, 0, 0);
    }
    static String friendly(Exception e) {
        if (e instanceof javax.net.ssl.SSLException) return AppText.sync_secure_connection_failed;
        if (e instanceof java.net.UnknownHostException) return AppText.sync_source_offline;
        if (e instanceof java.net.SocketTimeoutException) return AppText.sync_source_timed_out;
        if (e instanceof SecurityException) return AppText.sync_folder_permission;
        if (e instanceof UserMessage || e instanceof NetClient.HttpFailure && ((NetClient.HttpFailure) e).displayMessage)
            return e.getMessage();
        return AppText.sync_action_failed;
    }
    private static final class TransferResult {
        final boolean saved; final String uri;
        TransferResult(boolean saved, String uri) { this.saved = saved; this.uri = uri; }
    }
    /** Sizes from provider metadata are preferred, then the cached exact
     * identity, then a header-only network probe. No audio bytes are consumed.
     * Unavailable lengths remain unknown, not zero-byte estimates.
     */
    static String preparationKey(Store store,AppSettings settings){return settings.catalogPreparationKey()+"|"+BotRangePolicy.choice(store,settings)+"|"+PreparedDuplicates.generation();}
    static boolean hasPreparedCatalog(Store store,AppSettings settings){return preparedCatalogMatches(store,preparationKey(store,settings));}
    /** A prepared offline list needs neither a foreground service nor another
     * local scan. Use the same admission lock as a normal session so scheduled
     * work cannot race this waiting-state update. */
    static boolean reuseBlockedPreparedCatalog(Context context,String mode){
        if(!"sync".equals(mode)&&!"refresh".equals(mode))return false;
        synchronized(App.SETTINGS_LOCK){
            if(App.running||ManualUpdateService.isRequested()||!App.SYNC_LOCK.tryLock())return false;
            try{
                AppSettings settings=AppSettings.load(context);
                settings.manualNetwork=true;
                String blocked=UpdateConditions.blockedReason(context,settings,false);
                Store store=Store.get(context);
                if(blocked.isEmpty()&&store.remainingGeneralBytes(settings)<=0)blocked=AppText.sync_session_state_6;
                if(blocked.isEmpty()||!hasPreparedCatalog(store,settings))return false;
                int count=store.catalogSummary(settings).optInt("eligibleCount");
                String message=AppText.format(AppText.sync_local_catalog_waiting,count,blocked);
                try{
                    JSONObject previous=new JSONObject(store.readState("sync","{}"));
                    if(!previous.optBoolean("running")&&"waiting".equals(previous.optString("phase"))
                            &&message.equals(previous.optString("homeMessage")))return true;
                }catch(org.json.JSONException malformed){}
                writeState(context,"waiting",message,100,false,0,0,message,"","");
                return true;
            }finally{App.SYNC_LOCK.unlock();}
        }
    }
    private void markPreparedCatalog(boolean liveChecked){
        String at=Long.toString(System.currentTimeMillis());
        store.state("preparedCatalogKey",originalPreparationKey);
        store.state("preparedCatalogLiveAt",liveChecked?at:"0");
        store.state("preparedCatalogAt",at);
    }
    static boolean preparedCatalogMatches(Store store,String key){
        try{return Long.parseLong(store.readState("preparedCatalogAt","0"))>0&&key.equals(store.readState("preparedCatalogKey",""));}
        catch(NumberFormatException invalid){return false;}
    }
    static boolean preparedCatalogIsFresh(Store store, AppSettings settings, long now) {
        long scanned;
        try { scanned = Long.parseLong(store.readState("preparedCatalogAt", "0")); }
        catch (NumberFormatException invalid) { return false; }
        return scanned > 0 && Long.toString(scanned).equals(store.readState("preparedCatalogLiveAt","0"))
                && now >= scanned && now - scanned < PREPARED_CATALOG_MAX_AGE_MS
                && preparedCatalogMatches(store,preparationKey(store,settings));
    }
    static boolean needsFileLengths(AppSettings settings) {
        return settings.preferSmaller||settings.deferFileMb>0||settings.maxFileMb>0;
    }
    private void resolveLiveMetadata(java.util.Set<String> liveIds,Storage storage,DuplicateDetector detector) throws Exception {
        NetClient.Budget original=NetClient.currentBudget();
        NetClient.setBudget(new NetClient.Budget(){
            private Store.Reservation reservation;
            public int reserve(int requested){
                reservation=store.reserve(requested,settings,NetworkUsage.METADATA,"");
                return reservation.amount;
            }
            public void refund(int unused){store.refund(reservation,unused);}
        });
        try{resolveDetails(liveIds,storage,detector);}
        finally{NetClient.setBudget(original);}
    }
    private void resolveDetails(java.util.Set<String> liveIds,Storage storage,DuplicateDetector detector) throws Exception {
        if(liveIds.isEmpty()||store.remainingGeneralBytes(settings)<=0||!UpdateConditions.blockedReason(ctx,settings,false).isEmpty())return;
        List<Song> candidates=store.candidates(settings,"","auto".equals(mode));
        // Newest live rows first. Older archive gaps belong to the repository's
        // recurring inventory job, not an unbounded user-device network scan.
        candidates.sort((a,b)->Long.compare(Math.max(b.date,b.firstSeenAt),Math.max(a.date,a.firstSeenAt)));
        long deadline=android.os.SystemClock.elapsedRealtime()+60000L;
        int probes=0;
        for(Song song:candidates){
            if(!liveIds.contains(song.id)||song.url.isEmpty()||(!song.needsSizeProbe()&&(song.durationMs>0||CompressedFile.is(song))))continue;
            if(preparedDownload||probes>=64||android.os.SystemClock.elapsedRealtime()>=deadline)break;
            check();
            if(store.remainingGeneralBytes(settings)<=0||!UpdateConditions.blockedReason(ctx,settings,false).isEmpty())break;
            long now=System.currentTimeMillis();
            boolean durationDue=SearchSizeResolver.durationDue(song,now)&&!store.recentMissingProbe(song,true,now);
            Long cached=song.size<=0?store.cachedProbe(song,now):null;
            if(cached!=null&&cached>0){song.size=cached;store.recordProbedSize(song);SearchArchive.rememberSize(ctx,song,cached);}
            if(!durationDue&&(!song.needsSizeProbe()||cached!=null||store.recentMissingProbe(song,false,now)))continue;
            if(DriveAccess.skipPublicProbe(ctx,song))continue;
            probes++;
            try{
                if(durationDue){
                    NetClient.HeaderDetails details=NetClient.probeMissingAudioDetails(SourceRepository.publicTransfer(song,()->cancelled()||preparedDownload),()->cancelled()||preparedDownload);
                    store.recordProbedDetails(song,details.size,details.duration,now);
                    if(details.duration<=0)store.recordMissingProbe(song,true,now);
                    if(details.size<=0&&song.size<=0)store.recordMissingProbe(song,false,now);
                    if(details.size>0){
                        if(song.size<=0||song.size==details.size){
                            song.size=details.size;
                            if(details.duration>0){
                                song.durationMs=details.duration;
                                SearchArchive.rememberHeaderDetails(ctx,song,details.size,details.duration);
                                store.updateCatalog(()->precheckDuplicates(storage,detector,Collections.singletonList(song)));
                            }else SearchArchive.rememberSize(ctx,song,details.size);
                        }
                        store.cacheProbe(song,now);
                    }
                }else{
                    song.size=NetClient.probeAudioSize(SourceRepository.publicTransfer(song,()->cancelled()||preparedDownload),()->cancelled()||preparedDownload);
                    store.cacheProbe(song,now);
                    if(song.size<=0)store.recordMissingProbe(song,false,now);
                    if(song.size>0){store.recordProbedSize(song);SearchArchive.rememberSize(ctx,song,song.size);}
                }
            }catch(java.io.IOException unavailable){
                check();if(preparedDownload)break;
                if(UpdateConditions.blockedReason(ctx,settings,false).isEmpty()){
                    if(durationDue){store.recordProbedDetails(song,0,0,now);store.recordMissingProbe(song,true,now);}
                    if(song.size<=0)store.recordMissingProbe(song,false,now);
                }
            }
        }
    }
    private void resolveSizes(List<Song> songs, String phase) throws Exception {
        // Visible update totals need a size for each representative. Preserve size-based
        // ranking and file limits by probing every eligible alternative under those policies.
        java.util.Set<String> hidden = "catalog".equals(phase) && !settings.preferSmaller && settings.maxFileMb == 0
                && settings.deferFileMb == 0 ? UpdateQueue.alternativeIds(songs, settings) : Collections.emptySet();
        int total = 0, checked = 0,requests=0;
        long deadline=android.os.SystemClock.elapsedRealtime()+60000L;
        for (Song song : songs) if (song.needsSizeProbe() && !song.url.isEmpty() && !hidden.contains(song.id)) total++;
        if (total == 0) return;
        for (Song song : songs) {
            if(requests>=64||android.os.SystemClock.elapsedRealtime()>=deadline)break;
            if (!song.needsSizeProbe() || song.url.isEmpty() || hidden.contains(song.id)) continue;
            check();
            if(!UpdateConditions.blockedReason(ctx,settings,false).isEmpty())break;
            Song cached = store.song(song.id);
            if (cached != null && cached.size > 0 && cached.url.equals(song.url) && cached.revision.equals(song.revision))
                song.size = cached.size;
            else {
                long now = System.currentTimeMillis();
                Long cachedLength = store.cachedProbe(song, now);
                if (cachedLength != null) {
                    song.size = cachedLength;
                    if (song.size > 0) {store.recordProbedSize(song);SearchArchive.rememberSize(ctx,song,song.size);}
                    continue;
                }
                if(store.recentMissingProbe(song,false,now))continue;
                if (store.remainingGeneralBytes(settings) <= 0) break;
                if (checked == 0 || checked % 10 == 0)
                    state("catalog".equals(phase)?"sizes":phase, AppText.format(AppText.sync_size_check_progress, checked, total), checked * 100 / total, true);
                if(DriveAccess.skipPublicProbe(ctx,song))continue;
                requests++;
                try { song.size = NetClient.probeAudioSize(SourceRepository.publicTransfer(song,this::cancelled), this::cancelled); }
                catch (java.io.IOException unavailable) { check();store.cacheProbe(song,now);
                    if(UpdateConditions.blockedReason(ctx,settings,false).isEmpty())store.recordMissingProbe(song,false,now);
                    continue; }
                check();
                store.cacheProbe(song, now);
                if(song.size<=0)store.recordMissingProbe(song,false,now);
            }
            check(); checked++;
            if (song.size > 0) {store.recordProbedSize(song);SearchArchive.rememberSize(ctx,song,song.size);}
        }
    }
    // Cheap local metadata/history preflight. Acoustic matching still follows download.
    private void precheckDuplicates(Storage storage, DuplicateDetector detector, List<Song> candidates) throws Exception {
        if(!settings.filterDuplicates)return;
        for (Song item : candidates) {
            check();
            if(settings.completeAlbums&&settings.driveAlbums&&(!item.releaseId.isEmpty()||item.multiTrackFolder))continue;
            String uri = store.historicalUri(item);
            String kind = "exact", reason = AppText.store_duplicate_log;
            if (uri.isEmpty()) {
                uri = store.knownUri(item);
                if (!uri.isEmpty() && !uri.startsWith("history:") && !(Store.referenceRef(uri) ? store.referenceAudio(uri)!=null : storage.unchanged(store.audioFile(uri)))) uri = "";
                reason = AppText.store_known_duplicate_decision;
            }
            if (uri.isEmpty()) {
                uri = store.md5DuplicateUri(item.md5);
                if (!uri.isEmpty() && !storage.unchanged(store.audioFile(uri))) uri = "";
                reason = AppText.sync_session_reason;
            }
            if(uri.isEmpty()){
                uri=referenceBeforeTransfer(item);
                if(!uri.isEmpty())reason=AppText.reference_duplicate_reason;
            }
            if (uri.isEmpty()) {
                DuplicateDetector.Match match = detector.beforeDownload(item);
                if (match.found()) { uri = match.uri; kind = match.kind; reason = match.reason; }
            }
            if (!uri.isEmpty()) { store.complete(item, uri, true, kind, reason); store.recordDuplicate(item, uri, kind, reason, origin); }
        }
    }
    private String referenceBeforeTransfer(Song song){
        if(!settings.filterDuplicates)return "";
        if(settings.duplicateAudio)return store.referenceMd5Uri(song.md5);
        if(!settings.referenceNameOnly()||song.size<=0)return "";
        // Never infer an extension from MIME, a guessed size or a title.
        return store.referenceNameSize(song.fileName,song.size);
    }
    private TransferResult preflight(Song song, Storage storage, DuplicateDetector detector, boolean[] approved) throws Exception {
        check();
        if(!settings.acceptsFile(song))throw new UserMessage.Input(AppText.archives_disabled);
        if (filteredRetryId <= 0 && settings.sizeBlocked(song)) throw new DownloadEngine.SizeBlockedException(Math.max(song.catalogSize(), song.sizeLowerBound), song.size > 0);
        String known = approved[0] ? "" : store.knownUri(song);
        if (!known.isEmpty() && !known.startsWith("history:") && !(Store.referenceRef(known)?store.referenceAudio(known)!=null:storage.unchanged(store.audioFile(known)))) {
            // A current location is not durable evidence of the original bytes. Successful
            // deliveries have their own immutable history, independent of this file index.
            if (!storage.exists(known)) store.forgetUnavailableFile(known);
            known = "";
        }
        if (!known.isEmpty()) {
            JSONObject decision = store.knownDuplicateDecision(song.id, known);
            if (skipDuplicate(song, known, decision.optString("kind", "exact"), decision.optString("reason"), approved))
                return new TransferResult(false, known);
        }
        String previous = approved[0] ? "" : store.historicalUri(song);
        if (!previous.isEmpty() && skipDuplicate(song, previous, "exact", AppText.store_duplicate_log, approved))
            return new TransferResult(false, previous);
        String matchingFile = approved[0] ? "" : store.md5DuplicateUri(song.md5);
        while (!matchingFile.isEmpty() && !storage.unchanged(store.audioFile(matchingFile))) {
            store.forgetUnavailableFile(matchingFile); matchingFile = store.md5DuplicateUri(song.md5);
        }
        if (!matchingFile.isEmpty() && skipDuplicate(song, matchingFile, "exact", AppText.sync_session_reason, approved))
            return new TransferResult(false, matchingFile);
        String reference=approved[0]?"":referenceBeforeTransfer(song);
        if(!reference.isEmpty()&&skipDuplicate(song,reference,"exact",AppText.reference_duplicate_reason,approved))return new TransferResult(false,reference);
        if (!approved[0]) {
            DuplicateDetector.Match match = detector.beforeDownload(song);
            if (match.found() && skipDuplicate(song, match.uri, match.kind, match.reason, approved))
                return new TransferResult(false, match.uri);
        }
        return null;
    }
    private TransferResult transfer(Song song, Storage storage, DuplicateDetector detector, boolean[] approved,Song next,boolean scheduled) throws Exception {
        PrefetchedDownload ready=prefetched;
        if(ready!=null&&!ready.matches(song)){discardPrefetched(NetworkUsage.INTERRUPTED);ready=null;}
        TransferResult skipped;
        try{skipped=preflight(song,storage,detector,approved);}
        catch(Exception failure){if(ready!=null)discardPrefetched(NetworkUsage.INTERRUPTED);throw failure;}
        if(skipped!=null){if(ready!=null)discardPrefetched(NetworkUsage.DUPLICATE);return skipped;}
        String trafficId=ready==null?java.util.UUID.randomUUID().toString():ready.trafficId;
        String usageResult = NetworkUsage.FAILED;
        File file = null;
        try {
            store.status(song.id, "downloading", "");
            state("downloading", AppText.format(AppText.sync_current_download, song.title), 0, true);
            DownloadEngine.Progress progress=(received,length)->state("downloading",AppText.format(AppText.sync_current_download,song.title),
                    length>0?(int)Math.min(99,received*100/length):0,true);
            File destination=storage.downloadStagingDirectory();
            if(ready!=null){
                try{file=ready.await(this::cancelled);}
                catch(DownloadEngine.SerialFallback fallback){
                    // Header size changed; retry normally without recording a song failure.
                    file=engine.download(song,progress,filteredRetryId<=0,trafficId,destination);
                }
            }else{
                file=engine.download(song,progress,filteredRetryId<=0,trafficId,destination,
                        size->{if(!settings.filterDuplicates||!approved[0])startPrefetch(song,next,size,destination,storage,detector,scheduled);},0);
            }
            check();
            boolean archive=CompressedFile.is(song);
            if(!archive)AudioContent.validate(file);
            state("checking",AppText.sync_session_check_5,100,true);
            AudioHasher.Hashes hashes = archive ? CompressedFile.hash(file,song,this::cancelled) : AudioHasher.hash(file, this::cancelled);
            song.mime = hashes.mime; song.size = hashes.size;
            if (!song.md5.isEmpty() && !song.md5.equalsIgnoreCase(hashes.md5))
                throw new UserMessage.Technical("checksum", AppText.sync_session_check_6);
            // Retain the complete byte digest, never the tag-stripped audio digest.
            if(!archive)song.recordFullHash(hashes.fullSha256,hashes.size,hashes.md5,System.currentTimeMillis());
            SearchArchive.rememberDownloadedMetadata(ctx,song,hashes.size,hashes.md5,0);
            String duplicate = approved[0] ? "" : store.duplicateUri(hashes);
            while (!duplicate.isEmpty() && !storage.unchanged(store.audioFile(duplicate))) {
                store.forgetUnavailableFile(duplicate); duplicate = store.duplicateUri(hashes);
            }
            if (!duplicate.isEmpty() && skipDuplicate(song, duplicate, "exact", AppText.sync_session_check_7, approved)) {
                usageResult = NetworkUsage.DUPLICATE;
                return new TransferResult(false, duplicate);
            }
            String historical = approved[0] ? "" : store.historicalDuplicateUri(hashes);
            if (!historical.isEmpty() && skipDuplicate(song, historical, "exact", AppText.sync_session_transfer_result, approved)) {
                usageResult = NetworkUsage.DUPLICATE;
                return new TransferResult(false, historical);
            }
            String referenceHash=approved[0]||!settings.filterDuplicates?"":
                    settings.referenceNameOnly()?store.referenceNameSize(song.fileName.isEmpty()
                            ?Storage.storageStem(song)+hashes.extension:song.fileName,hashes.size):
                    settings.duplicateAudio?store.referenceDuplicateUri(hashes,!"light".equals(settings.duplicateLevel)):"";
            if(!referenceHash.isEmpty()&&skipDuplicate(song,referenceHash,"exact",AppText.reference_duplicate_reason,approved)){
                usageResult=NetworkUsage.DUPLICATE;return new TransferResult(false,referenceHash);
            }
            AudioMetadata.Value tags = archive ? AudioMetadata.empty() : AudioMetadata.read(file, this::cancelled);
            AudioMetadata.Value metadata = tags.fallback(song);
            if (metadata.durationMs > 0) {
                song.durationMs = metadata.durationMs;
                SearchArchive.rememberDownloadedMetadata(ctx,song,hashes.size,hashes.md5,song.durationMs);
            }
            AcousticFingerprint.Result acoustic = null;
            if (!archive && !approved[0]) {
                DuplicateDetector.Match match = detector.metadataMatch(song, tags);
                java.util.List<String> acousticRefs = match.found() ? Collections.emptyList() : detector.acousticCandidates(song, tags);
                if (!match.found() && !acousticRefs.isEmpty()) {
                    state("checking", AppText.sync_session_state_25, 100, true);
                    acoustic = AcousticFingerprint.read(file, this::cancelled);
                    check(); metadata = metadata.duration(acoustic.durationMs);
                    if (metadata.durationMs > 0) song.durationMs = metadata.durationMs;
                    match = detector.acousticMatch(acousticRefs, acoustic);
                }
                if (match.found() && skipDuplicate(song, match.uri, match.kind, match.reason, approved)) {
                    usageResult = NetworkUsage.DUPLICATE;
                    return new TransferResult(false, match.uri);
                }
            }
            // No acoustic fingerprint for unrelated or explicitly approved downloads.
            check();
            if (hashes.size > store.remainingDownloadBytes(settings, java.time.LocalDate.now()))
                throw new DownloadEngine.QuotaException(AppText.download_engine_check_12);
            state("saving", AppText.sync_session_state_27, 100, true);
            if(archive && settings.extractArchives && ArchiveTracks.supports(hashes.extension)){
                boolean verified=saveArchiveTracks(file,song,hashes,storage,detector);
                check();
                if(verified && settings.discardArchive(hashes.extension)){
                    // Only the temporary transfer is removed by the existing finally block.
                    store.completeExtracted(song,trafficId);
                    usageResult=NetworkUsage.SAVED;
                    return new TransferResult(true,"");
                }
            }
            String savedUri = storage.save(file, song, hashes, this::cancelled, metadata, acoustic, trafficId);
            usageResult = NetworkUsage.SAVED;
            detector.saved(song, savedUri, acoustic);
            return new TransferResult(true, savedUri);
        } catch (DownloadEngine.SizeBlockedException filtered) {
            usageResult = NetworkUsage.FILTERED;
            throw filtered;
        } catch (InterruptedException | DownloadFailurePolicy.ControlException interrupted) {
            usageResult = NetworkUsage.INTERRUPTED;
            throw interrupted;
        } finally {
            if(ready!=null){ready.stopAndJoin();prefetched=null;DownloadEngine.discardStagedFile(store,ready.file());}
            DownloadEngine.discardStagedFile(store,file);
            if (!NetworkUsage.SAVED.equals(usageResult)) {
                try { store.finishNetworkTransfer(trafficId, usageResult); }
                catch (android.database.sqlite.SQLiteException unavailable) {
                    android.util.Log.w("MusicUpdater", "Transfer usage will be reconciled on restart", unavailable);
                }
            }
        }
    }
    /** Look ahead only one item. The worker stages bytes but never publishes
     * or makes a duplicate decision. */
    private boolean saveArchiveTracks(File file,Song parent,AudioHasher.Hashes archive,
                                   Storage storage,DuplicateDetector detector) throws Exception {
        ArchiveTracks staged;
        try {
            staged=ArchiveTracks.stage(file,ctx.getCacheDir(),this::cancelled);
        } catch(java.io.IOException invalid){
            check();
            throw new UserMessage.Technical("archive",AppText.extract_archive_failed,invalid);
        }
        try(ArchiveTracks batch=staged){
            List<Song> tracks=new ArrayList<>();
            List<AudioHasher.Hashes> hashes=new ArrayList<>();
            for(ArchiveTracks.Track entry:batch.tracks){
                check();
                Song track=ArchiveTracks.trackSong(parent,archive.fullSha256,tracks.size(),batch.tracks.size(),entry.name);
                AudioHasher.Hashes hash=AudioHasher.hash(entry.file,this::cancelled);
                track.size=hash.size;
                track.mime=hash.mime;
                track.md5=hash.md5;
                track.recordFullHash(hash.fullSha256,hash.size,hash.md5,System.currentTimeMillis());
                storage.albums.include(track);
                tracks.add(track);
                hashes.add(hash);
            }
            List<String> outputs=new ArrayList<>();
            for(int i=0;i<tracks.size();i++){
                check();
                Song track=tracks.get(i);
                AudioHasher.Hashes hash=hashes.get(i);
                if(settings.filterDuplicates){
                    String previous=store.knownUri(track);
                    if(!storage.albums.protectTrack(settings,track) && !previous.isEmpty() && storage.unchanged(store.audioFile(previous))){outputs.add(previous);continue;}
                    if(!storage.albums.protectTrack(settings,track)){
                        String duplicate=store.duplicateUri(hash);
                        if(!duplicate.isEmpty() && storage.unchanged(store.audioFile(duplicate))){outputs.add(duplicate);continue;}
                    }
                }
                File audio=batch.tracks.get(i).file;
                AudioMetadata.Value tags=AudioMetadata.read(audio,this::cancelled).fallback(track);
                track.durationMs=tags.durationMs;
                String uri=storage.save(audio,track,hash,this::cancelled,tags,null);
                detector.saved(track,uri,null);
                outputs.add(uri);
            }
            if(!settings.discardArchive(archive.extension) || outputs.isEmpty() || outputs.size()!=tracks.size())return false;
            for(int i=0;i<outputs.size();i++){
                check();
                try {
                    if(!storage.verifiedTrack(outputs.get(i),hashes.get(i),this::cancelled))return false;
                } catch(java.io.IOException unavailable){
                    check();
                    return false;
                }
            }
            return true;
        }
    }

    private void startPrefetch(Song first,Song next,long firstLength,File destination,Storage storage,DuplicateDetector detector,boolean scheduled){
        if(prefetched!=null||settings.parallelDownloads!=2||next==null||cancelled())return;
        try{
            if(!ParallelDownloadPolicy.canPair(first,next,firstLength,store.remainingBytes(settings))
                    || !settings.acceptsFile(next)||settings.sizeBlocked(next))return;
            File disk=destination==null?ctx.getCacheDir():destination;
            if(disk.getUsableSpace()<firstLength+next.size+64L*1024*1024)return;
            if(settings.filterDuplicates&&(!store.knownUri(next).isEmpty()||!store.historicalUri(next).isEmpty()
                    ||!store.md5DuplicateUri(next.md5).isEmpty()||!referenceBeforeTransfer(next).isEmpty()
                    ||detector.beforeDownload(next).found()))return;
            check();
            PrefetchedDownload work=new PrefetchedDownload(ctx,store,settings,next,destination,scheduled,this::cancelled);
            prefetched=work;work.start();
        }catch(Exception unavailable){
            discardPrefetched(NetworkUsage.INTERRUPTED);
        }
    }
    private void discardPrefetched(String purpose){
        PrefetchedDownload work=prefetched;if(work==null)return;
        work.stopAndJoin();prefetched=null;
        DownloadEngine.discardStagedFile(store,work.file());
        try{store.finishNetworkTransfer(work.trafficId,purpose);}
        catch(android.database.sqlite.SQLiteException unavailable){
            android.util.Log.w("MusicUpdater","Parallel usage will be reconciled on restart",unavailable);
        }
    }
    private boolean skipDuplicate(Song song, String existingUri, String kind, String reason, boolean[] approved) throws Exception {
        if (approved[0]) return false;
        if ("searchSelected".equals(mode)) {
            state("duplicate_review", AppText.sync_session_state_28, 0, true);
            if (DuplicateReview.awaitDecision(store.duplicateComparison(song, existingUri, kind, reason), this::cancelled)) {
                check(); approved[0] = true; return false;
            }
            check();
        }
        store.complete(song, existingUri, true, kind, reason);
        store.recordDuplicate(song, existingUri, kind, reason, origin);
        return true;
    }
    private void unfinished(Song song, String previousStatus, String fallback, String message) {
        boolean alreadySaved = "downloaded".equals(previousStatus) || "existing".equals(previousStatus) || "duplicate".equals(previousStatus);
        store.status(song.id, alreadySaved ? previousStatus : fallback, message);
    }
    private void retryPause(int attempts) throws InterruptedException {
        long until = android.os.SystemClock.elapsedRealtime() + 500L * attempts;
        while (android.os.SystemClock.elapsedRealtime() < until) {
            check(); Thread.sleep(Math.min(250, Math.max(1, until - android.os.SystemClock.elapsedRealtime())));
        }
    }
}
