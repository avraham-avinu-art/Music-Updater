package com.musicupdater.app;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.View;
import android.webkit.JavascriptInterface;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import androidx.documentfile.provider.DocumentFile;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Trusted packaged UI. Remote HTML is parsed by native providers and is never displayed here. */
public final class MainActivity extends Activity {
    private static final String ORIGIN = "https://music-updater.local";
    private static final int PICK_FOLDER = 100, NOTIFICATION_PERMISSION = 101, STORAGE_SETTINGS = 102, STORAGE_PERMISSION = 103, PICK_REFERENCE = 104;
    private static final java.util.concurrent.atomic.AtomicLong SNAPSHOT_SEQUENCE = new java.util.concurrent.atomic.AtomicLong();
    private static final Set<String> ASSETS = new java.util.HashSet<>(java.util.Arrays.asList("index.html", "style.css", "calendar.css", "texts.js", "app.js", "brand-logo.png", "brand-wordmark.webp",
            "fonts/VarelaRound-Regular.ttf", "fonts/Yellowtail-Regular.ttf", "fonts/GveretLevin-Regular.ttf"));
    private static String brandHash(String name) {
        if ("brand-logo.png".equals(name)) return "f19b47bc5f453dce0368b4a05ea9f0f7849e9d7bbfaa01f11623dedf2e4ab97f";
        if ("brand-wordmark.webp".equals(name)) return "e1f567c367b8dee5418d7adaff0984d9db3e98be0917b1454c002a86e4cce82a";
        return "";
    }
    // Reject corrupted or substituted local artwork; the WebView keeps its text fallback.
    private java.io.InputStream openPackagedAsset(String name) throws Exception {
        String expected = brandHash(name);
        if (expected.isEmpty()) return getAssets().open(name);
        try (java.io.InputStream input = getAssets().open(name);
             java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream()) {
            byte[] chunk = new byte[4096]; int n;
            while ((n = input.read(chunk)) != -1) {
                if (bytes.size() + n > 65536) throw new java.io.IOException("Invalid brand asset size");
                bytes.write(chunk, 0, n);
            }
            byte[] data = bytes.toByteArray();
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(data);
            StringBuilder hex = new StringBuilder(64);
            for (byte value : digest) hex.append(String.format(java.util.Locale.ROOT, "%02x", value & 255));
            if (!expected.equals(hex.toString())) throw new java.io.IOException("Invalid brand asset");
            return new ByteArrayInputStream(data);
        }
    }
    /** Threads expire after short bursts instead of surviving a whole idle session. */
    static java.util.concurrent.ThreadPoolExecutor shortExecutor(String name) {
        java.util.concurrent.ThreadPoolExecutor pool = new java.util.concurrent.ThreadPoolExecutor(
                1, 1, 2, java.util.concurrent.TimeUnit.SECONDS,
                new java.util.concurrent.LinkedBlockingQueue<>(),
                task -> new Thread(task, name));
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }
    private final ExecutorService commands = shortExecutor("music-ui-command");
    private final ExecutorService urgent = shortExecutor("music-ui-cancel");
    private NativeUi nativeUi;
    private WebView web; private volatile boolean destroyed, uiVisible;
    private FrameLayout content;
    private LocalFolderPicker localPicker;
    private InlinePlayer inlinePlayer;
    private boolean duplicateRetryDialogOpen;
    private int pendingBrowse;
    @Override protected void onCreate(Bundle state) {
        if (!BuildConfig.NATIVE_UI) App.prepareData(this);
        AppSettings appearance = AppSettings.load(this);
        setTheme(themeResource(appearance.theme));
        super.onCreate(state);
        if (state != null) pendingBrowse = state.getInt("pendingBrowse", 0);
        content = new FrameLayout(this);
        if (BuildConfig.NATIVE_UI) {
            applyNativeTheme(appearance.theme);
            nativeUi = new NativeUi(this, appearance, state);
            content.addView(nativeUi.root(), new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
            setContentView(content);
            applySafeInsets();
            return;
        }
        web = new WebView(this); applyNativeTheme(appearance.theme);
        WebSettings s = web.getSettings(); s.setJavaScriptEnabled(true); s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false); s.setAllowContentAccess(false); s.setAllowFileAccessFromFileURLs(false);
        s.setAllowUniversalAccessFromFileURLs(false); s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        s.setSupportMultipleWindows(false); s.setJavaScriptCanOpenWindowsAutomatically(false);
        s.setTextZoom(Math.round(getResources().getConfiguration().fontScale * 100));
        s.setBuiltInZoomControls(false); s.setSafeBrowsingEnabled(true);
        web.setVerticalScrollBarEnabled(false); web.addJavascriptInterface(new Bridge(), "Native");
        web.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_BOUND, true);
        web.setWebViewClient(new WebViewClient() {
            @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl(); String path = uri.getPath();
                if ("https".equals(uri.getScheme()) && "music-updater.local".equals(uri.getHost()) && path != null && request.getMethod().equals("GET")) {
                    String name = path.startsWith("/") ? path.substring(1) : path;
                    if (ASSETS.contains(name)) {
                        try {
                            String mime = name.endsWith(".png") ? "image/png" : name.endsWith(".webp") ? "image/webp" : name.endsWith(".ttf") ? "font/ttf" : name.endsWith(".css") ? "text/css" : name.endsWith(".js") ? "application/javascript" : "text/html";
                            WebResourceResponse response = new WebResourceResponse(mime, name.endsWith(".png") || name.endsWith(".webp") || name.endsWith(".ttf") ? null : "UTF-8", openPackagedAsset(name));
                            response.setResponseHeaders(Collections.singletonMap("Cache-Control", "no-store")); return response;
                        } catch (Exception ignored) { }
                    }
                }
                return new WebResourceResponse("text/plain", "UTF-8", 403, "Blocked", Collections.emptyMap(), new ByteArrayInputStream(new byte[0]));
            }
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                return !("https".equals(uri.getScheme()) && "music-updater.local".equals(uri.getHost()) && "/index.html".equals(uri.getPath()));
            }
            @Override public void onPageFinished(WebView view, String url) { publish(); }
            @Override public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                if (content != null) content.removeView(view);
                view.destroy();
                if (web == view) {
                    web = null;
                    if (!destroyed && !isFinishing()) recreate();
                }
                return true;
            }
        });
        // WebView padding does not reliably inset its HTML viewport. Let a native
        // parent own the safe area, so fixed web navigation and the wordmark stay
        // clear of Android 15's edge-to-edge system bars and display cutouts.
        content.addView(web, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        setContentView(content); applySafeInsets(); web.loadUrl(ORIGIN + "/index.html");
    }
    private void applySafeInsets() {
        content.setOnApplyWindowInsetsListener((view, insets) -> {
            int left = insets.getSystemWindowInsetLeft(), top = insets.getSystemWindowInsetTop();
            int right = insets.getSystemWindowInsetRight(), bottom = insets.getSystemWindowInsetBottom();
            if (Build.VERSION.SDK_INT >= 28 && insets.getDisplayCutout() != null) {
                android.view.DisplayCutout cutout = insets.getDisplayCutout();
                left = Math.max(left, cutout.getSafeInsetLeft()); top = Math.max(top, cutout.getSafeInsetTop());
                right = Math.max(right, cutout.getSafeInsetRight()); bottom = Math.max(bottom, cutout.getSafeInsetBottom());
            }
            view.setPadding(left, top, right, bottom);
            android.view.WindowInsets consumed = insets.consumeSystemWindowInsets();
            return Build.VERSION.SDK_INT >= 28 ? consumed.consumeDisplayCutout() : consumed;
        });
        content.requestApplyInsets();
    }
    private static int themeResource(String theme) {
        return "light".equals(theme) ? R.style.AppThemeLight : "dim".equals(theme) ? R.style.AppThemeDim : R.style.AppTheme;
    }
    private void applyNativeTheme(String theme) {
        boolean light = "light".equals(theme);
        setTheme(themeResource(theme));
        int background = Color.parseColor(light ? "#F5F6FA" : "dim".equals(theme) ? "#242D3D" : "#0B1017");
        getWindow().setStatusBarColor(background); getWindow().setNavigationBarColor(background);
        getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(background));
        if (content != null) content.setBackgroundColor(background);
        if (web != null) web.setBackgroundColor(background);
        if (nativeUi != null) nativeUi.refresh();
        int lightBars = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        View decor = getWindow().getDecorView();
        int flags = decor.getSystemUiVisibility();
        decor.setSystemUiVisibility(light ? flags | lightBars : flags & ~lightBars);
    }
    private final android.os.Handler refreshHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private final java.util.concurrent.atomic.AtomicBoolean refreshQueued = new java.util.concurrent.atomic.AtomicBoolean();
    private final Runnable refreshChangedState = () -> {
        refreshQueued.set(false);
        if (uiVisible && !destroyed) {
            if (nativeUi != null) nativeUi.refresh();
            else if (web != null) web.evaluateJavascript("window.onStoreRevision && window.onStoreRevision()", null);
        }
    };
    private final Runnable storeObserver = () -> {
        if (refreshQueued.compareAndSet(false, true)) refreshHandler.postDelayed(refreshChangedState, 500);
    };
    @Override protected void onResume() {
        super.onResume(); uiVisible = true; Store.observeUi(storeObserver);
        if (nativeUi != null) nativeUi.resume();
        if (web != null) { web.resumeTimers(); web.onResume(); publish(); }
    }
    @Override public void onConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
        if (localPicker != null) localPicker.close();
        if (web != null) {
            web.getSettings().setTextZoom(Math.round(configuration.fontScale * 100));
            web.requestLayout();
        }
        if (content != null) content.requestApplyInsets();
        if (nativeUi != null) nativeUi.configurationChanged();
    }
    @Override protected void onPause() {
        if (nativeUi != null) { uiVisible=false; nativeUi.pause(); }
        if (web != null) web.onPause();
        super.onPause();
    }
    @Override protected void onStop() {
        uiVisible = false;
        Store.forgetUi(storeObserver);
        refreshHandler.removeCallbacks(refreshChangedState);
        refreshQueued.set(false);
        if (web != null) web.pauseTimers();
        boolean changing=isChangingConfigurations();
        commands.execute(() -> {
            String retention=AppSettings.load(this).searchRetention;
            if(!changing&&!"keep".equals(retention))requestClearSearch();
            Store.trimIdleMemory();
        });
        super.onStop();
    }
    @Override protected void onSaveInstanceState(Bundle state) {
        state.putInt("pendingBrowse", pendingBrowse);
        if (nativeUi != null) nativeUi.saveState(state);
        super.onSaveInstanceState(state);
    }
    @Override protected void onDestroy() {
        destroyed = true; commands.shutdown(); urgent.shutdown();
        if (nativeUi != null) { nativeUi.destroy(); nativeUi = null; }
        if (inlinePlayer != null) inlinePlayer.close();
        if (localPicker != null) localPicker.close();
        if (web != null) {
            web.removeJavascriptInterface("Native");
            if (content != null) content.removeView(web);
            web.destroy(); web = null;
        }
        content = null;
        super.onDestroy();
    }
    @Override public void onBackPressed() {
        if (nativeUi != null) { if (!nativeUi.back()) super.onBackPressed(); return; }
        if (web == null) { super.onBackPressed(); return; }
        web.evaluateJavascript("Boolean(window.onNativeBack && window.onNativeBack())", result -> { if (!"true".equals(result)) MainActivity.super.onBackPressed(); });
    }
    private final class Bridge {
        @JavascriptInterface public long uiRevision() { return Store.uiRevision(); }
        @JavascriptInterface public String snapshot() { return buildSnapshot().toString(); }
        @JavascriptInterface public String calendarDate(String iso) { return NativeCalendar.calendarDate(iso).toString(); }
        @JavascriptInterface public String resolveHebrewDate(int year, int month, int day) {
            return NativeCalendar.resolveHebrewDate(year, month, day).toString();
        }
        @JavascriptInterface public String snapshotWithQueries(String catalogQuery, String libraryQuery, String catalogFilter) {
            return buildSnapshot(searchQuery(catalogQuery), searchQuery(libraryQuery), catalogFilter).toString();
        }
        @JavascriptInterface public String snapshotWithAllQueries(String catalogQuery, String libraryQuery, String catalogFilter, String logQuery) {
            return buildSnapshot(searchQuery(catalogQuery), searchQuery(libraryQuery), catalogFilter, searchQuery(logQuery)).toString();
        }
        @JavascriptInterface public String snapshotForScreen(String screen, String journal, String libraryQuery, String logQuery) {
            return buildSnapshot("", searchQuery(libraryQuery), "new", searchQuery(logQuery), screen, journal).toString();
        }
        @JavascriptInterface public String snapshotForScreenPage(String screen,String journal,String libraryQuery,String logQuery,int searchLimit) {
            return buildSnapshot("",searchQuery(libraryQuery),"new",searchQuery(logQuery),screen,journal,searchLimit).toString();
        }
        @JavascriptInterface public String snapshotForScreenSortedPage(String screen,String journal,String libraryQuery,String logQuery,int searchLimit,String sort) {
            return buildSnapshot("",searchQuery(libraryQuery),"new",searchQuery(logQuery),screen,journal,searchLimit,sort).toString();
        }
        @JavascriptInterface public void command(String action, String payload) {
            if (destroyed || action == null || payload == null) return;
            int limit = ("downloadSelected".equals(action) || "downloadSearchSelected".equals(action)) ? DownloadSelection.MAX_PAYLOAD_CHARS
                    : "saveSettings".equals(action) ? 110000 : 32000;
            if (payload.length() > limit) {
                message(AppText.main_activity_message, true); return;
            }
            commands.execute(() -> {
                try { execute(action, new JSONObject(payload)); }
                catch (Exception e) { message(SyncWorker.friendly(e), true); }
            });
        }
    }
    private static String searchQuery(String value) {
        if (value == null) return "";
        String query = value.trim();
        return query.length() > 256 ? query.substring(0, 256) : query;
    }
    private JSONObject buildSnapshot() {
        return buildSnapshot("", "", "new");
    }
    private JSONObject buildSnapshot(String catalogQuery, String libraryQuery, String catalogFilter) {
        return buildSnapshot(catalogQuery, libraryQuery, catalogFilter, "");
    }
    private JSONObject buildSnapshot(String catalogQuery, String libraryQuery, String catalogFilter, String logQuery) {
        return buildSnapshot(catalogQuery, libraryQuery, catalogFilter, logQuery, "all", "");
    }
    private JSONObject buildSnapshot(String catalogQuery, String libraryQuery, String catalogFilter, String logQuery, String screen, String journal) {
        return buildSnapshot(catalogQuery,libraryQuery,catalogFilter,logQuery,screen,journal,1500);
    }
    private JSONObject buildSnapshot(String catalogQuery,String libraryQuery,String catalogFilter,String logQuery,String screen,String journal,int searchLimit) {
        return buildSnapshot(catalogQuery,libraryQuery,catalogFilter,logQuery,screen,journal,searchLimit,"relevance");
    }
    private JSONObject buildSnapshot(String catalogQuery,String libraryQuery,String catalogFilter,String logQuery,String screen,String journal,int searchLimit,String sort) {
        long sequence = SNAPSHOT_SEQUENCE.incrementAndGet();
        JSONObject out = new JSONObject();
        try {
            out.put("snapshotSequence", sequence);
            AppSettings settings = AppSettings.load(this); Store store = Store.get(this);
            JSONObject sync = new JSONObject(store.readState("sync", "{}"));
            if (UpdatePause.isPaused()) sync.put("phase", "paused").put("message", AppText.sync_paused).put("paused", true);
            sync.put("lastSync", Long.parseLong(store.readState("lastSync", "0")))
                    .put("lastAttempt", Long.parseLong(store.readState("lastAttempt", "0")));
            out.put("schedulerError", Scheduler.error(this)).put("referenceIndex",store.referenceStatus())
                    .put("operationBusy", App.running || ManualUpdateService.isRequested())
                    .put("searchActive", ManualUpdateService.isSearchRequested());
            boolean all="all".equals(screen);
            if(!all) {
                store.releaseInactiveUiPages(screen,journal);
                out.put("screenScope",screen);
            }
            if(all || "home".equals(screen)){
                Store.SongPage page=store.songPage(false,settings,catalogQuery,catalogFilter);
                out.put("songs",page.rows).put("catalogInfo",page.info);
            }
            if(all || "library".equals(screen)){
                Store.SongPage page=store.songPage(true,settings,libraryQuery);
                out.put("history",page.rows).put("historyInfo",page.info);
            }
            if(all || "search".equals(screen)){
                Store.SongPage page=store.searchPage(settings,searchLimit,sort);
                out.put("searchSongs",page.rows).put("searchInfo",page.info).put("searchSources",store.searchSourceStates())
                        .put("searchSizes",SearchSizeResolver.info(store.searchQuery()));
            }
            if(all || ("journal".equals(screen)&&"duplicates".equals(journal))){
                DuplicateLog.Page page=store.duplicateLogPage(settings,logQuery);
                out.put("duplicateLog",page.rows).put("duplicateLogInfo",page.info);
            }
            if(all || ("journal".equals(screen)&&"failures".equals(journal))){
                FailureLog.Page page=store.failureLogPage(settings,logQuery);
                out.put("failureLog",page.rows).put("failureLogInfo",page.info);
            }
            if(all || ("journal".equals(screen)&&"filtered".equals(journal))){
                FilteredLog.Page page=store.filteredLogPage(settings,logQuery);
                out.put("filteredLog",page.rows).put("filteredLogInfo",page.info);
            }
            out.put("settings", settings.toJson()).put("sync", sync)
                    .put("calendarDefaults", NativeCalendar.defaults(System.currentTimeMillis(), java.time.ZoneId.systemDefault()))
                    .put("folderExamples", Storage.folderExamples(System.currentTimeMillis(), java.time.ZoneId.systemDefault()))
                    .put("platform", new JSONObject().put("gesher", RuntimePlatform.isGesher())
                            .put("desktopPlayerAvailable", RuntimePlatform.isDesktopRuntime()))
                    .put("storageAccess", new JSONObject().put("granted", SharedMusicDirectory.hasAccess(this))
                            .put("supported", true).put("permissionKind", Build.VERSION.SDK_INT >= 30 ? "allFiles" : "legacy")
                            .put("pcVolumesAvailable", !SharedMusicDirectory.pcRoots(this).isEmpty())
                            .put("sharedFoldersAvailable", !SharedMusicDirectory.sharedRoots(this).isEmpty()))
                    .put("stats", new JSONObject().put("todayBytes", store.downloadTodayBytes()).put("dailyLimitBytes", settings.limitBytes())
                            .put("generalTodayBytes", store.todayBytes()).put("generalMonthBytes", store.generalMonthBytes(settings))
                            .put("networkUsage", store.networkUsage(settings))
                            .put("monthBytes", store.downloadMonthBytes(settings)).put("monthlyLimitBytes", settings.monthlyLimitBytes())
                            .put("downloadedCount", store.visibleLibrarySavedCount()).put("downloadedThisMonth", store.downloadedThisMonth(System.currentTimeMillis(), java.time.ZoneId.systemDefault())).put("duplicateCount", store.count("duplicate")))
                    .put("searchCompletionEvents", store.searchCompletionEvents())
                    .put("duplicateReview", DuplicateReview.snapshot())
                    .put("selectionCompletedIds", selectionCompletedIds(store, "selectedDownloads"))
                    .put("searchCompletedIds", selectionCompletedIds(store, "searchSelectedDownloads"))
                    .put("selectionLimit", DownloadSelection.MAX_IDS)
                    .put("version", BuildConfig.VERSION_NAME);
            // Search already has its own source results. Avoid unrelated catalog counts on every search update.
            if (!"search".equals(screen)) out.put("sources", store.sourceStates(settings));
        } catch (Exception ignored) { }
        return out;
    }
    private org.json.JSONArray selectionCompletedIds(Store store, String key) {
        try {
            String saved = store.readState(key, "[]");
            if (saved.length() > DownloadSelection.MAX_PAYLOAD_CHARS) return new org.json.JSONArray();
            org.json.JSONArray ids = new org.json.JSONArray(saved);
            if (ids.length() == 0) return ids;
            return new org.json.JSONArray(store.completedSelectionIds(DownloadSelection.parse(new JSONObject().put("ids", ids))));
        } catch (Exception invalidSelection) { return new org.json.JSONArray(); }
    }
    private void publish() {
        if (destroyed || !uiVisible) return;
        runOnUiThread(() -> {
            if (destroyed || !uiVisible) return;
            if (nativeUi != null) nativeUi.refresh();
            else if (web != null) web.evaluateJavascript("window.requestNativeState && window.requestNativeState()", null);
        });
    }
    private void message(String message, boolean error) {
        runOnUiThread(() -> {
            if (destroyed) return;
            if (nativeUi != null) nativeUi.message(message,error);
            else if (web != null) web.evaluateJavascript("window.onNativeMessage && window.onNativeMessage(" + JSONObject.quote(message) + "," + error + ")", null);
        });
    }
    private final java.util.concurrent.atomic.AtomicLong nativeSearchGeneration=new java.util.concurrent.atomic.AtomicLong();
    private final Object nativeSearchAdmission=new Object();
    void nativeCommand(String action,JSONObject payload) {
        if (destroyed) return;
        final boolean search="searchSongs".equals(action);
        final boolean stop="stopSearch".equals(action);
        final long generation=search||stop||"clearSearch".equals(action)
                ?nativeSearchGeneration.incrementAndGet():nativeSearchGeneration.get();
        // A stop request never waits behind a database page read or the normal command queue.
        ExecutorService target=("stop".equals(action)||"stopSearch".equals(action)) ? urgent : commands;
        target.execute(() -> {
            try {
                if(search&&generation!=nativeSearchGeneration.get())return;
                if (!"stop".equals(action)&&!"stopSearch".equals(action))App.prepareData(getApplicationContext());
                if ("saveSettings".equals(action)) {
                    // Legacy apply() treats an omitted lookupSearchSizes as false.
                    // Native individual setting edits must not silently reset it.
                    if (!payload.has("lookupSearchSizes"))
                        payload.put("lookupSearchSizes",AppSettings.load(this).lookupSearchSizes);
                }
                if(search){
                    payload.put("_nativeSearchGeneration",generation);
                    execute(action,payload);
                }else if(stop){
                    synchronized(nativeSearchAdmission){
                        if(generation==nativeSearchGeneration.get())execute(action,payload);
                    }
                }else execute(action,payload);
            } catch(Exception e) { message(SyncWorker.friendly(e),true); }
            finally { publish(); }
        });
    }
    android.graphics.drawable.Drawable nativeBrand() {
        try(java.io.InputStream input=openPackagedAsset("brand-wordmark.webp")){
            return android.graphics.drawable.Drawable.createFromStream(input,"brand-wordmark.webp");
        }catch(Exception e){return null;}
    }
    private void execute(String action, JSONObject payload) throws Exception {
        Store store = Store.get(this);
        switch (action) {
            case "toggleAutomatic": {
                boolean enabled = payload.getBoolean("enabled");
                synchronized (App.SETTINGS_LOCK) {
                    AppSettings settings = AppSettings.load(this);
                    settings.autoEnabled = enabled;
                    settings.autoEverEnabled |= enabled;
                    settings.validate();
                    settings.save(this);
                }
                Scheduler.configure(this);
                publish();
                break;
            }
            case "saveSettings": {
                // Destinations are accepted only by the native folder selection flows, never by text fields.
                payload.remove("treeUri"); payload.remove("treeName"); payload.remove("newSince"); payload.remove("continuousUpdates"); payload.remove("dateTo");
                payload.remove("autoEnabled"); payload.remove("autoEverEnabled");
                AppSettings settings;
                boolean updateChanged, interrupted;
                synchronized (App.SETTINGS_LOCK) {
                    AppSettings previous = AppSettings.load(this);
                    settings = AppSettings.load(this); settings.apply(payload);
                    settings.continuousUpdates = true;
                    settings.includeUndated = false;
                    // A deliberate policy change creates a new activation day;
                    // unrelated automatic saves must never move the anchor.
                    boolean datePolicyChanged = !settings.dateMode.equals(previous.dateMode)
                            || ("recent".equals(settings.dateMode) && settings.lookbackDays != previous.lookbackDays)
                            || ("range".equals(settings.dateMode) && !settings.dateFrom.equals(previous.dateFrom));
                    if (datePolicyChanged || settings.newSince <= 0)
                        settings.newSince = CoreRules.startOfDay(java.time.LocalDate.now().toString(), java.time.ZoneId.systemDefault());
                    if ("range".equals(settings.dateMode))
                        settings.dateTo = settings.anchorDate(java.time.LocalDate.now(), java.time.ZoneId.systemDefault()).toString();
                    settings.validate();
                    if (BotRangePolicy.requiresChoice(store, settings)) {
                        AppSettings requested = settings;
                        askBotRange(requested, () -> execute("saveSettings", payload));
                        return;
                    }
                    updateChanged = !settings.sameUpdateConfiguration(previous);
                    interrupted = updateChanged && (App.running || ManualUpdateService.isRequested() || App.SYNC_LOCK.isLocked());
                    // Cancel the previous generation before invalidating its catalog.
                    // A new session takes its settings under the same lock.
                    if (interrupted) Scheduler.stop(this);
                    synchronized (store) {
                        settings.save(this);
                        if (!settings.sameDriveConfiguration(previous)) store.invalidateDriveCatalog();
                        if (updateChanged) {
                            store.state("preparedCatalogAt", "0");
                            store.settingsCatalogChanged();
                        }
                        if (!previous.duplicateMode.equals(settings.duplicateMode) && "content".equals(settings.duplicateMode))
                            store.reconsiderMetadataDuplicates();
                        // A previous refresh summary belongs to its previous range/source settings.
                        if (updateChanged && !interrupted) store.state("sync", new JSONObject()
                                .put("phase", "idle").put("message", "").put("running", false).toString());
                    }
                }
                runOnUiThread(() -> applyNativeTheme(settings.theme));
                if (updateChanged) Scheduler.configure(this);
                publish();
                // Automatic persistence is silent. Only an interrupted
                // running update warrants a user-visible operational notice.
                if (interrupted) message(AppText.main_activity_publish, false);
                break;
            }
            case "pickFolder": runOnUiThread(this::pickFolder); break;
            case "pickWindowsFolder": runOnUiThread(this::pickFolder); break;
            case "browseFolders": runOnUiThread(() -> browseFolders(false)); break;
            case "browseSharedFolders": runOnUiThread(() -> browseFolders(true)); break;
            case "requestStorageAccess": runOnUiThread(() -> requestStorageAccess(0)); break;
            case "previewTheme": {
                String theme = payload.optString("theme");
                if (!theme.equals("dark") && !theme.equals("dim") && !theme.equals("light")) throw new UserMessage.Input(AppText.app_settings_illegal_argument_exception_10);
                runOnUiThread(() -> applyNativeTheme(theme)); break;
            }
            case "useAppFolder": runOnUiThread(this::showManagedFolderChoice); break;
            case "refresh": enqueue("refresh", ""); break;
            case "sync": enqueue("sync", ""); break;
            case "download": {
                String id = payload.optString("id");
                String blocked = store.selectedDownloadBlockedReason(id, AppSettings.load(this));
                if (!blocked.isEmpty()) throw new IllegalArgumentException(blocked);
                enqueue("download", id); break;
            }
            case "downloadSelected": enqueueSelected(DownloadSelection.parse(payload)); break;
            case "searchSongs": {
                String query = SongSearch.parseRequest(payload);
                final long generation=payload.optLong("_nativeSearchGeneration",-1);
                CheckedAction start=()->{
                    synchronized(nativeSearchAdmission){
                        if(destroyed || generation>=0 && generation!=nativeSearchGeneration.get())return;
                        enqueue("search",query);
                    }
                };
                if (SongSearch.isDateRequest(query)) {
                    AppSettings requested = AppSettings.load(this);
                    requested.continuousUpdates = false;
                    requested.dateMode = "range"; requested.dateFrom = SongSearch.dateFrom(query); requested.dateTo = SongSearch.dateTo(query);
                    if (BotRangePolicy.requiresChoiceForDateSearch(store, requested)) {
                        askBotRange(requested, start); break;
                    }
                }
                start.run(); break;
            }
            case "downloadSearchSelected": {
                String query = payload.has("requestKey") ? SongSearch.validateRequestKey(payload.optString("requestKey", ""))
                        : SongSearch.parseRequest(payload);
                if (!query.equals(store.searchQuery()))
                    throw new UserMessage.Input(AppText.main_activity_illegal_argument_exception);
                enqueueSelected(DownloadSelection.parse(payload), true, query); break;
            }
            case "resolveDuplicate": {
                if (!DuplicateReview.resolve(payload.optString("token"), payload.optString("decision")))
                    throw new UserMessage.Input(AppText.main_activity_illegal_argument_exception_2);
                publish(); break;
            }
            case "retryDuplicate": {
                long id = eventId(payload); DuplicateLog event = store.duplicateEvent(id);
                if (event == null) throw new UserMessage.Input(AppText.main_activity_publish_2);
                String blocked = event.retryBlockedReason(AppSettings.load(this));
                if (!blocked.isEmpty()) throw new IllegalArgumentException(blocked);
                runOnUiThread(() -> showDuplicateRetryChoice(event)); break;
            }
            case "retryFailure": enqueueJournalRetry(eventId(payload), "failure"); break;
            case "retryFiltered": enqueueJournalRetry(eventId(payload), "filtered"); break;
            case "pickReferenceFolder": runOnUiThread(this::pickReferenceFolder); break;
            case "scanReferenceFolder": {
                if(store.readState("referenceTreeUri","").isEmpty()){runOnUiThread(this::pickReferenceFolder);break;}
                enqueue("referenceIndex","");break;
            }
            case "resetReferenceIndex": runOnUiThread(this::confirmReferenceReset);break;
            case "indexFolder": enqueue("index", ""); break;
            case "resetLibrary": runOnUiThread(this::showLibraryResetChoice); break;
            case "cancelWaiting": Scheduler.cancelWaiting(this); publish(); break;
            case "clearSearch": requestClearSearch(); publish(); break;
            case "stopSearch":
                if (!ManualUpdateService.cancelSearch(this)) SearchSizeResolver.cancelCurrent();
                publish(); break;
            case "stop":
                if (ManualUpdateService.isSearchRequested())ManualUpdateService.cancelSearch(this);
                else {Scheduler.stop(this); message(AppText.main_activity_run_on_ui_thread, false);}
                publish(); break;
            case "openFile": {
                String id = payload.optString("id"), uri = store.uriForSong(id); Song song = store.song(id);
                Storage storage = new Storage(this, store, AppSettings.load(this));
                if (uri.isEmpty() || !storage.exists(uri)) throw new UserMessage.Input(AppText.main_activity_run_on_ui_thread_2);
                Uri local = storage.playbackUri(uri);
                runOnUiThread(() -> playInline(song == null ? AppText.main_activity_run_on_ui_thread_3 : song.title, local, null)); break;
            }
            case "previewSong": {
                String key = SongSearch.validateRequestKey(payload.optString("requestKey"));
                Song song = store.previewSong(payload.optString("id"), key);
                if (song == null || !AppSettings.load(this).sourceEnabled(song.source) || song.url.isEmpty())
                    throw new UserMessage.Input(AppText.main_activity_illegal_argument_exception_3);
                NetClient.validatedUrl(song.url);
                runOnUiThread(() -> playInline(song.title, null, song.url)); break;
            }
            case "openBatterySettings": runOnUiThread(() -> {
                try { startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)); }
                catch (ActivityNotFoundException e) { startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName()))); }
            }); break;
            case "clearErrors": store.clearErrors(); publish(); message(AppText.main_activity_run_on_ui_thread_4, false); break;
            default: throw new UserMessage.Input(AppText.main_activity_run_on_ui_thread_5);
        }
    }
    private void requestClearSearch() {
        Store store=Store.get(this);
        boolean searching=ManualUpdateService.isSearchRequested();
        if(searching)ManualUpdateService.cancelSearch(this);
        SearchSizeResolver.cancelCurrent();
        if(!searching&&(App.running||ManualUpdateService.isRequested()||App.SYNC_LOCK.isLocked()))
            store.state("clearSearchAfterWork","1");
        else store.clearSearch();
    }

    private void showLibraryResetChoice() {
        if (destroyed || isFinishing()) return;
        if (App.running || ManualUpdateService.isRequested()) {
            message(AppText.main_activity_message_2, true); return;
        }
        new AlertDialog.Builder(this).setTitle(AppText.main_activity_message_3)
                .setMessage(AppText.main_activity_message_4)
                .setNegativeButton(AppText.cancel, null)
                .setPositiveButton(AppText.library_reset, (dialog, which) -> commands.execute(() -> {
                    if (!App.SYNC_LOCK.tryLock()) {
                        message(AppText.main_activity_message_2, true); return;
                    }
                    try {
                        if (App.running || ManualUpdateService.isRequested()) {
                            message(AppText.main_activity_message_2, true); return;
                        }
                        Store.get(this).clearLibraryListing(); publish(); message(AppText.main_activity_message_5, false);
                    } catch (Exception error) { message(SyncWorker.friendly(error), true); }
                    finally { App.SYNC_LOCK.unlock(); }
                })).show();
    }
    private void playInline(String title, Uri local, String url) {
        if (destroyed) return;
        if (inlinePlayer != null) inlinePlayer.close();
        inlinePlayer = new InlinePlayer(this); inlinePlayer.show(title, local, url);
    }
    private interface CheckedAction { void run() throws Exception; }
    private void askBotRange(AppSettings requested, CheckedAction next) {
        runOnUiThread(() -> {
            if (destroyed) return;
            new android.app.AlertDialog.Builder(this)
                    .setTitle(AppText.main_activity_run_on_ui_thread_6)
                    .setMessage(AppText.main_activity_run_on_ui_thread_7)
                    .setPositiveButton(AppText.main_activity_run_on_ui_thread_8, (dialog, which) -> saveBotChoice(requested, BotRangePolicy.INCLUDE, next))
                    .setNegativeButton(AppText.main_activity_run_on_ui_thread_9, (dialog, which) -> saveBotChoice(requested, BotRangePolicy.EXCLUDE, next))
                    .setNeutralButton(AppText.cancel, (dialog, which) -> message(AppText.main_activity_run_on_ui_thread_10, true))
                    .setOnCancelListener(dialog -> message(AppText.main_activity_run_on_ui_thread_10, true)).show();
        });
    }
    private void saveBotChoice(AppSettings requested, String choice, CheckedAction next) {
        commands.execute(() -> {
            try { Store.get(this).state(BotRangePolicy.key(requested), choice); next.run(); }
            catch (Exception error) { message(SyncWorker.friendly(error), true); }
        });
    }
    private void enqueue(String mode, String id) throws Exception {
        AppSettings settings = AppSettings.load(this);
        if (!mode.equals("referenceIndex") && !mode.equals("refresh") && !mode.equals("search") && settings.treeUri.isEmpty()) { runOnUiThread(this::pickFolder); return; }
        if (App.running || ManualUpdateService.isRequested()) { message(AppText.main_activity_enqueue, false); return; }
        if (("sync".equals(mode) || "refresh".equals(mode)) && BotRangePolicy.requiresChoice(Store.get(this), settings)) {
            askBotRange(settings, () -> enqueue(mode, id)); return;
        }
        if (!mode.equals("index") && !mode.equals("referenceIndex") && !settings.sourceNigun && !settings.sourceNews && !settings.sourceBot && !settings.sourceShmil && !settings.driveEnabled) throw new UserMessage.Input(AppText.main_activity_ask_bot_range);
        requestUpdateNotifications();
        Scheduler.enqueue(this, mode, id); publish();
    }
    private void enqueueSelected(java.util.List<String> ids) throws Exception {
        enqueueSelected(ids, false, "");
    }
    private void enqueueSelected(java.util.List<String> ids, boolean fromSearch, String requestKey) throws Exception {
        AppSettings settings = AppSettings.load(this); Store store = Store.get(this);
        if (settings.treeUri.isEmpty()) { runOnUiThread(this::pickFolder); return; }
        if (App.running || ManualUpdateService.isRequested()) {
            message(AppText.main_activity_enqueue, false); return;
        }
        if ((fromSearch ? store.searchReviewCandidates(settings, ids) : store.selectedCandidates(settings, ids)).isEmpty())
            throw new IllegalArgumentException(fromSearch
                    ? AppText.main_activity_illegal_argument_exception_4
                    : AppText.main_activity_illegal_argument_exception_5);
        requestUpdateNotifications();
        if (fromSearch) Scheduler.enqueueSearchSelected(this, ids, requestKey);
        else Scheduler.enqueueSelected(this, ids);
        store.state(fromSearch ? "searchSelectedDownloads" : "selectedDownloads", new org.json.JSONArray(ids).toString());
        publish();
    }
    private static long eventId(JSONObject payload) {
        Object value = payload.opt("eventId");
        if (!(value instanceof Number)) throw new UserMessage.Input(AppText.main_activity_event_id);
        long id = ((Number)value).longValue();
        if (id <= 0 || ((Number)value).doubleValue() != (double)id)
            throw new UserMessage.Input(AppText.main_activity_event_id);
        return id;
    }
    private void showDuplicateRetryChoice(DuplicateLog event) {
        if (destroyed || isFinishing() || duplicateRetryDialogOpen) return;
        if (App.running || ManualUpdateService.isRequested()) {
            message(AppText.main_activity_message_6, true); return;
        }
        duplicateRetryDialogOpen = true;
        boolean historical = event.existingUri.startsWith("history:");
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle(AppText.main_activity_message_7)
                .setMessage(event.song.title + (historical
                        ? AppText.main_activity_message_8
                        : AppText.main_activity_message_9) + event.existingName
                        + AppText.main_activity_message_10)
                .setNegativeButton(AppText.cancel, null)
                .setPositiveButton(AppText.main_activity_message_11, (view, which) -> commands.execute(() -> {
                    try { enqueueJournalRetry(event.id, "duplicate"); }
                    catch (Exception error) { message(SyncWorker.friendly(error), true); }
                })).create();
        dialog.setOnDismissListener(ignored -> duplicateRetryDialogOpen = false);
        dialog.show();
    }
    private void enqueueJournalRetry(long id, String type) throws Exception {
        Store store = Store.get(this); AppSettings settings = AppSettings.load(this);
        String blocked;
        if ("duplicate".equals(type)) {
            DuplicateLog event = store.duplicateEvent(id);
            if (event == null) throw new UserMessage.Input(AppText.main_activity_publish_2);
            blocked = event.retryBlockedReason(settings);
        } else if ("failure".equals(type)) {
            FailureLog event = store.failureEvent(id);
            if (event == null) throw new UserMessage.Input(AppText.main_activity_publish_2);
            blocked = event.retryBlockedReason(settings);
        } else {
            FilteredLog event = store.filteredEvent(id);
            if (event == null) throw new UserMessage.Input(AppText.main_activity_publish_2);
            blocked = event.retryBlockedReason(settings);
        }
        if (!blocked.isEmpty()) throw new IllegalArgumentException(blocked);
        if (settings.treeUri.isEmpty()) { runOnUiThread(this::pickFolder); return; }
        if (App.running || ManualUpdateService.isRequested()) {
            message(AppText.main_activity_enqueue, false); return;
        }
        requestUpdateNotifications();
        if ("duplicate".equals(type)) Scheduler.enqueueDuplicateRetry(this, id);
        else if ("failure".equals(type)) Scheduler.enqueueFailureRetry(this, id);
        else Scheduler.enqueueFilteredRetry(this, id);
        publish();
    }
    private void requestUpdateNotifications() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                && !getPreferences(MODE_PRIVATE).getBoolean("askedNotifications", false)) {
            getPreferences(MODE_PRIVATE).edit().putBoolean("askedNotifications", true).apply();
            runOnUiThread(() -> requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, NOTIFICATION_PERMISSION));
        }
    }
    private void pickReferenceFolder() {
        if(destroyed||isFinishing()||App.running||ManualUpdateService.isRequested())return;
        String previous=Store.get(this).readState("referenceTreeUri","");
        if(RuntimePlatform.isGesher()&&SharedMusicDirectory.hasAccess(this)){browseReferenceFolder();return;}
        if(!FolderPicker.launchReference(intent->startActivityForResult(intent,PICK_REFERENCE),previous.isEmpty()?null:Uri.parse(previous)))
            browseReferenceFolder();
    }
    private void browseReferenceFolder(){
        if(!SharedMusicDirectory.hasAccess(this)){requestStorageAccess(3);return;}
        if(localPicker!=null)localPicker.close();
        localPicker=LocalFolderPicker.show(this,false,directory->commands.execute(()->{
            try{saveReferenceFolder(Uri.fromFile(directory),directory.getName());}
            catch(Exception error){message(SyncWorker.friendly(error),true);}
        }));
    }
    private void saveReferenceFolder(Uri uri,String name)throws Exception {
        if(!App.SYNC_LOCK.tryLock())throw new UserMessage.State(AppText.main_activity_message_2);
        try{
            if(App.running||ManualUpdateService.isRequested())throw new UserMessage.State(AppText.main_activity_message_2);
            Store store=Store.get(this);store.state("referenceTreeUri",uri.toString());store.state("referenceTreeName",name);
            publish();
        }finally{App.SYNC_LOCK.unlock();}
    }
    private void confirmReferenceReset(){
        if(App.running||ManualUpdateService.isRequested()){message(AppText.main_activity_message_2,true);return;}
        new AlertDialog.Builder(this).setTitle(AppText.reference_reset).setMessage(AppText.reference_reset_confirm)
                .setNegativeButton(AppText.cancel,null).setPositiveButton(AppText.reference_reset,(dialog,which)->commands.execute(()->{
                    if(!App.SYNC_LOCK.tryLock()){message(AppText.main_activity_message_2,true);return;}
                    try{
                        if(App.running||ManualUpdateService.isRequested())return;
                        Store.get(this).clearReferenceIndex();publish();message(AppText.reference_reset_done,false);
                    }finally{App.SYNC_LOCK.unlock();}
                })).show();
    }
    private void pickFolder() {
        if (destroyed || isFinishing()) return;
        String previous = AppSettings.load(this).treeUri;
        Uri initial = previous.isEmpty() ? null : Uri.parse(previous);
        if (!FolderPicker.launch(intent -> startActivityForResult(intent, PICK_FOLDER), initial)) showPickerAlternatives();
    }
    private void showPickerAlternatives() {
        if (destroyed || isFinishing()) return;
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle(AppText.main_activity_show_picker_alternatives)
                .setItems(new String[]{AppText.storage_span, RuntimePlatform.isGesher() ? AppText.main_activity_show_picker_alternatives_2 : AppText.settings_storage_shared, AppText.storage_span_2, RuntimePlatform.isGesher() ? AppText.main_activity_show_picker_alternatives_3 : AppText.main_activity_show_picker_alternatives_4}, (view, which) -> {
                    if (which == 0) browseFolders(false);
                    else if (which == 1) browseFolders(true);
                    else if (which == 2) showManagedFolderChoice();
                    else pickFolder();
                }).setNegativeButton(AppText.cancel, null).show();
        if (dialog.getListView() != null) {
            dialog.getListView().setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
            dialog.getListView().setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG_RTL);
            dialog.getListView().setTextAlignment(View.TEXT_ALIGNMENT_VIEW_START);
        }
    }
    private void showManagedFolderChoice() {
        if (destroyed || isFinishing()) return;
        String explanation = AppText.main_activity_explanation;
        new AlertDialog.Builder(this)
                .setTitle(AppText.main_activity_show_managed_folder_choice)
                .setMessage(explanation + AppText.main_activity_show_managed_folder_choice_2)
                .setPositiveButton(AppText.main_activity_show_managed_folder_choice, (view, which) -> selectManagedFolder())
                .setNegativeButton(AppText.cancel, null).show();
    }
    private void browseFolders(boolean sharedOnly) {
        if (destroyed || isFinishing()) return;
        if (!SharedMusicDirectory.hasAccess(this)) {
            String permission = Build.VERSION.SDK_INT >= 30 ? AppText.storage_access : AppText.main_activity_browse_folders;
            new AlertDialog.Builder(this).setTitle(AppText.main_activity_browse_folders_2)
                    .setMessage(AppText.format(AppText.folder_picker_permission_prompt, permission))
                    .setPositiveButton(AppText.main_activity_browse_folders_5, (dialog, which) -> requestStorageAccess(sharedOnly ? 2 : 1))
                    .setNegativeButton(AppText.cancel, null).show();
            return;
        }
        if (sharedOnly && SharedMusicDirectory.sharedRoots(this).isEmpty()) {
            boolean gesher = RuntimePlatform.isGesher();
            new AlertDialog.Builder(this).setTitle(gesher ? AppText.main_activity_show_picker_alternatives_2 : AppText.settings_storage_shared)
                    .setMessage(gesher
                            ? AppText.main_activity_browse_folders_6
                            : AppText.main_activity_browse_folders_7)
                    .setPositiveButton(gesher ? AppText.main_activity_browse_folders_8 : AppText.main_activity_browse_folders_9, (dialog, which) -> { if (gesher) pickFolder(); else browseFolders(false); })
                    .setNegativeButton(AppText.close, null).show();
            return;
        }
        if (localPicker != null) localPicker.close();
        localPicker = LocalFolderPicker.show(this, sharedOnly, directory -> {
            if (destroyed) return;
            commands.execute(() -> {
                try { saveDestination(Uri.fromFile(directory), directory.getName()); }
                catch (Exception error) { message(SyncWorker.friendly(error), true); }
            });
        });
    }
    private void requestStorageAccess(int browseAfterGrant) {
        if (destroyed || isFinishing()) return;
        pendingBrowse = browseAfterGrant;
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                startActivityForResult(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:" + getPackageName())), STORAGE_SETTINGS);
                return;
            } catch (RuntimeException unavailable) {
                try { startActivityForResult(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION), STORAGE_SETTINGS); return; }
                catch (RuntimeException missingSettings) {
                    pendingBrowse = 0;
                    message(AppText.main_activity_message_12, true);
                    return;
                }
            }
        }
        if (SharedMusicDirectory.hasAccess(this)) {
            if (browseAfterGrant != 0) { pendingBrowse = 0; if(browseAfterGrant==3)browseReferenceFolder();else browseFolders(browseAfterGrant == 2); }
            else {
                try { startActivityForResult(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName())), STORAGE_SETTINGS); }
                catch (RuntimeException unavailable) { message(AppText.main_activity_message_13, false); }
            }
        } else {
            requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE}, STORAGE_PERMISSION);
        }
    }
    private void storagePermissionReturned() {
        int resume = pendingBrowse; pendingBrowse = 0; publish();
        if (SharedMusicDirectory.hasAccess(this)) {
            if(resume==3)browseReferenceFolder();else if (resume != 0) browseFolders(resume == 2);
            else message(AppText.main_activity_message_14, false);
        } else if (resume != 0) message(AppText.main_activity_message_15, true);
    }
    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == STORAGE_PERMISSION && !destroyed) storagePermissionReturned();
    }
    private void selectManagedFolder() {
        if (destroyed) return;
        commands.execute(() -> {
            try {
                java.io.File directory = ManagedMusicDirectory.create(this);
                saveDestination(Uri.fromFile(directory), AppText.main_activity_save_destination);
            } catch (Exception error) { message(SyncWorker.friendly(error), true); }
        });
    }
    private void saveDestination(Uri uri, String name) throws Exception {
        synchronized (App.SETTINGS_LOCK) {
            AppSettings settings = AppSettings.load(this);
            if (!settings.treeUri.equals(uri.toString())
                    && (App.running || ManualUpdateService.isRequested() || App.SYNC_LOCK.isLocked())) Scheduler.stop(this);
            settings.treeUri = uri.toString(); settings.treeName = name; settings.save(this);
        }
        Scheduler.configure(this); publish();
        message(AppText.main_activity_message_16, false);
    }
    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == STORAGE_SETTINGS && !destroyed) { storagePermissionReturned(); return; }
        if(requestCode==PICK_REFERENCE){
            if(resultCode==RESULT_OK&&!destroyed&&data!=null&&data.getData()!=null){
                Uri uri=data.getData();int flags=data.getFlags();
                commands.execute(()->{
                    try{DocumentFile tree=FolderPicker.persistReference(this,uri,flags);saveReferenceFolder(uri,tree.getName()==null?AppText.reference_folder:tree.getName());}
                    catch(Exception error){message(SyncWorker.friendly(error),true);}
                });
            }return;
        }
        // Back/cancel is a normal user decision: keep the previous destination and show no fallback.
        if (requestCode != PICK_FOLDER || resultCode != RESULT_OK || destroyed) return;
        if (data == null || data.getData() == null) { showPickerAlternatives(); return; }
        Uri uri = data.getData(); int flags = data.getFlags() & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        commands.execute(() -> {
            try {
                DocumentFile tree = FolderPicker.persistAndValidate(this, uri, flags);
                saveDestination(uri, tree.getName() == null ? AppText.main_activity_save_destination_2 : tree.getName());
            } catch (Exception error) {
                android.util.Log.w("MusicUpdater", "Selected folder could not be validated", error);
                message(SyncWorker.friendly(error), true);
                runOnUiThread(this::showPickerAlternatives);
            }
        });
    }
}
