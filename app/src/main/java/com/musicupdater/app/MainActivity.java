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
    private static final int PICK_FOLDER = 100, NOTIFICATION_PERMISSION = 101, STORAGE_SETTINGS = 102, STORAGE_PERMISSION = 103, PICK_REFERENCE = 104;
    private static String brandHash(String name) {
        if ("brand-logo.png".equals(name)) return "f19b47bc5f453dce0368b4a05ea9f0f7849e9d7bbfaa01f11623dedf2e4ab97f";
        if ("brand-wordmark.webp".equals(name)) return "e1f567c367b8dee5418d7adaff0984d9db3e98be0917b1454c002a86e4cce82a";
        return "";
    }
    // Reject corrupted or substituted local artwork.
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
    private final AppUpdate appUpdate=new AppUpdate(this,this::message);
    private volatile boolean destroyed, uiVisible;
    private FrameLayout content;
    private LocalFolderPicker localPicker;
    private InlinePlayer inlinePlayer;
    private boolean duplicateRetryDialogOpen;
    private int pendingBrowse;
    private volatile boolean pendingLibraryScan,activateAfterSelection;
    @Override protected void onCreate(Bundle state) {
        AppSettings appearance = AppSettings.load(this);
        setTheme(themeResource(appearance.theme));
        super.onCreate(state);
        if (state != null) { activateAfterSelection=state.getBoolean("activateAfterSelection"); pendingBrowse = state.getInt("pendingBrowse", 0); pendingLibraryScan=state.getBoolean("pendingLibraryScan"); }
        content = new FrameLayout(this);
        applyNativeTheme(appearance.theme);
        nativeUi = new NativeUi(this, appearance, state);
        content.addView(nativeUi.root(), new FrameLayout.LayoutParams(-1, -1));
        setContentView(content);
        applySafeInsets();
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
        }
    };
    private final java.util.function.Consumer<Boolean> storeObserver = firstResults -> {
        if(firstResults){
            refreshHandler.removeCallbacks(refreshChangedState);
            refreshQueued.set(true);
            refreshHandler.post(refreshChangedState);
            return;
        }
        if (refreshQueued.compareAndSet(false, true)) refreshHandler.postDelayed(refreshChangedState, 500);
    };
    @Override protected void onResume() {
        super.onResume(); uiVisible = true; Store.observeUi(storeObserver);
        if (nativeUi != null) nativeUi.resume();
        appUpdate.resume();
    }
    @Override public void onConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
        if (localPicker != null) localPicker.close();
        if (content != null) content.requestApplyInsets();
        if (nativeUi != null) nativeUi.configurationChanged();
    }
    @Override protected void onPause() {
        if (nativeUi != null) { uiVisible=false; nativeUi.pause(); }
        super.onPause();
    }
    @Override protected void onStop() {
        uiVisible = false;
        Store.forgetUi(storeObserver);
        refreshHandler.removeCallbacks(refreshChangedState);
        refreshQueued.set(false);
        boolean finishing=isFinishing()&&!isChangingConfigurations();
        commands.execute(() -> {
            String retention=AppSettings.load(this).searchRetention;
            if(finishing&&!"keep".equals(retention))requestClearSearch();
            Store.trimIdleMemory();
        });
        super.onStop();
    }
    @Override protected void onSaveInstanceState(Bundle state) {
        state.putBoolean("activateAfterSelection",activateAfterSelection);state.putInt("pendingBrowse", pendingBrowse);state.putBoolean("pendingLibraryScan",pendingLibraryScan);
        if (nativeUi != null) nativeUi.saveState(state);
        super.onSaveInstanceState(state);
    }
    @Override protected void onDestroy() {
        destroyed = true; commands.shutdown(); urgent.shutdown();
        if(destinationChoice!=null)destinationChoice.dismiss();
        if (nativeUi != null) { nativeUi.destroy(); nativeUi = null; }
        if (inlinePlayer != null) inlinePlayer.close();
        if (localPicker != null) localPicker.close();
        content = null;
        super.onDestroy();
    }
    @Override public boolean dispatchGenericMotionEvent(android.view.MotionEvent event){
        if(nativeUi!=null&&nativeUi.dispatchWheel(event))return true;
        return super.dispatchGenericMotionEvent(event);
    }
    private boolean touchpadScrolling;
    @Override public boolean dispatchTouchEvent(android.view.MotionEvent event){
        int action=event.getActionMasked();
        if(action==android.view.MotionEvent.ACTION_DOWN)touchpadScrolling=false;
        boolean consumed=nativeUi!=null&&nativeUi.dispatchWheel(event);
        if(consumed&&action==android.view.MotionEvent.ACTION_MOVE&&!touchpadScrolling){
            // End a raw touchpad sequence in the original child before taking
            // over scrolling; releasing the fingers must not click a button.
            android.view.MotionEvent cancel=android.view.MotionEvent.obtain(event);
            cancel.setAction(android.view.MotionEvent.ACTION_CANCEL);
            try{super.dispatchTouchEvent(cancel);}finally{cancel.recycle();}
            touchpadScrolling=true;
        }
        if(touchpadScrolling){if(action==android.view.MotionEvent.ACTION_UP||action==android.view.MotionEvent.ACTION_CANCEL)touchpadScrolling=false;return true;}
        if(consumed)return true;
        return super.dispatchTouchEvent(event);
    }
    @Override public boolean dispatchKeyEvent(android.view.KeyEvent event){
        if(nativeUi!=null&&nativeUi.dispatchPageKey(event))return true;
        return super.dispatchKeyEvent(event);
    }
    @Override public void onBackPressed() {
        if (nativeUi == null || !nativeUi.back()) super.onBackPressed();
    }
    private void publish() {
        if (destroyed || !uiVisible) return;
        runOnUiThread(() -> {
            if (destroyed || !uiVisible) return;
            if (nativeUi != null) nativeUi.refresh();
        });
    }
    private void message(String message, boolean error) {
        runOnUiThread(() -> {
            if (destroyed) return;
            if (nativeUi != null) nativeUi.message(message,error);
        });
    }
    private final java.util.concurrent.atomic.AtomicLong nativeSearchGeneration=new java.util.concurrent.atomic.AtomicLong();
    private final Object nativeSearchAdmission=new Object();
    // Stop invalidates update commands that were queued but have not been admitted.
    private final java.util.concurrent.atomic.AtomicLong nativeUpdateGeneration=new java.util.concurrent.atomic.AtomicLong();
    private final Object nativeUpdateAdmission=new Object();
    private long nativeUpdateStopApplied;
    void nativeCommand(String action,JSONObject payload) {
        if (destroyed) return;
        if("stopLibraryScan".equals(action)||"stopReferenceScan".equals(action)){urgent.execute(()->{try{if("stopLibraryScan".equals(action))ManualUpdateService.cancelLibraryIndex(this);else ManualUpdateService.cancelReferenceIndex(this);}finally{publish();}});return;}
        if("stopSearchDownload".equals(action)){urgent.execute(()->{try{ManualUpdateService.cancelSearchDownload(this);}finally{publish();}});return;}
        final boolean search="searchSongs".equals(action);
        final boolean stop="stopSearch".equals(action);
        final boolean dismissWaiting="cancelWaiting".equals(action);
        final boolean updateStop="stop".equals(action)||dismissWaiting;
        final boolean updateStart=java.util.Arrays.asList("sync","refresh","download","downloadSelected",
                "downloadSearchSelected","downloadAllSearch","retryFailure","retryFiltered","scanReferenceFolder","indexFolder").contains(action);
        final long updateGeneration=updateStop?nativeUpdateGeneration.incrementAndGet():nativeUpdateGeneration.get();
        final long generation=search||stop||"clearSearch".equals(action)
                ?nativeSearchGeneration.incrementAndGet():nativeSearchGeneration.get();
        // A stop request never waits behind a database page read or the normal command queue.
        ExecutorService target=(updateStop||stop) ? urgent : commands;
        target.execute(() -> {
            try {
                if(search&&generation!=nativeSearchGeneration.get())return;
                if(updateStart&&updateGeneration!=nativeUpdateGeneration.get())return;
                if (!updateStop&&!stop)App.prepareData(getApplicationContext());
                if(updateStop){
                    synchronized(nativeUpdateAdmission){
                        try{if(dismissWaiting)Scheduler.cancelWaiting(this);else execute(action,payload);}
                        finally{nativeUpdateStopApplied=Math.max(nativeUpdateStopApplied,updateGeneration);nativeUpdateAdmission.notifyAll();}
                    }
                }else if(updateStart){
                    synchronized(nativeUpdateAdmission){
                        // A new command issued after Stop must not race ahead of Stop itself.
                        long deadline=android.os.SystemClock.elapsedRealtime()+15000;
                        while(!destroyed&&updateGeneration==nativeUpdateGeneration.get()&&nativeUpdateStopApplied<updateGeneration){
                            long remaining=deadline-android.os.SystemClock.elapsedRealtime();
                            if(remaining<=0)throw new UserMessage.State(AppText.main_activity_enqueue);
                            nativeUpdateAdmission.wait(remaining);
                        }
                        if(destroyed||updateGeneration!=nativeUpdateGeneration.get())return;
                        execute(action,payload);
                    }
                }else if(search){
                    payload.put("_nativeSearchGeneration",generation);
                    execute(action,payload);
                }else if(stop){
                    synchronized(nativeSearchAdmission){
                        if(generation==nativeSearchGeneration.get())execute(action,payload);
                    }
                }else execute(action,payload);
            } catch(Exception e) {
                if(dismissWaiting){android.util.Log.e("MusicUpdater","Local waiting cancellation failed",e);message(AppText.waiting_cancel_failed,true);}
                else message(SyncWorker.friendly(e),true);
            }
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
                    if(enabled && settings.updateDays==0) throw new UserMessage.Input(AppText.auto_no_days);
                    if(enabled&&settings.treeUri.isEmpty()){
                        runOnUiThread(()->chooseDestination(true));
                        return;
                    }
                    settings.autoEnabled = enabled;
                    settings.autoEverEnabled |= enabled;
                    settings.validate();
                    settings.save(this);
                }
                Scheduler.configure(this,enabled);
                publish();
                break;
            }
            case "setDriveFolderEnabled":
            case "removeDriveFolder":
            case "editDriveFolder": {
                // Read the latest saved list on the serial command executor.
                // Independent rapid edits cannot overwrite each other's changes.
                AppSettings current=AppSettings.load(this);
                java.util.List<DriveSource> folders=new java.util.ArrayList<>(current.effectiveDriveSources());
                String id=payload.optString("id",payload.optString("oldId"));int index=-1;
                for(int i=0;i<folders.size();i++)if(id.equals(folders.get(i).id)){index=i;break;}
                if("editDriveFolder".equals(action)){
                    DriveSource folder=DriveSource.fromJson(payload.getJSONObject("folder"));
                    if(id.isEmpty()){if(folders.size()>=20)throw new UserMessage.Input(AppText.sources_drive_editor_4);folders.add(folder);}
                    else if(index>=0)folders.set(index,folder);else throw new UserMessage.Input(AppText.sources_drive_unchecked);
                }else if(index>=0){
                    if("removeDriveFolder".equals(action))folders.remove(index);
                    else {DriveSource folder=folders.get(index);folders.set(index,new DriveSource(folder.url,folder.name,payload.getBoolean("enabled")));}
                }else break;
                org.json.JSONArray array=new org.json.JSONArray();for(DriveSource folder:folders)array.put(folder.toJson());
                JSONObject change=new JSONObject().put("driveSources",array);
                if(folders.isEmpty())change.put("driveEnabled",false);
                execute("saveSettings",change);
                if(!id.isEmpty() && folders.stream().noneMatch(folder->folder.id.equals(id)))
                    DriveAccess.bind(this,id,null);
                break;
            }
            case "setDownloadQuotaEnabled": {
                // Apply independent switches against the latest saved settings on the serial command queue.
                AppSettings current=AppSettings.load(this);
                String mode=payload.getString("mode");
                if(!"daily".equals(mode)&&!"monthly".equals(mode))throw new IllegalArgumentException("Invalid quota mode");
                execute("saveSettings",new JSONObject().put("quotaMode",AppSettings.withDownloadQuota(current.quotaMode,mode,payload.getBoolean("enabled"))).put("lookupSearchSizes",current.lookupSearchSizes));
                break;
            }
            case "checkAppUpdate": appUpdate.check();break;
            case "checkCatalog":
                CatalogUpdateWorker.manual(this);
                message(AppText.catalog_check_requested,false);
                break;
            case "saveSettings": {
                // Destinations are accepted only by the native folder selection flows, never by text fields.
                payload.remove("treeUri"); payload.remove("treeName"); payload.remove("newSince"); payload.remove("continuousUpdates"); payload.remove("dateTo");
                payload.remove("autoEnabled"); payload.remove("autoEverEnabled");
                AppSettings settings;
                boolean updateChanged, interrupted, themeChanged, scheduleChanged;
                synchronized (App.SETTINGS_LOCK) {
                    AppSettings previous = AppSettings.load(this);
                    settings = AppSettings.load(this); settings.apply(payload);
                    if(settings.autoEnabled && settings.updateDays==0 && payload.has("updateDays")) throw new UserMessage.Input(AppText.auto_no_days);
                    themeChanged = !previous.theme.equals(settings.theme);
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
                    // No archive-wide confirmation: use verified dates and include whole archive months only when fully covered.
                    BotRangePolicy.enforceVerifiedDates(store,settings);
                    updateChanged = !settings.sameUpdateConfiguration(previous);
                    scheduleChanged = !settings.sameSchedule(previous);
                    boolean catalogChanged = updateChanged && !settings.catalogPreparationKey().equals(previous.catalogPreparationKey());
                    interrupted = updateChanged && (ManualUpdateService.isHomeUpdateRequested() || UpdatePause.homeUpdateActive());
                    // Cancel the previous generation before invalidating its catalog.
                    // A new session takes its settings under the same lock.
                    if (interrupted) Scheduler.stop(this);
                    synchronized (store) {
                        settings.save(this);
                        if(settings.filterDuplicates!=previous.filterDuplicates ||
                                !settings.duplicateLevel.equals(previous.duplicateLevel) ||
                                settings.duplicateAudio!=previous.duplicateAudio)store.recheckReferenceMatches();
                        if (!settings.sameDriveConfiguration(previous)) store.invalidateDriveCatalog();
                        if (catalogChanged) {
                            store.state("preparedCatalogAt", "0");
                            store.settingsCatalogChanged();
                        }
                        // A previous refresh summary belongs to its previous range/source settings.
                        if (updateChanged && !interrupted) store.state("sync", new JSONObject()
                                .put("phase", "idle").put("message", "").put("running", false).toString());
                    }
                }
                if(payload.has("lookupSearchSizes")&&!settings.lookupSearchSizes)SearchSizeResolver.cancelCurrent();
                if(themeChanged) runOnUiThread(() -> applyNativeTheme(settings.theme));
                if (scheduleChanged || interrupted) Scheduler.configure(this);
                if(payload.has("catalogAuto")||settings.catalogAuto&&(payload.has("wifiOnly")||payload.has("chargingOnly")))
                    CatalogUpdateWorker.schedule(this,settings);
                // Automatic persistence is silent. Only an interrupted
                // running update warrants a user-visible operational notice.
                if (interrupted) message(AppText.main_activity_publish, false);
                break;
            }
            case "pickFolder": activateAfterSelection=false; pendingLibraryScan=false; runOnUiThread(this::pickFolder); break;
            case "pickWindowsFolder": activateAfterSelection=false; pendingLibraryScan=false; runOnUiThread(this::pickFolder); break;
            case "browseFolders": activateAfterSelection=false; pendingLibraryScan=false; runOnUiThread(() -> browseFolders(false)); break;
            case "browseSharedFolders": activateAfterSelection=false; pendingLibraryScan=false; runOnUiThread(() -> browseFolders(true)); break;
            case "requestStorageAccess": runOnUiThread(() -> requestStorageAccess(0)); break;
            case "previewTheme": {
                String theme = payload.optString("theme");
                if (!theme.equals("dark") && !theme.equals("dim") && !theme.equals("light")) throw new UserMessage.Input(AppText.app_settings_illegal_argument_exception_10);
                runOnUiThread(() -> applyNativeTheme(theme)); break;
            }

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
                    // The inline choice defaults to verified dates and cannot
                    // change the automatic update policy or stop search admission.
                    synchronized(nativeSearchAdmission){
                        if(destroyed || generation>=0 && generation!=nativeSearchGeneration.get())break;
                        store.state(BotRangePolicy.manualKey(requested),
                                BotRangePolicy.EXCLUDE);
                        start.run();
                    }
                    break;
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
            case "downloadAllSearch": {
                String query=SongSearch.validateRequestKey(payload.optString("requestKey"));
                if(!query.equals(store.searchQuery()))throw new UserMessage.Input(AppText.main_activity_illegal_argument_exception);
                AppSettings current=AppSettings.load(this);
                if(current.treeUri.isEmpty()){runOnUiThread(()->chooseDestination(false));break;}
                if(App.running||ManualUpdateService.isRequested()){message(AppText.main_activity_enqueue,false);break;}
                java.util.List<String> ids=store.nativeAllSearchIds(current,query,payload.optJSONArray("alternatives"));
                if(ids.isEmpty())throw new UserMessage.Input(AppText.main_activity_illegal_argument_exception_4);
                requestUpdateNotifications();
                Scheduler.enqueueAllSearchSelected(this,ids,query);
                publish();break;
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
            case "removeLibraryCopy": {
                if(ManualUpdateService.isRequested()||!App.SYNC_LOCK.tryLock()){
                    message(AppText.main_activity_enqueue,true);break;
                }
                try{
                    Storage storage=new Storage(this,Store.get(this),AppSettings.load(this));
                    boolean removed=storage.removeVerifiedCopy(payload.getString("id"),payload.getString("target"),
                            payload.getString("keep"),()->destroyed||Thread.currentThread().isInterrupted());
                    message(removed?AppText.library_copy_removed:AppText.library_copy_unchanged,!removed);
                }finally{App.SYNC_LOCK.unlock();Store.uiChanged();}
                break;
            }
            case "retryFailure": enqueueJournalRetry(eventId(payload), "failure"); break;
            case "retryFiltered": enqueueJournalRetry(eventId(payload), "filtered"); break;
            case "pickReferenceFolder": runOnUiThread(this::pickReferenceFolder); break;
            case "scanReferenceFolder": {
                if(store.readState("referenceTreeUri","").isEmpty()){runOnUiThread(this::pickReferenceFolder);break;}
                enqueue("referenceIndex","");break;
            }
            case "stopReferenceScan":
                if(ManualUpdateService.cancelReferenceIndex(this))message(AppText.reference_stopped,false);
                publish();break;
            case "resetReferenceIndex": runOnUiThread(this::confirmReferenceReset);break;
            case "indexFolder": enqueue("index", ""); break;
            case "resetLibrary": runOnUiThread(this::showLibraryResetChoice); break;
            case "cancelWaiting": Scheduler.cancelWaiting(this); publish(); break;
            case "clearSearch": requestClearSearch(); publish(); break;
            case "stopSearchDownload": ManualUpdateService.cancelSearchDownload(this);break;
            case "stopSearch":
                if (!ManualUpdateService.cancelSearch(this)) SearchSizeResolver.cancelCurrent();
                publish(); break;
            case "stop":
                if(ManualUpdateService.isReferenceIndexRequested()||ManualUpdateService.isLibraryIndexRequested()||ManualUpdateService.isSearchDownloadRequested())break;
                if (ManualUpdateService.isSearchRequested())ManualUpdateService.cancelSearch(this);
                else {Scheduler.stop(this); message(AppText.main_activity_run_on_ui_thread, false);}
                publish(); break;
            case "openFile": {
                String id = payload.optString("id"), uri = store.uriForSong(id); Song song = store.song(id);
                Storage storage = new Storage(this, store, AppSettings.load(this));
                if (uri.isEmpty() || !storage.exists(uri)) throw new UserMessage.Input(AppText.main_activity_run_on_ui_thread_2);
                Uri local = storage.playbackUri(uri);
                runOnUiThread(() -> {
                    playInline(song == null ? AppText.main_activity_run_on_ui_thread_3 : song.title, local, null);
                    attachFallback(song,payload.optString("requestKey"),new SourceFallback(),false);
                }); break;
            }
            case "previewSong": {
                String key = SongSearch.validateRequestKey(payload.optString("requestKey"));
                Song song = store.previewSong(payload.optString("id"), key);
                if (song == null || !Store.retainedSearchSource(AppSettings.load(this),song.source,song.driveSourceId) || song.url.isEmpty())
                    throw new UserMessage.Input(AppText.main_activity_illegal_argument_exception_3);
                preview(song,key,new SourceFallback(),null); break;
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
        NativeDialogs.builder(this).setTitle(AppText.main_activity_message_3)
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
    private void preview(Song song,String key,SourceFallback chain,InlinePlayer prior) throws Exception {
        preview(song,key,chain,prior,false);
    }
    private void preview(Song song,String key,SourceFallback chain,InlinePlayer prior,boolean remoteOnly) throws Exception {
                Store store=Store.get(this);
                // A local URI from a duplicate scan may have expired or lost its grant.
                String savedUri=store.uriForSong(song.id);
                Storage storage=new Storage(this,store,AppSettings.load(this));
                Uri candidate=null;
                if(!remoteOnly&&savedUri!=null&&!savedUri.isEmpty()){
                    try{candidate=storage.playbackUri(savedUri);}
                    catch(java.io.IOException|SecurityException|IllegalArgumentException unavailable){
                        android.util.Log.i("MusicUpdater","Local preview no longer accessible");
                    }
                }
                final Uri local=candidate;
                if(local==null){
                    AppSettings network=AppSettings.load(this);
                    network.manualNetwork=true;
                    String blocked=UpdateConditions.blockedReason(this,network,false);
                    if(!blocked.isEmpty())throw new UserMessage.Io(blocked);
                }
                final String remoteAddress;
                String playbackSource=DriveAccess.source(this,song);
                try{
                    remoteAddress=local==null?DriveAccess.privateSource(playbackSource)?DriveAccess.media(song.driveId):SourceRepository.publicTransfer(song,()->Thread.currentThread().isInterrupted()):null;
                    if(local==null)NetClient.validatedUrl(remoteAddress);
                }catch(java.io.IOException unavailable){
                    if(destroyed||Thread.currentThread().isInterrupted()||DownloadFailurePolicy.isNetwork(unavailable)
                            ||unavailable instanceof DownloadFailurePolicy.ControlException)throw unavailable;
                    chain.tried(song);
                    AppSettings settings=AppSettings.load(this);
                    settings.manualNetwork=true;
                    if(!chain.hasBackupProof()&&!settings.fallbackPlayback)throw unavailable;
                    Song other=key.isEmpty()?store.fallbackCatalogSong(settings,song,chain,false)
                            :store.fallbackSearchSong(settings,key,song.id,chain,false);
                    if(other==null||store.remainingGeneralBytes(settings)<=0||
                            !UpdateConditions.blockedReason(this,settings,false).isEmpty())throw unavailable;
                    preview(other,key,chain,prior);
                    return;
                }
                runOnUiThread(() -> {
                    if(destroyed||prior!=null&&(prior!=inlinePlayer||prior.isClosed()))return;
                    playInline(song.title, local, local==null?remoteAddress:null,playbackSource,song.resourceKey,"bot".equals(song.source)?song.id:"",
                        local==null?(length,duration)->{
                            if(destroyed||duration<=0||duration>=86400000L)return;
                            try{commands.execute(()->{
                                try{
                                    Store db=Store.get(this);long checked=System.currentTimeMillis();
                                    db.applySearchPlayerDetails(key,song,length,duration,checked,()->!destroyed);
                                    db.recordPlayerDetails(song,length,duration,checked);
                                    SearchArchive.rememberPlayerDetails(this,song,length,duration);
                                }catch(RuntimeException failure){android.util.Log.w("MusicUpdater","Could not retain verified preview details",failure);}
                            });}catch(java.util.concurrent.RejectedExecutionException ignored){}
                        }:null);
                    attachFallback(song,key,chain,local!=null);
                });
    }
    private void attachFallback(Song song,String key,SourceFallback chain,boolean local){
        InlinePlayer active=inlinePlayer;
        if(active==null||song==null||CompressedFile.is(song))return;
        chain.tried(song);
        active.onSourceFailure=()->{
            if(destroyed)return;
            try{commands.execute(()->{
                if(active.isClosed()||destroyed)return;
                AppSettings settings=AppSettings.load(this);
                settings.manualNetwork=true;
                if(local){
                    // Retry this exact recording once, independently of alternate-source preferences.
                    try{preview(song,key,chain,active,true);}
                    catch(Exception failed){runOnUiThread(()->{
                        if(!destroyed&&active==inlinePlayer&&!active.isClosed())message(SyncWorker.friendly(failed),true);
                    });}
                    return;
                }
                if(!settings.fallbackPlayback&&!chain.hasBackupProof())return;
                Store db=Store.get(this);
                Song other=key.isEmpty()?db.fallbackCatalogSong(settings,song,chain,false)
                        :db.fallbackSearchSong(settings,key,song.id,chain,false);
                if(other==null||active.isClosed()||destroyed)return;
                if(db.uriForSong(other.id).isEmpty()&&(db.remainingGeneralBytes(settings)<=0||
                        !UpdateConditions.blockedReason(this,settings,false).isEmpty()))return;
                try{preview(other,key,chain,active);}
                catch(Exception unavailable){android.util.Log.w("MusicUpdater","Alternate preview unavailable",unavailable);}
            });}catch(java.util.concurrent.RejectedExecutionException ignored){}
        };
    }
    private void playInline(String title, Uri local, String url) {playInline(title,local,url,"","","",null);}
    private void playInline(String title, Uri local, String url, String source, String resourceKey, String botId, java.util.function.BiConsumer<Long,Long> metadata) {
        if (destroyed) return;
        if (inlinePlayer != null) inlinePlayer.close();
        inlinePlayer = new InlinePlayer(this); inlinePlayer.show(title, local, url, metadata,botId,source,resourceKey);
    }
    private interface CheckedAction { void run() throws Exception; }
    private void enqueue(String mode, String id) throws Exception {
        AppSettings settings = AppSettings.load(this);
        if (!mode.equals("referenceIndex") && !mode.equals("refresh") && !mode.equals("search") && settings.treeUri.isEmpty()) { runOnUiThread(()->chooseDestination(false,"index".equals(mode))); return; }
        if("sync".equals(mode)&&ManualUpdateService.requestPreparedDownload()){Store.uiChanged();publish();return;}
        if (App.running || ManualUpdateService.isRequested()) { message(AppText.main_activity_enqueue, false); return; }
        if("sync".equals(mode)||"refresh".equals(mode))BotRangePolicy.enforceVerifiedDates(Store.get(this),settings);
        if (!mode.equals("index") && !mode.equals("referenceIndex") && !settings.sourceNigun && !settings.sourceNews && !settings.sourceBot && !settings.sourceShmil && !settings.driveEnabled && !settings.anyPersonalSite()) throw new UserMessage.Input(AppText.main_activity_ask_bot_range);
        if(SyncSession.reuseBlockedPreparedCatalog(this,mode)){publish();return;}
        // Searching should not pause the results screen for a notification prompt.
        if(!"search".equals(mode))requestUpdateNotifications();
        Scheduler.enqueue(this, mode, id); publish();
    }
    private void enqueueSelected(java.util.List<String> ids) throws Exception {
        enqueueSelected(ids, false, "");
    }
    private void enqueueSelected(java.util.List<String> ids, boolean fromSearch, String requestKey) throws Exception {
        AppSettings settings = AppSettings.load(this); Store store = Store.get(this);
        if (settings.treeUri.isEmpty()) { runOnUiThread(()->chooseDestination(false)); return; }
        if (App.running || ManualUpdateService.isRequested()) {
            message(AppText.main_activity_enqueue, false); return;
        }
        if ((fromSearch ? store.searchReviewCandidates(settings, ids) : store.selectedCandidates(settings, ids)).isEmpty())
            throw new UserMessage.Input(fromSearch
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
        AlertDialog dialog = NativeDialogs.builder(this).setTitle(AppText.main_activity_message_7)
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
        if (settings.treeUri.isEmpty()) { runOnUiThread(()->chooseDestination(false)); return; }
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
        localPicker=LocalFolderPicker.show(this,nativeUi,false,directory->commands.execute(()->{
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
        enqueue("referenceIndex","");
    }
    private void confirmReferenceReset(){
        if(App.running||ManualUpdateService.isRequested()){message(AppText.main_activity_message_2,true);return;}
        NativeDialogs.builder(this).setTitle(AppText.reference_reset).setMessage(AppText.reference_reset_confirm)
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
        java.util.ArrayList<String> labels=new java.util.ArrayList<>();
        java.util.ArrayList<Runnable> actions=new java.util.ArrayList<>();
        labels.add(AppText.storage_span);actions.add(()->browseFolders(false));
        if(RuntimePlatform.isDesktopRuntime()){
            labels.add(RuntimePlatform.isGesher()?AppText.main_activity_show_picker_alternatives_2:AppText.settings_storage_shared);actions.add(()->browseFolders(true));
        }
        labels.add(RuntimePlatform.isGesher()?AppText.main_activity_show_picker_alternatives_3:AppText.main_activity_show_picker_alternatives_4);actions.add(this::pickFolder);
        AlertDialog dialog = NativeDialogs.builder(this).setTitle(AppText.main_activity_show_picker_alternatives)
                .setItems(labels.toArray(new String[0]),(view,which)->actions.get(which).run()).setNegativeButton(AppText.cancel,(d,w)->cancelDestination()).show();
        dialog.setOnCancelListener(d->cancelDestination());
        if (dialog.getListView() != null) {
            dialog.getListView().setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
            dialog.getListView().setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG_RTL);
            dialog.getListView().setTextAlignment(View.TEXT_ALIGNMENT_VIEW_START);
        }
    }
    private void cancelDestination(){
        activateAfterSelection=false;pendingLibraryScan=false;
    }
    private AlertDialog destinationChoice;
    void chooseDestination(boolean automatic){chooseDestination(automatic,false);}
    private void chooseDestination(boolean automatic,boolean scan){
        if(destroyed||isFinishing())return;
        activateAfterSelection=automatic;
        pendingLibraryScan=scan;
        if(destinationChoice!=null)destinationChoice.dismiss();
        destinationChoice=nativeUi.destinationDialog(automatic,()->browseFolders(false),this::pickFolder,()->browseFolders(true),this::cancelDestination);
        destinationChoice.setOnDismissListener(d->{if(destinationChoice==d)destinationChoice=null;});
        destinationChoice.show();
    }
    private void browseFolders(boolean sharedOnly) {
        if (destroyed || isFinishing()) return;
        if(sharedOnly&&!RuntimePlatform.isDesktopRuntime())return;
        if (!SharedMusicDirectory.hasAccess(this)) {
            String permission = Build.VERSION.SDK_INT >= 30 ? AppText.storage_access : AppText.main_activity_browse_folders;
            NativeDialogs.builder(this).setTitle(AppText.storage_permission_title)
                    .setMessage(AppText.format(AppText.storage_permission_details,permission))
                    .setPositiveButton(AppText.main_activity_browse_folders_5,(d,w)->requestStorageAccess(sharedOnly?2:1))
                    .setNegativeButton(AppText.cancel,(d,w)->cancelDestination())
                    .setOnCancelListener(d->cancelDestination()).show();
            return;
        }
        if (sharedOnly && SharedMusicDirectory.sharedRoots(this).isEmpty()) {
            boolean gesher = RuntimePlatform.isGesher();
            NativeDialogs.builder(this).setTitle(gesher ? AppText.main_activity_show_picker_alternatives_2 : AppText.settings_storage_shared)
                    .setMessage(gesher
                            ? AppText.main_activity_browse_folders_6
                            : AppText.main_activity_browse_folders_7)
                    .setPositiveButton(gesher ? AppText.main_activity_browse_folders_8 : AppText.main_activity_browse_folders_9, (dialog, which) -> { if (gesher) pickFolder(); else browseFolders(false); })
                    .setNegativeButton(AppText.close, null).show();
            return;
        }
        if (localPicker != null) localPicker.close();
        localPicker = LocalFolderPicker.show(this,nativeUi, sharedOnly, directory -> {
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
        } else if (resume != 0) { cancelDestination();message(AppText.main_activity_message_15,true); }
    }
    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == STORAGE_PERMISSION && !destroyed) storagePermissionReturned();
    }
    private void saveDestination(Uri uri, String name) throws Exception {
        boolean activate=activateAfterSelection;
        activateAfterSelection=false;
        synchronized (App.SETTINGS_LOCK) {
            AppSettings settings = AppSettings.load(this);
            if(activate){
                if(settings.updateDays==0)throw new UserMessage.Input(AppText.auto_no_days);
                settings.autoEnabled=true;settings.autoEverEnabled=true;
            }
            if (!settings.treeUri.equals(uri.toString())
                    && (App.running || ManualUpdateService.isRequested() || App.SYNC_LOCK.isLocked())) Scheduler.stop(this);
            settings.treeUri = uri.toString(); settings.treeName = name; settings.save(this);
        }
        Scheduler.configure(this,activate); publish();
        message(AppText.main_activity_message_16, false);
        boolean scan=pendingLibraryScan;pendingLibraryScan=false;
        if(scan)enqueue("index","");
    }
    private static final int BACKUP_BASE=8110;
    void chooseBackup(boolean restore){
        String[] kinds={AppText.backup_settings,AppText.saved_searches,AppText.backup_sites};
        NativeDialogs.builder(this).setTitle(restore?AppText.backup_import:AppText.backup_export)
            .setItems(kinds,(dialog,kind)->{
                Intent intent=new Intent(restore?Intent.ACTION_OPEN_DOCUMENT:Intent.ACTION_CREATE_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType(restore?"*/*":"application/octet-stream");
                if(!restore)intent.putExtra(Intent.EXTRA_TITLE,"Music-Updater-"+new String[]{"settings","searches","sites"}[kind]+".mub");
                try{startActivityForResult(intent,BACKUP_BASE+kind+(restore?3:0));}
                catch(android.content.ActivityNotFoundException unavailable){message(AppText.backup_failed,true);}
            }).setNegativeButton(AppText.cancel,null).show();
    }
    private void backupFile(int code,Uri uri){
        if(!"content".equals(uri.getScheme())){message(AppText.backup_failed,true);return;}
        boolean restore=code>=3;
        commands.execute(()->{
            try{
                PortableBackup file=new PortableBackup();
                if(restore){
                    try(java.io.InputStream input=getContentResolver().openInputStream(uri)){
                        file.importFile(this,code-3,input,values->execute("saveSettings",values));
                    }
                }else{
                    try(java.io.OutputStream output=getContentResolver().openOutputStream(uri,"wt")){
                        file.exportFile(this,code,output);
                    }
                }
                publish();
                if(code==3)runOnUiThread(()->{if(!destroyed&&!isFinishing())recreate();});
                message(restore?AppText.backup_restored:AppText.backup_written,false);
            }catch(Exception failure){message(AppText.backup_failed,true);}
        });
    }
    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if(requestCode>=BACKUP_BASE&&requestCode<BACKUP_BASE+6){
            if(resultCode==RESULT_OK&&data!=null&&data.getData()!=null){
                int code=requestCode-BACKUP_BASE;Uri uri=data.getData();
                if(code<3)backupFile(code,uri);
                else NativeDialogs.builder(this).setMessage(new String[]{AppText.backup_apply_settings,AppText.backup_apply_lists,AppText.backup_apply_sites}[code-3])
                    .setNegativeButton(AppText.cancel,null).setPositiveButton(AppText.backup_import,(d,w)->backupFile(code,uri)).show();
            }
            return;
        }
        if(requestCode==7321){if(nativeUi!=null)nativeUi.refresh();return;}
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
        if (requestCode != PICK_FOLDER || destroyed) return;
        if(resultCode!=RESULT_OK){cancelDestination();return;}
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
