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
public class SearchTimingTest {
    private final Instrumentation ins=InstrumentationRegistry.getInstrumentation();
    private final Context context=ins.getTargetContext();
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
    @Test public void visibleFrame() throws Exception {
        String mode=InstrumentationRegistry.getArguments().getString("timing");
        org.junit.Assume.assumeTrue(mode!=null);
        ConnectivityManager cm=context.getSystemService(ConnectivityManager.class);
        long readyUntil=SystemClock.elapsedRealtime()+60000;
        boolean online;
        do{
            NetworkCapabilities caps=cm.getNetworkCapabilities(cm.getActiveNetwork());
            online=caps!=null&&caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    &&caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
            if("online".equals(mode)?online:caps==null)break;
            SystemClock.sleep(250);
        }while(SystemClock.elapsedRealtime()<readyUntil);
        if("online".equals(mode))assertTrue("Network unavailable before search",online);
        else assertNull(cm.getActiveNetwork());
        Store store=Store.get(context);
        App.prepareData(context);
        store.clearSearch();
        MainActivity a=(MainActivity)ins.startActivitySync(new Intent(context,MainActivity.class)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_CLEAR_TASK));
        try{
            long windowDeadline=SystemClock.elapsedRealtime()+15000;
            while(!a.hasWindowFocus()&&SystemClock.elapsedRealtime()<windowDeadline)SystemClock.sleep(100);
            assertTrue("Search screen obscured by another window",a.hasWindowFocus());
            click(a,AppText.search_title);
            ins.waitForIdleSync();
            EditText q=(EditText)view(a,x->x instanceof EditText);
            ins.runOnMainSync(()->q.setText("ניגון"));
            ins.waitForIdleSync();
            View start=view(a,x->"search-start-action".equals(x.getTag()));
            View decor=a.getWindow().getDecorView();
            long[] times=new long[2];
            java.util.concurrent.CountDownLatch frame=new java.util.concurrent.CountDownLatch(1);
            ins.runOnMainSync(()->{
                assertTrue(decor.isHardwareAccelerated());
                assertTrue(start.isAttachedToWindow()&&start.isEnabled()&&start.isShown());
                assertEquals("ניגון",q.getText().toString());
                decor.getViewTreeObserver().addOnPreDrawListener(new android.view.ViewTreeObserver.OnPreDrawListener(){
                    public boolean onPreDraw(){
                        ListView list=(ListView)find(decor,x->x instanceof ListView && x.isShown());
                        if(list==null)return true;
                        int index=list.getHeaderViewsCount()-list.getFirstVisiblePosition();
                        View row=list.getChildAt(index);
                        if(list.getCount()>list.getHeaderViewsCount()+list.getFooterViewsCount()&&row!=null&&row.getGlobalVisibleRect(new android.graphics.Rect())){
                            decor.getViewTreeObserver().removeOnPreDrawListener(this);
                            decor.getViewTreeObserver().registerFrameCommitCallback(()->{
                                times[1]=SystemClock.elapsedRealtime();frame.countDown();
                            });
                        }
                        return true;
                    }
                });
                times[0]=SystemClock.elapsedRealtime();
                assertTrue(start.performClick());
            });
            for(int i=0;i<24 && !frame.await(5,java.util.concurrent.TimeUnit.SECONDS);i++){
                String state=store.nativeSearchState().toString();
                ins.runOnMainSync(()->{
                    ListView list=(ListView)find(decor,x->x instanceof ListView);
                    android.util.Log.i("NativeQA",mode+" "+state+" list="+(list==null?"absent":list.getCount()+" visible="+list.isShown()+" y="+list.getTop()+" height="+list.getHeight()));
                });
            }
            assertEquals("No visible first row",0,frame.getCount());
            android.util.Log.i("NativeQA",mode+" firstFrameMs="+(times[1]-times[0]));
            long reportAt=times[0];
            while(!Arrays.asList("complete","partial").contains(store.nativeSearchState().optString("status"))){
                String status=store.nativeSearchState().optString("status");
                assertFalse("Unexpected search state "+status,Arrays.asList("error","cancelled").contains(status));
                if(SystemClock.elapsedRealtime()>=reportAt){
                    android.util.Log.i("NativeQA",mode+" progress="+store.nativeSearchState()+" sources="+store.searchSourceStates());
                    reportAt=SystemClock.elapsedRealtime()+10000;
                }
                assertTrue("Search timeout",SystemClock.elapsedRealtime()-times[0]<180000);
                SystemClock.sleep(50);
            }
            android.util.Log.i("NativeQA",mode+" status="+store.nativeSearchState().optString("status")+" sources="+store.searchSourceStates()+" completedByMs="+(SystemClock.elapsedRealtime()-times[0]));
        }finally{ins.runOnMainSync(a::finish);}
    }
}
