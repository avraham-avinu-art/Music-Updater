package com.musicupdater.app;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.SystemClock;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.TextView;
import android.widget.EditText;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public final class ResponsiveNativeInstrumentedTest {
    private final Instrumentation ins=InstrumentationRegistry.getInstrumentation();
    private final Context context=ins.getTargetContext();
    private static final String[] NAV={AppText.main_home,AppText.search_title,AppText.main_library,AppText.journal_title,AppText.main_sources_2,AppText.settings_title};
    private static final String[] DETAILS={AppText.settings_schedule_title,AppText.traffic_settings_title,AppText.filters_settings_title,AppText.settings_storage_title,AppText.settings_appearance_title};
    private static View find(View v,Predicate<View> pred){
        if(v.isShown()&&pred.test(v))return v;
        if(v instanceof ViewGroup){ViewGroup g=(ViewGroup)v;for(int i=0;i<g.getChildCount();i++){View hit=find(g.getChildAt(i),pred);if(hit!=null)return hit;}}
        return null;
    }
    private View waitView(MainActivity a,Predicate<View> pred){
        long until=SystemClock.elapsedRealtime()+20000;
        do{
            AtomicReference<View> hit=new AtomicReference<>();
            ins.runOnMainSync(()->hit.set(find(a.getWindow().getDecorView(),pred)));
            if(hit.get()!=null)return hit.get();
            SystemClock.sleep(100);
        }while(SystemClock.elapsedRealtime()<until);
        fail("Expected visible control not found");return null;
    }
    private static boolean label(View v,String text){return v instanceof TextView&&text.contentEquals(((TextView)v).getText())||v.getContentDescription()!=null&&text.contentEquals(v.getContentDescription());}
    private void open(MainActivity a,String text,boolean nav){
        View v=waitView(a,x->label(x,text)&&(!nav||x instanceof Button));
        ins.runOnMainSync(()->{
            View target=v;
            while(!target.isClickable()&&target.getParent() instanceof View)target=(View)target.getParent();
            assertTrue("Not clickable: "+text,target.isClickable()&&target.isEnabled());
            target.requestRectangleOnScreen(new Rect(0,0,target.getWidth(),target.getHeight()),true);
            assertTrue("Click rejected: "+text,target.performClick());
        });
        ins.waitForIdleSync();SystemClock.sleep(500);
    }
    private void checkNav(MainActivity a){
        ins.runOnMainSync(()->{
            View root=a.getWindow().getDecorView();
            assertNull(find(root,v->v instanceof android.webkit.WebView));
            for(String name:NAV){
                View view=find(root,v->v instanceof Button&&name.contentEquals(((Button)v).getText()));
                assertNotNull("Missing navigation: "+name,view);
                Button b=(Button)view;
                Rect visible=new Rect();
                assertTrue("Hidden navigation: "+name,b.getGlobalVisibleRect(visible));
                assertTrue("Navigation clipped horizontally: "+name,visible.width()+2>=b.getWidth());
                assertTrue("Navigation clipped vertically: "+name,visible.height()+2>=b.getHeight());
                assertNotNull("No text layout: "+name,b.getLayout());
                int lines=b.getLayout().getLineCount();
                assertTrue("Navigation text incomplete: "+name,lines>0&&b.getLayout().getLineEnd(lines-1)>=b.getText().length());
                for(int i=0;i<lines;i++)assertEquals("Ellipsized navigation: "+name,0,b.getLayout().getEllipsisCount(i));
            }
        });
    }
    private void capture(MainActivity a,File dir,String name) throws Exception {
        checkNav(a);
        Bitmap bitmap=ins.getUiAutomation().takeScreenshot();
        assertNotNull("Screenshot unavailable",bitmap);
        try(FileOutputStream out=new FileOutputStream(new File(dir,name+".png"))){assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG,100,out));}
        bitmap.recycle();
    }
    private void verifyOffline() {
        ConnectivityManager connectivity=(ConnectivityManager)context.getSystemService(Context.CONNECTIVITY_SERVICE);
        assertNotNull("ConnectivityManager unavailable",connectivity);
        long until=SystemClock.elapsedRealtime()+30000;
        do {
            NetworkInfo active=connectivity.getActiveNetworkInfo();
            if(active==null||!active.isConnected())return;
            SystemClock.sleep(500);
        }while(SystemClock.elapsedRealtime()<until);
        fail("Actual app network remained connected after offline setup");
    }
    @Test public void nativeScreensAdaptToRealWindowAndTextScale() throws Exception {
        assertTrue(BuildConfig.NATIVE_UI);
        verifyOffline();
        Bundle args=InstrumentationRegistry.getArguments();
        int width=Integer.parseInt(args.getString("widthDp","393"));
        boolean landscape=Boolean.parseBoolean(args.getString("landscape","false"));
        AppSettings previous=AppSettings.load(context),settings=AppSettings.load(context);
        settings.autoEnabled=false;
        settings.theme=args.getString("theme","dark");
        settings.textScale=args.getString("textScale","100");
        settings.displayScale=args.getString("displayScale","100");
        settings.save(context);
        MainActivity a=null;
        try{
            a=(MainActivity)ins.startActivitySync(new Intent(context,MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_CLEAR_TASK));
            Configuration cfg=a.getResources().getConfiguration();
            assertTrue("Actual width differs: "+cfg.screenWidthDp+" vs "+width,Math.abs(cfg.screenWidthDp-width)<=32);
            assertEquals("Actual orientation mismatch",landscape?Configuration.ORIENTATION_LANDSCAPE:Configuration.ORIENTATION_PORTRAIT,cfg.orientation);
            File dir=new File(context.getFilesDir(),"responsive-evidence");assertTrue(dir.isDirectory()||dir.mkdirs());
            ins.waitForIdleSync();SystemClock.sleep(1200);
            for(int i=0;i<NAV.length;i++){
                if(i>0)open(a,NAV[i],true);
                capture(a,dir,"screen-"+i);
                if(i==1){
                    EditText q=(EditText)waitView(a,v->v instanceof EditText);
                    ins.runOnMainSync(()->{q.requestFocus();q.setText("בדיקת חיפוש");});
                    assertTrue(q.getText().toString().contains("בדיקת"));
                    ins.runOnMainSync(()->q.clearFocus());
                    open(a,AppText.search_mode_dates,false);
                    capture(a,dir,"search-dates");
                }
            }
            for(int i=0;i<DETAILS.length;i++){
                open(a,DETAILS[i],false);
                waitView(a,v->label(v,AppText.settings_back_aria_label));
                capture(a,dir,"settings-"+i);
                open(a,AppText.settings_back_aria_label,false);
            }
        } finally{
            if(a!=null){MainActivity activity=a;ins.runOnMainSync(activity::finish);}
            previous.save(context);
        }
    }
}
