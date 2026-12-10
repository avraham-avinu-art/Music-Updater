package com.musicupdater.app;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.Instrumentation;
import android.app.UiAutomation;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.database.DatabaseErrorHandler;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.webkit.WebView;
import android.view.PixelCopy;
import android.view.View;
import android.view.ViewTreeObserver;
import android.view.WindowInsets;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.work.Data;
import androidx.work.ExistingWorkPolicy;
import androidx.work.OneTimeWorkRequest;
import androidx.work.WorkInfo;
import androidx.work.WorkManager;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestName;
import org.junit.runner.RunWith;
import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import static org.junit.Assert.*;

/** Real dispatch, service/worker, HTTPS, extraction, hashing, budget and saved-file integration. */
@RunWith(AndroidJUnit4.class)
public final class ManualUpdateInstrumentedTest {
    @Rule public final TestName testName = new TestName();
    private final Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
    private final Context context = instrumentation.getTargetContext();
    private final List<UUID> workIds = new ArrayList<>();
    private Store previousStore, isolatedStore;
    private SearchArchive previousArchive,isolatedArchive;
    private Field archiveInstance;
    private Field storeInstance;
    private AppSettings previousSettings;
    private File databaseDirectory;
    private MainActivity activity;
    private WebView web;
    private UiAutomation ui;
    private int previousAutomationFlags = -1;

    @Before public void prepareIsolatedDatabaseAndDestination() throws Exception {
        awaitActualInternetRoute();
        assertTrue("No previous session may overlap the test", ManualUpdateProbe.idle());
        // Connect before launching the Activity or opening a native dialog so
        // the observer sees the real window transitions from their beginning.
        ui = instrumentation.getUiAutomation();
        AccessibilityServiceInfo automation = ui.getServiceInfo();
        assertNotNull("The UI automation window observer must be connected", automation);
        previousAutomationFlags = automation.flags;
        automation.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
        ui.setServiceInfo(automation);
        previousSettings = AppSettings.load(context);
        previousStore = Store.get(context);
        storeInstance = Store.class.getDeclaredField("instance"); storeInstance.setAccessible(true);
        databaseDirectory = new File(context.getCacheDir(), "manual-update-db-" + UUID.randomUUID());
        assertTrue(databaseDirectory.mkdirs());
        Context isolated = new ContextWrapper(context) {
            @Override public Context getApplicationContext() { return this; }
            @Override public File getDatabasePath(String name) { return new File(databaseDirectory, name); }
            @Override public SQLiteDatabase openOrCreateDatabase(String name, int mode, SQLiteDatabase.CursorFactory factory) {
                return SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name), factory);
            }
            @Override public SQLiteDatabase openOrCreateDatabase(String name, int mode, SQLiteDatabase.CursorFactory factory, DatabaseErrorHandler handler) {
                return SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).getPath(), factory, handler);
            }
        };
        Constructor<Store> constructor = Store.class.getDeclaredConstructor(Context.class); constructor.setAccessible(true);
        isolatedStore = constructor.newInstance(isolated);
        storeInstance.set(null, isolatedStore);
        // The TLS suite has its own synthetic public catalog. Real archive
        // content and offline migrations are covered by the separate device suite.
        archiveInstance=SearchArchive.class.getDeclaredField("instance");archiveInstance.setAccessible(true);
        previousArchive=(SearchArchive)archiveInstance.get(null);
        Constructor<SearchArchive> archiveConstructor=SearchArchive.class.getDeclaredConstructor(Context.class);
        archiveConstructor.setAccessible(true);
        isolatedArchive=archiveConstructor.newInstance(isolated);
        archiveInstance.set(null,isolatedArchive);
        AppSettings settings = new AppSettings(); settings.apply(previousSettings.toJson());
        settings.treeUri = Uri.fromFile(ManagedMusicDirectory.create(context)).toString();
        settings.treeName = "Generated manual update fixture"; settings.autoEnabled = false; settings.folderMode = "none";
        settings.save(context);
        isolatedStore.state("lastSync", "0"); isolatedStore.state("lastAttempt", "0");
        isolatedStore.state("sync", "{\"phase\":\"idle\",\"running\":false}");
    }

    private void awaitActualInternetRoute() throws Exception {
        ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
        long started = SystemClock.elapsedRealtime();
        JSONObject observation = new JSONObject();
        while (SystemClock.elapsedRealtime() - started < 45_000) {
            Network active = manager == null ? null : manager.getActiveNetwork();
            NetworkCapabilities capabilities = active == null ? null : manager.getNetworkCapabilities(active);
            boolean internet = capabilities != null && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
            observation = new JSONObject().put("status", internet ? "READY" : "WAITING")
                    .put("test", testName.getMethodName()).put("sdk", android.os.Build.VERSION.SDK_INT)
                    .put("waitedMs", SystemClock.elapsedRealtime() - started)
                    .put("activeNetwork", active == null ? "" : active.toString()).put("internet", internet)
                    .put("validated", capabilities != null && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
                    .put("required", "Actual active network with INTERNET; VALIDATED is not required")
                    .put("time", System.currentTimeMillis());
            if (internet) {
                evidence("network-", observation); Log.i("MusicUpdaterQA", "MU_NETWORK_READY " + observation); return;
            }
            SystemClock.sleep(100);
        }
        observation.put("status", "FAIL").put("waitedMs", SystemClock.elapsedRealtime() - started);
        evidence("network-", observation); Log.e("MusicUpdaterQA", "MU_NETWORK_UNAVAILABLE " + observation);
        throw new AssertionError("Emulator precondition failed: no actual active network with INTERNET within 45 seconds; " + observation);
    }

    private void launchRealMainActivity() throws Exception {
        activity = (MainActivity) instrumentation.startActivitySync(new Intent(context, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        instrumentation.waitForIdleSync();
        Field field = MainActivity.class.getDeclaredField("web"); field.setAccessible(true); web = (WebView) field.get(activity);
        assertNotNull(web);
        // The disposable API 35 Google APIs image has exhibited a system ANR
        // dialog from Pixel Launcher (not from the application under test).
        // Dismiss only that exact external dialog, then still require genuine
        // application window focus and a live JavaScript bridge.
        AtomicInteger launcherDismissals = new AtomicInteger();
        AtomicReference<Long> nextLauncherCheck = new AtomicReference<>(0L);
        try {
            await("The actual focused WebView bridge must be ready", () -> {
                try {
                    if (focusedWebView()) return "true".equals(javascript("Boolean(window.Native && typeof Native.command === 'function' && document.getElementById('main-sync-button'))"));
                    long now = SystemClock.elapsedRealtime();
                    if (Build.VERSION.SDK_INT == 35 && launcherDismissals.get() < 2 && now >= nextLauncherCheck.get()) {
                        nextLauncherCheck.set(now + 1000);
                        if (dismissExternalLauncherAnr()) launcherDismissals.incrementAndGet();
                    }
                    return false;
                } catch (Exception failure) { return false; }
            });
        } catch (AssertionError failure) {
            recordWindowFailure("activity-launch", null, failure); throw failure;
        }
    }
    private boolean dismissExternalLauncherAnr() {
        for (AccessibilityWindowInfo window : ui.getWindows()) {
            if (window.getType() != AccessibilityWindowInfo.TYPE_SYSTEM || !window.isFocused()) continue;
            AccessibilityNodeInfo root = window.getRoot();
            if (root == null) continue;
            try {
                if (!"android".contentEquals(String.valueOf(root.getPackageName()))) continue;
                boolean launcherAnr = false;
                List<AccessibilityNodeInfo> titles = root.findAccessibilityNodeInfosByText("Pixel Launcher");
                for (AccessibilityNodeInfo title : titles) {
                    try {
                        String label = String.valueOf(title.getText()).replace('\u2019', '\'');
                        launcherAnr |= title.isVisibleToUser() && "Pixel Launcher isn't responding".equals(label);
                    } finally { title.recycle(); }
                }
                if (!launcherAnr) continue;
                List<AccessibilityNodeInfo> buttons = root.findAccessibilityNodeInfosByText("Close app");
                boolean dismissed = false;
                for (AccessibilityNodeInfo button : buttons) {
                    try {
                        if (dismissed || !button.isVisibleToUser() || !button.isEnabled()
                                || !"Close app".contentEquals(String.valueOf(button.getText()))) continue;
                        AccessibilityNodeInfo target = AccessibilityNodeInfo.obtain(button);
                        try {
                            while (target != null && !target.isClickable()) {
                                AccessibilityNodeInfo parent = target.getParent();
                                target.recycle(); target = parent;
                            }
                            if (target != null && "android".contentEquals(String.valueOf(target.getPackageName()))) {
                                dismissed = target.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                            }
                        } finally { if (target != null) target.recycle(); }
                    } finally { button.recycle(); }
                }
                if (dismissed) {
                    Log.w("MusicUpdaterQA", "Dismissed verified external Pixel Launcher ANR; still requiring actual app focus");
                    return true;
                }
            } finally { root.recycle(); }
        }
        return false;
    }
    private boolean focusedWebView() {
        AtomicBoolean ready = new AtomicBoolean();
        instrumentation.runOnMainSync(() -> ready.set(activity != null && web != null
                && !activity.isDestroyed() && !activity.isFinishing()
                && web.isAttachedToWindow() && web.hasWindowFocus()));
        return ready.get();
    }
    private String javascript(String script) throws Exception {
        AtomicReference<String> result = new AtomicReference<>(); CountDownLatch complete = new CountDownLatch(1);
        instrumentation.runOnMainSync(() -> web.evaluateJavascript(script, value -> { result.set(value); complete.countDown(); }));
        assertTrue("JavaScript result arrived", complete.await(5, TimeUnit.SECONDS));
        return result.get();
    }
    private void bridge(String action) throws Exception {
        assertTrue(action.equals("sync") || action.equals("stop"));
        bridgeCommand(action, new JSONObject());
    }
    private void bridgeCommand(String action, JSONObject payload) throws Exception {
        assertTrue(action.equals("sync") || action.equals("refresh") || action.equals("stop") || action.equals("cancelWaiting") || action.equals("saveSettings")
                || action.equals("download") || action.equals("downloadSelected")
                || action.equals("searchSongs") || action.equals("downloadSearchSelected")
                || action.equals("resolveDuplicate") || action.equals("retryDuplicate")
                || action.equals("retryFailure") || action.equals("retryFiltered"));
        assertEquals("true", javascript("Native.command('" + action + "', " + JSONObject.quote(payload.toString()) + "); true;"));
    }
    private void settingsMustPreserveTheActiveTransfer() throws Exception {
        long generation = App.CANCEL_GENERATION.get();
        String attempt = isolatedStore.readState("lastAttempt", "0");
        String theme = AppSettings.load(context).theme.equals("dark") ? "light" : "dark";
        bridgeCommand("saveSettings", new JSONObject().put("theme", theme));
        awaitActivityCommandCompletion();
        assertEquals(theme, AppSettings.load(context).theme);
        assertTransferUnchanged(generation, attempt);
        bridgeCommand("saveSettings", AppSettings.load(context).toJson());
        awaitActivityCommandCompletion();
        assertTransferUnchanged(generation, attempt);
    }
    private void awaitActivityCommandCompletion() throws Exception {
        // A fence on the actual single-thread command executor proves both
        // asynchronous bridge commands finished; no timing sleep is required.
        Field commands = MainActivity.class.getDeclaredField("commands"); commands.setAccessible(true);
        ((ExecutorService) commands.get(activity)).submit(() -> { }).get(10, TimeUnit.SECONDS);
    }
    private void assertTransferUnchanged(long generation, String attempt) throws Exception {
        assertEquals("Display-only/unchanged settings must not cancel a transfer", generation, App.CANCEL_GENERATION.get());
        assertEquals("The same session must continue", attempt, isolatedStore.readState("lastAttempt", "0"));
        assertTrue(App.running); assertTrue(ManualUpdateService.isRequested());
        JSONObject state = new JSONObject(isolatedStore.readState("sync", "{}"));
        assertEquals("downloading", state.getString("phase")); assertTrue(state.getBoolean("running"));
        assertTrue(state.getInt("progress") > 0 && state.getInt("progress") < 100);
    }
    private void await(String label, BooleanSupplier condition) {
        await(label,condition,25_000);
    }
    private void await(String label, BooleanSupplier condition,long timeoutMs) {
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        while (SystemClock.elapsedRealtime() < deadline) {
            if (condition.getAsBoolean()) return;
            SystemClock.sleep(50);
        }
        throw new AssertionError(label);
    }
    private void evidence(JSONObject report) throws Exception {
        evidence("update-", report);
    }
    private void evidence(String prefix, JSONObject report) throws Exception {
        File directory = new File(context.getFilesDir(), "native-qa");
        assertTrue(directory.isDirectory() || directory.mkdirs());
        File file = new File(directory, prefix + testName.getMethodName() + ".json");
        try (FileOutputStream output = new FileOutputStream(file)) {
            output.write(report.toString(2).getBytes(StandardCharsets.UTF_8)); output.getFD().sync();
        }
    }
    private interface ProbeAction { JSONObject run(ManualUpdateProbe probe) throws Exception; }
    private void manual(ProbeAction action) throws Exception {
        manual(LocalDate.now().toString(), false, action);
    }
    private void manual(String publicationDate, boolean includeDateSearchSong, ProbeAction action) throws Exception {
        manual(publicationDate, includeDateSearchSong, false, action);
    }
    private void manual(String publicationDate, boolean includeDateSearchSong, boolean includeFilteredSong, ProbeAction action) throws Exception {
        try (ManualUpdateProbe probe = new ManualUpdateProbe(context, instrumentation.getContext(), this::bridge,
                "MainActivity Native.command", publicationDate, includeDateSearchSong, includeFilteredSong)) {
            launchRealMainActivity(); evidence(action.run(probe));
        } catch (Throwable failure) {
            evidence(new JSONObject().put("status", "FAIL").put("error", failure.toString())
                    .put("state", isolatedStore.readState("sync", "{}")));
            throw failure;
        }
    }

    @Test public void manualUpdateStartsProgressesSavesAndDoesNotDownloadTwice() throws Exception {
        manual(probe -> {
            JSONObject insets = captureHomeWithSafeNativeInsets();
            JSONObject artwork = capturePackagedBrandArtwork();
            return probe.successfulUpdateThenNoDuplicate().put("homeNativeInsets", insets).put("packagedBrandArtwork", artwork);
        });
    }
    @Test public void allSourceErrorsEndTheSessionWithoutFalseSuccessTime() throws Exception {
        manual(ManualUpdateProbe::allSourcesFailureIsTerminal);
    }
    @Test public void refreshSkipsExistingSongsAndImmediateUpdateReusesThePreparedCatalog() throws Exception {
        manual(LocalDate.now().toString(), true, probe -> {
            probe.server.releaseCatalog();
            probe.server.releaseAudio();
            AppSettings settings = AppSettings.load(context);
            settings.duplicateMode = "smart";
            // This scenario specifically verifies that a size-dependent
            // preference pre-resolves the missing length and reuses it.
            settings.preferSmaller=true;
            settings.freshUpdatesPolicy = "newFirst";
            settings.save(context);
            List<File> owned = new ArrayList<>();
            try {
                seedMatchingRecording(probe, settings, false, System.currentTimeMillis(), owned);
                long before = isolatedStore.downloadTodayBytes();
                runCommand("refresh", new JSONObject());
                assertEquals("done", terminal().getString("phase"));
                assertEquals(1, probe.server.catalogRequests.get());
                assertEquals(0, probe.server.audioRequests.get());
                assertEquals(before, isolatedStore.downloadTodayBytes());
                assertEquals("duplicate", isolatedStore.statusForSong(probe.server.songId));
                assertEquals(probe.server.songId, onlyDuplicate(settings).snapshotSong().id);
                Store.SongPage pending = isolatedStore.songPage(false, settings, "", "new");
                assertEquals(1, pending.info.getInt("eligibleCount"));
                assertEquals(probe.server.dateSongId, pending.rows.getJSONObject(0).getString("id"));

                long preparedAt = Long.parseLong(isolatedStore.readState("preparedCatalogAt", "0"));
                assertTrue(SyncSession.preparedCatalogIsFresh(isolatedStore, settings, preparedAt));
                assertFalse(SyncSession.preparedCatalogIsFresh(isolatedStore, settings, preparedAt + 600_000L));
                AppSettings changed = AppSettings.load(context);
                changed.lookbackDays++;
                assertFalse(SyncSession.preparedCatalogIsFresh(isolatedStore, changed, preparedAt));
                int probes = probe.server.audioMetadataRequests.get();
                assertTrue("The new track was sized without an audio transfer", probes > 0);
                assertEquals(probe.server.dateWave.length,isolatedStore.song(probe.server.dateSongId).size);
                runCommand("sync", new JSONObject());
                assertEquals("done", terminal().getString("phase"));
                assertEquals("An immediate update must reuse the catalog", 1, probe.server.catalogRequests.get());
                assertEquals("An immediate update must reuse the resolved size", probes, probe.server.audioMetadataRequests.get());
                assertEquals(1, probe.server.audioRequests.get());
                assertEquals("Only the pending track may reach the audio endpoint", 1, probe.server.dateAudioRequests.get());
                assertEquals(probe.server.dateWave.length, probe.server.audioBytesWritten.get());
                assertEquals(before + probe.server.dateWave.length, isolatedStore.downloadTodayBytes());
                JSONObject traffic = isolatedStore.networkUsage(settings).getJSONObject("today").getJSONObject("breakdown");
                assertEquals(probe.server.catalogApi.length, traffic.getLong(NetworkUsage.SCAN));
                assertEquals(probe.server.dateWave.length, traffic.getLong(NetworkUsage.SAVED));
                assertEquals(0, traffic.optLong(NetworkUsage.DUPLICATE));
                File delivered = output(probe.server.dateSongId);
                assertEquals(probe.server.dateSha256, AudioHasher.hash(delivered, () -> false).fullSha256);
                assertEquals(0, isolatedStore.songPage(false, settings, "", "new").rows.length());
                assertEquals(2, isolatedStore.songPage(true, settings, "").rows.length());

                probe.server.catalogStatus = 503;
                runCommand("refresh", new JSONObject());
                // A successfully retained catalog is still useful after a live
                // failure. It must not be reported as a fresh full verification.
                assertEquals("partial", terminal().getString("phase"));
                assertEquals(0,isolatedStore.catalogSummary(settings).getInt("eligibleCount"));
                assertFalse(SyncSession.preparedCatalogIsFresh(isolatedStore, settings, System.currentTimeMillis()));
                assertTrue(probe.server.failures.toString(), probe.server.failures.isEmpty());
                return new JSONObject().put("status", "PASS").put("duplicateAudioRequests", 0)
                        .put("catalogRequestsForRefreshAndUpdate", 1).put("newAudioRequests", 1)
                        .put("newDownloadBytes", probe.server.dateWave.length).put("catalogBytes", probe.server.catalogApi.length)
                        .put("failedRefreshInvalidatesPreparation", true);
            } finally { removeOwned(owned); }
        });
    }
    @Test public void cancellingTransferCleansPartialAndAllowsNextManualUpdate() throws Exception {
        manual(probe -> {
            // This task belongs to the generation that the real Stop action
            // below cancels, but is deliberately delivered after the next run.
            SyncSession late = new SyncSession(context, "sync", "", () -> false, null);
            JSONObject report = probe.cancelThenResume(this::settingsMustPreserveTheActiveTransfer);
            String completed = isolatedStore.readState("sync", "{}"), attempt = isolatedStore.readState("lastAttempt", "0");
            assertEquals(SyncSession.Outcome.SUCCESS, late.run());
            assertEquals("A late canceled task must preserve the newer result", completed, isolatedStore.readState("sync", "{}"));
            assertEquals(attempt, isolatedStore.readState("lastAttempt", "0"));
            assertEquals("Cancellation must not increase file/site failures", 0, isolatedStore.technicalFailures(probe.server.songId));
            assertEquals(0, isolatedStore.failureLogPage(AppSettings.load(context), "").info.getInt("total"));
            return report.put("themeAndUnchangedSettingsPreserveTransfer", true)
                    .put("lateCancelledSessionPreservesNewerResult", true);
        });
    }
    @Test public void realWorkManagerDispatchRunsSharedAutomaticPipeline() throws Exception {
        WorkManager manager = WorkManager.getInstance(context);
        ManualUpdateProbe.Dispatch worker = action -> {
            if ("stop".equals(action)) {
                for (UUID id : workIds) manager.cancelWorkById(id).getResult().get(10, TimeUnit.SECONDS);
                return;
            }
            OneTimeWorkRequest request = new OneTimeWorkRequest.Builder(SyncWorker.class)
                    .setInputData(new Data.Builder().putString("mode", "auto").build())
                    .setConstraints(Scheduler.constraints(AppSettings.load(context), false)).build();
            workIds.add(request.getId());
            manager.enqueueUniqueWork("qa-automatic-update-" + request.getId(), ExistingWorkPolicy.KEEP, request)
                    .getResult().get(10, TimeUnit.SECONDS);
        };
        try (ManualUpdateProbe probe = new ManualUpdateProbe(context, instrumentation.getContext(), worker, "WorkManager OneTimeWorkRequest / SyncWorker auto")) {
            JSONObject report = probe.scheduledOneTimeUpdate();
            assertEquals(1, workIds.size());
            await("Actual WorkInfo must reach SUCCEEDED", () -> {
                try { return manager.getWorkInfoById(workIds.get(0)).get(5, TimeUnit.SECONDS).getState() == WorkInfo.State.SUCCEEDED; }
                catch (Exception error) { return false; }
            });
            report.put("workId", workIds.get(0).toString()).put("workInfo", "SUCCEEDED"); evidence(report);
        } catch (Throwable failure) {
            evidence(new JSONObject().put("status", "FAIL").put("error", failure.toString())
                    .put("state", isolatedStore.readState("sync", "{}")));
            throw failure;
        }
    }

    @Test public void selectedExistingRecordingIsSkippedBeforeAnyAudioRequest() throws Exception {
        String token = "qa" + UUID.randomUUID().toString().replace("-", "");
        String existingId = "qa-existing:" + token, incomingId = "qa-incoming:" + token;
        File source = null;
        try (ManualUpdateProbe probe = new ManualUpdateProbe(context, instrumentation.getContext(), this::bridge,
                "MainActivity Native.command download / ManualUpdateService")) {
            probe.server.releaseCatalog(); probe.server.releaseAudio();
            AppSettings settings = AppSettings.load(context); settings.duplicateMode = "smart"; settings.save(context);
            Storage storage = new Storage(context, isolatedStore, settings);
            source = File.createTempFile("preflight-", ".wav", context.getCacheDir());
            try (FileOutputStream out = new FileOutputStream(source)) { out.write(probe.server.wave); }
            Song existing = new Song(); existing.id = existingId; existing.source = "nigun";
            existing.title = "Morning Waves " + token; existing.artist = "Daniel Moran";
            existing.url = "https://" + LocalUpdateFixture.AUDIO_HOST + "/existing-" + token + ".wav";
            existing.mime = "audio/wav"; existing.date = System.currentTimeMillis(); existing.durationMs = 10000;
            isolatedStore.merge(Collections.singletonList(existing));
            AudioHasher.Hashes originalHash = AudioHasher.hash(source, () -> false);
            // Omit optional file metadata deliberately: the real library index
            // must recover artist/title from the saved catalogue row for tagless WAV.
            String saved = storage.save(source, existing, originalHash, () -> false);
            Song incoming = Song.fromJson(existing.toJson()); incoming.id = incomingId;
            incoming.title = "Morning, Waves " + token + " (Official Audio)";
            incoming.url = "https://" + LocalUpdateFixture.AUDIO_HOST + "/tone.wav";
            incoming.md5 = ""; incoming.size = 0;
            isolatedStore.merge(Collections.singletonList(incoming));
            assertEquals("No ID/URL identity shortcut may satisfy this test", "", isolatedStore.knownUri(incoming));
            File music = ManagedMusicDirectory.requireFile(context, Uri.parse(settings.treeUri), true);
            int countBefore = countFiles(music); long bytesBefore = isolatedStore.todayBytes();
            long attemptBefore = Long.parseLong(isolatedStore.readState("lastAttempt", "0"));
            launchRealMainActivity(); bridgeCommand("download", new JSONObject().put("id", incoming.id));
            await("The actual selected-song service must start", () -> Long.parseLong(isolatedStore.readState("lastAttempt", "0")) > attemptBefore);
            await("The selected-song service must release its session", ManualUpdateProbe::idle);
            JSONObject terminal = new JSONObject(isolatedStore.readState("sync", "{}"));
            assertEquals(terminal.toString(), "done", terminal.getString("phase")); assertFalse(terminal.getBoolean("running"));
            assertEquals("duplicate", isolatedStore.statusForSong(incoming.id)); assertEquals(saved, isolatedStore.uriForSong(incoming.id));
            try (Cursor row = isolatedStore.getReadableDatabase().rawQuery("SELECT duplicate_kind FROM songs WHERE id=?", new String[]{incoming.id})) {
                assertTrue(row.moveToFirst()); assertEquals("metadata", row.getString(0));
            }
            assertEquals("Saved catalog evidence supplies the artist without a redundant folder scan", existing.artist,
                    isolatedStore.savedMetadata(saved).artist);
            assertNotNull(isolatedStore.duplicateEvidence(saved));
            assertEquals(0, probe.server.catalogRequests.get()); assertEquals(0, probe.server.audioRequests.get());
            assertEquals(0, probe.server.audioBytesWritten.get()); assertEquals(bytesBefore, isolatedStore.todayBytes());
            assertEquals(countBefore, countFiles(music));
            DuplicateLog.Page journal = isolatedStore.duplicateLogPage(settings, "");
            assertEquals(1, journal.info.getInt("total"));
            DuplicateLog skipped = isolatedStore.duplicateEvent(journal.rows.getJSONObject(0).getLong("eventId"));
            assertEquals(incoming.id, skipped.snapshotSong().id); assertEquals("sync", skipped.origin);
            assertEquals("metadata", skipped.kind); assertEquals(saved, skipped.existingUri);
            assertEquals(incoming.title, skipped.toJson(settings).getJSONObject("song").getString("title"));
            assertEquals(existing.title, skipped.toJson(settings).getJSONObject("existing").getString("title"));
            assertEquals(existing.artist, skipped.toJson(settings).getJSONObject("existing").getString("artist"));
            File original = ManagedMusicDirectory.requireFile(context, Uri.parse(saved), false);
            assertTrue(original.isFile()); assertEquals(originalHash.fullSha256, AudioHasher.hash(original, () -> false).fullSha256);
            assertTrue(probe.server.failures.toString(), probe.server.failures.isEmpty());
            evidence(new JSONObject().put("status", "PASS").put("scenario", "metadata-preflight-before-network")
                    .put("dispatch", "MainActivity Native.command download / ManualUpdateService")
                    .put("duplicateKind", "metadata").put("audioRequests", 0).put("catalogRequests", 0)
                    .put("audioBytesWritten", 0).put("chargedBytes", isolatedStore.todayBytes() - bytesBefore)
                    .put("originalFilePreserved", true).put("fileCountUnchanged", true).put("terminal", terminal));
        } finally {
            if (source != null && source.exists()) assertTrue(source.delete());
            // Only the two uniquely named rows created by this case can name a
            // file eligible for cleanup; duplicate rows may share the same URI.
            for (String id : new String[]{existingId, incomingId}) {
                String uri = isolatedStore.uriForSong(id);
                if (!uri.isEmpty()) {
                    File owned = ManagedMusicDirectory.requireFile(context, Uri.parse(uri), false);
                    assertTrue(owned.getName().contains(token));
                    if (owned.exists()) assertTrue(owned.delete());
                }
            }
        }
    }

    @Test public void selectedBatchDownloadsOnlyChosenIdsAndInvalidSelectionNeverStartsGeneralSync() throws Exception {
        String token = "selectionqa" + UUID.randomUUID().toString().replace("-", "");
        Song first = selectionSong("selected-first:" + token, "First selected " + token, "tone.wav");
        Song second = selectionSong("selected-second:" + token, "Second selected " + token, "alternate.wav");
        Song unselected = selectionSong("unselected:" + token, "Not selected " + token, "unselected.wav");
        List<Song> owned = Arrays.asList(first, second, unselected);
        try {
            manual(probe -> {
                probe.server.releaseCatalog(); probe.server.releaseAudio();
                AppSettings settings = AppSettings.load(context);
                settings.apply(new JSONObject().put("duplicateMode", "content").put("freshUpdatesPolicy", "newFirst"));
                settings.save(context);
                assertEquals("newFirst", AppSettings.load(context).toJson().getString("freshUpdatesPolicy"));
                isolatedStore.merge(owned);
                assertEquals(3, isolatedStore.candidates(settings, "").size());
                File music = ManagedMusicDirectory.requireFile(context, Uri.parse(settings.treeUri), true);
                int filesBefore = countFiles(music); long bytesBefore = isolatedStore.todayBytes();
                String attemptBefore = isolatedStore.readState("lastAttempt", "0");
                String syncBefore = isolatedStore.readState("lastSync", "0");
                javascript("document.querySelector('[data-tab=home]').click(); document.getElementById('catalog-filter-new').click(); true;");
                awaitDom("The real fixture backlog must appear on Home, separate from the saved-file Library",
                        "!document.getElementById('screen-home').hidden && !!document.querySelector('#screen-home #catalog-list') && !document.querySelector('#screen-library #catalog-list')"
                        + " && document.getElementById('catalog-list').textContent.includes(" + JSONObject.quote(first.title) + ")"
                        + " && document.getElementById('catalog-list').textContent.includes(" + JSONObject.quote(second.title) + ")"
                        + " && document.getElementById('catalog-list').textContent.includes(" + JSONObject.quote(unselected.title) + ")");
                javascript("document.getElementById('catalog-list').scrollIntoView({block:'start'}); true;");
                screenshot("home-pending-fixture-before-transfer.png", "catalog-list", first.title);

                // The real bridge must reject the entire malformed selection,
                // including a valid prefix, before admitting any update request.
                for (JSONObject malformed : new JSONObject[]{new JSONObject(),
                        new JSONObject().put("ids", new JSONArray()),
                        new JSONObject().put("ids", "not-an-array"),
                        new JSONObject().put("ids", new JSONArray().put(first.id).put(7))}) {
                    bridgeCommand("downloadSelected", malformed);
                    awaitActivityCommandCompletion();
                    assertTrue("Invalid selection cannot request a service", ManualUpdateProbe.idle());
                    assertEquals(attemptBefore, isolatedStore.readState("lastAttempt", "0"));
                    assertEquals(syncBefore, isolatedStore.readState("lastSync", "0"));
                    assertEquals(0, probe.server.catalogRequests.get()); assertEquals(0, probe.server.audioRequests.get());
                    for (Song song : owned) assertEquals("new", isolatedStore.statusForSong(song.id));
                }

                bridgeCommand("downloadSelected", new JSONObject().put("ids", new JSONArray().put(first.id).put(second.id)));
                await("The actual selected-batch service must start", () ->
                        Long.parseLong(isolatedStore.readState("lastAttempt", "0")) > Long.parseLong(attemptBefore));
                await("The selected-batch service must finish", ManualUpdateProbe::idle);
                JSONObject terminal = new JSONObject(isolatedStore.readState("sync", "{}"));
                assertEquals(terminal.toString(), "done", terminal.getString("phase")); assertFalse(terminal.getBoolean("running"));
                assertEquals("downloaded", isolatedStore.statusForSong(first.id));
                assertEquals("downloaded", isolatedStore.statusForSong(second.id));
                assertEquals("new", isolatedStore.statusForSong(unselected.id));
                assertEquals("", isolatedStore.uriForSong(unselected.id));
                assertEquals(1, isolatedStore.candidates(settings, "").size());
                assertEquals(unselected.id, isolatedStore.candidates(settings, "").get(0).id);
                awaitDom("The Home pending filter must remove both completed transfers while retaining the untouched fixture song",
                        "document.getElementById('catalog-list').textContent.includes(" + JSONObject.quote(unselected.title) + ")"
                        + " && !document.getElementById('catalog-list').textContent.includes(" + JSONObject.quote(first.title) + ")"
                        + " && !document.getElementById('catalog-list').textContent.includes(" + JSONObject.quote(second.title) + ")");
                assertEquals(0, probe.server.catalogRequests.get());
                assertEquals(2, probe.server.audioRequests.get()); assertEquals(1, probe.server.alternateAudioRequests.get());
                assertTrue(probe.server.failures.toString(), probe.server.failures.isEmpty());
                assertTrue(probe.server.hostnameValidationUnchanged());
                assertNotEquals(probe.server.sha256, probe.server.alternateSha256);
                String firstUri = isolatedStore.uriForSong(first.id), secondUri = isolatedStore.uriForSong(second.id);
                assertNotEquals(firstUri, secondUri);
                File firstFile = ManagedMusicDirectory.requireFile(context, Uri.parse(firstUri), false);
                File secondFile = ManagedMusicDirectory.requireFile(context, Uri.parse(secondUri), false);
                assertEquals(probe.server.sha256, AudioHasher.hash(firstFile, () -> false).fullSha256);
                assertEquals(probe.server.alternateSha256, AudioHasher.hash(secondFile, () -> false).fullSha256);
                long expectedBytes = (long) probe.server.wave.length + probe.server.alternateWave.length;
                assertEquals(expectedBytes, isolatedStore.todayBytes() - bytesBefore);
                assertEquals(expectedBytes, probe.server.audioBytesWritten.get());
                assertEquals(filesBefore + 2, countFiles(music)); assertEquals(0, isolatedStore.pendingFiles().length());
                assertTrue(Long.parseLong(isolatedStore.readState("lastSync", "0")) > Long.parseLong(syncBefore));
                javascript("document.querySelector('[data-tab=library]').click(); true;");
                awaitDom("The two saved fixture files must appear in the actual Library",
                        "!document.getElementById('screen-library').hidden && document.getElementById('library-list').textContent.includes(" + JSONObject.quote(first.title) + ")"
                        + " && document.getElementById('library-list').textContent.includes(" + JSONObject.quote(second.title) + ")");
                javascript("if(!document.getElementById('toast').hidden) document.querySelector('#toast button').click(); document.getElementById('library-list').scrollIntoView({block:'start'}); true;");
                screenshot("library-saved-fixture-after-transfer.png", "library-list", first.title);
                return new JSONObject().put("status", "PASS").put("scenario", "selected-two-of-three")
                        .put("dispatch", "MainActivity Native.command downloadSelected / ManualUpdateService")
                        .put("freshUpdatesPolicy", "newFirst").put("selectedCount", 2).put("savedCount", 2)
                        .put("invalidSelectionsRejectedBeforeStart", 4).put("unselectedStatus", "new")
                        .put("homePendingAndSavedLibraryVerified", true)
                        .put("catalogRequests", 0).put("audioRequests", 2).put("chargedBytes", expectedBytes)
                        .put("firstSha256", probe.server.sha256).put("secondSha256", probe.server.alternateSha256)
                        .put("terminal", terminal);
            });
        } finally {
            // Each URI must be a newly downloaded, UUID-named output of this
            // case. A duplicate pointing at an unrelated existing file is never deleted.
            for (Song song : owned) {
                if (!"downloaded".equals(isolatedStore.statusForSong(song.id))) continue;
                String uri = isolatedStore.uriForSong(song.id); if (uri.isEmpty()) continue;
                File file = ManagedMusicDirectory.requireFile(context, Uri.parse(uri), false);
                assertTrue(file.getName().contains(token));
                if (file.exists()) assertTrue(file.delete());
            }
        }
    }

    @Test public void searchDownloadStartsWhileIndependentMetadataIsStillPending() throws Exception {
        manual("2010-01-15",false,probe -> {
            probe.server.releaseCatalog();
            probe.server.releaseAudio();
            probe.server.holdMetadata=true;
            AppSettings settings=AppSettings.load(context);
            settings.lookupSearchSizes=true;
            settings.preferSmaller=false;
            settings.maxFileMb=0;
            settings.deferFileMb=0;
            settings.duplicateMode="content";
            settings.save(context);
            String query=probe.server.title;
            String homeBefore=isolatedStore.readState("sync","{}");
            String lastUpdate=isolatedStore.readState("lastAttempt","0");
            try{
                runCommand("searchSongs",new JSONObject().put("query",query));
                await("Independent metadata request is blocked at the fixture",()->probe.server.audioMetadataRequests.get()>0);
                assertTrue(SearchSizeResolver.info(query).optBoolean("active"));
                assertTrue(ManualUpdateProbe.idle());
                bridgeCommand("downloadSearchSelected",new JSONObject().put("requestKey",query)
                        .put("ids",new JSONArray().put(probe.server.songId)));
                await("Audio GET must begin while the metadata response is still held",()->probe.server.audioRequests.get()>0);
                // Release the independent metadata response only after the download was admitted.
            }finally{probe.server.releaseMetadata();}
            await("Search download must finish",ManualUpdateProbe::idle);
            JSONObject result=new JSONObject(isolatedStore.readState("searchDownloadSync","{}"));
            assertEquals(result.toString(),"done",result.getString("phase"));
            assertEquals(query,result.getString("requestKey"));
            assertEquals(homeBefore,isolatedStore.readState("sync","{}"));
            assertEquals(lastUpdate,isolatedStore.readState("lastAttempt","0"));
            assertEquals("downloaded",isolatedStore.statusForSong(probe.server.songId));
            assertEquals(probe.server.sha256,AudioHasher.hash(output(probe.server.songId),()->false).fullSha256);
            assertEquals("No repeat catalog request",1,probe.server.catalogRequests.get());
            return new JSONObject().put("status","PASS").put("audioStartedWhileMetadataHeld",true).put("homeStatePreserved",true);
        });
    }

    @Test public void updateIntentDuringMandatorySizeCheckReusesPreparedList() throws Exception {
        manual(LocalDate.now().toString(),false,probe -> {
            probe.server.releaseCatalog();
            probe.server.releaseAudio();
            probe.server.holdMetadata=true;
            AppSettings settings=AppSettings.load(context);
            settings.preferSmaller=true;
            settings.lookupUpdateDetails=false;
            settings.save(context);
            String before=isolatedStore.readState("lastAttempt","0");
            try{
                bridgeCommand("refresh",new JSONObject());
                await("Refresh reaches the held size request",()->ManualUpdateService.isPreparedMetadata()&&probe.server.audioMetadataRequests.get()>0);
                bridgeCommand("sync",new JSONObject());
                awaitActivityCommandCompletion();
                assertTrue("Download request must be accepted during size calculation",ManualUpdateService.preparedDownloadQueued());
                assertEquals(1,probe.server.catalogRequests.get());
                assertEquals("Required size rule is not bypassed",0,probe.server.audioRequests.get());
            }finally{probe.server.releaseMetadata();}
            await("Accepted update completes from the prepared list",ManualUpdateProbe::idle,45000);
            assertEquals("done",terminal().getString("phase"));
            assertEquals("Prepared update does not rescan providers",1,probe.server.catalogRequests.get());
            assertEquals(1,probe.server.audioRequests.get());
            assertEquals("downloaded",isolatedStore.statusForSong(probe.server.songId));
            assertTrue(Long.parseLong(isolatedStore.readState("lastAttempt","0"))>Long.parseLong(before));
            return new JSONObject().put("status","PASS").put("downloadAcceptedDuringSizeCheck",true).put("catalogRequests",1);
        });
    }

    @Test public void independentNameAndDateSearchKeepTheirOwnMembershipAndSaveToTheCorrectFolders() throws Exception {
        String token = "searchqa" + UUID.randomUUID().toString().replace("-", "");
        Song ordinary = selectionSong("ordinary-after-search:" + token, "Ordinary monthly " + token, "alternate.wav");
        File root = ManagedMusicDirectory.requireFile(context, Uri.parse(AppSettings.load(context).treeUri), true);
        String historicalMonth = CoreRules.gregorianMonth(CoreRules.startOfDay("2010-01-15", ZoneId.systemDefault()), ZoneId.systemDefault());
        File historicalDirectory = new File(root, historicalMonth);
        boolean createdHistoricalDirectory = !historicalDirectory.exists();
        File sentinel = new File(historicalDirectory, "keep-" + token + ".txt");
        byte[] sentinelBytes = new byte[]{7, 19, 42};
        try {
            assertTrue(historicalDirectory.isDirectory() || historicalDirectory.mkdirs());
            try (FileOutputStream output = new FileOutputStream(sentinel)) { output.write(sentinelBytes); }
            manual("2010-01-15", true, probe -> {
                probe.server.releaseCatalog(); probe.server.releaseAudio();
                AppSettings settings = AppSettings.load(context);
                settings.duplicateMode = "content"; settings.folderMode = "gregorian"; settings.lookupSearchSizes=true;
                settings.freshUpdatesPolicy = "newFirst"; settings.save(context);
                String automaticSettings = AppSettings.load(context).toJson().toString();
                isolatedStore.merge(Collections.singletonList(ordinary));
                File music = ManagedMusicDirectory.requireFile(context, Uri.parse(settings.treeUri), true);
                int filesBefore = countFiles(music); long bytesBefore = isolatedStore.todayBytes();
                assertEquals(1, isolatedStore.catalogSummary(settings).getInt("matchingCount"));
                assertEquals(1, isolatedStore.catalogSummary(settings).getInt("totalAvailable"));

                String query = probe.server.title;
                String homeBeforeSearch = isolatedStore.readState("sync", "{}");
                String homeAttempt = isolatedStore.readState("lastAttempt", "0");
                String beforeSearch = isolatedStore.readState("lastSearchAttempt", "0");
                probe.server.holdMetadata = true;
                bridgeCommand("searchSongs", new JSONObject().put("query", query));
                await("The independent search must start a real foreground session", () ->
                        Long.parseLong(isolatedStore.readState("lastSearchAttempt", "0")) > Long.parseLong(beforeSearch));
                await("The provider search must terminate", ManualUpdateProbe::idle);
                assertEquals(query, isolatedStore.searchQuery());
                Store.SongPage results = isolatedStore.searchPage(settings);
                assertEquals(results.info.toString(), 1, results.info.getInt("total"));
                assertEquals(1, results.rows.length());
                assertEquals(probe.server.songId, results.rows.getJSONObject(0).getString("id"));
                Song historical = isolatedStore.song(probe.server.songId);
                assertNotNull(historical); assertTrue(historical.date > 0 && historical.date < settings.earliestDate());
                assertEquals(1, probe.server.catalogRequests.get()); assertEquals(0, probe.server.audioRequests.get());
                // The fixture deliberately withholds the HEAD response. The catalog
                // must finish and expose its row without waiting for that response.
                try {
                    await("Independent header probe starts", () -> probe.server.audioMetadataRequests.get() > 0);
                    assertEquals("Search row is already present with an unknown size", 0L, results.rows.getJSONObject(0).optLong("size"));
                    assertTrue("Metadata lookup is still pending", SearchSizeResolver.info(query).optBoolean("active"));
                    assertEquals("Results are selectable before metadata arrives", 1, isolatedStore.selectedSearchCandidates(settings, Collections.singletonList(historical.id)).size());
                    assertTrue("Size checks must not hold the update lock", ManualUpdateProbe.idle());
                } finally { probe.server.releaseMetadata(); }
                await("File size appears in the same search row after the HEAD response", () -> isolatedStore.searchPage(settings).rows.optJSONObject(0).optLong("size") == probe.server.wave.length);
                assertEquals("Metadata only, no audio body downloaded", 0, probe.server.audioRequests.get());
                assertEquals("Search must not overwrite update progress", homeBeforeSearch, isolatedStore.readState("sync", "{}"));
                assertEquals(homeAttempt, isolatedStore.readState("lastAttempt", "0"));
                assertEquals(1, isolatedStore.selectedSearchCandidates(settings, Collections.singletonList(historical.id)).size());
                assertTrue("A search-only result cannot enter ordinary selected downloads",
                        isolatedStore.selectedCandidates(settings, Collections.singletonList(historical.id)).isEmpty());
                assertEquals(1, isolatedStore.candidates(settings, "").size());
                assertEquals(ordinary.id, isolatedStore.candidates(settings, "").get(0).id);
                assertEquals(1, isolatedStore.catalogSummary(settings).getInt("matchingCount"));
                assertEquals("Search membership must not inflate ordinary available counts", 1,
                        isolatedStore.catalogSummary(settings).getInt("totalAvailable"));
                assertEquals("new", isolatedStore.statusForSong(ordinary.id));

                String beforeInvalid = isolatedStore.readState("lastSearchDownloadAttempt", "0");
                bridgeCommand("downloadSearchSelected", new JSONObject().put("query", query)
                        .put("ids", new JSONArray().put(ordinary.id)));
                awaitActivityCommandCompletion();
                assertTrue("Only current search members can start a search download", ManualUpdateProbe.idle());
                assertEquals(beforeInvalid, isolatedStore.readState("lastSearchDownloadAttempt", "0"));
                assertEquals(0, probe.server.audioRequests.get());

                // The requested song is eligible, so this rejection specifically
                // proves request-key ownership rather than completion filtering.
                bridgeCommand("downloadSearchSelected", new JSONObject().put("requestKey", query + " previous")
                        .put("ids", new JSONArray().put(historical.id)));
                awaitActivityCommandCompletion();
                assertTrue("A stale result key cannot admit an otherwise eligible song", ManualUpdateProbe.idle());
                assertEquals(beforeInvalid, isolatedStore.readState("lastSearchDownloadAttempt", "0"));
                assertEquals("new", isolatedStore.statusForSong(historical.id));
                assertEquals(0, probe.server.audioRequests.get());

                bridgeCommand("downloadSearchSelected", new JSONObject().put("query", query)
                        .put("ids", new JSONArray().put(historical.id)));
                await("The selected search result must start downloading", () ->
                        Long.parseLong(isolatedStore.readState("lastSearchDownloadAttempt", "0")) > Long.parseLong(beforeInvalid));
                await("The search download must complete", ManualUpdateProbe::idle);
                JSONObject searchTerminal = new JSONObject(isolatedStore.readState("searchDownloadSync", "{}"));
                assertEquals("Search download must not overwrite Home",homeBeforeSearch,isolatedStore.readState("sync","{}"));
                assertEquals(homeAttempt,isolatedStore.readState("lastAttempt","0"));
                assertEquals(searchTerminal.toString(), "done", searchTerminal.getString("phase"));
                assertFalse(searchTerminal.getBoolean("running"));
                assertEquals("downloaded", isolatedStore.statusForSong(historical.id));
                File searchFile = ManagedMusicDirectory.requireFile(context, Uri.parse(isolatedStore.uriForSong(historical.id)), false);
                assertEquals(new File(music, "שירים מחיפוש").getCanonicalFile(), searchFile.getParentFile().getCanonicalFile());
                assertEquals(probe.server.sha256, AudioHasher.hash(searchFile, () -> false).fullSha256);
                assertEquals(1, isolatedStore.catalogSummary(settings).getInt("totalAvailable"));
                assertEquals(1, isolatedStore.catalogSummary(settings).getInt("eligibleCount"));
                assertEquals("new", isolatedStore.statusForSong(ordinary.id));

                String beforeOrdinary = isolatedStore.readState("lastAttempt", "0");
                bridgeCommand("download", new JSONObject().put("id", ordinary.id));
                await("The next ordinary download must start independently", () ->
                        Long.parseLong(isolatedStore.readState("lastAttempt", "0")) > Long.parseLong(beforeOrdinary));
                await("The ordinary download must complete", ManualUpdateProbe::idle);
                JSONObject terminal = new JSONObject(isolatedStore.readState("sync", "{}"));
                assertEquals(terminal.toString(), "done", terminal.getString("phase"));
                assertFalse(terminal.getBoolean("running"));
                assertEquals("downloaded", isolatedStore.statusForSong(ordinary.id));
                File ordinaryFile = ManagedMusicDirectory.requireFile(context, Uri.parse(isolatedStore.uriForSong(ordinary.id)), false);
                String month = CoreRules.gregorianMonth(ordinary.date, ZoneId.systemDefault());
                assertEquals(new File(music, month).getCanonicalFile(), ordinaryFile.getParentFile().getCanonicalFile());
                assertNotEquals(searchFile.getParentFile(), ordinaryFile.getParentFile());
                assertEquals(probe.server.alternateSha256, AudioHasher.hash(ordinaryFile, () -> false).fullSha256);
                assertEquals("A later ordinary download cannot move or replace the search result",
                        probe.server.sha256, AudioHasher.hash(searchFile, () -> false).fullSha256);

                // Date search has its own request/range. Its new 880 Hz recording
                // must use the ordinary historical month, without rewriting the
                // automatic update policy or activating search-only catalog rows.
                String beforeDateSearch = isolatedStore.readState("lastSearchAttempt", "0");
                bridgeCommand("searchSongs", new JSONObject().put("mode", "dates")
                        .put("dateFrom", "2010-01-01").put("dateTo", "2010-01-31"));
                await("Explicit date search must start independently", () ->
                        Long.parseLong(isolatedStore.readState("lastSearchAttempt", "0")) > Long.parseLong(beforeDateSearch));
                await("Explicit date search must finish", ManualUpdateProbe::idle);
                Store.SongPage dateResults = isolatedStore.searchPage(settings);
                assertEquals(dateResults.info.toString(), "dates", dateResults.info.getString("mode"));
                assertEquals("2010-01-01", dateResults.info.getString("dateFrom"));
                assertEquals("2010-01-31", dateResults.info.getString("dateTo"));
                assertEquals(2, dateResults.info.getInt("total"));
                List<String> dateIds = new ArrayList<>();
                for (int i = 0; i < dateResults.rows.length(); i++) dateIds.add(dateResults.rows.getJSONObject(i).getString("id"));
                assertTrue(dateIds.contains(historical.id)); assertTrue(dateIds.contains(probe.server.dateSongId));
                assertEquals("Independent search must preserve every persisted automatic setting",
                        automaticSettings, AppSettings.load(context).toJson().toString());
                assertEquals(0, isolatedStore.catalogSummary(settings).getInt("totalAvailable"));
                assertTrue(isolatedStore.candidates(settings, "").isEmpty());
                assertEquals("downloaded", isolatedStore.statusForSong(historical.id));
                assertEquals("downloaded", isolatedStore.statusForSong(ordinary.id));
                assertEquals("new", isolatedStore.statusForSong(probe.server.dateSongId));
                assertEquals(1, isolatedStore.selectedSearchCandidates(settings, Collections.singletonList(probe.server.dateSongId)).size());

                String beforeDateDownload = isolatedStore.readState("lastSearchDownloadAttempt", "0");
                bridgeCommand("downloadSearchSelected", new JSONObject().put("requestKey", dateResults.info.getString("requestKey"))
                        .put("ids", new JSONArray().put(probe.server.dateSongId)));
                await("The selected date-search result must start downloading", () ->
                        Long.parseLong(isolatedStore.readState("lastSearchDownloadAttempt", "0")) > Long.parseLong(beforeDateDownload));
                await("The selected date-search result must finish", ManualUpdateProbe::idle);
                JSONObject dateTerminal = new JSONObject(isolatedStore.readState("searchDownloadSync", "{}"));
                assertEquals(dateTerminal.toString(), "done", dateTerminal.getString("phase"));
                assertFalse(dateTerminal.getBoolean("running"));
                assertEquals("downloaded", isolatedStore.statusForSong(probe.server.dateSongId));
                File dateFile = ManagedMusicDirectory.requireFile(context, Uri.parse(isolatedStore.uriForSong(probe.server.dateSongId)), false);
                assertEquals("Date search reuses the existing ordinary month directory",
                        historicalDirectory.getCanonicalFile(), dateFile.getParentFile().getCanonicalFile());
                assertArrayEquals(sentinelBytes, java.nio.file.Files.readAllBytes(sentinel.toPath()));
                assertEquals(probe.server.dateSha256, AudioHasher.hash(dateFile, () -> false).fullSha256);
                assertNotEquals(probe.server.sha256, probe.server.dateSha256);
                assertNotEquals(probe.server.alternateSha256, probe.server.dateSha256);
                assertEquals(new File(music, "שירים מחיפוש").getCanonicalFile(), searchFile.getParentFile().getCanonicalFile());
                assertEquals(probe.server.sha256, AudioHasher.hash(searchFile, () -> false).fullSha256);
                assertEquals(automaticSettings, AppSettings.load(context).toJson().toString());
                assertEquals(0, isolatedStore.catalogSummary(settings).getInt("totalAvailable"));
                assertEquals(2, probe.server.catalogRequests.get());
                assertEquals(3, probe.server.audioRequests.get()); assertEquals(1, probe.server.alternateAudioRequests.get());
                assertEquals(1, probe.server.dateAudioRequests.get());
                assertEquals(2L * probe.server.catalogApi.length + probe.server.wave.length + probe.server.alternateWave.length + probe.server.dateWave.length,
                        isolatedStore.todayBytes() - bytesBefore);
                assertEquals(filesBefore + 3, countFiles(music)); assertEquals(0, isolatedStore.pendingFiles().length());
                assertTrue(probe.server.failures.toString(), probe.server.failures.isEmpty());
                assertTrue(probe.server.hostnameValidationUnchanged());
                return new JSONObject().put("status", "PASS").put("scenario", "independent-search-directory-isolation")
                        .put("dispatch", "MainActivity searchSongs / downloadSearchSelected / download")
                        .put("historicalPublication", "2010-01-15").put("ordinaryCatalogCount", 1)
                        .put("searchFolder", searchFile.getParentFile().getName()).put("ordinaryFolder", month)
                        .put("dateSearchFolder", historicalMonth).put("existingMonthSentinelPreserved", true)
                        .put("nonMemberRejectedBeforeStart", true).put("staleRequestKeyRejectedBeforeStart", true)
                        .put("catalogRequests", 2).put("audioRequests", 3)
                        .put("independentDateSearch", dateResults.info).put("automaticSettingsPreserved", true)
                        .put("chargedBytes", isolatedStore.todayBytes() - bytesBefore).put("terminal", dateTerminal);
            });
        } finally {
            // The probe removes its two UUID-named historical WAVs. Only this
            // ordinary output and the UUID-owned non-audio sentinel remain ours.
            if ("downloaded".equals(isolatedStore.statusForSong(ordinary.id))) {
                String uri = isolatedStore.uriForSong(ordinary.id);
                if (!uri.isEmpty()) {
                    File file = ManagedMusicDirectory.requireFile(context, Uri.parse(uri), false);
                    assertTrue(file.getName().contains(token));
                    if (file.exists()) assertTrue(file.delete());
                }
            }
            if (sentinel.exists()) assertTrue(sentinel.delete());
            if (createdHistoricalDirectory) {
                File[] remaining = historicalDirectory.listFiles();
                if (remaining != null && remaining.length == 0) assertTrue(historicalDirectory.delete());
            }
        }
    }

    @Test public void searchDuplicateNeedsAnExactOneShotDecisionBeforeAnyAudioAndForcePreservesTheOriginal() throws Exception {
        List<File> owned = new ArrayList<>();
        try {
            manual(probe -> {
                probe.server.releaseCatalog(); probe.server.releaseAudio();
                AppSettings settings = AppSettings.load(context); settings.duplicateMode = "smart";
                settings.folderMode = "gregorian"; settings.save(context);
                File original = seedMatchingRecording(probe, settings, true, System.currentTimeMillis(), owned);
                File root = ManagedMusicDirectory.requireFile(context, Uri.parse(settings.treeUri), true);
                int before = countFiles(root); long charged = isolatedStore.todayBytes();
                runCommand("searchSongs", new JSONObject().put("query", probe.server.title));
                assertEquals(1, isolatedStore.searchPage(settings).rows.length());
                JSONObject selection = new JSONObject().put("requestKey", isolatedStore.searchQuery())
                        .put("ids", new JSONArray().put(probe.server.songId));
                bridgeCommand("downloadSearchSelected", selection);
                await("The actual Search session must ask before the first audio request", () -> !DuplicateReview.snapshot().optString("token").isEmpty());
                JSONObject comparison = DuplicateReview.snapshot(); String token = comparison.getString("token");
                assertEquals("metadata", comparison.getString("kind"));
                assertEquals(probe.server.title, comparison.getJSONObject("song").getString("title"));
                assertEquals(probe.server.artist, comparison.getJSONObject("existing").getString("artist"));
                assertEquals(original.getName(), comparison.getJSONObject("existing").getString("name"));
                awaitDom("The real comparison must be visible before capture",
                        "!document.getElementById('duplicate-review-overlay').hidden && document.getElementById('duplicate-review-dialog').getAttribute('role') === 'dialog' && document.getElementById('duplicate-review-comparison').textContent.includes(" + JSONObject.quote(probe.server.artist) + ")");
                screenshot("duplicate-review-populated.png", "duplicate-review-dialog", probe.server.artist);
                javascript("var review=document.getElementById('duplicate-review-dialog'); review.scrollTop=review.scrollHeight; true;");
                screenshot("duplicate-review-actions.png", "duplicate-review-download", "להוריד בכל זאת");
                assertEquals(0, probe.server.audioRequests.get()); assertEquals(before, countFiles(root));
                assertEquals(charged + probe.server.catalogApi.length, isolatedStore.todayBytes());
                assertEquals(0, isolatedStore.duplicateLogPage(settings, "").info.getInt("total"));
                bridgeCommand("resolveDuplicate", new JSONObject().put("token", "stale-" + token).put("decision", "download"));
                awaitActivityCommandCompletion();
                assertEquals(token, DuplicateReview.snapshot().getString("token")); assertEquals(0, probe.server.audioRequests.get());
                bridgeCommand("resolveDuplicate", new JSONObject().put("token", token).put("decision", "skip"));
                await("The confirmed skip must finish", ManualUpdateProbe::idle);
                assertEquals("duplicate", isolatedStore.statusForSong(probe.server.songId));
                assertEquals(0, probe.server.audioRequests.get()); assertEquals(before, countFiles(root));
                DuplicateLog skipped = onlyDuplicate(settings);
                assertEquals("nameSearch", skipped.origin); assertEquals("metadata", skipped.kind);
                assertEquals(original.toURI().getPath(), Uri.parse(skipped.existingUri).getPath());
                long handled = isolatedStore.searchCompletionEvents().getJSONObject(0).getLong("sequence");
                awaitDom("The closed comparison must release navigation", "document.getElementById('duplicate-review-overlay').hidden");
                javascript("document.querySelector('[data-tab=journal]').click(); document.getElementById('activity-duplicates-tab').click(); true;");
                awaitDom("The real declined decision must populate its activity journal",
                        "!document.getElementById('screen-journal').hidden && !document.getElementById('activity-log-panel').hidden && document.getElementById('activity-duplicates-tab').getAttribute('aria-pressed') === 'true' && document.getElementById('activity-log-list').textContent.includes(" + JSONObject.quote(probe.server.title) + ")");
                javascript("if(!document.getElementById('toast').hidden) document.querySelector('#toast button').click(); true;");
                awaitDom("The expected stale-token notice must no longer cover the journal", "document.getElementById('toast').hidden");
                String journalRow = JSONObject.quote("#activity-log-list article[data-log-row='duplicates:" + skipped.id + "']");
                awaitDom("The real journal row must show the song and comparison without a disclosure control",
                        "(function(){var r=document.querySelector(" + journalRow + "),t=r&&r.querySelector('[data-journal-details]'),c=r&&r.querySelector('.journal-comparison');return !!r&&!!t&&!!c&&!r.querySelector('summary')&&t.textContent.includes(" + JSONObject.quote(probe.server.title) + ")&&c.getBoundingClientRect().height>0;})()");
                javascript("document.getElementById('activity-log-list').scrollIntoView({block:'start'}); true;");
                screenshot("duplicate-journal-populated.png", "activity-log-list", probe.server.title);
                awaitDom("The existing retry action must be available immediately in the journal",
                        "(function(){var r=document.querySelector(" + journalRow + "),b=r&&r.querySelector('[data-log-action=duplicate]');return !!b&&!b.disabled&&b.getBoundingClientRect().height>0;})()");
                javascript("document.querySelector(" + journalRow + ").querySelector('[data-log-action=duplicate]').scrollIntoView({block:'center'}); true;");
                awaitDom("The journal retry action must be visible above navigation",
                        "(function(){var row=document.querySelector(" + journalRow + "),b=row&&row.querySelector('[data-log-action=duplicate]');if(!b||b.disabled)return false;var r=b.getBoundingClientRect(),n=document.querySelector('.bottom-nav').getBoundingClientRect();return r.width>0&&r.height>0&&r.top>=0&&r.bottom<=n.top+1;})()");
                screenshot("duplicate-journal-visible-actions.png", "activity-log-list", "להוריד בכל זאת");
                javascript("document.querySelector(" + journalRow + ").querySelector('[data-journal-details]').click(); true;");
                awaitDom("The title must open the complete journal details",
                        "document.getElementById('journal-detail-dialog').open && document.getElementById('journal-detail-title').textContent.includes(" + JSONObject.quote(probe.server.title) + ") && document.getElementById('journal-detail-text').textContent.includes(" + JSONObject.quote(probe.server.artist) + ")");
                screenshot("duplicate-journal-details.png", "journal-detail-dialog", probe.server.title);
                javascript("document.querySelector('#journal-detail-dialog button').click(); true;");
                awaitDom("Closing details must return to the journal", "!document.getElementById('journal-detail-dialog').open");
                assertEquals("Opening and closing journal details must not start a download", 0, probe.server.audioRequests.get());
                assertTrue("Opening journal details must leave the update session idle", ManualUpdateProbe.idle());
                assertEquals(1, isolatedStore.searchReviewCandidates(settings, Collections.singletonList(probe.server.songId)).size());
                assertTrue(isolatedStore.selectedSearchCandidates(settings, Collections.singletonList(probe.server.songId)).isEmpty());

                bridgeCommand("downloadSearchSelected", selection);
                await("A deliberate second choice must receive its own decision token", () -> !DuplicateReview.snapshot().optString("token").isEmpty());
                String next = DuplicateReview.snapshot().getString("token"); assertNotEquals(token, next);
                bridgeCommand("resolveDuplicate", new JSONObject().put("token", token).put("decision", "download"));
                awaitActivityCommandCompletion(); assertEquals(next, DuplicateReview.snapshot().getString("token"));
                assertEquals(0, probe.server.audioRequests.get());
                bridgeCommand("resolveDuplicate", new JSONObject().put("token", next).put("decision", "download"));
                await("The explicitly approved copy must complete", ManualUpdateProbe::idle);
                assertEquals("done", terminal().getString("phase")); assertFalse(terminal().getBoolean("running"));
                assertEquals("downloaded", isolatedStore.statusForSong(probe.server.songId));
                File copy = output(probe.server.songId);
                assertNotEquals(original.getCanonicalPath(), copy.getCanonicalPath());
                assertEquals(original.getParentFile().getCanonicalPath(), copy.getParentFile().getCanonicalPath());
                assertEquals("שירים מחיפוש", copy.getParentFile().getName());
                assertEquals(probe.server.sha256, AudioHasher.hash(original, () -> false).fullSha256);
                assertEquals(probe.server.sha256, AudioHasher.hash(copy, () -> false).fullSha256);
                assertEquals(before + 1, countFiles(root)); assertEquals(1, probe.server.audioRequests.get());
                assertEquals(charged + probe.server.catalogApi.length + probe.server.wave.length, isolatedStore.todayBytes());
                assertTrue(isolatedStore.searchCompletionEvents().getJSONObject(0).getLong("sequence") > handled);
                assertEquals("smart", AppSettings.load(context).duplicateMode);
                assertEquals("The historical skipped decision remains recorded", 1, isolatedStore.duplicateLogPage(settings, "").info.getInt("total"));
                assertTrue(DuplicateReview.snapshot().optString("token").isEmpty());
                assertTrue(probe.server.failures.toString(), probe.server.failures.isEmpty());
                return new JSONObject().put("status", "PASS").put("scenario", "search-duplicate-skip-then-force")
                        .put("comparisonKind", "metadata").put("audioRequestsBeforeDecision", 0)
                        .put("staleTokensRejected", 2).put("audioRequestsAfterApproval", 1)
                        .put("originalPreserved", true).put("extraCopyInSearchFolder", true).put("preventionModeUnchanged", true);
            });
        } finally { removeOwned(owned); }
    }

    @Test public void automaticSkipJournalRetriesOnlyItsConfirmedSnapshotAndLaterAutomaticDedupStillWorks() throws Exception {
        List<File> owned = new ArrayList<>(); JSONObject firstReport = new JSONObject();
        try {
            manual("2010-01-15", false, probe -> {
                probe.server.releaseCatalog(); probe.server.releaseAudio();
                AppSettings settings = AppSettings.load(context); settings.duplicateMode = "smart"; settings.folderMode = "gregorian";
                settings.dateMode = "range"; settings.dateFrom = "2010-01-01"; settings.dateTo = "2010-01-31"; settings.save(context);
                File original = seedMatchingRecording(probe, settings, true, CoreRules.startOfDay("2010-01-15", ZoneId.systemDefault()), owned);
                File root = ManagedMusicDirectory.requireFile(context, Uri.parse(settings.treeUri), true); int before = countFiles(root);
                runAutomatic();
                assertEquals("duplicate", isolatedStore.statusForSong(probe.server.songId)); assertEquals(0, probe.server.audioRequests.get());
                DuplicateLog skipped = onlyDuplicate(settings); assertEquals("auto", skipped.origin); assertEquals("metadata", skipped.kind);
                assertEquals(probe.server.songId, skipped.snapshotSong().id);
                assertEquals(probe.server.title, skipped.toJson(settings).getJSONObject("song").getString("title"));
                assertEquals(original.getName(), skipped.toJson(settings).getJSONObject("existing").getString("name"));
                long sourceDate = skipped.snapshotSong().date;
                // The exact historical journal owns its URL/date, even if a later catalog version changes them.
                Song changed = Song.fromJson(isolatedStore.song(probe.server.songId).toJson());
                changed.title = "Changed catalog title " + probe.server.pid; changed.date = System.currentTimeMillis();
                changed.url = "https://" + LocalUpdateFixture.AUDIO_HOST + "/must-not-request.wav";
                isolatedStore.merge(Collections.singletonList(changed));
                settings = AppSettings.load(context); settings.dateMode = "recent"; settings.lookbackDays = 1; settings.save(context);
                long attempt = stamp(); int catalogs = probe.server.catalogRequests.get();
                bridgeCommand("retryDuplicate", new JSONObject().put("eventId", skipped.id));
                awaitNativeButton("הורדה בכל זאת", false);
                assertTrue("The confirmation itself must not admit a service", ManualUpdateProbe.idle());
                assertEquals(attempt, stamp()); assertEquals(0, probe.server.audioRequests.get());
                awaitNativeButton("הורדה בכל זאת", true);
                await("Confirmed exact-event retry must start", () -> stamp() > attempt);
                await("Confirmed exact-event retry must finish", ManualUpdateProbe::idle);
                assertEquals("done", terminal().getString("phase")); assertEquals("downloaded", isolatedStore.statusForSong(probe.server.songId));
                File copy = output(probe.server.songId); owned.add(copy); probe.keepCompletedFileForRestart();
                assertEquals(CoreRules.gregorianMonth(sourceDate, ZoneId.systemDefault()), copy.getParentFile().getName());
                assertNotEquals(original.getCanonicalPath(), copy.getCanonicalPath()); assertTrue(copy.getName().startsWith(probe.server.title));
                assertEquals(probe.server.sha256, AudioHasher.hash(original, () -> false).fullSha256);
                assertEquals(probe.server.sha256, AudioHasher.hash(copy, () -> false).fullSha256);
                assertEquals(before + 1, countFiles(root)); assertEquals(catalogs, probe.server.catalogRequests.get());
                assertEquals(1, probe.server.audioRequests.get()); assertEquals("downloaded", isolatedStore.duplicateEvent(skipped.id).resolution);
                assertFalse(isolatedStore.duplicateEvent(skipped.id).retryBlockedReason(AppSettings.load(context)).isEmpty());
                assertEquals("smart", AppSettings.load(context).duplicateMode);
                long after = stamp(); bridgeCommand("retryDuplicate", new JSONObject().put("eventId", skipped.id)); awaitActivityCommandCompletion();
                assertTrue(ManualUpdateProbe.idle()); assertEquals(after, stamp()); assertEquals(1, probe.server.audioRequests.get());
                assertTrue(probe.server.failures.toString(), probe.server.failures.isEmpty());
                firstReport.put("confirmedNativeDialog", true).put("snapshotDateReused", sourceDate)
                        .put("snapshotTitleAndUrlReused", true).put("resolvedRetryRejected", true).put("originalPreserved", true)
                        .put("historicalTitle", probe.server.title);
                return new JSONObject(firstReport.toString()).put("status", "PASS").put("scenario", "exact-auto-journal-retry");
            });
            // A real successful app download must remain evidence independently
            // of both the Library display and the current destination contents.
            isolatedStore.clearLibraryListing(); assertEquals(0, isolatedStore.visibleLibrarySavedCount());
            assertEquals(2, owned.size()); removeOwned(owned);
            for (File deleted : owned) assertFalse(deleted.exists());
            firstReport.put("libraryResetBeforeHistoryCheck", true).put("allGeneratedCopiesDeleted", true);
            instrumentation.runOnMainSync(activity::finish); instrumentation.waitForIdleSync(); activity = null; web = null;
            manual(probe -> {
                probe.server.releaseCatalog(); probe.server.releaseAudio();
                AppSettings settings = AppSettings.load(context); settings.duplicateMode = "smart"; settings.folderMode = "gregorian"; settings.save(context);
                File root = ManagedMusicDirectory.requireFile(context, Uri.parse(settings.treeUri), true); int before = countFiles(root);
                assertNull(isolatedStore.song(probe.server.songId)); runAutomatic();
                assertEquals("duplicate", isolatedStore.statusForSong(probe.server.songId));
                assertEquals(before, countFiles(root)); assertEquals(0, probe.server.audioRequests.get());
                assertEquals("smart", AppSettings.load(context).duplicateMode);
                DuplicateLog.Page journal = isolatedStore.duplicateLogPage(settings, "");
                DuplicateLog newest = isolatedStore.duplicateEvent(journal.rows.getJSONObject(0).getLong("eventId"));
                assertEquals(probe.server.songId, newest.snapshotSong().id); assertEquals("auto", newest.origin);
                assertEquals("skipped", newest.resolution);
                JSONObject historical = newest.toJson(settings).getJSONObject("existing");
                assertEquals("history", historical.getString("evidence")); assertTrue(historical.getLong("downloadedAt") > 0);
                assertEquals(firstReport.getString("historicalTitle"), historical.getString("title"));
                assertEquals("", historical.getString("displayPath"));
                for (File deleted : owned) assertFalse(deleted.exists());
                int catalogs = probe.server.catalogRequests.get(); long attempt = stamp();
                bridgeCommand("retryDuplicate", new JSONObject().put("eventId", newest.id));
                awaitNativeButton("הורדה בכל זאת", false);
                assertEquals(0, probe.server.audioRequests.get()); assertTrue(ManualUpdateProbe.idle());
                awaitNativeButton("הורדה בכל זאת", true);
                await("A confirmed history override must start", () -> stamp() > attempt);
                await("A confirmed history override must finish", ManualUpdateProbe::idle);
                assertEquals("downloaded", isolatedStore.statusForSong(probe.server.songId));
                assertEquals("downloaded", isolatedStore.duplicateEvent(newest.id).resolution);
                File recovered = output(probe.server.songId);
                assertEquals(probe.server.sha256, AudioHasher.hash(recovered, () -> false).fullSha256);
                assertEquals(CoreRules.gregorianMonth(newest.snapshotSong().date, ZoneId.systemDefault()), recovered.getParentFile().getName());
                assertEquals(1, probe.server.audioRequests.get()); assertEquals(catalogs, probe.server.catalogRequests.get());
                assertEquals(before + 1, countFiles(root)); assertEquals("smart", AppSettings.load(context).duplicateMode);
                assertTrue(probe.server.failures.toString(), probe.server.failures.isEmpty());
                return new JSONObject(firstReport.toString()).put("status", "PASS").put("scenario", "durable-download-history-and-explicit-override")
                        .put("newProviderIdStillDeduplicated", true).put("historyAutomaticAudioRequests", 0)
                        .put("historyEvidence", historical).put("explicitNativeHistoryRetrySaved", true);
            });
        } finally { removeOwned(owned); }
    }

    @Test public void threeTechnicalAttemptsContinueToNextSongAndNetworkAndFilteredRetriesKeepSeparateJournals() throws Exception {
        manual(LocalDate.now().toString(), true, true, probe -> {
            probe.server.releaseCatalog(); probe.server.releaseAudio(); probe.server.toneStatus = 503;
            AppSettings settings = AppSettings.load(context); settings.duplicateMode = "content";
            settings.excludedTitleWords = new ArrayList<>(Collections.singletonList("Filtered")); settings.save(context);
            runCommand("sync", new JSONObject());
            assertEquals("partial", terminal().getString("phase"));
            assertEquals(3, isolatedStore.technicalFailures(probe.server.songId)); assertEquals("error", isolatedStore.statusForSong(probe.server.songId));
            assertEquals("downloaded", isolatedStore.statusForSong(probe.server.dateSongId));
            assertEquals(4, probe.server.audioRequests.get()); assertEquals(1, probe.server.dateAudioRequests.get());
            assertEquals(Arrays.asList("/tone.wav", "/tone.wav", "/tone.wav", "/date-only.wav"), probe.server.audioRequestPaths);
            assertEquals(0, probe.server.alternateAudioRequests.get());
            assertEquals(probe.server.dateSha256, AudioHasher.hash(output(probe.server.dateSongId), () -> false).fullSha256);
            FailureLog.Page failed = isolatedStore.failureLogPage(settings, ""); assertEquals(1, failed.info.getInt("total"));
            long failureId = failed.rows.getJSONObject(0).getLong("eventId");
            assertEquals(3, isolatedStore.failureEvent(failureId).attempts); assertEquals("http", isolatedStore.failureEvent(failureId).kind);
            assertEquals(probe.server.songId, isolatedStore.failureEvent(failureId).snapshotSong().id);
            assertEquals(0, isolatedStore.duplicateLogPage(settings, "").info.getInt("total"));
            FilteredLog.Page excluded = isolatedStore.filteredLogPage(settings, ""); assertEquals(1, excluded.info.getInt("total"));
            long filteredId = excluded.rows.getJSONObject(0).getLong("eventId");
            assertEquals(probe.server.filteredSongId, isolatedStore.filteredEvent(filteredId).snapshotSong().id);
            assertEquals("new", isolatedStore.statusForSong(probe.server.filteredSongId));

            runAutomatic();
            assertEquals("Automatic retries must skip the durable three-failure row", 4, probe.server.audioRequests.get());
            assertEquals(3, isolatedStore.technicalFailures(probe.server.songId));
            assertEquals(1, isolatedStore.failureLogPage(settings, "").info.getInt("total"));
            assertEquals("Repeated word filtering must retain one unresolved event", 1, isolatedStore.filteredLogPage(settings, "").info.getInt("total"));

            int catalogs = probe.server.catalogRequests.get();
            runCommand("retryFiltered", new JSONObject().put("eventId", filteredId));
            assertEquals("downloaded", isolatedStore.statusForSong(probe.server.filteredSongId));
            assertEquals("downloaded", isolatedStore.filteredEvent(filteredId).resolution);
            assertEquals(1, probe.server.alternateAudioRequests.get());
            assertEquals(probe.server.alternateSha256, AudioHasher.hash(output(probe.server.filteredSongId), () -> false).fullSha256);
            assertEquals(catalogs, probe.server.catalogRequests.get());
            assertEquals(Collections.singletonList("Filtered"), AppSettings.load(context).excludedTitleWords);

            // An explicit retry resets the technical attempt budget, but a real
            // truncated HTTPS body is a connection failure, never attempt 1/3.
            probe.server.toneStatus = 200; probe.server.truncateTone = true;
            long successfulSync = Long.parseLong(isolatedStore.readState("lastSync", "0"));
            runCommand("download", new JSONObject().put("id", probe.server.songId));
            assertEquals("waiting", terminal().getString("phase"));
            assertEquals(0, isolatedStore.technicalFailures(probe.server.songId));
            assertEquals(3, isolatedStore.failureEvent(failureId).attempts);
            assertEquals(1, isolatedStore.failureLogPage(settings, "").info.getInt("total"));
            assertEquals(successfulSync, Long.parseLong(isolatedStore.readState("lastSync", "0")));
            assertEquals(0, isolatedStore.pendingFiles().length());
            bridgeCommand("cancelWaiting",new JSONObject());
            awaitActivityCommandCompletion();
            assertEquals("idle",terminal().getString("phase"));
            assertEquals(catalogs,probe.server.catalogRequests.get());
            assertEquals(settings.autoEnabled,AppSettings.load(context).autoEnabled);
            probe.server.truncateTone = false;
            runCommand("retryFailure", new JSONObject().put("eventId", failureId));
            assertEquals("downloaded", isolatedStore.statusForSong(probe.server.songId));
            assertEquals("downloaded", isolatedStore.failureEvent(failureId).resolution);
            assertEquals(0, isolatedStore.technicalFailures(probe.server.songId));
            assertEquals(probe.server.sha256, AudioHasher.hash(output(probe.server.songId), () -> false).fullSha256);
            assertEquals(catalogs, probe.server.catalogRequests.get());
            assertEquals(0, isolatedStore.duplicateLogPage(settings, "").info.getInt("total"));
            assertTrue(probe.server.hostnameValidationUnchanged()); assertTrue(probe.server.failures.toString(), probe.server.failures.isEmpty());
            return new JSONObject().put("status", "PASS").put("scenario", "technical-network-and-title-filter-journals")
                    .put("technicalAttemptsBeforeMovingOn", 3).put("nextSongSaved", true).put("automaticRetrySuppressed", true)
                    .put("filteredRetryUsedOnlyItsSnapshot", true).put("titleFilterUnchanged", true)
                    .put("transportTruncationPhase", "waiting").put("transportFailureAttemptCount", 0)
                    .put("failureRetrySucceeded", true).put("duplicateEvents", 0);
        });
    }

    private File seedMatchingRecording(ManualUpdateProbe probe, AppSettings settings, boolean search, long date, List<File> owned) throws Exception {
        Song existing = selectionSong("seed:" + probe.server.pid, probe.server.title, "existing-" + probe.server.pid + ".wav");
        existing.artist = probe.server.artist; existing.date = date;
        File source = File.createTempFile("seed-", ".wav", context.getCacheDir());
        try {
            try (FileOutputStream out = new FileOutputStream(source)) { out.write(probe.server.wave); }
            isolatedStore.merge(Collections.singletonList(existing));
            String uri = new Storage(context, isolatedStore, settings, search).save(source, existing, AudioHasher.hash(source, () -> false), () -> false);
            File file = ManagedMusicDirectory.requireFile(context, Uri.parse(uri), false); assertTrue(file.getName().contains(probe.server.pid));
            owned.add(file); return file;
        } finally { if (source.exists()) assertTrue(source.delete()); }
    }
    private DuplicateLog onlyDuplicate(AppSettings settings) throws Exception {
        DuplicateLog.Page page = isolatedStore.duplicateLogPage(settings, ""); assertEquals(page.info.toString(), 1, page.info.getInt("total"));
        return isolatedStore.duplicateEvent(page.rows.getJSONObject(0).getLong("eventId"));
    }
    private long stamp() { return Long.parseLong(isolatedStore.readState("lastAttempt", "0")); }
    private JSONObject terminal() throws Exception { return new JSONObject(isolatedStore.readState("sync", "{}")); }
    private File output(String id) throws Exception { return ManagedMusicDirectory.requireFile(context, Uri.parse(isolatedStore.uriForSong(id)), false); }
    private void runCommand(String action, JSONObject payload) throws Exception {
        String key = "searchSongs".equals(action) ? "lastSearchAttempt" : "lastAttempt";
        long before = Long.parseLong(isolatedStore.readState(key, "0")); bridgeCommand(action, payload);
        await("The actual " + action + " service must start", () -> Long.parseLong(isolatedStore.readState(key, "0")) > before);
        await("The actual " + action + " service must finish", ManualUpdateProbe::idle);
    }
    private void runAutomatic() throws Exception {
        AppSettings settings = AppSettings.load(context); settings.autoEnabled = true; settings.windowStart = "00:00"; settings.windowEnd = "00:00"; settings.save(context);
        WorkManager manager = WorkManager.getInstance(context); long before = stamp();
        OneTimeWorkRequest request = new OneTimeWorkRequest.Builder(SyncWorker.class)
                .setInputData(new Data.Builder().putString("mode", "auto").build())
                .setConstraints(Scheduler.constraints(settings, false)).build(); workIds.add(request.getId());
        manager.enqueueUniqueWork("qa-journal-auto-" + request.getId(), ExistingWorkPolicy.KEEP, request).getResult().get(10, TimeUnit.SECONDS);
        await("Actual automatic worker must acquire its session", () -> stamp() > before);
        await("Actual automatic worker must complete successfully", () -> {
            try { return manager.getWorkInfoById(request.getId()).get(5, TimeUnit.SECONDS).getState() == WorkInfo.State.SUCCEEDED; }
            catch (Exception failure) { return false; }
        },120_000); // WorkManager may reschedule after a transient loss of its network callback.
        await("Automatic worker must release the session", ManualUpdateProbe::idle);
        settings = AppSettings.load(context); settings.autoEnabled = false; settings.save(context);
    }
    private void awaitNativeButton(String text, boolean click) {
        try {
            await("The real app confirmation must expose " + text, () -> {
                // Re-acquire the actual foreground application window on each
                // observation. The active accessibility root alone can still
                // refer to the previous window while a native dialog opens.
                for (AccessibilityWindowInfo window : ui.getWindows()) {
                    if (window.getType() != AccessibilityWindowInfo.TYPE_APPLICATION
                            || (!window.isActive() && !window.isFocused())) continue;
                    AccessibilityNodeInfo root = window.getRoot();
                    if (root == null) continue;
                    try {
                        if (root.refresh() && nativeButton(root, text, click)) return true;
                    } finally { root.recycle(); }
                }
                return false;
            });
        } catch (AssertionError failure) {
            recordWindowFailure("native-confirmation", text, failure); throw failure;
        }
    }
    private void recordWindowFailure(String stage, String expectedButton, AssertionError failure) {
        try {
            JSONObject state = new JSONObject().put("status", "FAIL").put("stage", stage)
                    .put("sdk", Build.VERSION.SDK_INT).put("error", failure.toString());
            boolean[] nativeState = new boolean[4];
            instrumentation.runOnMainSync(() -> {
                nativeState[0] = activity != null && !activity.isDestroyed() && !activity.isFinishing();
                nativeState[1] = nativeState[0] && activity.hasWindowFocus();
                nativeState[2] = web != null && web.isAttachedToWindow();
                nativeState[3] = web != null && web.hasWindowFocus();
            });
            state.put("activityLive", nativeState[0]).put("activityFocused", nativeState[1])
                    .put("webAttached", nativeState[2]).put("webFocused", nativeState[3]);
            JSONArray windows = new JSONArray();
            for (AccessibilityWindowInfo window : ui.getWindows()) {
                JSONObject entry = new JSONObject().put("id", window.getId()).put("type", window.getType())
                        .put("active", window.isActive()).put("focused", window.isFocused());
                AccessibilityNodeInfo root = window.getRoot();
                if (root != null) try {
                    entry.put("package", String.valueOf(root.getPackageName())).put("class", String.valueOf(root.getClassName()));
                    if (expectedButton != null) entry.put("matchingVisibleEnabledButton", nativeButton(root, expectedButton, false));
                } finally { root.recycle(); }
                windows.put(entry);
            }
            state.put("windows", windows); evidence("window-", state);
            android.graphics.Bitmap bitmap = ui.takeScreenshot();
            if (bitmap != null) try {
                File file = new File(context.getFilesDir(), "native-qa/window-" + testName.getMethodName() + ".png");
                try (FileOutputStream output = new FileOutputStream(file)) {
                    assertTrue(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, output)); output.getFD().sync();
                }
            } finally { bitmap.recycle(); }
        } catch (Exception | AssertionError diagnosticFailure) { failure.addSuppressed(diagnosticFailure); }
    }
    private void awaitDom(String label, String predicate) {
        await(label, () -> { try { return "true".equals(javascript("Boolean(" + predicate + ")")); } catch (Exception error) { return false; } });
    }
    private JSONObject visibleDom(String id) throws Exception {
        String encoded = javascript("JSON.stringify((function(){var target=" + JSONObject.quote(id) + ";var e=target.startsWith('.')?document.querySelector(target):document.getElementById(target);"
                + "if(!e)return {visible:false,id:" + JSONObject.quote(id) + "};var r=e.getBoundingClientRect(),s=getComputedStyle(e),opacity=1;"
                + "for(var n=e;n;n=n.parentElement){var a=getComputedStyle(n);opacity*=Number(a.opacity);if(a.display==='none'||a.visibility!=='visible')opacity=0;}"
                + "return {id:e.id,role:e.getAttribute('role')||'',visible:!e.closest('[hidden]')&&opacity>=0.99&&s.display!=='none'&&s.visibility==='visible'&&r.width>0&&r.height>0&&r.bottom>0&&r.right>0&&r.top<innerHeight&&r.left<innerWidth,"
                + "text:e.textContent,effectiveOpacity:opacity,bounds:{x:r.x,y:r.y,width:r.width,height:r.height},viewport:{width:innerWidth,height:innerHeight},"
                + "visibleScreens:Array.from(document.querySelectorAll('.screen')).filter(function(n){return !n.hidden;}).map(function(n){return n.id;})};})())");
        return new JSONObject(new JSONArray("[" + encoded + "]").getString(0));
    }
    private JSONObject nativeInsetBounds() throws Exception {
        AtomicReference<int[]> measured = new AtomicReference<>();
        instrumentation.runOnMainSync(() -> {
            View decor = activity.getWindow().getDecorView(); WindowInsets insets = decor.getRootWindowInsets();
            if (insets == null || !web.isAttachedToWindow() || decor.getWidth() <= 0 || web.getWidth() <= 0) return;
            int left, top, right, bottom;
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                left = bars.left; top = bars.top; right = bars.right; bottom = bars.bottom;
            } else {
                left = insets.getSystemWindowInsetLeft(); top = insets.getSystemWindowInsetTop();
                right = insets.getSystemWindowInsetRight(); bottom = insets.getSystemWindowInsetBottom();
            }
            int[] windowLocation = new int[2], webLocation = new int[2];
            decor.getLocationOnScreen(windowLocation); web.getLocationOnScreen(webLocation);
            measured.set(new int[]{windowLocation[0], windowLocation[1], decor.getWidth(), decor.getHeight(),
                    webLocation[0], webLocation[1], web.getWidth(), web.getHeight(), left, top, right, bottom});
        });
        int[] g = measured.get();
        if (g == null) return new JSONObject().put("ready", false).put("safe", false);
        boolean safe = g[4] >= g[0] + g[8] && g[5] >= g[1] + g[9]
                && g[4] + g[6] <= g[0] + g[2] - g[10] && g[5] + g[7] <= g[1] + g[3] - g[11];
        return new JSONObject().put("ready", true).put("safe", safe).put("sdk", Build.VERSION.SDK_INT)
                .put("basis", "Actual screen coordinates and systemBars/displayCutout insets of the Activity window")
                .put("window", new JSONObject().put("x", g[0]).put("y", g[1]).put("width", g[2]).put("height", g[3]))
                .put("webView", new JSONObject().put("x", g[4]).put("y", g[5]).put("width", g[6]).put("height", g[7]))
                .put("insets", new JSONObject().put("left", g[8]).put("top", g[9]).put("right", g[10]).put("bottom", g[11]));
    }
    private JSONObject captureHomeWithSafeNativeInsets() throws Exception {
        AtomicReference<JSONObject> latest = new AtomicReference<>(new JSONObject());
        try {
            await("The actual WebView bounds must stay clear of system bars and display cutouts", () -> {
                try { JSONObject bounds = nativeInsetBounds(); latest.set(bounds); return bounds.optBoolean("safe"); }
                catch (Exception failure) { return false; }
            });
        } catch (AssertionError failure) {
            evidence("insets-", latest.get().put("status", "FAIL")); throw failure;
        }
        screenshot("home-safe-native-insets.png", "screen-home", "עדכון מוזיקה");
        JSONObject after = nativeInsetBounds();
        assertTrue("Native safe bounds must remain valid throughout the Home capture", after.getBoolean("safe"));
        after.put("status", "PASS"); evidence("insets-", after); return after;
    }
    private JSONObject capturePackagedBrandArtwork() throws Exception {
        String artwork = "(function(){return ['home-brand-banner','settings-brand-banner'].every(function(id){"
                + "var b=document.getElementById(id);return b&&b.parentNode.classList.contains('brand-art-ready')"
                + "&&Array.from(b.querySelectorAll('img')).length===2&&Array.from(b.querySelectorAll('img')).every(function(i){"
                + "return i.complete&&i.naturalWidth===420&&i.naturalHeight===141&&i.getAttribute('src')==='brand-wordmark.webp';});});})()";
        awaitDom("Both original packaged brand banners must decode in the actual Android WebView", artwork);
        screenshot("home-packaged-brand-artwork.png", "home-brand-banner", "");
        javascript("document.querySelector('[data-tab=settings]').click(); true;");
        awaitDom("Settings must expose the original banner above the navigation bar",
                "(function(){var b=document.getElementById('settings-brand-banner');if(!b||b.closest('[hidden]'))return false;"
                + "b.scrollIntoView({block:'center',behavior:'instant'});var r=b.getBoundingClientRect(),n=document.querySelector('.bottom-nav').getBoundingClientRect();"
                + "return b.parentNode.classList.contains('brand-art-ready')&&b.getAttribute('aria-label')==='מעדכן music'"
                + "&&r.width>0&&r.height>0&&r.top>=0&&r.bottom<=n.top+1;})()");
        screenshot("settings-packaged-brand-artwork.png", "settings-brand-banner", "");
        javascript("document.querySelector('[data-tab=home]').click(); true;");
        JSONObject result=new JSONObject().put("status","PASS").put("asset","brand-wordmark.webp")
                .put("decodedWidth",420).put("decodedHeight",141).put("bothBanners",true).put("sdk",Build.VERSION.SDK_INT);
        evidence("artwork-",result);return result;
    }
    private void screenshot(String name, String targetId, String expectedText) throws Exception {
        try {
            await("The capture target must be focused, laid out and visible in the actual viewport", () -> {
                try {
                    if (!focusedWebView()) return false;
                    JSONObject state = visibleDom(targetId);
                    return state.optBoolean("visible") && state.optString("text").contains(expectedText);
                } catch (Exception failure) { return false; }
            });
        } catch (AssertionError failure) {
            recordWindowFailure("capture-" + name, null, failure); throw failure;
        }
        JSONObject domBefore = visibleDom(targetId);
        CountDownLatch committed = new CountDownLatch(1);
        AtomicBoolean observingFrame = new AtomicBoolean(true);
        AtomicReference<String> frameFailure = new AtomicReference<>();
        AtomicReference<Runnable> frameCallback = new AtomicReference<>();
        AtomicReference<ViewTreeObserver.OnDrawListener> drawListener = new AtomicReference<>();
        instrumentation.runOnMainSync(() -> {
            assertFalse("Capture must use a live Activity", activity.isDestroyed() || activity.isFinishing());
            assertTrue("Capture must use the attached, focused WebView", web.isAttachedToWindow() && web.hasWindowFocus());
            web.postVisualStateCallback(0, new WebView.VisualStateCallback() {
                @Override public void onComplete(long requestId) {
                    if (!observingFrame.get()) return;
                    // WebView's callback means READY for the NEXT draw, not that it is on screen.
                    View decor = activity.getWindow().getDecorView();
                    if (Build.VERSION.SDK_INT >= 29) {
                        if (!decor.isHardwareAccelerated()) {
                            frameFailure.set("A frame commit requires hardware rendering"); committed.countDown(); return;
                        }
                        Runnable callback = committed::countDown; frameCallback.set(callback);
                        decor.getViewTreeObserver().registerFrameCommitCallback(callback);
                    } else {
                        ViewTreeObserver.OnDrawListener listener = new ViewTreeObserver.OnDrawListener() {
                            private boolean observed;
                            @Override public void onDraw() {
                                if (observed) return;
                                observed = true;
                                decor.post(() -> {
                                    if (decor.getViewTreeObserver().isAlive()) decor.getViewTreeObserver().removeOnDrawListener(this);
                                    decor.postOnAnimation(committed::countDown);
                                });
                            }
                        };
                        drawListener.set(listener); decor.getViewTreeObserver().addOnDrawListener(listener);
                    }
                    web.invalidate(); decor.invalidate();
                }
            });
        });
        boolean frameReady;
        try { frameReady = committed.await(5, TimeUnit.SECONDS); }
        finally {
            instrumentation.runOnMainSync(() -> {
                observingFrame.set(false);
                ViewTreeObserver observer = activity.getWindow().getDecorView().getViewTreeObserver();
                if (!observer.isAlive()) return;
                if (Build.VERSION.SDK_INT >= 29 && frameCallback.get() != null) observer.unregisterFrameCommitCallback(frameCallback.get());
                if (drawListener.get() != null) observer.removeOnDrawListener(drawListener.get());
            });
        }
        assertTrue("The actual window must submit the requested WebView frame", frameReady);
        assertNull("The actual window must support capture synchronization", frameFailure.get());
        AtomicReference<android.graphics.Bitmap> captured = new AtomicReference<>();
        AtomicInteger copyStatus = new AtomicInteger(-1); CountDownLatch copied = new CountDownLatch(1);
        instrumentation.runOnMainSync(() -> {
            View decor = activity.getWindow().getDecorView();
            assertTrue("The actual window must have positive bounds", decor.getWidth() > 0 && decor.getHeight() > 0);
            android.graphics.Bitmap bitmap = android.graphics.Bitmap.createBitmap(decor.getWidth(), decor.getHeight(), android.graphics.Bitmap.Config.ARGB_8888);
            captured.set(bitmap);
            PixelCopy.request(activity.getWindow(), bitmap, result -> { copyStatus.set(result); copied.countDown(); }, new Handler(Looper.getMainLooper()));
        });
        android.graphics.Bitmap bitmap = captured.get(); assertNotNull(bitmap);
        try {
            assertTrue("PixelCopy must return the committed real window", copied.await(5, TimeUnit.SECONDS));
            assertEquals("PixelCopy must succeed", PixelCopy.SUCCESS, copyStatus.get());
            JSONObject domAfter = visibleDom(targetId);
            assertTrue("The real view must remain visible during capture", domAfter.getBoolean("visible"));
            assertTrue("The real view must retain the generated comparison or journal text", domAfter.getString("text").contains(expectedText));
            File directory = new File(context.getFilesDir(), "native-qa"); assertTrue(directory.isDirectory() || directory.mkdirs());
            try (FileOutputStream out = new FileOutputStream(new File(directory, name))) {
                assertTrue(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)); out.getFD().sync();
            }
            JSONObject frame = new JSONObject().put("status", "CAPTURED").put("file", name)
                    .put("widthPx", bitmap.getWidth()).put("heightPx", bitmap.getHeight())
                    .put("fontScale", activity.getResources().getConfiguration().fontScale)
                    .put("sdk", Build.VERSION.SDK_INT).put("capture", "PixelCopy of actual Activity window")
                    .put("frameReadiness", Build.VERSION.SDK_INT >= 29 ? "WebView visual state then hardware frame commit" : "WebView visual state then actual draw and animation frame")
                    .put("pixelCopyStatus", copyStatus.get()).put("domBefore", domBefore).put("domAfter", domAfter);
            try (FileOutputStream out = new FileOutputStream(new File(directory, name + ".json"))) {
                out.write(frame.toString(2).getBytes(StandardCharsets.UTF_8));
            }
        } finally { bitmap.recycle(); }
    }
    private boolean nativeButton(AccessibilityNodeInfo node, String text, boolean click) {
        if (node == null) return false;
        if (node.isVisibleToUser() && node.isEnabled() && text.contentEquals(node.getText() == null ? "" : node.getText())
                && context.getPackageName().contentEquals(node.getPackageName() == null ? "" : node.getPackageName())) {
            AccessibilityNodeInfo target = node;
            while (target != null && !target.isClickable()) target = target.getParent();
            return target != null && (!click || target.performAction(AccessibilityNodeInfo.ACTION_CLICK));
        }
        for (int i = 0; i < node.getChildCount(); i++) if (nativeButton(node.getChild(i), text, click)) return true;
        return false;
    }
    private static void removeOwned(List<File> files) {
        for (File file : files) {
            assertTrue("Only generated test filenames may be removed", file.getName().contains("manual-qa-"));
            if (file.exists()) assertTrue(file.delete());
        }
    }

    private static Song selectionSong(String id, String title, String path) {
        Song song = new Song(); song.id = id; song.source = "nigun"; song.title = title;
        song.url = "https://" + LocalUpdateFixture.AUDIO_HOST + "/" + path;
        song.date = System.currentTimeMillis(); song.durationMs = 10000; song.mime = "audio/wav";
        return song;
    }
    private static int countFiles(File directory) {
        File[] children = directory.listFiles(); int count = 0;
        if (children != null) for (File file : children) count += file.isDirectory() ? countFiles(file) : 1;
        return count;
    }

    @After public void restoreOnlyTestOwnedState() throws Exception {
        try {
            for (UUID id : workIds) WorkManager.getInstance(context).cancelWorkById(id).getResult().get(10, TimeUnit.SECONDS);
            if (!ManualUpdateProbe.idle()) { Scheduler.stop(context); await("Session must release before database restoration", ManualUpdateProbe::idle); }
            if (activity != null) { instrumentation.runOnMainSync(activity::finish); instrumentation.waitForIdleSync(); }
        } finally {
            try {
                if (ui != null && previousAutomationFlags >= 0) {
                    AccessibilityServiceInfo automation = ui.getServiceInfo();
                    if (automation != null) { automation.flags = previousAutomationFlags; ui.setServiceInfo(automation); }
                }
            } finally {
                if (previousSettings != null) previousSettings.save(context);
                if (storeInstance != null && previousStore != null) storeInstance.set(null, previousStore);
                if (isolatedStore != null) isolatedStore.close();
                if(archiveInstance!=null)archiveInstance.set(null,previousArchive);
                if(isolatedArchive!=null)isolatedArchive.close();
                if (databaseDirectory != null) {
                    File[] files = databaseDirectory.listFiles();
                    if (files != null) for (File file : files) assertTrue(file.delete());
                    assertTrue(databaseDirectory.delete());
                }
            }
        }
    }
}
