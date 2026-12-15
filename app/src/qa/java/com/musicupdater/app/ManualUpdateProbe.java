package com.musicupdater.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.SystemClock;
import androidx.documentfile.provider.DocumentFile;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Shared, QA-only assertions for the actual manual service in Android and Gesher. */
public final class ManualUpdateProbe implements AutoCloseable {
    public interface Dispatch { void command(String action) throws Exception; }
    public interface TransferCheck { void verify() throws Exception; }
    private interface Condition { boolean ready() throws Exception; }
    private final Context context;
    private final Store store;
    private final Dispatch dispatch;
    private final String dispatchName;
    private final AppSettings previousSettings;
    private final Map<String, ?> previousHistory;
    private final JSONArray observed = new JSONArray();
    private String previousObservation = "";
    private boolean keepFile;
    private File orphan, keeper;
    private final long usedBefore;
    public final LocalUpdateFixture server;

    public ManualUpdateProbe(Context context, Context assetContext, Dispatch dispatch, String dispatchName) throws Exception {
        this(context, assetContext, dispatch, dispatchName, LocalDate.now().toString());
    }

    /** A historical publication date lets search tests retain the real provider and TLS path. */
    public ManualUpdateProbe(Context context, Context assetContext, Dispatch dispatch, String dispatchName,
                             String publicationDate) throws Exception {
        this(context, assetContext, dispatch, dispatchName, publicationDate, false);
    }

    public ManualUpdateProbe(Context context, Context assetContext, Dispatch dispatch, String dispatchName,
                             String publicationDate, boolean includeDateSearchSong) throws Exception {
        this(context, assetContext, dispatch, dispatchName, publicationDate, includeDateSearchSong, false);
    }

    public ManualUpdateProbe(Context context, Context assetContext, Dispatch dispatch, String dispatchName,
                             String publicationDate, boolean includeDateSearchSong, boolean includeFilteredSong) throws Exception {
        this.context = context; this.store = Store.get(context); this.dispatch = dispatch; this.dispatchName = dispatchName;
        require(idle(), "A previous update must be idle before creating the test fixture");
        previousSettings = AppSettings.load(context);
        require(!previousSettings.treeUri.isEmpty(), "The test must supply a real writable destination");
        previousHistory = new HashMap<>(context.getSharedPreferences("source_status", Context.MODE_PRIVATE).getAll());
        AppSettings test = new AppSettings(); test.apply(previousSettings.toJson());
        test.autoEnabled = false; test.wifiOnly = false; test.chargingOnly = false;
        test.sourceNigun = true; test.sourceNews = false; test.sourceBot = false; test.sourceShmil = false; test.driveEnabled = false;
        test.dateMode = "recent"; test.lookbackDays = 1; test.includeUndated = false; test.folderMode = "none";
        test.excludedTitleWords = new java.util.ArrayList<>();
        test.dailyLimitMb = 10; test.save(context);
        usedBefore = store.todayBytes();
        LocalUpdateFixture created = null;
        try (InputStream ca = assetContext.getAssets().open("update-fixture/ca.pem");
             InputStream certificate = assetContext.getAssets().open("update-fixture/server.pem");
             InputStream key = assetContext.getAssets().open("update-fixture/server-key.pem")) {
            created = new LocalUpdateFixture(ca, certificate, key, LocalDate.parse(publicationDate).toString(), includeDateSearchSong, includeFilteredSong);
        } catch (Exception failure) {
            try { if (created != null) created.close(); }
            finally { previousSettings.save(context); }
            throw failure;
        }
        server = created;
    }

    public static boolean idle() {
        return !ManualUpdateService.isRequested() && !App.running && !App.SYNC_LOCK.isLocked();
    }
    public void keepCompletedFileForRestart() { keepFile = true; }
    private static void require(boolean value, String message) { if (!value) throw new AssertionError(message); }
    private long stamp(String key) { return Long.parseLong(store.readState(key, "0")); }
    private JSONObject snapshot() throws Exception {
        JSONObject state = new JSONObject(store.readState("sync", "{}"));
        String observation = state.optString("phase") + ":" + state.optInt("progress") + ":" + state.optBoolean("running");
        if (!observation.equals(previousObservation) && observed.length() < 100) {
            observed.put(new JSONObject().put("phase", state.optString("phase")).put("progress", state.optInt("progress"))
                    .put("running", state.optBoolean("running")).put("time", System.currentTimeMillis()));
            previousObservation = observation;
        }
        return state;
    }
    private void await(String label, Condition condition) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + TimeUnit.SECONDS.toMillis(25);
        while (SystemClock.elapsedRealtime() < deadline) {
            snapshot();
            if (condition.ready()) return;
            SystemClock.sleep(50);
        }
        throw new AssertionError(label + "; state=" + snapshot() + "; TLS fixture=" + server.failures);
    }
    private long start() throws Exception {
        long before = stamp("lastAttempt");
        dispatch.command("sync");
        await("Manual dispatch must start an actual session", () -> stamp("lastAttempt") > before);
        return stamp("lastAttempt");
    }
    private void awaitCatalog() throws Exception {
        await("Production source request must reach localhost TLS fixture", () -> server.catalogRequests.get() > 0);
        JSONObject state = snapshot();
        require(state.optBoolean("running") && "catalog".equals(state.optString("phase")), "Catalog work must be visibly running");
        require(server.hostnameValidationUnchanged(), "The test must retain hostname verification");
    }
    private void awaitProgress() throws Exception {
        await("Actual audio response must produce nonzero in-flight progress", () -> {
            JSONObject state = snapshot();
            return server.audioRequests.get() > 0 && "downloading".equals(state.optString("phase"))
                    && state.optBoolean("running") && state.optInt("progress") > 0 && state.optInt("progress") < 100;
        });
    }
    private void awaitTerminal(String expected) throws Exception {
        await("Manual session must release its active request and terminate", () -> idle() && !snapshot().optBoolean("running"));
        require(expected.equals(snapshot().optString("phase")), "Expected phase " + expected + ", observed " + snapshot());
        require(!"queued".equals(snapshot().optString("phase")), "Terminal session must not remain queued");
    }
    private String verifiedFile() throws Exception {
        require("downloaded".equals(store.statusForSong(server.songId)), "The actual pipeline must mark the synthetic song downloaded");
        String saved = store.uriForSong(server.songId);
        require(!saved.isEmpty(), "Successful update must store a destination URI");
        Storage storage = new Storage(context, store, AppSettings.load(context));
        require(storage.exists(saved), "The destination file must exist after completion");
        try (InputStream input = context.getContentResolver().openInputStream(storage.playbackUri(saved))) {
            require(input != null, "The saved file must be readable through its production playback provider");
            AudioHasher.Hashes hash = AudioHasher.hashStream(input, () -> false);
            require(server.sha256.equals(hash.fullSha256), "Saved synthetic WAV must match its source SHA-256");
            require(hash.size == server.wave.length, "Saved synthetic WAV length must be exact");
        }
        require(store.pendingFiles().length() == 0, "No pending copy may survive completion");
        require(stagedFiles() == 0, "No temporary audio download may survive completion");
        return saved;
    }
    private int stagedFiles() {
        File[] files = new File(context.getCacheDir(), "staging").listFiles((directory, name) -> name.startsWith("download-") && name.endsWith(".part"));
        return files == null ? 0 : files.length;
    }
    private JSONObject report(String scenario) throws Exception {
        return new JSONObject().put("status", "PASS").put("scenario", scenario).put("dispatch", dispatchName)
                .put("sdk", android.os.Build.VERSION.SDK_INT).put("gesher", RuntimePlatform.isGesher())
                .put("catalogRequests", server.catalogRequests.get()).put("audioRequests", server.audioRequests.get())
                .put("publicPageMetadataRequests",server.publicPageMetadataRequests.get())
                .put("catalogBytesWritten",server.catalogBytesWritten.get())
                .put("audioBytesWritten", server.audioBytesWritten.get()).put("expectedAudioBytes", server.wave.length)
                .put("lastAttempt", stamp("lastAttempt")).put("lastSync", stamp("lastSync"))
                .put("hostnameVerificationRetained", server.hostnameValidationUnchanged()).put("phases", observed)
                .put("terminal", snapshot()).put("pendingFiles", store.pendingFiles().length()).put("stagingFiles", stagedFiles());
    }
    private static JSONObject memorySample() throws Exception {
        android.os.Debug.MemoryInfo memory = new android.os.Debug.MemoryInfo();
        android.os.Debug.getMemoryInfo(memory);
        String swap = memory.getMemoryStat("summary.total-swap");
        Runtime runtime = Runtime.getRuntime();
        return new JSONObject().put("pssKiB", memory.getTotalPss())
                .put("swapKiB", swap == null ? JSONObject.NULL : Long.parseLong(swap))
                .put("usedJavaHeapKiB", (runtime.totalMemory() - runtime.freeMemory()) / 1024);
    }

    public JSONObject successfulUpdateThenNoDuplicate() throws Exception {
        File staging = new File(context.getCacheDir(), "staging");
        require(staging.isDirectory() || staging.mkdirs(), "Fixture staging directory must be available");
        orphan = File.createTempFile("download-fixture-", ".part", staging);
        keeper = File.createTempFile("fixture-keeper-", ".txt", staging);
        for (File fixture : new File[]{orphan, keeper}) {
            try (FileOutputStream out = new FileOutputStream(fixture)) { out.write(new byte[]{11, 22, 33}); out.getFD().sync(); }
        }
        long previousSync = stamp("lastSync");
        JSONObject memory = new JSONObject().put("scope", "QA app process, excludes WebView renderer")
                .put("idle", memorySample());
        start(); awaitCatalog();
        memory.put("waitingForCatalog", memorySample());
        server.releaseCatalog(); awaitProgress();
        memory.put("partialAudioTransfer", memorySample());
        // Sample real Android notifications while the synthetic server holds this transfer.
        if ("manual".equalsIgnoreCase(dispatchName) || ManualUpdateService.isRequested()) {
            android.app.NotificationManager manager = context.getSystemService(android.app.NotificationManager.class);
            // Android publishes the initial notification asynchronously.
            // Start the uninterrupted 12-sample check only after it appears.
            long deadline=SystemClock.elapsedRealtime()+2000;
            while(SystemClock.elapsedRealtime()<deadline){
                boolean posted=false;
                for(android.service.notification.StatusBarNotification n:manager.getActiveNotifications())
                    if(n.getId()==43)posted=true;
                if(posted)break;
                SystemClock.sleep(50);
            }
            String key = null;
            for (int sample = 0; sample < 12; sample++) {
                android.service.notification.StatusBarNotification active = null;
                for (android.service.notification.StatusBarNotification n : manager.getActiveNotifications()) {
                    if (n.getId() == 43) active = n;
                }
                require(active != null, "Foreground notification disappeared during transfer");
                if (key == null) key = active.getKey();
                require(key.equals(active.getKey()), "Notification identity changed during transfer");
                require((active.getNotification().flags & android.app.Notification.FLAG_ONLY_ALERT_ONCE) != 0,
                        "An update may re-alert");
                android.os.SystemClock.sleep(150);
            }
            memory.put("stableNotificationSamples",12);
        }
        server.releaseAudio(); awaitTerminal("done");
        memory.put("afterVerifiedSave", memorySample());
        require(!orphan.exists(), "A new actual session must clean its interrupted staging download");
        require(keeper.isFile() && keeper.length() == 3, "Recovery must retain a nonmatching cache file");
        String saved = verifiedFile(); long firstSync = stamp("lastSync");
        require(firstSync > previousSync, "Completed update must advance the last successful update time");
        require(server.audioRequests.get() == 1, "The first update must fetch exactly one synthetic audio response");
        start(); awaitTerminal("done");
        require(server.catalogRequests.get() == 2 && server.audioRequests.get() == 1, "Repeated update must refresh catalog without fetching duplicate audio");
        require(saved.equals(verifiedFile()), "Repeated update must preserve the same verified destination");
        require(stamp("lastSync") > firstSync, "A completed zero-new-songs update must still record success");
        require(server.catalogBytesWritten.get()==2L*server.catalogApi.length
                        +(long)server.publicPageMetadataRequests.get()*server.catalog.length,
                "Actual provider bodies must equal the indexed and supplemental page responses");
        require(store.todayBytes() - usedBefore == server.wave.length + server.catalogBytesWritten.get(),
                "Budget must reflect all actual provider bodies and the single audio body: used="
                        +(store.todayBytes()-usedBefore)+", expected="+(server.wave.length+server.catalogBytesWritten.get()));
        require(server.failures.isEmpty(), "Successful fixture must not hide TLS/network failures: " + server.failures);
        return report("complete-and-repeat").put("savedUri", saved).put("sha256", server.sha256)
                .put("songId", server.songId).put("secondRunAvoidsDuplicate", true).put("verifiedReadback", true)
                .put("interruptedStagingRecovered", true).put("unrelatedCacheFileRetained", true)
                .put("memory", memory);
    }

    public JSONObject allSourcesFailureIsTerminal() throws Exception {
        long previousSync = stamp("lastSync");
        server.catalogStatus = 503; start(); awaitCatalog(); server.releaseCatalog(); awaitTerminal("error");
        require(stamp("lastSync") == previousSync, "All-source failure must not report a successful update");
        require(server.audioRequests.get() == 0 && store.uriForSong(server.songId).isEmpty(), "A failed catalog must not create an audio file");
        require(store.pendingFiles().length() == 0 && stagedFiles() == 0, "Failed source must leave no partial file");
        JSONArray sources = new JSONArray(store.readState("sources", "[]")); boolean actualError = false;
        for (int i = 0; i < sources.length(); i++) {
            JSONObject source = sources.getJSONObject(i);
            if ("nigun".equals(source.optString("id")) && "error".equals(source.optString("status"))) actualError = true;
        }
        require(actualError, "The enabled source must expose the real 503 failure");
        return report("all-sources-failed").put("lastSuccessUnchanged", true);
    }

    public JSONObject scheduledOneTimeUpdate() throws Exception {
        AppSettings settings = AppSettings.load(context);
        // The real worker must be eligible even on days excluded by user defaults.
        settings.updateDays = 127;
        settings.autoEnabled = true; settings.windowStart = "00:00"; settings.windowEnd = "00:00";
        settings.save(context);
        long previousSync = stamp("lastSync");
        start(); awaitCatalog(); server.releaseCatalog(); awaitProgress(); server.releaseAudio(); awaitTerminal("done");
        String saved = verifiedFile();
        require(stamp("lastSync") > previousSync, "Actual automatic worker must record the completed update");
        require(server.catalogRequests.get() == 1 && server.audioRequests.get() == 1, "Automatic worker must fetch the real fixture catalog and audio once");
        require(server.catalogBytesWritten.get()==server.catalogApi.length
                        +(long)server.publicPageMetadataRequests.get()*server.catalog.length,
                "Automatic provider bytes must equal actual indexed and supplemental page responses");
        require(store.todayBytes() - usedBefore == server.wave.length + server.catalogBytesWritten.get(),
                "Automatic worker budget must match actual fixture response bytes: used="
                        +(store.todayBytes()-usedBefore)+", expected="+(server.wave.length+server.catalogBytesWritten.get()));
        require(server.failures.isEmpty(), "Automatic fixture must not hide a TLS/network error: " + server.failures);
        return report("scheduled-one-time-worker").put("savedUri", saved).put("sha256", server.sha256)
                .put("verifiedReadback", true).put("periodicTimingNotSimulated", true);
    }

    public JSONObject cancelThenResume(TransferCheck whileTransferIsPaused) throws Exception {
        long previousSync = stamp("lastSync");
        start(); awaitCatalog(); server.releaseCatalog(); awaitProgress();
        whileTransferIsPaused.verify();
        server.expectCancelledConnection(); dispatch.command("stop"); awaitTerminal("stopped");
        require(stamp("lastSync") == previousSync, "A cancelled update must not advance the successful update time");
        require(store.uriForSong(server.songId).isEmpty(), "Cancellation during transfer must not publish a final file");
        require(store.pendingFiles().length() == 0 && stagedFiles() == 0, "Cancellation must remove pending and partial downloads");
        require(store.technicalFailures(server.songId) == 0, "Cancellation must not consume a technical file/site attempt");
        require(store.failureLogPage(AppSettings.load(context), server.title).info.optInt("total") == 0,
                "Cancellation must not create a technical failure journal entry");
        server.releaseAudio(); start(); awaitTerminal("done");
        String saved = verifiedFile();
        require(stamp("lastSync") > previousSync && server.audioRequests.get() == 2, "A new manual update must really resume after cancellation");
        return report("cancel-then-resume").put("savedUri", saved).put("sha256", server.sha256)
                .put("cancelCleanedPartial", true).put("cancelTechnicalAttempts", 0).put("resumeCompleted", true);
    }

    @Override public void close() throws Exception {
        try {
            if (!idle()) { dispatch.command("stop"); await("Fixture session cleanup", ManualUpdateProbe::idle); }
            if (!keepFile) {
                removeOwnedDownload(server.songId, server.title);
                removeOwnedDownload(server.dateSongId, server.dateTitle);
                removeOwnedDownload(server.filteredSongId, server.filteredTitle);
            }
        } finally {
            try {
                try {
                    boolean removed = true;
                    for (File fixture : new File[]{orphan, keeper}) if (fixture != null && fixture.exists()) removed &= fixture.delete();
                    require(removed, "Generated recovery fixtures must be cleaned up");
                } finally { server.close(); }
            }
            finally {
                previousSettings.save(context);
                SharedPreferences.Editor history = context.getSharedPreferences("source_status", Context.MODE_PRIVATE).edit().clear();
                for (Map.Entry<String, ?> entry : previousHistory.entrySet()) {
                    Object value = entry.getValue();
                    if (value instanceof Long) history.putLong(entry.getKey(), (Long) value);
                    else if (value instanceof String) history.putString(entry.getKey(), (String) value);
                    else throw new IllegalStateException("Unexpected source history preference type");
                }
                require(history.commit(), "Source history preferences must be restored");
            }
        }
    }

    private void removeOwnedDownload(String songId, String title) throws Exception {
        String saved = store.uriForSong(songId);
        if (saved.isEmpty() || !"downloaded".equals(store.statusForSong(songId))) return;
        Uri uri = Uri.parse(saved);
        boolean removed;
        if ("file".equals(uri.getScheme())) {
            File file = new File(uri.getPath());
            require(file.getName().startsWith(title), "Cleanup must only target this generated filename");
            removed = file.delete();
        } else {
            DocumentFile document = DocumentFile.fromSingleUri(context, uri);
            require(document != null && document.getName() != null && document.getName().startsWith(title),
                    "Cleanup must only target this generated document");
            removed = document != null && document.delete();
        }
        require(removed, "Only the generated manual-update fixture file must be cleaned up");
    }
}
