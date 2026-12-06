package com.musicupdater.app;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

/** Offline manual home refresh and update must prepare the eligible list
 * before evaluating the conditions required for a network transfer. */
@RunWith(AndroidJUnit4.class)
public final class OfflineHomeInstrumentedTest {
    @Test public void localHomeCatalogSurvivesOfflineAndExhaustedQuota() throws Exception {
        Context context=InstrumentationRegistry.getInstrumentation().getTargetContext();
        ConnectivityManager cm=context.getSystemService(ConnectivityManager.class);
        NetworkCapabilities caps=cm.getNetworkCapabilities(cm.getActiveNetwork());
        assertTrue(caps==null||!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET));
        AppSettings previous=AppSettings.load(context),s=new AppSettings();
        s.apply(previous.toJson());s.sourceNigun=s.sourceNews=s.sourceShmil=true;s.sourceBot=s.driveEnabled=false;
        s.autoEnabled=false;s.chargingOnly=true;s.wifiOnly=true;s.continuousUpdates=false;
        s.dateMode="range";s.dateFrom="2026-10-12";s.dateTo="2026-11-10";s.includeUndated=false;
        s.generalQuotaMode="monthly";s.generalMonthlyLimitMb=1;s.excludedTitleWords=new java.util.ArrayList<>();s.maxFileMb=0;
        s.save(context);
        Store store=Store.get(context);
        Store.Reservation reserved=store.reserve(Integer.MAX_VALUE,s);
        try {
            assertEquals(0L,store.remainingGeneralBytes(s));
            String oldRefresh=store.readState("lastRefresh","0");
            String preparedAt=null;
            // Repeated refresh AND update requests must not restart a local
            // scan, even though the application remains offline.
            for(String mode:new String[]{"refresh","refresh","sync","refresh","sync"}) {
                assertEquals(SyncSession.Outcome.SUCCESS,new SyncSession(context,mode,"",()->false,null).run());
                JSONObject info=store.catalogSummary(s),state=new JSONObject(store.readState("sync","{}"));
                assertEquals(state.toString(),"waiting",state.optString("phase"));
                assertTrue(state.toString(),state.optString("message").contains(UpdateConditions.blockedReason(context,s,false)));
                assertTrue("Expected visible eligible home rows",info.optInt("eligibleCount")>0);
                assertEquals("Offline work never reports a live refresh",oldRefresh,store.readState("lastRefresh","0"));
                assertEquals("Offline catalog must not be marked freshly checked","0",store.readState("preparedCatalogLiveAt","0"));
                assertFalse("Offline catalog is not live-fresh",SyncSession.preparedCatalogIsFresh(store,s,System.currentTimeMillis()));
                assertTrue("Offline results must remain prepared for download",SyncSession.hasPreparedCatalog(store,s));
                String at=store.readState("preparedCatalogAt","0");
                if(preparedAt==null){assertTrue(Long.parseLong(at)>0);preparedAt=at;}
                else assertEquals("Repeated offline actions must not re-prepare an unchanged local list",preparedAt,at);
                assertEquals("No network consumed",0L,store.remainingGeneralBytes(s));
                android.util.Log.i("CatalogQA","HOME offline "+mode+" eligible="+info.optInt("eligibleCount")+" status="+state.optString("phase"));
            }
            for(String mode:new String[]{"refresh","sync","refresh","sync"}){
                assertTrue("Prepared offline list must be handled before starting a service",SyncSession.reuseBlockedPreparedCatalog(context,mode));
                assertFalse("No foreground service should be reserved",ManualUpdateService.isRequested());
                assertFalse(App.running);
                assertEquals(preparedAt,store.readState("preparedCatalogAt","0"));
                assertEquals(oldRefresh,store.readState("lastRefresh","0"));
            }
            assertFalse("Local indexing has its own admission path",SyncSession.reuseBlockedPreparedCatalog(context,"index"));
            SourceRepository.Result local=new SourceRepository(context,s,()->false).loadForUpdate(rows->{});
            assertFalse("No provider should be attempted with no route",local.networkAttempted);
            assertTrue("Offline run must not discover any live IDs",local.liveIds.isEmpty());
        } finally {store.refund(reserved,reserved.amount);previous.save(context);}
    }
}
