package com.musicupdater.app;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.webkit.*;
import android.widget.Toast;
import androidx.webkit.*;
import java.net.URI;
import java.util.*;

final class SiteAccount {
    private SiteAccount() {}

    static boolean accepts(String id, String address) {
        if (id == null || !id.startsWith("site:") || address == null) return false;
        try {
            URI uri = URI.create(address);
            return "https".equalsIgnoreCase(uri.getScheme()) && uri.getRawUserInfo() == null
                    && (uri.getPort() == -1 || uri.getPort() == 443)
                    && PersonalSite.label(id).equalsIgnoreCase(uri.getHost());
        } catch (IllegalArgumentException invalid) { return false; }
    }

    private static SharedPreferences accounts(Context context) {
        return context.getSharedPreferences("site-profiles", Context.MODE_PRIVATE);
    }

    static String profile(Context context, String id) {
        if (context == null || id == null || !id.startsWith("site:")) return "";
        return accounts(context).getString(id, "");
    }

    private static final Map<String,CookieManager> managers = new java.util.concurrent.ConcurrentHashMap<>();

    static Map<String,String> headers(Context context, String id, String url) throws java.io.IOException {
        if (!accepts(id,url)) return Collections.emptyMap();
        String key = profile(context,id);
        if (key.isEmpty()) return Collections.emptyMap();
        CookieManager cookies = managers.get(key);
        if (cookies == null) {
            java.util.concurrent.FutureTask<CookieManager> lookup = new java.util.concurrent.FutureTask<>(() -> {
                if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) return null;
                Profile p = ProfileStore.getInstance().getProfile(key);
                return p == null ? null : p.getCookieManager();
            });
            android.os.Looper main = android.os.Looper.getMainLooper();
            if (android.os.Looper.myLooper() == main) lookup.run();
            else new android.os.Handler(main).post(lookup);
            try {
                cookies = lookup.get(5,java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException stop) {
                Thread.currentThread().interrupt();
                throw new java.io.InterruptedIOException();
            } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException unavailable) {
                throw new java.io.IOException(AppText.site_no_profile);
            }
            if (cookies == null) throw new java.io.IOException(AppText.site_no_profile);
            managers.put(key,cookies);
        }
        String value = cookies.getCookie(url);
        if (value == null || value.isEmpty() || !key.equals(profile(context,id)))
            throw new java.io.IOException(AppText.site_no_session);
        return Collections.singletonMap("Cookie",value);
    }

    static void disconnect(Context context, String id) {
        String key = profile(context,id);
        if (key.isEmpty()) return;
        accounts(context).edit().remove(id).apply();
        resetScan(context,id);
        clear(key);
    }

    private static void resetScan(Context context,String id) {
        context.getSharedPreferences("source_status",Context.MODE_PRIVATE).edit()
                .remove("web-progress-"+id).remove(id).remove("search:"+id).apply();
    }

    private static void clear(String key) {
        managers.remove(key);
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) return;
        ProfileStore store = ProfileStore.getInstance();
        Profile p = store.getProfile(key);
        if (p == null) return;
        p.getWebStorage().deleteAllData();
        p.getCookieManager().removeAllCookies(done -> {
            try { store.deleteProfile(key); } catch (IllegalStateException loaded) {
                // A loaded profile cannot be deleted until WebView restarts.
            }
        });
    }

    static void show(Activity host, PersonalSite site, Runnable refresh) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            Toast.makeText(host, AppText.site_no_profile, Toast.LENGTH_LONG).show();
            return;
        }
        NativeDialogs.builder(host).setTitle(site.host).setMessage(AppText.site_account_info)
                .setNegativeButton(android.R.string.cancel,null)
                .setPositiveButton(AppText.site_sign_in,(d,which)->open(host,site,refresh)).show();
    }

    @android.annotation.SuppressLint("SetJavaScriptEnabled")
    private static void open(Activity host, PersonalSite site, Runnable refresh) {
        String key = UUID.randomUUID().toString();
        WebView view;
        CookieManager cookies;
        if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            view = new WebView(host);
            WebViewCompat.setProfile(view,key);
            cookies = WebViewCompat.getProfile(view).getCookieManager();
        } else {
            Toast.makeText(host,AppText.site_no_profile,Toast.LENGTH_LONG).show();
            return;
        }
        cookies.setAcceptThirdPartyCookies(view,false);
        WebSettings options = view.getSettings();
        options.setAllowFileAccess(false);
        options.setAllowContentAccess(false);
        options.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        options.setCacheMode(WebSettings.LOAD_NO_CACHE);
        options.setJavaScriptEnabled(true);
        view.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                return !accepts(site.id,r.getUrl().toString());
            }
            @Override public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                return accepts(site.id,r.getUrl().toString()) ? null :
                        new WebResourceResponse("text/plain","UTF-8",null);
            }
        });
        android.app.AlertDialog dialog = NativeDialogs.builder(host)
                .setTitle(site.host).setView(view)
                .setPositiveButton(AppText.site_use_account,null)
                .setNegativeButton(android.R.string.cancel,null).create();
        dialog.setOnDismissListener(d -> {
            view.stopLoading();
            if (view.getParent() instanceof android.view.ViewGroup)
                ((android.view.ViewGroup)view.getParent()).removeView(view);
            view.destroy();
            if (!key.equals(profile(host,site.id))) clear(key);
        });
        dialog.show();
        if (dialog.getWindow()!=null) dialog.getWindow().setLayout(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,android.view.ViewGroup.LayoutParams.MATCH_PARENT);
        dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener(button -> {
            String cookie = cookies.getCookie(site.url);
            if (!accepts(site.id,view.getUrl()) || cookie == null || cookie.isEmpty()) {
                Toast.makeText(host,AppText.site_no_session,Toast.LENGTH_LONG).show();
                return;
            }
            resetScan(host,site.id);
            cookies.flush();
            managers.put(key,cookies);
            accounts(host).edit().putString(site.id,key).apply();
            dialog.dismiss();
            refresh.run();
        });
        view.loadUrl(site.url);
    }
}
