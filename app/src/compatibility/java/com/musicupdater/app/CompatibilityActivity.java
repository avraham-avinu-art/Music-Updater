package com.musicupdater.app;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.ScrollView;
import android.widget.TextView;
import androidx.documentfile.provider.DocumentFile;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.Collections;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Windows compatibility fixture, excluded from every production build.
 * The .compat application owns all preferences and databases used here. Only
 * generated WAV bytes are written, and only a dedicated MusicUpdaterSmoke folder
 * returned by the real system picker is accepted for shared-storage tests.
 */
public final class CompatibilityActivity extends Activity {
    private static final String TAG = "MusicUpdaterCompat";
    private static final int CANCEL_PICK = 8101, SELECT_PICK = 8102;
    private final ExecutorService work = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final JSONArray checks = new JSONArray();
    private TextView status;
    private String previousSettings = "";
    private volatile boolean closed;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        if (!getPackageName().equals("com.musicupdater.app.compat")) {
            throw new SecurityException("Compatibility fixture requires its separate application identity");
        }
        status = new TextView(this);
        status.setTextSize(18);
        status.setTextColor(0xffe8eef8);
        status.setBackgroundColor(0xff152032);
        status.setPadding(24, 24, 24, 24);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(status);
        setContentView(scroll);
        if (getIntent().getBooleanExtra("verify", false)) {
            work.execute(() -> guarded(this::verifyAfterRestart));
        } else {
            work.execute(() -> guarded(() -> {
                testManagedStorage();
                previousSettings = AppSettings.load(this).toJson().toString();
                emit("awaiting_cancel", "RUNNING", null);
                main.post(() -> launchPicker(CANCEL_PICK));
            }));
        }
    }

    @Override protected void onDestroy() {
        closed = true;
        work.shutdown();
        super.onDestroy();
    }

    private interface Checked { void run() throws Exception; }
    private void guarded(Checked action) {
        try { action.run(); }
        catch (Throwable error) {
            Log.e(TAG, "Compatibility check failed", error);
            try { emit("failed", "FAIL", error.getClass().getSimpleName() + ": " + error.getMessage()); }
            catch (Exception ignored) { Log.e(TAG, "Could not write failure report", ignored); }
        }
    }
    private void require(boolean value, String name) {
        if (!value) throw new AssertionError(name);
        checks.put(name);
    }
    private SharedPreferences state() { return getSharedPreferences("compatibility_fixture", MODE_PRIVATE); }

    private void launchPicker(int request) {
        if (closed) return;
        if (!FolderPicker.launch(intent -> startActivityForResult(intent, request))) {
            guarded(() -> { throw new AssertionError("The runtime did not launch ACTION_OPEN_DOCUMENT_TREE"); });
        }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == CANCEL_PICK) {
            guarded(() -> {
                require(result == RESULT_CANCELED, "picker_cancel_returns_cancelled");
                require(previousSettings.equals(AppSettings.load(this).toJson().toString()), "picker_cancel_preserves_all_settings_and_existing_destination");
                emit("awaiting_selection", "RUNNING", null);
                main.postDelayed(() -> launchPicker(SELECT_PICK), 750);
            });
        } else if (request == SELECT_PICK) {
            work.execute(() -> guarded(() -> {
                require(result == RESULT_OK && data != null && data.getData() != null, "picker_returns_selected_tree");
                Uri uri = data.getData();
                DocumentFile candidate = DocumentFile.fromTreeUri(this, uri);
                require(candidate != null && candidate.getName() != null
                        && candidate.getName().startsWith("MusicUpdaterSmoke"), "selected_folder_is_dedicated_fixture");
                DocumentFile tree = FolderPicker.persistAndValidate(this, uri, data.getFlags());
                require(tree.canRead() && tree.canWrite(), "persisted_tree_read_write_probe");
                runTreeChecks(tree, uri);
            }));
        }
    }

    private File wave(String name, int value) throws Exception {
        int bytes = 1600;
        ByteBuffer data = ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN);
        data.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36 + bytes).put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII));
        data.putInt(16).putShort((short)1).putShort((short)1).putInt(8000).putInt(16000).putShort((short)2).putShort((short)16);
        data.put("data".getBytes(StandardCharsets.US_ASCII)).putInt(bytes);
        while (data.hasRemaining()) data.putShort((short)value);
        File target = new File(getCacheDir(), name);
        try (FileOutputStream output = new FileOutputStream(target)) { output.write(data.array()); }
        return target;
    }
    private Song song(String title) {
        Song song = new Song();
        song.id = "compat:" + UUID.randomUUID();
        song.title = title;
        song.source = "nigun";
        song.mime = "audio/wav";
        song.date = LocalDate.of(2042, 1, 15).atTime(12, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
        return song;
    }
    private String digest(Uri uri) throws Exception {
        try (InputStream input = getContentResolver().openInputStream(uri)) {
            require(input != null, "readback_stream_available");
            return AudioHasher.hashStream(input, () -> false).fullSha256;
        }
    }

    private void testManagedStorage() throws Exception {
        AppSettings settings = new AppSettings();
        settings.treeUri = Uri.fromFile(ManagedMusicDirectory.create(this)).toString();
        settings.folderMode = "none";
        settings.theme = "light";
        settings.dailyLimitMb = 211;
        settings.windowStart = "03:17";
        settings.save(this);
        Store store = Store.get(this);
        Storage storage = new Storage(this, store, settings);
        File file = wave("managed-compat.wav", 7);
        Song song = song("compat-managed-" + UUID.randomUUID());
        store.merge(Collections.singletonList(song));
        AudioHasher.Hashes hash = AudioHasher.hash(file, () -> false);
        String saved = storage.save(file, song, hash, () -> false);
        try {
            Uri playback = storage.playbackUri(saved);
            require("content".equals(playback.getScheme()), "managed_playback_uses_content_uri");
            require(hash.fullSha256.equals(digest(playback)), "managed_storage_and_provider_roundtrip");
            require(store.pendingFiles().length() == 0, "managed_no_pending_copy");
        } finally {
            require(new File(Uri.parse(saved).getPath()).delete(), "managed_fixture_cleanup");
            file.delete();
        }
    }

    private void runTreeChecks(DocumentFile tree, Uri uri) throws Exception {
        Store store = Store.get(this);
        AppSettings settings = new AppSettings();
        settings.treeUri = uri.toString();
        settings.treeName = tree.getName();
        settings.folderMode = "gregorian";
        settings.theme = "light";
        settings.dailyLimitMb = 137;
        settings.save(this);
        Storage storage = new Storage(this, store, settings);
        String title = "compat-collision-" + UUID.randomUUID();
        Song first = song(title), second = song(title);
        File a = wave("compat-a.wav", 11), b = wave("compat-b.wav", 29);
        AudioHasher.Hashes ah = AudioHasher.hash(a, () -> false), bh = AudioHasher.hash(b, () -> false);
        store.merge(Arrays.asList(first, second));
        String au = storage.save(a, first, ah, () -> false);
        String bu = storage.save(b, second, bh, () -> false);
        require(!au.equals(bu), "same_name_files_have_distinct_destinations");
        require(ah.fullSha256.equals(digest(Uri.parse(au))), "first_file_not_overwritten");
        require(bh.fullSha256.equals(digest(Uri.parse(bu))), "second_file_exact_readback");
        DocumentFile month = tree.findFile("01-2042");
        require(month != null && month.isDirectory(), "gregorian_month_directory_created");
        require("downloaded".equals(store.statusForSong(first.id)) && "downloaded".equals(store.statusForSong(second.id)), "database_marks_verified_saves");

        // An independently created generated file forces Storage.index to hash new content.
        DocumentFile unindexed = tree.createFile("audio/wav", "compat-index-" + UUID.randomUUID() + ".wav");
        require(unindexed != null, "index_fixture_created");
        try (OutputStream output = getContentResolver().openOutputStream(unindexed.getUri(), "wt")) {
            require(output != null, "index_fixture_write_stream");
            output.write(java.nio.file.Files.readAllBytes(a.toPath()));
        }
        Storage.IndexResult indexed = storage.index(() -> false, ignored -> { });
        require(indexed.checked >= 3 && indexed.hashed >= 1 && indexed.failed == 0 && !indexed.incomplete, "production_index_reads_tree_audio");

        Song cancelled = song("compat-cancel-" + UUID.randomUUID());
        store.merge(Collections.singletonList(cancelled));
        boolean interrupted = false;
        try { storage.save(a, cancelled, ah, () -> true); }
        catch (InterruptedException expected) { interrupted = true; }
        require(interrupted && store.pendingFiles().length() == 0, "cancelled_copy_cleans_pending_document");
        require(!"downloaded".equals(store.statusForSong(cancelled.id)), "cancelled_copy_not_completed");
        require(month.findFile(cancelled.title + ".wav") == null, "cancelled_copy_has_no_final_file");

        JSONArray files = new JSONArray()
                .put(new JSONObject().put("uri", au).put("sha256", ah.fullSha256).put("song", first.id))
                .put(new JSONObject().put("uri", bu).put("sha256", bh.fullSha256).put("song", second.id))
                .put(new JSONObject().put("uri", unindexed.getUri().toString()).put("sha256", ah.fullSha256));
        JSONObject manual = runRealManualUpdate();
        files.put(new JSONObject().put("uri", manual.getString("savedUri"))
                .put("sha256", manual.getString("sha256")).put("song", manual.getString("songId")));
        JSONObject persisted = new JSONObject().put("tree", uri.toString()).put("files", files).put("checks", checks)
                .put("manualLastSync", manual.getLong("lastSync"));
        require(state().edit().putString("resume", persisted.toString()).commit(), "restart_fixture_committed");
        a.delete(); b.delete();
        emit("stage1_pass", "PASS", null);
    }

    private JSONObject runRealManualUpdate() throws Exception {
        ManualUpdateProbe.Dispatch dispatch = action -> {
            CountDownLatch complete = new CountDownLatch(1);
            AtomicReference<Throwable> failure = new AtomicReference<>();
            main.post(() -> {
                try {
                    if ("stop".equals(action)) Scheduler.stop(this);
                    else Scheduler.enqueue(this, "sync", "");
                } catch (Throwable error) { failure.set(error); }
                finally { complete.countDown(); }
            });
            if (!complete.await(10, TimeUnit.SECONDS)) throw new AssertionError("Manual dispatch did not reach the Activity main thread");
            if (failure.get() != null) throw new AssertionError("Real manual Scheduler dispatch failed", failure.get());
        };
        try (ManualUpdateProbe probe = new ManualUpdateProbe(this, this, dispatch, "Scheduler.enqueue from visible CompatibilityActivity")) {
            JSONObject result = probe.successfulUpdateThenNoDuplicate();
            require("PASS".equals(result.getString("status")), "manual_scheduler_starts_and_reports_progress");
            require(result.getBoolean("verifiedReadback"), "manual_tls_wav_saved_and_read_back");
            require(result.getBoolean("secondRunAvoidsDuplicate"), "manual_repeat_does_not_download_twice");
            JSONObject compact = new JSONObject();
            for (String key : new String[]{"status", "dispatch", "catalogRequests", "audioRequests", "audioBytesWritten",
                    "expectedAudioBytes", "lastAttempt", "lastSync", "hostnameVerificationRetained",
                    "verifiedReadback", "secondRunAvoidsDuplicate", "interruptedStagingRecovered",
                    "unrelatedCacheFileRetained"}) compact.put(key, result.get(key));
            require(state().edit().putString("manualUpdate", compact.toString()).commit(), "manual_update_result_committed");
            try (FileOutputStream output = openFileOutput("manual-update-result.json", MODE_PRIVATE)) {
                output.write(result.toString(2).getBytes(StandardCharsets.UTF_8)); output.getFD().sync();
            }
            Log.i(TAG, "MU_UPDATE " + result);
            probe.keepCompletedFileForRestart();
            return result;
        }
    }

    private void verifyAfterRestart() throws Exception {
        JSONObject persisted = new JSONObject(state().getString("resume", "{}"));
        require(persisted.has("tree"), "stage1_state_present_after_restart");
        AppSettings settings = AppSettings.load(this);
        require(persisted.getString("tree").equals(settings.treeUri), "selected_tree_survives_process_restart");
        require("light".equals(settings.theme) && settings.dailyLimitMb == 137 && "gregorian".equals(settings.folderMode), "settings_survive_process_restart");
        DocumentFile tree = FolderPicker.persistAndValidate(this, Uri.parse(settings.treeUri), 0);
        require(tree != null, "persisted_grant_survives_device_restart");
        Store store = Store.get(this);
        require(persisted.getLong("manualLastSync") > 0
                && persisted.getLong("manualLastSync") == Long.parseLong(store.readState("lastSync", "0")),
                "manual_update_timestamp_survives_runtime_restart");
        Storage storage = new Storage(this, store, settings);
        JSONArray files = persisted.getJSONArray("files");
        for (int i = 0; i < files.length(); i++) {
            JSONObject file = files.getJSONObject(i);
            String uri = file.getString("uri");
            require(storage.exists(uri), "saved_file_exists_after_restart_" + i);
            require(file.getString("sha256").equals(digest(storage.playbackUri(uri))), "saved_file_hash_after_restart_" + i);
            if (file.has("song")) require("downloaded".equals(store.statusForSong(file.getString("song"))), "saved_database_row_after_restart_" + i);
        }
        require(store.pendingFiles().length() == 0, "restart_has_no_pending_copy");
        for (int i = 0; i < files.length(); i++) {
            DocumentFile file = DocumentFile.fromSingleUri(this, Uri.parse(files.getJSONObject(i).getString("uri")));
            require(file != null && file.delete(), "shared_fixture_cleanup_" + i);
        }
        DocumentFile month = tree.findFile("01-2042");
        if (month != null && month.listFiles().length == 0) require(month.delete(), "empty_fixture_month_cleanup");
        emit("stage2_pass", "PASS", null);
    }

    private synchronized void emit(String stage, String result, String error) throws Exception {
        JSONObject report = new JSONObject().put("stage", stage).put("result", result)
                .put("package", getPackageName()).put("sdk", android.os.Build.VERSION.SDK_INT)
                .put("manufacturer", android.os.Build.MANUFACTURER).put("brand", android.os.Build.BRAND)
                .put("treeUri", AppSettings.load(this).treeUri)
                .put("checks", checks).put("time", System.currentTimeMillis());
        String manual = state().getString("manualUpdate", "");
        if (!manual.isEmpty()) report.put("manualUpdate", new JSONObject(manual));
        if (error != null) report.put("error", error);
        String json = report.toString();
        try (FileOutputStream output = openFileOutput("compatibility-result.json", MODE_PRIVATE)) {
            output.write(json.getBytes(StandardCharsets.UTF_8));
            output.getFD().sync();
        }
        Log.i(TAG, "MU_COMPAT " + json);
        main.post(() -> { if (!closed) status.setText("Music Updater compatibility checks\n\n" + json); });
    }
}
