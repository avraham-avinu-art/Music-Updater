package com.musicupdater.app;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.View;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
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
    private static final int PICK_FOLDER = 100, NOTIFICATION_PERMISSION = 101;
    private static final Set<String> ASSETS = new java.util.HashSet<>(java.util.Arrays.asList("index.html", "style.css", "app.js"));
    private final ExecutorService commands = Executors.newSingleThreadExecutor();
    private WebView web; private volatile boolean destroyed;
    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setStatusBarColor(Color.rgb(11, 16, 23)); getWindow().setNavigationBarColor(Color.rgb(11, 16, 23));
        web = new WebView(this); web.setBackgroundColor(Color.rgb(11, 16, 23));
        WebSettings s = web.getSettings(); s.setJavaScriptEnabled(true); s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false); s.setAllowContentAccess(false); s.setAllowFileAccessFromFileURLs(false);
        s.setAllowUniversalAccessFromFileURLs(false); s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        s.setSupportMultipleWindows(false); s.setJavaScriptCanOpenWindowsAutomatically(false);
        s.setTextZoom(100); s.setBuiltInZoomControls(false); s.setSafeBrowsingEnabled(true);
        web.setVerticalScrollBarEnabled(false); web.addJavascriptInterface(new Bridge(), "Native");
        web.setWebViewClient(new WebViewClient() {
            @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl(); String path = uri.getPath();
                if ("https".equals(uri.getScheme()) && "music-updater.local".equals(uri.getHost()) && path != null && request.getMethod().equals("GET")) {
                    String name = path.startsWith("/") ? path.substring(1) : path;
                    if (ASSETS.contains(name)) {
                        try {
                            String mime = name.endsWith(".css") ? "text/css" : name.endsWith(".js") ? "application/javascript" : "text/html";
                            WebResourceResponse response = new WebResourceResponse(mime, "UTF-8", getAssets().open(name));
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
        });
        web.setOnApplyWindowInsetsListener((view, insets) -> {
            view.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(), insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            return insets.consumeSystemWindowInsets();
        });
        setContentView(web); web.loadUrl(ORIGIN + "/index.html");
    }
    @Override protected void onResume() { super.onResume(); if (web != null) { web.onResume(); publish(); } }
    @Override protected void onPause() { if (web != null) web.onPause(); super.onPause(); }
    @Override protected void onDestroy() {
        destroyed = true; commands.shutdown();
        if (web != null) { web.removeJavascriptInterface("Native"); web.destroy(); web = null; }
        super.onDestroy();
    }
    @Override public void onBackPressed() {
        if (web == null) { super.onBackPressed(); return; }
        web.evaluateJavascript("Boolean(window.onNativeBack && window.onNativeBack())", result -> { if (!"true".equals(result)) MainActivity.super.onBackPressed(); });
    }
    private final class Bridge {
        @JavascriptInterface public String snapshot() { return buildSnapshot().toString(); }
        @JavascriptInterface public void command(String action, String payload) {
            if (destroyed || action == null || payload == null || payload.length() > 32000) return;
            commands.execute(() -> {
                try { execute(action, new JSONObject(payload)); }
                catch (Exception e) { message(SyncWorker.friendly(e), true); }
            });
        }
    }
    private JSONObject buildSnapshot() {
        JSONObject out = new JSONObject();
        try {
            AppSettings settings = AppSettings.load(this); Store store = Store.get(this);
            JSONObject sync = new JSONObject(store.readState("sync", "{}"));
            sync.put("lastSync", Long.parseLong(store.readState("lastSync", "0")));
            out.put("settings", settings.toJson()).put("sync", sync)
                    .put("stats", new JSONObject().put("todayBytes", store.todayBytes()).put("dailyLimitBytes", settings.limitBytes())
                            .put("downloadedCount", store.count("downloaded") + store.count("existing")).put("duplicateCount", store.count("duplicate")))
                    .put("songs", store.songList(false, settings)).put("history", store.songList(true, settings))
                    .put("sources", new JSONArray(store.readState("sources", "[]"))).put("version", "1.0.0");
        } catch (Exception ignored) { }
        return out;
    }
    private void publish() {
        if (destroyed) return;
        commands.execute(() -> {
            String json = buildSnapshot().toString();
            runOnUiThread(() -> { if (!destroyed && web != null) web.evaluateJavascript("window.onNativeState && window.onNativeState(" + json + ")", null); });
        });
    }
    private void message(String message, boolean error) {
        runOnUiThread(() -> { if (!destroyed && web != null) web.evaluateJavascript("window.onNativeMessage && window.onNativeMessage(" + JSONObject.quote(message) + "," + error + ")", null); });
    }
    private void execute(String action, JSONObject payload) throws Exception {
        Store store = Store.get(this);
        switch (action) {
            case "saveSettings": {
                AppSettings settings = AppSettings.load(this);
                String oldDriveFolder = settings.driveFolderUrl; boolean oldRecursive = settings.driveRecursive;
                // Folder capabilities can only come from the system picker, never from text fields.
                payload.remove("treeUri"); payload.remove("treeName");
                settings.apply(payload); settings.save(this);
                if (!oldDriveFolder.equals(settings.driveFolderUrl) || oldRecursive != settings.driveRecursive) store.invalidateDriveCatalog();
                Scheduler.stop(this); Scheduler.configure(this); publish(); message("ההגדרות נשמרו", false); break;
            }
            case "pickFolder": runOnUiThread(this::pickFolder); break;
            case "refresh": enqueue("refresh", ""); break;
            case "sync": enqueue("sync", ""); break;
            case "download": {
                String id = payload.optString("id");
                if (store.song(id) == null) throw new IllegalArgumentException("השיר אינו נמצא ברשימה. יש לרענן את המקורות");
                enqueue("download", id); break;
            }
            case "indexFolder": enqueue("index", ""); break;
            case "stop": Scheduler.stop(this); message("בקשת העצירה התקבלה", false); publish(); break;
            case "openFile": {
                String id = payload.optString("id"), uri = store.uriForSong(id); Song song = store.song(id);
                if (uri.isEmpty() || !new Storage(this, store, AppSettings.load(this)).exists(uri)) throw new IllegalArgumentException("הקובץ אינו זמין בתיקייה. ייתכן שהועבר או נמחק");
                String resolvedMime = getContentResolver().getType(Uri.parse(uri));
                String mime = resolvedMime != null && resolvedMime.startsWith("audio/") ? resolvedMime : song == null ? "audio/*" : song.mime;
                runOnUiThread(() -> {
                    try { startActivity(new Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(uri), mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)); }
                    catch (ActivityNotFoundException e) { message("לא נמצאה אפליקציה לפתיחת קובץ שמע במכשיר", true); }
                }); break;
            }
            case "openBatterySettings": runOnUiThread(() -> {
                try { startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)); }
                catch (ActivityNotFoundException e) { startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName()))); }
            }); break;
            case "clearErrors": store.clearErrors(); publish(); message("אפשר לנסות שוב את ההורדות שלא הושלמו", false); break;
            default: throw new IllegalArgumentException("פעולה לא מוכרת");
        }
    }
    private void enqueue(String mode, String id) throws Exception {
        AppSettings settings = AppSettings.load(this);
        if (!mode.equals("refresh") && settings.treeUri.isEmpty()) { runOnUiThread(this::pickFolder); return; }
        if (App.running) { message("עדכון כבר פועל. ניתן לעצור אותו לפני התחלת פעולה נוספת", false); return; }
        if (!mode.equals("index") && !settings.sourceNigun && !settings.sourceNews && !settings.sourceBot && !settings.driveEnabled) throw new IllegalArgumentException("יש להפעיל לפחות מקור מוזיקה אחד");
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                && !getPreferences(MODE_PRIVATE).getBoolean("askedNotifications", false)) {
            getPreferences(MODE_PRIVATE).edit().putBoolean("askedNotifications", true).apply();
            runOnUiThread(() -> requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, NOTIFICATION_PERMISSION));
        }
        Store.get(this).state("sync", new JSONObject().put("running", true).put("phase", "queued")
                .put("message", "הפעולה בתור; ממתין לחיבור ולתנאים שנבחרו").put("progress", 0).put("done", 0).put("total", 0).toString());
        Scheduler.enqueue(this, mode, id); publish();
    }
    private void pickFolder() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
        try { startActivityForResult(intent, PICK_FOLDER); }
        catch (ActivityNotFoundException e) { message("בורר התיקיות של Android אינו זמין במכשיר", true); }
    }
    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != PICK_FOLDER || resultCode != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData(); int flags = data.getFlags() & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        if (!"content".equals(uri.getScheme())) { message("יש לבחור תיקייה דרך בורר התיקיות של Android", true); return; }
        commands.execute(() -> {
            try {
                if ((flags & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION)) != (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION)) throw new java.io.IOException("יש לאשר קריאה וכתיבה בתיקייה");
                getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                DocumentFile tree = DocumentFile.fromTreeUri(this, uri);
                if (tree == null || !tree.isDirectory() || !tree.canRead() || !tree.canWrite()) throw new java.io.IOException("יש לבחור תיקייה עם הרשאת קריאה וכתיבה");
                Scheduler.stop(this);
                AppSettings settings = AppSettings.load(this); settings.treeUri = uri.toString(); settings.treeName = tree.getName() == null ? "תיקיית המוזיקה" : tree.getName(); settings.save(this);
                Scheduler.configure(this); publish(); message("תיקיית השמירה נבחרה. היא תיסרק לפני ההורדה כדי למנוע כפילויות", false);
            } catch (Exception e) { message(SyncWorker.friendly(e), true); }
        });
    }
}
