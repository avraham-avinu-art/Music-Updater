package com.musicupdater.app;

import android.app.Activity;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

/** QA-only native screen. Never included in the normal distribution APK.
 * The three modes deliberately isolate initialization, database access and the
 * current home-page materialization without starting a web renderer. */
public final class IdleProbeActivity extends Activity {
    private TextView status, details;
    private ConnectivityManager connectivity;
    private ConnectivityManager.NetworkCallback callback;
    private String mode;
    private boolean usesStore;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        mode = getIntent().getStringExtra("mode");
        if (mode == null) mode = "bare";
        usesStore = !"bare".equals(mode);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        int pad = (int) (20 * getResources().getDisplayMetrics().density);
        root.setPadding(pad, pad, pad, pad);
        root.setGravity(Gravity.TOP | Gravity.RIGHT);
        root.addView(text("מעדכן — ניסוי ממשק טבעי", 24));
        status = text("", 18);
        details = text(usesStore ? "Loading local data..." : "Native controls only", 16);
        root.addView(status);
        root.addView(details);
        setContentView(root);
        if (usesStore) {
            // A short-lived worker, no executor or polling timer survives the read.
            new Thread(() -> {
                try {
                    App.prepareData(getApplicationContext());
                    AppSettings settings = AppSettings.load(this);
                    Store store = Store.get(this);
                    String summary = "Today: " + store.downloadTodayBytes()
                            + " bytes\nMonth: " + store.downloadMonthBytes(settings)
                            + " bytes\nLibrary: " + store.visibleLibrarySavedCount()
                            + "\nSaved search results: " + store.searchResultCount();
                    if ("page".equals(mode)) {
                        Store.SongPage page = store.songPage(false, settings, "", "new");
                        summary += "\nExisting home page: " + page.rows.length() + " rows";
                    }
                    final String output = summary;
                    runOnUiThread(() -> {
                        if (!isDestroyed()) details.setText(output);
                        android.util.Log.i("IdleProbe", "READY mode=" + mode);
                    });
                } catch (Exception e) {
                    android.util.Log.e("IdleProbe", "FAILED mode=" + mode, e);
                    runOnUiThread(() -> details.setText("Probe failed"));
                }
            }, "idle-probe-read").start();
        } else {
            android.util.Log.i("IdleProbe", "READY mode=" + mode);
        }
    }
    private TextView text(String value, int sp) {
        TextView t = new TextView(this);
        t.setText(value);
        t.setTextSize(sp);
        t.setGravity(Gravity.RIGHT);
        return t;
    }
    private void renderConnectivity() {
        if (isDestroyed()) return;
        NetworkCapabilities caps = connectivity == null ? null
                : connectivity.getNetworkCapabilities(connectivity.getActiveNetwork());
        status.setText(caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                ? "רשת זמינה" : "אין חיבור לרשת");
    }
    @Override protected void onStart() {
        super.onStart();
        connectivity = getSystemService(ConnectivityManager.class);
        if (connectivity != null) {
            callback = new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(Network n) { runOnUiThread(() -> renderConnectivity()); }
                @Override public void onLost(Network n) { runOnUiThread(() -> renderConnectivity()); }
                @Override public void onCapabilitiesChanged(Network n, NetworkCapabilities c) {
                    runOnUiThread(() -> renderConnectivity());
                }
            };
            connectivity.registerDefaultNetworkCallback(callback);
        }
        renderConnectivity();
    }
    @Override protected void onStop() {
        if (connectivity != null && callback != null) {
            connectivity.unregisterNetworkCallback(callback);
            callback = null;
        }
        if (usesStore && !App.running) Store.trimIdleMemory();
        super.onStop();
    }
}
