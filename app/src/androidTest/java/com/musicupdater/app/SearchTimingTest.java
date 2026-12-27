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
        NetworkCapabilities caps=cm.getNetworkCapabilities(cm.getActiveNetwork());
        assertEquals("online".equals(mode),caps!=null&&caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET));
        Store store=Store.get(context);
        store.clearSearch();
        MainActivity a=(MainActivity)ins.startActivitySync(new Intent(context,MainActivity.class)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_CLEAR_TASK));
        try{
            click(a,AppText.search_title);
            EditText q=(EditText)view(a,x->x instanceof EditText);
            ins.runOnMainSync(()->q.setText("ניגון"));
            ins.waitForIdleSync();
            View start=view(a,x->"search-start-action".equals(x.getTag()));
            ListView list=(ListView)view(a,x->x instanceof ListView);
            long[] times=new long[2];
            java.util.concurrent.CountDownLatch frame=new java.util.concurrent.CountDownLatch(1);
            ins.runOnMainSync(()->{
                assertTrue(list.isHardwareAccelerated());
                list.getViewTreeObserver().addOnPreDrawListener(new android.view.ViewTreeObserver.OnPreDrawListener(){
                    public boolean onPreDraw(){
                        int index=list.getHeaderViewsCount()-list.getFirstVisiblePosition();
                        View row=list.getChildAt(index);
                        if(list.getCount()>list.getHeaderViewsCount()+list.getFooterViewsCount()&&row!=null&&row.getGlobalVisibleRect(new android.graphics.Rect())){
                            list.getViewTreeObserver().removeOnPreDrawListener(this);
                            list.getViewTreeObserver().registerFrameCommitCallback(()->{
                                times[1]=SystemClock.elapsedRealtime();frame.countDown();
                            });
                        }
                        return true;
                    }
                });
                times[0]=SystemClock.elapsedRealtime();
                assertTrue(start.performClick());
            });
            assertTrue("No visible first row",frame.await(120,java.util.concurrent.TimeUnit.SECONDS));
            android.util.Log.i("NativeQA",mode+" firstFrameMs="+(times[1]-times[0]));
            while(!Arrays.asList("complete","partial").contains(store.nativeSearchState().optString("status"))){
                assertTrue("Search timeout",SystemClock.elapsedRealtime()-times[0]<180000);
                SystemClock.sleep(50);
            }
            android.util.Log.i("NativeQA",mode+" status="+store.nativeSearchState().optString("status")+" completedByMs="+(SystemClock.elapsedRealtime()-times[0]));
        }finally{ins.runOnMainSync(a::finish);}
    }
}
