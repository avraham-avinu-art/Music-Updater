package com.musicupdater.app;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.ListAdapter;
import android.widget.HeaderViewListAdapter;
import android.widget.TextView;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public final class NativeRuntimeInstrumentedTest {
    @Test public void modifiedDatesAndCompressedFilesUseActualMetadata() throws Exception {
        JSONObject row=new JSONObject().put("date",1796119200000L).put("source","bot").put("dateKind","drive-created");
        String day=NativeUi.resultDetails(row);
        assertFalse(day.isEmpty());
        assertEquals(day,NativeUi.resultDetails(row.put("dateKind","drive-modified")));
        row.put("mime","application/zip").put("size",1012956288L).put("durationMs",185000L);
        assertEquals("ZIP",NativeUi.archiveType(row));
        assertTrue(NativeUi.resultDetails(row).contains("ZIP"));
        assertFalse(NativeUi.resultDetails(row).contains("3:05"));
    }
    @Test public void boundedPhonePagesPreserveDesktopCapacity() {
        assertEquals(24,NativeUi.libraryPageForViewport(393,780));
        assertEquals(NativeUi.LIBRARY_PAGE,NativeUi.libraryPageForViewport(800,780));
        assertEquals(NativeUi.LIBRARY_PAGE,NativeUi.libraryPageForViewport(393,1000));
    }

    private final Instrumentation ins=InstrumentationRegistry.getInstrumentation();
    private final Context context=ins.getTargetContext();

    @Test public void pagedSearchMatchesExistingResults() throws Exception {
        try(StoreTestFixture fixture=new StoreTestFixture("native-page")) {
            Store store=fixture.open();AppSettings settings=new AppSettings();
            String key=SongSearch.parseRequest(new JSONObject().put("query","NativeFixture"));
            ArrayList<Song> items=new ArrayList<>();
            for(int i=0;i<513;i++){
                Song s=new Song();s.id="news:native-"+i;s.source="news";
                s.title="NativeFixture "+i;s.artist="Artist "+i;
                s.url="https://example.com/audio/"+i+".mp3";s.date=1770000000000L+i;
                s.size=2000000+i;s.durationMs=100000+i;items.add(s);
            }
            store.beginSearch(key);
            store.mergeSearchResults(key,items,new JSONArray().put(new JSONObject().put("id","news").put("status","ok")));
            for(int size:new int[]{20,30,40,50}){
                Store.SongPage a=store.nativeSearchPage(settings,0,"relevance",size);
                Store.SongPage b=store.nativeSearchPage(settings,size,"relevance",size);
                assertEquals(size,a.rows.length());assertEquals(size,b.rows.length());
                assertNotEquals(a.rows.getJSONObject(size-1).getString("id"),b.rows.getJSONObject(0).getString("id"));
            }
            for(String sort:new String[]{"relevance","title","artist","newest","smallest","longest"}){
                Store.SongPage full=store.searchPage(settings,5000,sort);
                assertEquals(513,full.info.optInt("total"));
                HashSet<String> seen=new HashSet<>();
                for(int at=0;at<513;at+=40){
                    Store.SongPage page=store.nativeSearchPage(settings,at,sort);
                    assertTrue(page.rows.length()<=40);
                    assertEquals(at,page.info.optInt("offset"));
                    assertEquals(513,page.info.optInt("total"));
                    for(int j=0;j<page.rows.length();j++){
                        String id=page.rows.getJSONObject(j).getString("id");
                        assertEquals(full.rows.getJSONObject(at+j).getString("id"),id);
                        assertTrue(seen.add(id));
                    }
                }
                assertEquals(513,seen.size());
                seen.clear();
                for(int at=0;at<513;at+=NativeUi.SEARCH_PAGE){
                    Store.SongPage page=store.nativeSearchPage(settings,at,sort,NativeUi.SEARCH_PAGE);
                    assertEquals(NativeUi.SEARCH_PAGE,page.info.optInt("limit"));
                    assertTrue(page.rows.length()<=NativeUi.SEARCH_PAGE);
                    for(int j=0;j<page.rows.length();j++){
                        String id=page.rows.getJSONObject(j).getString("id");
                        assertEquals(full.rows.getJSONObject(at+j).getString("id"),id);
                        assertTrue(seen.add(id));
                    }
                }
                assertEquals(513,seen.size());
            }
        }
    }

    @Test public void representativeIndexAndCompletionWatermarksPreserveAlternatives() throws Exception {
        try(StoreTestFixture fixture=new StoreTestFixture("native-group")){
            Store store=fixture.open();AppSettings settings=new AppSettings();
            String key="Native Group";
            Song a=new Song();a.id="news:group-a";a.source="news";a.title="Native Group";a.artist="Fixture Artist";a.url="https://example.com/a.mp3";a.durationMs=120000;
            Song b=Song.fromJson(a.toJson());b.id="shmil:group-b";b.source="shmil";b.url="https://example.com/b.mp3";
            CatalogAnalysis.prepare(a);CatalogAnalysis.prepare(b);
            store.beginSearch(key);
            store.mergeSearchResults(key,Arrays.asList(a,b),new JSONArray().put(new JSONObject().put("id","news").put("status","ok")).put(new JSONObject().put("id","shmil").put("status","ok")));
            Store.SongPage old=store.searchPage(settings,40,"relevance");
            Store.SongPage page=store.nativeSearchPage(settings,0,"relevance");
            assertEquals(old.info.getInt("total"),page.info.getInt("total"));
            assertEquals(1,page.rows.length());JSONObject first=page.rows.getJSONObject(0);
            String id=first.getString("id");assertEquals(old.rows.getJSONObject(0).getString("id"),id);
            assertEquals(1,first.getInt("catalogAlternativeCount"));assertFalse(first.has("catalogAlternatives"));
            Store.SongPage alternatives=store.nativeSearchAlternatives(settings,key,id,0);
            assertEquals(1,alternatives.rows.length());
            assertEquals(old.rows.getJSONObject(0).getJSONArray("catalogAlternatives").getJSONObject(0).getString("id"),alternatives.rows.getJSONObject(0).getString("id"));
            Map<String,Long> selection=new HashMap<>();selection.put(id,0L);
            long handled=store.markSearchHandled(id);
            assertTrue(store.nativeHandledSelections(key,selection).contains(id));
            selection.put(id,handled);
            assertFalse(store.nativeHandledSelections(key,selection).contains(id));
            store.clearSearch();
            assertEquals(0,store.nativeSearchPage(settings,0,"relevance").rows.length());
        }
    }

    @Test public void largeHistoryPageDoesNotMaterializeEntireLibrary() throws Exception {
        try(StoreTestFixture fixture=new StoreTestFixture("native-history")) {
            Store store=fixture.open();AppSettings settings=new AppSettings();
            android.database.sqlite.SQLiteDatabase db=store.getWritableDatabase();
            db.beginTransaction();
            try{
                for(int i=0;i<12000;i++){
                    Song s=new Song();s.id="news:history-"+i;s.source="news";s.title="History "+i;s.artist="Fixture";
                    s.url="https://example.com/"+i+".mp3";
                    android.content.ContentValues v=new android.content.ContentValues();
                    v.put("id",s.id);v.put("source",s.source);v.put("json",s.toJson().toString());v.put("status","downloaded");
                    v.put("updated",i+1);v.put("downloaded_at",i+1);v.put("library_visible",1);v.put("catalog_active",0);
                    db.insertOrThrow("songs",null,v);
                }
                db.setTransactionSuccessful();
            }finally{db.endTransaction();}
            Store.SongPage first=store.nativeSongPage(true,settings,"",0);
            Store.SongPage last=store.nativeSongPage(true,settings,"",11960);
            assertEquals(12000,first.info.getInt("total"));assertEquals(40,first.rows.length());
            assertEquals(40,last.rows.length());assertFalse(last.info.getBoolean("hasMore"));
            Store.SongPage boundedFirst=store.nativeSongPage(true,settings,"",0,NativeUi.LIBRARY_PAGE);
            Store.SongPage boundedNext=store.nativeSongPage(true,settings,"",NativeUi.LIBRARY_PAGE,NativeUi.LIBRARY_PAGE);
            Store.SongPage boundedLast=store.nativeSongPage(true,settings,"",12000-NativeUi.LIBRARY_PAGE,NativeUi.LIBRARY_PAGE);
            assertEquals(12000,boundedFirst.info.getInt("total"));
            assertEquals(NativeUi.LIBRARY_PAGE,boundedFirst.rows.length());
            assertEquals(NativeUi.LIBRARY_PAGE,boundedNext.rows.length());
            java.util.HashSet<String> boundedIds=new java.util.HashSet<>();
            for(int i=0;i<boundedFirst.rows.length();i++)assertTrue(boundedIds.add(boundedFirst.rows.getJSONObject(i).getString("id")));
            for(int i=0;i<boundedNext.rows.length();i++)assertTrue(boundedIds.add(boundedNext.rows.getJSONObject(i).getString("id")));
            assertEquals(NativeUi.LIBRARY_PAGE,boundedLast.rows.length());assertFalse(boundedLast.info.getBoolean("hasMore"));
            assertEquals("news:history-11999",first.rows.getJSONObject(0).getString("id"));
            assertEquals("news:history-0",last.rows.getJSONObject(39).getString("id"));
        }
    }

    private View find(View v,Predicate<View> match){
        if(match.test(v))return v;
        if(v instanceof ViewGroup){ViewGroup g=(ViewGroup)v;for(int i=0;i<g.getChildCount();i++){View found=find(g.getChildAt(i),match);if(found!=null)return found;}}
        return null;
    }
    private View view(MainActivity a,Predicate<View> predicate) {
        AtomicReference<View> ref=new AtomicReference<>();
        ins.runOnMainSync(()->ref.set(find(a.getWindow().getDecorView(),predicate)));
        return ref.get();
    }
    private void click(MainActivity a,String label) {
        long deadline=SystemClock.elapsedRealtime()+15000;
        do{
            View v=view(a,x->x instanceof Button && (label.equals(((Button)x).getText().toString())||label.equals(x.getContentDescription())) && x.isEnabled() && x.isShown());
            if(v!=null){ins.runOnMainSync(v::performClick);return;}
            SystemClock.sleep(100);
        }while(SystemClock.elapsedRealtime()<deadline);
        fail("Enabled button not found: "+label);
    }
    private int listCount(MainActivity a){
        AtomicReference<Integer> count=new AtomicReference<>(0);
        ins.runOnMainSync(()->{
            View v=find(a.getWindow().getDecorView(),x->x instanceof ListView);
            if(v==null)return;
            ListAdapter adapter=((ListView)v).getAdapter();
            if(adapter instanceof HeaderViewListAdapter)
                adapter=((HeaderViewListAdapter)adapter).getWrappedAdapter();
            count.set(adapter.getCount());
        });
        return count.get();
    }
    private void waitRows(MainActivity a,int count) {
        long deadline=SystemClock.elapsedRealtime()+120000;
        do{if(listCount(a)==count)return;SystemClock.sleep(100);}while(SystemClock.elapsedRealtime()<deadline);
        fail("Expected "+count+" native rows; got "+listCount(a));
    }
    private void awaitOffline(){
        ConnectivityManager cm=context.getSystemService(ConnectivityManager.class);
        long deadline=SystemClock.elapsedRealtime()+20000;
        do{NetworkCapabilities caps=cm.getNetworkCapabilities(cm.getActiveNetwork());if(caps==null||!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET))return;SystemClock.sleep(200);}while(SystemClock.elapsedRealtime()<deadline);
        fail("Device still online");
    }


    private boolean idle(){return !ManualUpdateService.isRequested()&&!App.running&&!App.SYNC_LOCK.isLocked();}
    private void awaitIdle(long timeout){
        long deadline=SystemClock.elapsedRealtime()+timeout;
        do{if(idle())return;SystemClock.sleep(50);}while(SystemClock.elapsedRealtime()<deadline);
        fail("Operation did not release its session lock");
    }
    @Test public void homeShowsLocalArchiveWhenOfflineEvenWithQuotaExhausted() throws Exception {
        awaitOffline();
        Store store=Store.get(context);
        AppSettings prior=AppSettings.load(context),settings=AppSettings.load(context);
        settings.sourceNigun=settings.sourceNews=settings.sourceShmil=true;
        settings.sourceBot=settings.driveEnabled=false;settings.autoEnabled=false;
        settings.continuousUpdates=false;settings.dateMode="range";settings.dateFrom="2026-10-12";settings.dateTo="2026-11-10";
        settings.includeUndated=false;settings.excludedTitleWords=new ArrayList<>();settings.maxFileMb=0;
        settings.generalQuotaMode="monthly";settings.generalMonthlyLimitMb=1;
        settings.save(context);
        Store.Reservation reserved=store.reserve(Integer.MAX_VALUE,settings);
        MainActivity activity=null;
        try{
            store.state("sync",new JSONObject().put("phase","idle").put("running",false).toString());
            activity=(MainActivity)ins.startActivitySync(new Intent(context,MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_CLEAR_TASK));
            String priorRefresh=store.readState("lastRefresh","0");
            long start=SystemClock.elapsedRealtime();
            click(activity,AppText.home_refresh_accessibility);
            long end=start+90000;
            boolean done=false;
            while(SystemClock.elapsedRealtime()<end){
                JSONObject state=new JSONObject(store.readState("sync","{}"));
                if("waiting".equals(state.optString("phase"))&&idle()&&listCount(activity)>0){
                    assertTrue(state.toString(),state.optString("message").contains(UpdateConditions.blockedReason(context,settings,false)));
                    done=true;break;
                }
                SystemClock.sleep(100);
            }
            assertTrue("Offline home list not published",done);
            assertEquals(priorRefresh,store.readState("lastRefresh","0"));
            assertEquals(0L,store.remainingGeneralBytes(settings));
            assertTrue(listCount(activity)<=40);
            android.util.Log.i("NativeQA","offline-home rows="+listCount(activity)+" elapsedMs="+(SystemClock.elapsedRealtime()-start));
        }finally{
            ManualUpdateService.cancel(context);awaitIdle(15000);
            if(activity!=null){MainActivity a=activity;ins.runOnMainSync(a::finish);}
            store.refund(reserved,reserved.amount);prior.save(context);
        }
    }

    @Test public void cancelledSearchReleasesSessionAndNextSearchWorks() throws Exception {
        awaitOffline();
        Store store=Store.get(context);
        AppSettings prior=AppSettings.load(context),settings=AppSettings.load(context);
        settings.sourceNigun=settings.sourceNews=settings.sourceShmil=true;
        settings.sourceBot=settings.driveEnabled=false;settings.autoEnabled=false;settings.lookupSearchSizes=false;settings.searchRetention="keep";
        settings.save(context);
        MainActivity activity=null;
        try{
            store.clearSearch();
            activity=(MainActivity)ins.startActivitySync(new Intent(context,MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_CLEAR_TASK));
            final MainActivity a=activity;
            click(a,"חיפוש");
            JSONObject wide=new JSONObject().put("mode","dates").put("dateFrom","2015-02-01").put("dateTo","2026-12-02");
            // A stop queued immediately after a start must prevent late admission.
            ins.runOnMainSync(()->{a.nativeCommand("searchSongs",wide);a.nativeCommand("stopSearch",new JSONObject());});
            SystemClock.sleep(1000);awaitIdle(15000);SystemClock.sleep(500);
            assertTrue("Search began after stop",idle());
            assertFalse("running".equals(store.nativeSearchState().optString("status")));
            store.clearSearch();
            ins.runOnMainSync(()->a.nativeCommand("searchSongs",wide));
            long deadline=SystemClock.elapsedRealtime()+15000;
            while(!ManualUpdateService.isSearchRequested()&&SystemClock.elapsedRealtime()<deadline)SystemClock.sleep(20);
            assertTrue("Broad request was not admitted",ManualUpdateService.isSearchRequested());
            long start=SystemClock.elapsedRealtime();
            ins.runOnMainSync(()->a.nativeCommand("stopSearch",new JSONObject()));
            awaitIdle(15000);
            assertFalse("running".equals(store.nativeSearchState().optString("status")));
            assertFalse(SearchSizeResolver.info(store.searchQuery()).optBoolean("active"));
            android.util.Log.i("NativeQA","cancelled broad search elapsedMs="+(SystemClock.elapsedRealtime()-start));
            ins.runOnMainSync(()->a.nativeCommand("clearSearch",new JSONObject()));
            long cleared=SystemClock.elapsedRealtime()+10000;
            while(store.searchResultCount()!=0&&SystemClock.elapsedRealtime()<cleared)SystemClock.sleep(50);
            assertEquals(0,store.searchResultCount());
            JSONObject next=new JSONObject().put("mode","name").put("query","ניגון");
            ins.runOnMainSync(()->a.nativeCommand("searchSongs",next));
            waitRows(a,NativeUi.SEARCH_PAGE);awaitIdle(15000);
            assertTrue(store.searchResultCount()>40);
            assertEquals("complete",store.nativeSearchState().optString("status"));
        }finally{
            ManualUpdateService.cancelSearch(context);SearchSizeResolver.cancelCurrent();awaitIdle(15000);
            if(activity!=null){MainActivity a=activity;ins.runOnMainSync(a::finish);}
            prior.save(context);
        }
    }

    @Test public void actualNativeUiSearchesOfflineAndPagesRealCatalog() throws Exception {
        assertTrue(BuildConfig.NATIVE_UI);
        awaitOffline();
        AppSettings settings=AppSettings.load(context),previous=AppSettings.load(context);
        settings.sourceNews=settings.sourceNigun=settings.sourceShmil=settings.sourceBot=true;
        settings.driveEnabled=false;settings.autoEnabled=false;settings.wifiOnly=true;settings.chargingOnly=true;
        settings.lookupSearchSizes=false;settings.searchRetention="keep";settings.save(context);
        Store store=Store.get(context);MainActivity activity=null;
        try {
            store.clearSearch();
            activity=(MainActivity)ins.startActivitySync(new Intent(context,MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_CLEAR_TASK));
            assertNull(view(activity,v->v instanceof android.webkit.WebView));
            click(activity,"חיפוש");
            View query=view(activity,v->v instanceof EditText);
            assertNotNull(query);
            ins.runOnMainSync(()->((EditText)query).setText("ניגון"));
            click(activity,AppText.search_start);waitRows(activity,NativeUi.SEARCH_PAGE);
            // The first page is published incrementally. Verify the terminal
            // state before comparing membership and page order.
            long searchDeadline=SystemClock.elapsedRealtime()+120000;
            while(SystemClock.elapsedRealtime()<searchDeadline){
                JSONObject state=store.nativeSearchState();
                if("complete".equals(state.optString("status"))&&idle())break;
                if(!"running".equals(state.optString("status"))&&idle()){
                    assertEquals(state.toString(),"complete",state.optString("status"));break;
                }
                SystemClock.sleep(100);
            }
            assertEquals("Offline search did not finish: "+store.nativeSearchState(),"complete",store.nativeSearchState().optString("status"));
            assertTrue("Offline search retained its session lock",idle());
            waitRows(activity,NativeUi.SEARCH_PAGE);
            Store.SongPage first=store.nativeSearchPage(settings,0,"relevance",NativeUi.SEARCH_PAGE);
            assertEquals(NativeUi.SEARCH_PAGE,first.rows.length());
            assertTrue(first.info.toString(),first.info.getInt("total")>NativeUi.SEARCH_PAGE);
            assertEquals("complete",first.info.optString("status"));
            Store.SongPage second=store.nativeSearchPage(settings,NativeUi.SEARCH_PAGE,"relevance",NativeUi.SEARCH_PAGE);
            assertTrue(second.rows.length()>0);
            String expected=second.rows.getJSONObject(0).getString("id");
            click(activity,"הצגת תוצאות נוספות");
            long until=SystemClock.elapsedRealtime()+20000;
            boolean matched=false;
            while(SystemClock.elapsedRealtime()<until){
                AtomicReference<String> identity=new AtomicReference<>("");
                MainActivity current=activity;
                ins.runOnMainSync(()->{
                    View list=find(current.getWindow().getDecorView(),v->"bounded-results-list".equals(v.getTag()));
                    if(list instanceof ListView){
                        ListAdapter adapter=((ListView)list).getAdapter();
                        if(adapter.getCount()>0&&adapter.getItem(0) instanceof JSONObject)
                            identity.set(((JSONObject)adapter.getItem(0)).optString("id"));
                    }
                });
                if(expected.equals(identity.get())){matched=true;break;}
                SystemClock.sleep(100);
            }
            assertTrue("Actual next page identity did not match the store",matched);
            click(activity,"ראשי");click(activity,"ספרייה");click(activity,"יומן");click(activity,"מקורות");click(activity,"הגדרות");click(activity,"חיפוש");
            waitRows(activity,NativeUi.SEARCH_PAGE);
            assertNull(view(activity,v->v instanceof android.webkit.WebView));
            android.util.Log.i("NativeQA","actual offline result count="+first.info.getInt("total"));
        }finally{
            ManualUpdateService.cancelSearch(context);SearchSizeResolver.cancelCurrent();
            if(activity!=null){MainActivity a=activity;ins.runOnMainSync(a::finish);}
            previous.save(context);
        }
    }
}
