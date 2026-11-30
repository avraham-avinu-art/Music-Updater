package com.musicupdater.app;

import android.app.Instrumentation;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.database.DatabaseErrorHandler;
import android.database.sqlite.SQLiteDatabase;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.SystemClock;
import android.util.Log;
import android.webkit.WebView;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.work.Data;
import androidx.work.ExistingWorkPolicy;
import androidx.work.OneTimeWorkRequest;
import androidx.work.WorkInfo;
import androidx.work.WorkManager;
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
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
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
    private Field storeInstance;
    private AppSettings previousSettings;
    private File databaseDirectory;
    private MainActivity activity;
    private WebView web;

    @Before public void prepareIsolatedDatabaseAndDestination() throws Exception {
        awaitActualInternetRoute();
        assertTrue("No previous session may overlap the test", ManualUpdateProbe.idle());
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
        await("The actual WebView bridge must be ready", () -> {
            try { return "true".equals(javascript("Boolean(window.Native && typeof Native.command === 'function' && document.getElementById('main-sync-button'))")); }
            catch (Exception failure) { return false; }
        });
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
        assertTrue(action.equals("sync") || action.equals("stop") || action.equals("saveSettings"));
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
        long deadline = SystemClock.elapsedRealtime() + 25_000;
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
        try (ManualUpdateProbe probe = new ManualUpdateProbe(context, instrumentation.getContext(), this::bridge, "MainActivity Native.command")) {
            launchRealMainActivity(); evidence(action.run(probe));
        } catch (Throwable failure) {
            evidence(new JSONObject().put("status", "FAIL").put("error", failure.toString())
                    .put("state", isolatedStore.readState("sync", "{}")));
            throw failure;
        }
    }

    @Test public void manualUpdateStartsProgressesSavesAndDoesNotDownloadTwice() throws Exception {
        manual(ManualUpdateProbe::successfulUpdateThenNoDuplicate);
    }
    @Test public void allSourceErrorsEndTheSessionWithoutFalseSuccessTime() throws Exception {
        manual(ManualUpdateProbe::allSourcesFailureIsTerminal);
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

    @After public void restoreOnlyTestOwnedState() throws Exception {
        try {
            for (UUID id : workIds) WorkManager.getInstance(context).cancelWorkById(id).getResult().get(10, TimeUnit.SECONDS);
            if (!ManualUpdateProbe.idle()) { Scheduler.stop(context); await("Session must release before database restoration", ManualUpdateProbe::idle); }
            if (activity != null) { instrumentation.runOnMainSync(activity::finish); instrumentation.waitForIdleSync(); }
        } finally {
            if (previousSettings != null) previousSettings.save(context);
            if (storeInstance != null && previousStore != null) storeInstance.set(null, previousStore);
            if (isolatedStore != null) isolatedStore.close();
            if (databaseDirectory != null) {
                File[] files = databaseDirectory.listFiles();
                if (files != null) for (File file : files) assertTrue(file.delete());
                assertTrue(databaseDirectory.delete());
            }
        }
    }
}
