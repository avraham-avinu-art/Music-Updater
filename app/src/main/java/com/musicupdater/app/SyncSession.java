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
    private final String mode, songId;
    private final List<String> selectedIds;
    private final BooleanSupplier externalCancelled;
    private final Progress observer;
    private final long generation;
    private final Object lifecycle = new Object();
    private long nextConditionsCheck, nextFreshCheck;
    private static final long FRESH_CHECK_INTERVAL_MS = TimeUnit.MINUTES.toMillis(10);
    private static final long NOTIFICATION_INTERVAL_MS = TimeUnit.SECONDS.toMillis(5);
    private long lastNotificationAt = -1;
    private String lastNotificationMessage = "";
    private int lastNotificationProgress = -1;
    private volatile DownloadEngine engine;
    private volatile boolean ownsLock, aborted;
    private volatile String conditionReason = "";
    private AppSettings settings;
    private String origin = "sync";
    private long duplicateRetryId, failureRetryId, filteredRetryId;
    private int done, total;

    public SyncSession(Context context, String mode, String songId,
                       BooleanSupplier externalCancelled, Progress observer) {
        this(context, mode, songId, Collections.emptyList(), externalCancelled, observer);
    }
    public SyncSession(Context context, String mode, String songId, List<String> selectedIds,
                       BooleanSupplier externalCancelled, Progress observer) {
        String requestedMode = mode == null ? "auto" : mode;
        if (!java.util.Arrays.asList("auto", "sync", "refresh", "download", "selected", "index", "search", "searchSelected",
                "duplicateRetry", "failureRetry", "filteredRetry").contains(requestedMode))
            throw new IllegalArgumentException("פעולת העדכון אינה תקינה");
        if ("selected".equals(requestedMode) || "searchSelected".equals(requestedMode)) this.selectedIds = DownloadSelection.validate(selectedIds);
        else {
            if (selectedIds != null && !selectedIds.isEmpty())
                throw new IllegalArgumentException("בחירת השירים אינה מתאימה לפעולה הזאת");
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
        // Catalog fetches, file hashing and indexing use the same cancellation
        // boundary. A changed user condition stops them with its actual reason.
        long now = android.os.SystemClock.elapsedRealtime();
        if (settings != null && now >= nextConditionsCheck) {
            nextConditionsCheck = now + 750;
            conditionReason = "auto".equals(mode) && !settings.automaticAllowed(java.time.LocalDateTime.now())
                    ? "שעות העדכון הסתיימו. ההורדה תמשיך בחלון העדכון הבא"
                    : UpdateConditions.blockedReason(ctx, settings, "index".equals(mode));
        }
        return !conditionReason.isEmpty();
    }
    private void check() throws InterruptedException {
        if (cancelled()) throw new InterruptedException("העדכון נעצר");
    }
    public void abort() {
        synchronized (lifecycle) {
            aborted = true;
            // Keep the ownership check atomic with releasing SYNC_LOCK. An old
            // service's late cleanup must never cancel a newer HTTPS session.
            if (ownsLock) NetClient.cancelActive();
            DownloadEngine active = engine;
            if (active != null) active.abort();
        }
    }
    static String initialMessage(String mode) {
        if ("search".equals(mode)) return "מתחיל חיפוש מוזיקה";
        if ("refresh".equals(mode)) return "סורק את מקורות המוזיקה";
        if ("index".equals(mode)) return "בודק את ספריית המוזיקה";
        if (java.util.Arrays.asList("download", "selected", "searchSelected", "duplicateRetry", "failureRetry", "filteredRetry").contains(mode))
            return "מתחיל הורדת מוזיקה";
        return "מתחיל את העדכון";
    }
    public Outcome run() {
        boolean scheduled = "auto".equals(mode);
        synchronized (App.SETTINGS_LOCK) {
            // A late task from a stopped service must not take the lock or
            // overwrite state belonging to a newly accepted request.
            if (aborted || externalCancelled.getAsBoolean() || Thread.currentThread().isInterrupted()
                    || generation != App.CANCEL_GENERATION.get()) return Outcome.SUCCESS;
            settings = AppSettings.load(ctx);
            if (!settings.newOnly() && !"range".equals(settings.dateMode) && !"recent".equals(settings.dateMode)) {
                // Keep this session's inclusive range stable even if a fresh-items poll crosses midnight.
                java.time.LocalDate today = java.time.LocalDate.now();
                settings.dateFrom = settings.rangeStart(today, java.time.ZoneId.systemDefault()).toString();
                settings.dateTo = today.toString(); settings.dateMode = "range";
            }
            if (scheduled && (!settings.autoEnabled || !settings.automaticAllowed(java.time.LocalDateTime.now()))) return Outcome.SUCCESS;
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
            if ("search".equals(mode)) store.beginSearch(songId);
            store.state("lastAttempt", Long.toString(System.currentTimeMillis()));
            state("starting", initialMessage(mode), 0, true);
            check();
            origin = "auto".equals(mode) ? "auto" : "searchSelected".equals(mode)
                    ? SongSearch.isDateRequest(songId) ? "dateSearch" : "nameSearch" : "sync";
            Song journalSong = null;
            if ("duplicateRetry".equals(mode)) {
                duplicateRetryId = Long.parseLong(songId);
                DuplicateLog event = store.duplicateEvent(duplicateRetryId);
                if (event == null) throw new IllegalArgumentException("הרשומה הזאת כבר לא נמצאת ביומן");
                String blocked = event.retryBlockedReason(settings);
                if (!blocked.isEmpty()) throw new IllegalArgumentException(blocked);
                journalSong = event.snapshotSong(); origin = event.origin;
            } else if ("failureRetry".equals(mode)) {
                failureRetryId = Long.parseLong(songId);
                FailureLog event = store.failureEvent(failureRetryId);
                if (event == null) throw new IllegalArgumentException("הרשומה הזאת כבר לא נמצאת ביומן");
                String blocked = event.retryBlockedReason(settings);
                if (!blocked.isEmpty()) throw new IllegalArgumentException(blocked);
                journalSong = event.snapshotSong(); origin = event.origin;
            } else if ("filteredRetry".equals(mode)) {
                filteredRetryId = Long.parseLong(songId);
                FilteredLog event = store.filteredEvent(filteredRetryId);
                if (event == null) throw new IllegalArgumentException("הרשומה הזאת כבר לא נמצאת ביומן");
                String blocked = event.retryBlockedReason(settings);
                if (!blocked.isEmpty()) throw new IllegalArgumentException(blocked);
                journalSong = event.snapshotSong(); origin = event.origin;
            }
            if (journalSong != null) { store.ensureRetrySong(journalSong); store.resetTechnicalFailures(journalSong.id); }
            List<String> acceptedSelection = new ArrayList<>();
            if (!selectedIds.isEmpty()) for (Song song : selectionCandidates(selectedIds)) {
                acceptedSelection.add(song.id); store.resetTechnicalFailures(song.id);
            }
            // Recover old sessions only after freezing which explicit ids were eligible.
            // A queued/downloading row must not enter this request merely because recovery reset it.
            store.recoverInterrupted();
            DownloadEngine.cleanInterrupted(ctx);
            boolean nameSearchDownload = "nameSearch".equals(origin);
            Storage storage = new Storage(ctx, store, settings, nameSearchDownload); storage.cleanPending();
            if (mode.equals("index")) {
                state("indexing", "בודק אילו שירים כבר נמצאים בתיקייה", 0, true);
                Storage.IndexResult result = storage.index(this::cancelled, message -> state("indexing", message, 0, true), true);
                state("done", "הסריקה הסתיימה. נמצאו " + result.checked + " קובצי שמע" + (result.failed > 0 ? ". " + result.failed + " קבצים לא נפתחו לבדיקה" : "") + (result.incomplete ? ". יש עוד תיקיות שלא נסרקו. אפשר לבחור תיקייה קטנה יותר" : ""), 100, false);
                completed = true; return Outcome.SUCCESS;
            }
            if (store.remainingGeneralBytes(settings) <= 0) {
                state("quota", "מכסת השימוש הכללית נוצלה. אפשר להגדיל אותה בהגדרות או להמתין לחידושה", 0, false);
                completed = true; return Outcome.SUCCESS;
            }
            NetClient.setBudget(new NetClient.Budget() {
                private Store.Reservation reservation;
                @Override public int reserve(int requested) { reservation = store.reserve(requested, settings); return reservation.amount; }
                @Override public void refund(int unused) { store.refund(reservation, unused); }
            });
            if ("search".equals(mode)) {
                state("searching", "מחפש שירים במקורות שבחרת", 0, true);
                SourceRepository.Result search = new SourceRepository(ctx, settings, this::cancelled).search(songId);
                int enabled = 0, usable = 0;
                for (int i = 0; i < search.statuses.length(); i++) {
                    String status = search.statuses.getJSONObject(i).optString("status");
                    if (!"disabled".equals(status)) enabled++;
                    if ("ok".equals(status) || "partial".equals(status)) usable++;
                    if ("error".equals(status) || "partial".equals(status)) sourceErrors++;
                }
                resolveSizes(search.songs, "searching");
                synchronized (store) { check(); store.mergeSearchResults(songId, search.songs, search.statuses); }
                if (store.remainingGeneralBytes(settings) <= 0) {
                    state("quota", "מכסת השימוש הכללית נוצלה בזמן החיפוש. התוצאות שכבר נמצאו נשמרו, ואפשר להמשיך כשהמכסה תתחדש או להגדיל אותה בהגדרות", 0, false);
                    completed = true; return Outcome.SUCCESS;
                }
                if (enabled == 0) throw new java.io.IOException("צריך לבחור לפחות מקור אחד במסך המקורות");
                if (usable == 0) throw new java.io.IOException("החיפוש לא הושלם. אפשר לראות את פרטי המקורות ולנסות שוב");
                int found = store.searchPage(settings).info.optInt("total");
                String summary = found > 0 ? "נמצאו " + found + " שירים. אפשר לבחור מה להוריד במסך החיפוש"
                        : "לא נמצאו שירים שמתאימים לחיפוש במקורות שנבדקו. אפשר לנסות שם אחר או טווח תאריכים אחר";
                if (sourceErrors > 0) summary += ". חלק מהמקורות נבדקו רק בחלקם. הפרטים מופיעים לצד תוצאות החיפוש";
                state(sourceErrors > 0 ? "partial" : "done", summary, 100, false);
                completed = true; return Outcome.SUCCESS;
            }
            // A completed explicit scan already prepared the current catalog.
            // Reuse it for an immediate manual update instead of requesting every
            // source twice. A policy change or a stale/failed scan invalidates it.
            boolean reusePrepared = "sync".equals(mode) && preparedCatalogIsFresh(store, settings, System.currentTimeMillis());
            if (reusePrepared) {
                long age = System.currentTimeMillis() - Long.parseLong(store.readState("preparedCatalogAt", "0"));
                nextFreshCheck = android.os.SystemClock.elapsedRealtime() + Math.max(0, FRESH_CHECK_INTERVAL_MS - age);
            }
            // Explicit selections never refresh providers.
            if (selectedIds.isEmpty() && journalSong == null && !reusePrepared) {
                store.state("preparedCatalogAt", "0");
                state("catalog", "בודק מה חדש במקורות שבחרת", 0, true);
                SourceRepository.Result catalog = new SourceRepository(ctx, settings, this::cancelled).load();
                synchronized (store) {
                    // A previous folder's response must not reactivate its rows
                    // after settings changed and invalidated that catalog.
                    check();
                    if (settings.newOnly() || settings.continuousUpdates) store.mergeIncremental(catalog.songs, catalog.botArchiveSnapshots, settings.newSince);
                    else store.mergeCatalog(catalog.songs, catalog.statuses, catalog.botArchiveSnapshots);
                    store.state("sources", catalog.statuses.toString());
                    SourceRepository.commitCheckpoints(ctx, catalog);
                }
                int usable = 0, enabled = 0;
                for (int i = 0; i < catalog.statuses.length(); i++) {
                    String status = catalog.statuses.getJSONObject(i).optString("status");
                    if (!"disabled".equals(status)) enabled++;
                    if ("ok".equals(status) || "partial".equals(status)) usable++;
                    if ("error".equals(status) || "partial".equals(status)) sourceErrors++;
                }
                if (store.remainingGeneralBytes(settings) <= 0) {
                    state("quota", "מכסת השימוש הכללית נוצלה בזמן בדיקת המקורות. השירים שכבר נמצאו נשמרו ברשימה", 0, false);
                    completed = true; return Outcome.SUCCESS;
                }
                if (enabled == 0) throw new java.io.IOException("צריך לבחור לפחות מקור אחד במסך המקורות");
                if (usable == 0) throw new java.io.IOException("לא הצלחנו לקרוא את המקורות שבחרת. פירוט השגיאות מופיע במסך המקורות");
                store.state("lastRefresh", Long.toString(System.currentTimeMillis()));
                nextFreshCheck = android.os.SystemClock.elapsedRealtime() + FRESH_CHECK_INTERVAL_MS;
                if ("refresh".equals(mode)) {
                    // Refresh must inspect the current storage, not just the
                    // index left by a previous session. This permits all known
                    // identity/metadata/checksum duplicates to be rejected now.
                    boolean prepared = sourceErrors == 0 && !settings.treeUri.isEmpty();
                    if (!settings.treeUri.isEmpty()) {
                        state("indexing", "בודק את התיקייה כדי למנוע הורדות כפולות", 0, true);
                        Storage.IndexResult local = storage.index(this::cancelled, message -> state("indexing", message, 0, true));
                        check();
                        prepared &= !local.incomplete && local.failed == 0;
                        precheckDuplicates(storage);
                    }
                    resolveSizes(store.candidates(settings, ""), "catalog");
                    if (!settings.excludedTitleWords.isEmpty() || settings.maxFileMb > 0) store.recordFilteredSkips(settings, origin);
                    check();
                    if (prepared && store.remainingGeneralBytes(settings) > 0) {
                        store.state("preparedCatalogKey", settings.catalogPreparationKey() + "|" + BotRangePolicy.choice(store, settings));
                        store.state("preparedCatalogAt", Long.toString(System.currentTimeMillis()));
                    }
                    int matching = store.catalogSummary(settings).optInt("eligibleCount");
                    state(sourceErrors > 0 ? "partial" : "done", "הרשימה עודכנה: " + matching + " שירים לפי ההגדרות שבחרת"
                            + (sourceErrors > 0 ? ". חלק מהמקורות לא נבדקו במלואם. פרטים במסך המקורות" : ""), 100, false);
                    completed = true; return Outcome.SUCCESS;
                }
            }
            storage.root();
            state("indexing", "בודק את התיקייה כדי למנוע הורדות כפולות", 0, true);
            Storage.IndexResult index = storage.index(this::cancelled, message -> state("indexing", message, 0, true));
            check();
            if (index.incomplete) throw new java.io.IOException("יש יותר מדי קבצים בתיקייה לסריקה אחת. כדאי לבחור תיקייה קטנה יותר");
            if (index.failed > 0) store.state("indexWarning", "לא היה אפשר לבדוק " + index.failed + " קבצים קיימים");
            else store.state("indexWarning", "");
            if (selectedIds.isEmpty() && journalSong == null) {
                precheckDuplicates(storage);
                if (!reusePrepared) resolveSizes(store.candidates(settings, ""), "catalog");
            }
            if (("auto".equals(mode) || "sync".equals(mode)) && (!settings.excludedTitleWords.isEmpty() || settings.maxFileMb > 0)) {
                check(); store.recordFilteredSkips(settings, origin); check();
            }
            List<Song> queue = journalSong != null ? Collections.singletonList(journalSong)
                    : selectedIds.isEmpty() ? store.candidates(settings, songId)
                    : acceptedSelection.isEmpty() ? Collections.emptyList() : selectionCandidates(acceptedSelection);
            total = queue.size();
            UpdateQueue updates = selectedIds.isEmpty() && journalSong == null ? new UpdateQueue(queue, settings) : null;
            java.util.Iterator<Song> selection = queue.iterator();
            boolean checkFresh = updates != null && ("sync".equals(mode) || "auto".equals(mode))
                    && "newFirst".equals(settings.freshUpdatesPolicy);
            if (nextFreshCheck == 0) nextFreshCheck = android.os.SystemClock.elapsedRealtime() + FRESH_CHECK_INTERVAL_MS;
            engine = new DownloadEngine(ctx, store, settings, this::cancelled, scheduled);
            DuplicateDetector detector = new DuplicateDetector(store, storage, settings, this::cancelled);
            while (true) {
                UpdatePause.await(this::cancelled);
                check();
                if (scheduled && !settings.automaticAllowed(java.time.LocalDateTime.now())) throw new DownloadEngine.WindowException();
                if (checkFresh && android.os.SystemClock.elapsedRealtime() >= nextFreshCheck) {
                    if (store.remainingBytes(settings) <= 0) { quota = true; break; }
                    state("catalog", "בודק אם נוספו שירים חדשים לפני המשך ההורדה", 0, true);
                    SourceRepository.Result recent = new SourceRepository(ctx, settings, this::cancelled).loadRecent();
                    synchronized (store) {
                        check();
                        store.mergeIncremental(recent.songs, recent.botArchiveSnapshots, (settings.newOnly() || settings.continuousUpdates) ? settings.newSince : 0);
                        store.state("sources", recent.statuses.toString());
                        SourceRepository.commitCheckpoints(ctx, recent);
                    }
                    // Only inspect newly scanned arrivals here; the existing
                    // queue was already checked. Do not repeatedly probe old
                    // unavailable sizes or recheck every pending song.
                    java.util.Set<String> recentIds = new java.util.HashSet<>();
                    for (Song item : recent.songs) recentIds.add(item.id);
                    List<Song> arrivals = new ArrayList<>();
                    for (Song item : store.candidates(settings, "")) if (recentIds.contains(item.id)) arrivals.add(item);
                    precheckDuplicates(storage, arrivals);
                    resolveSizes(arrivals, "catalog");
                    synchronized (store) {
                        check();
                        if (!settings.excludedTitleWords.isEmpty() || settings.maxFileMb > 0) store.recordFilteredSkips(settings, origin);
                        updates.refresh(store.candidates(settings, ""));
                    }
                    for (int i = 0; i < recent.statuses.length(); i++) {
                        String status = recent.statuses.getJSONObject(i).optString("status");
                        if ("error".equals(status) || "partial".equals(status)) sourceErrors++;
                    }
                    nextFreshCheck = android.os.SystemClock.elapsedRealtime() + FRESH_CHECK_INTERVAL_MS;
                    total = done + updates.size();
                    if (store.remainingBytes(settings) <= 0) { quota = true; break; }
                }
                Song queued = updates != null ? updates.take() : selection.hasNext() ? selection.next() : null;
                if (queued == null) break;
                final Song song;
                if (!selectedIds.isEmpty()) {
                    List<Song> current = selectionCandidates(Collections.singletonList(queued.id));
                    if (current.isEmpty()) { done++; continue; }
                    song = current.get(0);
                } else song = queued;
                if (scheduled && !settings.automaticAllowed(java.time.LocalDateTime.now())) throw new DownloadEngine.WindowException();
                String previousStatus = store.statusForSong(song.id);
                boolean[] approved = {duplicateRetryId > 0};
                while (true) {
                    try {
                        TransferResult result = transfer(song, storage, detector, approved);
                        if (result.saved) added++; else duplicates++;
                        if ("searchSelected".equals(mode)) store.markSearchHandled(song.id);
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
                            unfinished(song, previousStatus, "new", ""); throw new InterruptedException("העדכון נעצר");
                        }
                        if (DownloadFailurePolicy.isNetwork(e)) {
                            unfinished(song, previousStatus, "new", "");
                            throw new DownloadEngine.ConditionsException("החיבור להורדה נקטע. השיר לא נספר ככישלון טכני ואפשר להמשיך כשהחיבור יחזור");
                        }
                        if (DownloadFailurePolicy.isTechnical(e)) {
                            int attempts = store.recordTechnicalFailure(song, friendly(e), DownloadFailurePolicy.kind(e), origin);
                            if (attempts < 3) {
                                state("retrying", "ההורדה של " + song.title + " לא הצליחה. ניסיון " + (attempts + 1) + " מתוך 3", 0, true);
                                try { retryPause(attempts); }
                                catch (InterruptedException interrupted) { unfinished(song, previousStatus, "new", ""); throw interrupted; }
                                continue;
                            }
                            unfinished(song, previousStatus, "error", "ההורדה לא הצליחה אחרי 3 ניסיונות. אפשר לנסות שוב מיומן הפעילות");
                        } else unfinished(song, previousStatus, "error", friendly(e));
                        errors++; done++; break;
                    }
                }
            }
            store.state("lastSync", Long.toString(System.currentTimeMillis()));
            String summary = "נשמרו " + added + " שירים חדשים" + (duplicates > 0 ? ". דילגנו על " + duplicates + " שירים שכבר קיימים" : "")
                    + (errors > 0 ? ". " + errors + " הורדות לא הצליחו. אפשר לנסות שוב" : "")
                    + (quota ? ". לשאר הקבצים לא נשאר מספיק נפח במכסת העדכון" : "");
            if (index.failed > 0) summary += ". " + index.failed + " קבצים בתיקייה לא נפתחו לבדיקת כפילויות";
            if (total == 0) summary = selectedIds.isEmpty()
                    ? "לא נמצאו שירים חדשים לפי ההגדרות שבחרת. אפשר לבדוק את הטווח או את המקורות"
                    : "לא נשארו שירים זמינים להורדה מתוך הבחירה שלך";
            if (("auto".equals(mode) || "sync".equals(mode)) && store.catalogSummary(settings).optInt("wordFilteredCount") > 0)
                summary += ". שירים סוננו לפי המילים או מגבלת הגודל שהוגדרו. הפרטים ביומן הפעילות";
            if (sourceErrors > 0) summary += ". חלק מהמקורות לא נבדקו במלואם. פרטים במסך המקורות";
            state(quota ? "quota" : errors > 0 || sourceErrors > 0 ? "partial" : "done", summary, 100, false);
            completed = true; return Outcome.SUCCESS;
        } catch (DownloadEngine.ConditionsException e) {
            state("waiting", e.getMessage(), 0, false); completed = true; return Outcome.RETRY;
        } catch (DownloadEngine.WindowException e) {
            state("waiting", e.getMessage(), 0, false); completed = true; return Outcome.SUCCESS;
        } catch (InterruptedException e) {
            if (!conditionReason.isEmpty()) {
                state("waiting", conditionReason, 0, false); completed = true; return Outcome.RETRY;
            }
            state("stopped", "העדכון נעצר. שירים שכבר נשמרו נשארו בתיקייה", 0, false); return Outcome.SUCCESS;
        } catch (Exception e) {
            failed = true;
            if (cancelled()) {
                if (!conditionReason.isEmpty()) {
                    state("waiting", conditionReason, 0, false); completed = true; return Outcome.RETRY;
                }
                state("stopped", "העדכון נעצר", 0, false); return Outcome.SUCCESS;
            }
            state("error", friendly(e), 0, false);
            return Outcome.FAILURE;
        } finally {
            try {
                NetClient.setBudget(null);
                DownloadEngine current = engine; engine = null; if (current != null) current.abort();
                store.recoverInterrupted();
                if (!completed && !failed && externalCancelled.getAsBoolean()) state("stopped", "העדכון נעצר. אפשר להפעיל אותו שוב", 0, false);
            } finally {
                synchronized (lifecycle) {
                    UpdatePause.finish(); App.running = false; ownsLock = false; App.SYNC_LOCK.unlock();
                }
            }
        }
    }
    private void state(String phase, String message, int progress, boolean running) {
        if ("search".equals(mode) && !running) {
            String status = "done".equals(phase) ? "complete" : "partial".equals(phase) ? "partial"
                    : "stopped".equals(phase) || "waiting".equals(phase) ? "cancelled" : "error";
            store.finishSearch(songId, status, message);
        }
        writeState(ctx, phase, message, progress, running, done, total);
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
            throw new IllegalArgumentException("תוצאות החיפוש השתנו. צריך לבחור שוב את השירים מהרשימה הנוכחית");
        return "searchSelected".equals(mode) ? store.searchReviewCandidates(settings, ids)
                : store.selectedCandidates(settings, ids);
    }
    static void writeState(Context context, String phase, String message, int progress,
                           boolean running, int done, int total) {
        Store store = Store.get(context);
        try {
            JSONObject value = new JSONObject().put("running", running).put("phase", phase)
                    .put("message", message).put("progress", progress).put("done", done).put("total", total)
                    .put("lastSync", Long.parseLong(store.readState("lastSync", "0")))
                    .put("lastAttempt", Long.parseLong(store.readState("lastAttempt", "0")));
            store.state("sync", value.toString());
        } catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
    }
    public static void startupError(Context context, String message) {
        writeState(context, "error", message, 0, false, 0, 0);
    }
    static String friendly(Exception e) {
        if (e instanceof javax.net.ssl.SSLException) return "החיבור המאובטח לא עובד. כדאי לבדוק את הרשת ואת תעודות האבטחה במכשיר";
        if (e instanceof java.net.UnknownHostException) return "אין חיבור למקור. כדאי לבדוק שהאינטרנט עובד";
        if (e instanceof java.net.SocketTimeoutException) return "המקור לא ענה בזמן. אפשר לנסות שוב";
        if (e instanceof SecurityException) return "אין גישה לתיקייה. צריך לבחור אותה שוב בהגדרות";
        String text = e.getMessage();
        if (text != null && text.matches("(?s).*[\\u0590-\\u05ff].*") && text.length() < 400) return text;
        return "הפעולה לא הצליחה. כדאי לבדוק את החיבור לאינטרנט ואת הגישה והמקום הפנוי בתיקיית השמירה";
    }
    private static final class TransferResult {
        final boolean saved; final String uri;
        TransferResult(boolean saved, String uri) { this.saved = saved; this.uri = uri; }
    }
    /** Sizes from provider metadata are preferred, then the cached exact
     * identity, then a header-only network probe. No audio bytes are consumed.
     * Unavailable lengths remain unknown, not zero-byte estimates.
     */
    static boolean preparedCatalogIsFresh(Store store, AppSettings settings, long now) {
        long scanned;
        try { scanned = Long.parseLong(store.readState("preparedCatalogAt", "0")); }
        catch (NumberFormatException invalid) { return false; }
        return scanned > 0 && now >= scanned && now - scanned < FRESH_CHECK_INTERVAL_MS
                && (settings.catalogPreparationKey() + "|" + BotRangePolicy.choice(store, settings)).equals(store.readState("preparedCatalogKey", ""));
    }
    private void resolveSizes(List<Song> songs, String phase) throws Exception {
        int total = 0, checked = 0;
        for (Song song : songs) if (song.size <= 0 && !song.url.isEmpty()) total++;
        if (total == 0) return;
        for (Song song : songs) {
            if (song.size > 0 || song.url.isEmpty()) continue;
            check();
            if (store.remainingGeneralBytes(settings) <= 0) break;
            Song cached = store.song(song.id);
            if (cached != null && cached.size > 0 && cached.url.equals(song.url) && cached.revision.equals(song.revision))
                song.size = cached.size;
            else {
                if (checked == 0 || checked % 10 == 0)
                    state(phase, "בודק נפחי קבצים: " + checked + " / " + total, checked * 100 / total, true);
                try { song.size = NetClient.probeAudioSize(song.url, this::cancelled); }
                catch (java.io.IOException unavailable) { check(); }
            }
            check(); checked++;
            if (song.size > 0) store.recordProbedSize(song);
        }
    }
    // Cheap local metadata/history preflight. Acoustic matching still follows download.
    private void precheckDuplicates(Storage storage) throws Exception {
        precheckDuplicates(storage, store.candidates(settings, ""));
    }
    private void precheckDuplicates(Storage storage, List<Song> candidates) throws Exception {
        DuplicateDetector detector = new DuplicateDetector(store, storage, settings, this::cancelled);
        for (Song item : candidates) {
            check();
            String uri = store.historicalUri(item);
            String kind = "exact", reason = "השיר הזה כבר הורד בעבר דרך האפליקציה";
            if (uri.isEmpty()) {
                uri = store.knownUri(item);
                if (!uri.isEmpty() && !uri.startsWith("history:") && !storage.unchanged(store.audioFile(uri))) uri = "";
                reason = "השיר הזה כבר נמצא בתיקיית המוזיקה";
            }
            if (uri.isEmpty()) {
                uri = store.md5DuplicateUri(item.md5);
                if (!uri.isEmpty() && !storage.unchanged(store.audioFile(uri))) uri = "";
                reason = "פרטי הקובץ תואמים לקובץ שכבר קיים";
            }
            if (uri.isEmpty()) {
                DuplicateDetector.Match match = detector.beforeDownload(item);
                if (match.found()) { uri = match.uri; kind = match.kind; reason = match.reason; }
            }
            if (!uri.isEmpty()) { store.complete(item, uri, true, kind, reason); store.recordDuplicate(item, uri, kind, reason, origin); }
        }
    }
    private TransferResult transfer(Song song, Storage storage, DuplicateDetector detector, boolean[] approved) throws Exception {
        check();
        if (filteredRetryId <= 0 && settings.sizeBlocked(song)) throw new DownloadEngine.SizeBlockedException(Math.max(song.size, song.sizeLowerBound), song.size > 0);
        String known = approved[0] ? "" : store.knownUri(song);
        if (!known.isEmpty() && !known.startsWith("history:") && !storage.unchanged(store.audioFile(known))) {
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
        if (!previous.isEmpty() && skipDuplicate(song, previous, "exact", "השיר הזה כבר הורד בעבר דרך האפליקציה", approved))
            return new TransferResult(false, previous);
        String matchingFile = approved[0] ? "" : store.md5DuplicateUri(song.md5);
        while (!matchingFile.isEmpty() && !storage.unchanged(store.audioFile(matchingFile))) {
            store.forgetUnavailableFile(matchingFile); matchingFile = store.md5DuplicateUri(song.md5);
        }
        if (!matchingFile.isEmpty() && skipDuplicate(song, matchingFile, "exact", "פרטי הקובץ תואמים לקובץ שכבר קיים", approved))
            return new TransferResult(false, matchingFile);
        if (!approved[0]) {
            DuplicateDetector.Match match = detector.beforeDownload(song);
            if (match.found() && skipDuplicate(song, match.uri, match.kind, match.reason, approved))
                return new TransferResult(false, match.uri);
        }
        File file = null;
        try {
            store.status(song.id, "downloading", "");
            state("downloading", "מוריד: " + song.title, 0, true);
            file = engine.download(song, (received, length) -> state("downloading", "מוריד: " + song.title,
                    length > 0 ? (int)Math.min(99, received * 100 / length) : 0, true), filteredRetryId <= 0);
            check(); state("checking", "בודק את תוכן הקובץ לפני השמירה", 100, true);
            AudioContent.validate(file);
            AudioHasher.Hashes hashes = AudioHasher.hash(file, this::cancelled);
            song.mime = hashes.mime; song.size = hashes.size;
            if (!song.md5.isEmpty() && !song.md5.equalsIgnoreCase(hashes.md5))
                throw new DownloadFailurePolicy.TechnicalException("checksum", "הקובץ שהתקבל לא תואם לקובץ במקור. צריך לרענן את הרשימה ולנסות שוב");
            String duplicate = approved[0] ? "" : store.duplicateUri(hashes);
            while (!duplicate.isEmpty() && !storage.unchanged(store.audioFile(duplicate))) {
                store.forgetUnavailableFile(duplicate); duplicate = store.duplicateUri(hashes);
            }
            if (!duplicate.isEmpty() && skipDuplicate(song, duplicate, "exact", "תוכן הקובץ זהה לקובץ שכבר קיים", approved))
                return new TransferResult(false, duplicate);
            String historical = approved[0] ? "" : store.historicalDuplicateUri(hashes);
            if (!historical.isEmpty() && skipDuplicate(song, historical, "exact", "תוכן הקובץ זהה לשיר שהורד בעבר דרך האפליקציה", approved))
                return new TransferResult(false, historical);
            AudioMetadata.Value metadata = AudioMetadata.read(file, this::cancelled).fallback(song);
            if (metadata.durationMs > 0) song.durationMs = metadata.durationMs;
            AcousticFingerprint.Result acoustic = null;
            if (!approved[0]) {
                DuplicateDetector.Match match = detector.metadataMatch(song, metadata);
                if (!match.found() && detector.needsAcoustic(metadata.durationMs)) {
                    state("checking", "משווה את השמע לשירים שכבר קיימים", 100, true);
                    acoustic = AcousticFingerprint.read(file, this::cancelled);
                    check(); metadata = metadata.duration(acoustic.durationMs);
                    if (metadata.durationMs > 0) song.durationMs = metadata.durationMs;
                    match = detector.acousticMatch(acoustic);
                }
                if (match.found() && skipDuplicate(song, match.uri, match.kind, match.reason, approved))
                    return new TransferResult(false, match.uri);
            }
            if (acoustic == null) {
                // Save bounded, local acoustic evidence at delivery time so deletion or
                // replacement of this file cannot erase cross-format duplicate protection.
                state("checking", "שומר פרטי זיהוי למניעת הורדות חוזרות", 100, true);
                acoustic = AcousticFingerprint.read(file, this::cancelled);
                check(); metadata = metadata.duration(acoustic.durationMs);
                if (metadata.durationMs > 0) song.durationMs = metadata.durationMs;
            }
            check();
            if (hashes.size > store.remainingDownloadBytes(settings, java.time.LocalDate.now()))
                throw new DownloadEngine.QuotaException("לא נשאר מספיק נפח במכסת ההורדות לשמירת הקובץ");
            state("saving", "שומר את הקובץ בתיקייה שבחרת", 100, true);
            String savedUri = storage.save(file, song, hashes, this::cancelled, metadata, acoustic);
            detector.saved(song, savedUri, acoustic);
            return new TransferResult(true, savedUri);
        } finally { if (file != null) file.delete(); }
    }
    private boolean skipDuplicate(Song song, String existingUri, String kind, String reason, boolean[] approved) throws Exception {
        if (approved[0]) return false;
        if ("searchSelected".equals(mode)) {
            state("duplicate_review", "נמצא שיר דומה. צריך לבחור אם להוריד אותו בכל זאת", 0, true);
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
