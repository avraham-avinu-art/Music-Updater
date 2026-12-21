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
        if(!done.await(8,TimeUnit.SECONDS))return null;
        return response.get();
    }
    private void dispatchJs(String script) {
        ins.runOnMainSync(()->web.evaluateJavascript(script,null));
    }
    private void startVisibleTimer(String listId) throws Exception {
        js("(() => { const list=document.getElementById("+JSONObject.quote(listId)+");"
            +"const start=performance.now(); window.qaFirstRowMs=null;"
            +"const observer=new MutationObserver(()=>{if(list.querySelector('.song-row')){"
            +"window.qaFirstRowMs=Math.round(performance.now()-start);observer.disconnect();}});"
            +"observer.observe(list,{childList:true,subtree:true});})()");
    }
    private void reportVisibleTimer(String screen,long started) throws Exception {
        String first=js("window.qaFirstRowMs");
        android.util.Log.i("CatalogQA","VISIBLE_BENCH screen="+screen+" firstRowMs="+first
                +" terminalMs="+(SystemClock.elapsedRealtime()-started)+" pssKiB="+android.os.Debug.getPss());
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
        long until=SystemClock.elapsedRealtime()+60000;
        while(SystemClock.elapsedRealtime()<until) {
            if("true".equals(js(script)))return;
            SystemClock.sleep(150);
        }
        fail("WebView condition was not met: "+script);
    }
    private Store.SongPage awaitSearch(Store store,AppSettings settings,String key,boolean verifyUi) throws Exception {
        long until=SystemClock.elapsedRealtime()+60000;
        Store.SongPage page=null;
        while(SystemClock.elapsedRealtime()<until) {
            page=store.searchPage(settings,40);
            String status=page.info.optString("status");
            if(key.equals(page.info.optString("requestKey")) && !"running".equals(status) && !"idle".equals(status)
                    && !ManualUpdateService.isRequested() && !App.running) {
                assertEquals(page.info.toString(),"complete",status);
                assertTrue("Actual offline search must return visible rows",page.rows.length()>0);
                if(verifyUi) {
                    JSONObject first=page.rows.getJSONObject(0);
                    String title=first.optString("catalogTitle");if(title.isEmpty())title=first.getString("title");
                    awaitJs("Boolean(document.getElementById('music-search-list').textContent.includes("+JSONObject.quote(title)+"))");
                    awaitJs("!document.getElementById('music-search-status').textContent.includes("+JSONObject.quote(AppText.search_cancelled)+")");
                }
                return page;
            }
            SystemClock.sleep(100);
        }
        fail("Search did not finish through MainActivity and ManualUpdateService: "+(page==null?"":page.info));
        return null;
    }

    @Test public void searchButtonWorksOfflineWithNetworkChargingAndQuotaRestrictions() throws Exception {
        runOfflineSearch(true);
    }

    @Test public void foregroundServiceWorksOfflineWithNetworkChargingAndQuotaRestrictions() throws Exception {
        runOfflineSearch(false);
    }

    @Test public void homeRefreshButtonShowsArchiveAndExplainsOfflineState() throws Exception {
        awaitOffline();
        Store store=Store.get(context);
        AppSettings previous=AppSettings.load(context),settings=new AppSettings();
        settings.apply(previous.toJson());
        settings.sourceNigun=settings.sourceNews=settings.sourceShmil=true;
        settings.sourceBot=settings.driveEnabled=false;
        settings.autoEnabled=false;settings.wifiOnly=true;settings.chargingOnly=true;
        settings.continuousUpdates=false;settings.dateMode="range";
        settings.dateFrom="2026-10-12";settings.dateTo="2026-11-10";
        settings.includeUndated=false;settings.excludedTitleWords=new java.util.ArrayList<>();settings.maxFileMb=0;
        settings.generalQuotaMode="monthly";settings.generalMonthlyLimitMb=1;
        settings.save(context);
        Store.Reservation reserved=store.reserve(Integer.MAX_VALUE,settings);
        MainActivity activity=null;
        try {
            store.state("sync",new JSONObject().put("phase","idle").put("running",false).put("message","").toString());
            activity=(MainActivity)ins.startActivitySync(new Intent(context,MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_CLEAR_TASK));
            ins.waitForIdleSync();
            Field f=MainActivity.class.getDeclaredField("web");f.setAccessible(true);web=(WebView)f.get(activity);
            assertNotNull(web);
            awaitJs("document.documentElement.getAttribute('data-app-ready') === 'true' && !document.getElementById('screen-home').hidden && !document.querySelector('.home-refresh').disabled");
            String reason=UpdateConditions.blockedReason(context,settings,false);
            assertFalse(reason.isEmpty());
            long started=SystemClock.elapsedRealtime();
            startVisibleTimer("catalog-list");
            dispatchJs("document.querySelector('.home-refresh').click()");
            long until=SystemClock.elapsedRealtime()+60000;
            JSONObject state=null;
            while(SystemClock.elapsedRealtime()<until){
                state=new JSONObject(store.readState("sync","{}"));
                if("waiting".equals(state.optString("phase"))&&!App.running&&!ManualUpdateService.isRequested())break;
                SystemClock.sleep(100);
            }
            assertNotNull(state);
            assertEquals(state.toString(),"waiting",state.optString("phase"));
            assertTrue(state.optString("message").contains(reason));
            assertTrue(store.catalogSummary(settings).optInt("eligibleCount")>0);
            awaitJs("document.querySelectorAll('#catalog-list .catalog-row').length > 0");
            awaitJs("document.getElementById('hero-message').textContent.includes("+JSONObject.quote(reason)+")");
            assertEquals(0L,store.remainingGeneralBytes(settings));
            reportVisibleTimer("home",started);
            android.util.Log.i("CatalogQA","HOME UI offline eligible="+store.catalogSummary(settings).optInt("eligibleCount"));
        } finally {
            if(activity!=null){MainActivity shown=activity;ins.runOnMainSync(shown::finish);}
            store.refund(reserved,reserved.amount);previous.save(context);
        }
    }

    private void runOfflineSearch(boolean verifyUi) throws Exception {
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
            activity=(MainActivity)ins.startActivitySync(new Intent(context,MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_CLEAR_TASK));
            ins.waitForIdleSync();
            MainActivity shown=activity;
            java.util.concurrent.atomic.AtomicBoolean visible=new java.util.concurrent.atomic.AtomicBoolean();
            long focusDeadline=SystemClock.elapsedRealtime()+30000;
            do {
                ins.runOnMainSync(()->visible.set(shown.hasWindowFocus()&&!shown.isFinishing()&&!shown.isDestroyed()));
                if(visible.get())break;
                SystemClock.sleep(100);
            } while(SystemClock.elapsedRealtime()<focusDeadline);
            assertTrue("MainActivity must actually be foreground",visible.get());
            if(verifyUi) {
                Field f=MainActivity.class.getDeclaredField("web");f.setAccessible(true);web=(WebView)f.get(activity);
                assertNotNull(web);
                awaitJs("Boolean(window.Native && document.documentElement.getAttribute('data-app-ready') === 'true' && document.getElementById('music-search-submit') && document.querySelector('[data-tab=search]'))");
                dispatchJs("document.querySelector('[data-tab=search]').click()");
                awaitJs("!document.getElementById('screen-search').hidden && !document.getElementById('music-search-submit').disabled");
            }
            String q="\u05e0\u05d9\u05d2\u05d5\u05df";
            String key=SongSearch.parseRequest(new JSONObject().put("query",q));
            long started=SystemClock.elapsedRealtime();
            if(verifyUi)startVisibleTimer("music-search-list");
            if(verifyUi)dispatchJs("document.querySelector('[data-song-mode=name]').click(); document.getElementById('music-search-query').value="+JSONObject.quote(q)+"; document.getElementById('music-search-submit').click()");
            else assertTrue("Foreground service accepted offline name request",ManualUpdateService.start(activity,"search",key));
            Store.SongPage named=awaitSearch(store,settings,key,verifyUi);
            if(verifyUi)reportVisibleTimer("search",started);
            int expected=0;
            try(android.database.Cursor c=SearchArchive.get(context).getReadableDatabase()
                    .rawQuery("SELECT item FROM items WHERE source IN ('bot','shmil','news','nigun')",null)){
                while(c.moveToNext()){
                    Song item=Song.fromJson(new JSONObject(c.getString(0)));
                    if((" "+SongSearch.normalize(item.title+" "+item.artist)+" ").contains(" "+q+" "))expected++;
                }
            }
            assertTrue("The offline fixture must contain whole-word matches",expected>0);
            assertTrue("Missing whole-word results",named.info.optInt("rawTotal",named.info.getInt("total"))>=expected);
            android.util.Log.i("CatalogQA",(verifyUi?"UI":"SERVICE")+" offline name="+named.info.getInt("total")+" status="+named.info.optString("status"));

            if(verifyUi)awaitJs("!document.getElementById('music-search-submit').disabled");
            String range=SongSearch.parseRequest(new JSONObject().put("mode","dates").put("dateFrom","2026-10-12").put("dateTo","2026-11-10"));
            if(verifyUi)dispatchJs("document.querySelector('[data-song-mode=dates]').click(); document.getElementById('music-search-date-from').value='2026-10-12'; document.getElementById('music-search-date-to').value='2026-11-10'; document.getElementById('music-search-submit').click()");
            else assertTrue("Foreground service accepted offline date request",ManualUpdateService.start(activity,"search",range));
            Store.SongPage dates=awaitSearch(store,settings,range,verifyUi);
            assertEquals("All offline date matches",345,dates.info.optInt("rawTotal",dates.info.getInt("total")));
            assertEquals("Local searches consume no network allowance",before,store.remainingGeneralBytes(settings));
            assertFalse("No file-size network jobs are queued offline",SearchSizeResolver.info(range).optBoolean("active"));
            android.util.Log.i("CatalogQA",(verifyUi?"UI":"SERVICE")+" offline date="+dates.info.getInt("total")+" status="+dates.info.optString("status"));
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
