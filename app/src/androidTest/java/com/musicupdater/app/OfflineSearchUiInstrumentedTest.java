package com.musicupdater.app;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.os.SystemClock;
import android.webkit.WebView;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.lang.reflect.Field;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

/** Regression of the actual user-facing failure: the previous SyncSession
 * cancelled the search before the prepared database could be read. */
@RunWith(AndroidJUnit4.class)
public final class OfflineSearchUiInstrumentedTest {
    private final Instrumentation ins=InstrumentationRegistry.getInstrumentation();
    private final Context context=ins.getTargetContext();
    private WebView web;

    private String js(String script) throws Exception {
        AtomicReference<String> response=new AtomicReference<>();
        CountDownLatch done=new CountDownLatch(1);
        ins.runOnMainSync(()->web.evaluateJavascript(script,value->{response.set(value);done.countDown();}));
        assertTrue("WebView response",done.await(5,TimeUnit.SECONDS));
        return response.get();
    }
    private boolean offline() {
        ConnectivityManager cm=context.getSystemService(ConnectivityManager.class);
        if(cm==null)return true;
        NetworkCapabilities caps=cm.getNetworkCapabilities(cm.getActiveNetwork());
        return caps==null||!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
    }
    private void awaitOffline() {
        long until=SystemClock.elapsedRealtime()+20000;
        while(!offline()&&SystemClock.elapsedRealtime()<until)SystemClock.sleep(100);
        assertTrue("Actual offline device, not just a synthetic repository flag",offline());
    }
    private void awaitJs(String script) throws Exception {
        long until=SystemClock.elapsedRealtime()+25000;
        while(SystemClock.elapsedRealtime()<until) {
            if("true".equals(js(script)))return;
            SystemClock.sleep(100);
        }
        fail("WebView condition was not met: "+script);
    }
    private Store.SongPage awaitSearch(Store store,AppSettings settings,String key) throws Exception {
        long until=SystemClock.elapsedRealtime()+25000;
        Store.SongPage page=null;
        while(SystemClock.elapsedRealtime()<until) {
            page=store.searchPage(settings,40);
            String status=page.info.optString("status");
            if(key.equals(page.info.optString("requestKey")) && !"running".equals(status) && !"idle".equals(status)
                    && !ManualUpdateService.isRequested() && !App.running) {
                assertEquals(page.info.toString(),"complete",status);
                assertTrue("Actual offline search must return visible rows",page.rows.length()>0);
                String title=page.rows.getJSONObject(0).getString("title");
                awaitJs("Boolean(document.getElementById('music-search-list').textContent.includes("+JSONObject.quote(title)+"))");
                assertFalse("Offline search was incorrectly cancelled",js("document.getElementById('music-search-status').textContent").contains(AppText.search_cancelled));
                return page;
            }
            SystemClock.sleep(100);
        }
        fail("Search did not finish through MainActivity and ManualUpdateService: "+(page==null?"":page.info));
        return null;
    }

    @Test public void searchButtonWorksOfflineWithNetworkChargingAndQuotaRestrictions() throws Exception {
        awaitOffline();
        Store store=Store.get(context);
        AppSettings previous=AppSettings.load(context),settings=new AppSettings();
        settings.apply(previous.toJson());
        settings.sourceBot=settings.sourceNews=settings.sourceNigun=settings.sourceShmil=true;
        settings.driveEnabled=false;
        settings.autoEnabled=false;settings.wifiOnly=true;settings.chargingOnly=true;
        settings.lookupSearchSizes=true;
        settings.generalQuotaMode="monthly";settings.generalMonthlyLimitMb=1;
        settings.treeUri="";settings.treeName="";
        settings.save(context);
        Store.Reservation reserved=store.reserve(Integer.MAX_VALUE,settings);
        MainActivity activity=null;
        try {
            assertEquals("General network quota is exhausted",0L,store.remainingGeneralBytes(settings));
            assertFalse("Network/charging policy must reject network work",UpdateConditions.blockedReason(context,settings,false).isEmpty());
            long before=store.remainingGeneralBytes(settings);
            activity=(MainActivity)ins.startActivitySync(new Intent(context,MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            ins.waitForIdleSync();
            Field f=MainActivity.class.getDeclaredField("web");f.setAccessible(true);web=(WebView)f.get(activity);
            assertNotNull(web);
            awaitJs("Boolean(window.Native && document.getElementById('music-search-submit') && document.querySelector('[data-tab=search]'))");
            assertEquals("true",js("document.querySelector('[data-tab=search]').click(); true"));
            awaitJs("!document.getElementById('music-search-submit').disabled");
            String q="\u05e0\u05d9\u05d2\u05d5\u05df";
            String key=SongSearch.parseRequest(new JSONObject().put("query",q));
            assertEquals("true",js("document.querySelector('[data-song-mode=name]').click(); document.getElementById('music-search-query').value="+JSONObject.quote(q)+"; document.getElementById('music-search-submit').click(); true"));
            Store.SongPage named=awaitSearch(store,settings,key);
            assertEquals("All offline name matches",425,named.info.getInt("total"));
            android.util.Log.i("CatalogQA","UI offline name="+named.info.getInt("total")+" status="+named.info.optString("status"));

            awaitJs("!document.getElementById('music-search-submit').disabled");
            String range=SongSearch.parseRequest(new JSONObject().put("mode","dates").put("dateFrom","2026-10-12").put("dateTo","2026-11-10"));
            assertEquals("true",js("document.querySelector('[data-song-mode=dates]').click(); document.getElementById('music-search-date-from').value='2026-10-12'; document.getElementById('music-search-date-to').value='2026-11-10'; document.getElementById('music-search-submit').click(); true"));
            Store.SongPage dates=awaitSearch(store,settings,range);
            assertEquals("All offline date matches",345,dates.info.getInt("total"));
            assertEquals("Local searches consume no network allowance",before,store.remainingGeneralBytes(settings));
            assertFalse("No file-size network jobs are queued offline",SearchSizeResolver.info(range).optBoolean("active"));
            android.util.Log.i("CatalogQA","UI offline date="+dates.info.getInt("total")+" status="+dates.info.optString("status"));
        } finally {
            ManualUpdateService.cancelSearch(context);
            SearchSizeResolver.cancelCurrent();
            if(activity!=null) {
                MainActivity finished=activity;
                ins.runOnMainSync(finished::finish);
            }
            store.refund(reserved,reserved.amount);
            previous.save(context);
        }
    }
}
