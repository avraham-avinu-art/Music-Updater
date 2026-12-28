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
import android.widget.ScrollView;
import android.widget.LinearLayout;
import android.text.Layout;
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
    private static final String[] DETAILS={AppText.settings_schedule_title,AppText.traffic_settings_title,AppText.filters_settings_title,AppText.settings_storage_title,AppText.settings_appearance_title,AppText.duplicate_settings,AppText.catalog_preferences,AppText.guide_title};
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
        File evidence=new File(context.getFilesDir(),"responsive-evidence");
        if(evidence.isDirectory())dismissLauncherAnr(evidence);
    }
    private void checkNav(MainActivity a){
        ins.runOnMainSync(()->{
            View root=a.getWindow().getDecorView();
            assertNull(find(root,v->v instanceof android.webkit.WebView));
            View nav=tagged(root,"bottom-navigation"),body=tagged(root,"screen-body");
            assertNotNull(nav);assertNotNull(body);
            int[] navPos=new int[2],bodyPos=new int[2];nav.getLocationOnScreen(navPos);body.getLocationOnScreen(bodyPos);
            assertEquals("Navigation overlaps content or leaves a blank strip",bodyPos[1]+body.getHeight(),navPos[1],2);
            assertEquals("Navigation not centered in actual content window",bodyPos[0]+body.getWidth()/2,navPos[0]+nav.getWidth()/2,2);
            View footer=tagged(root,"reference-settings-brand");
            if(footer!=null&&tagged(root,"desktop-settings-card-row")!=null){
                assertEquals("Desktop footer not centered",((View)footer.getParent()).getWidth()/2,(footer.getLeft()+footer.getRight())/2,2);
                View panel=tagged(root,"settings-content-width");assertNotNull(panel);
                int tileRows=0,totalTiles=0;
                for(int n=0;n<((ViewGroup)panel).getChildCount();n++){
                    View child=((ViewGroup)panel).getChildAt(n);
                    if(!"desktop-settings-card-row".equals(child.getTag()))continue;
                    ViewGroup cards=(ViewGroup)child;tileRows++;totalTiles+=cards.getChildCount();
                    assertTrue("Unbalanced 4+1 menu",cards.getChildCount()!=4);
                    int left=Integer.MAX_VALUE,right=0;
                    for(int j=0;j<cards.getChildCount();j++){
                        View tile=cards.getChildAt(j);
                        assertTrue("Invisible desktop settings tile",tile.getVisibility()==View.VISIBLE);
                        assertEquals("Unequal menu tile heights",cards.getChildAt(0).getHeight(),tile.getHeight(),2);
                        left=Math.min(left,tile.getLeft());right=Math.max(right,tile.getRight());
                    }
                    assertEquals("Menu row not centered",cards.getWidth()/2,(left+right)/2,2);
                }
                assertEquals("Settings entries lost",DETAILS.length,totalTiles);
                assertTrue("Unexpected desktop menu row count",tileRows==1||tileRows==2||tileRows==3);
            }else if(footer!=null&&tagged(root,"wide-settings-card-row")!=null)
                assertEquals("Wide settings footer not centered",((View)footer.getParent()).getWidth()/2,(footer.getLeft()+footer.getRight())/2,2);
            int selectedTabs=0;
            for(String name:NAV){
                View view=find(root,v->v instanceof Button&&name.contentEquals(((Button)v).getText()));
                assertNotNull("Missing navigation: "+name,view);
                Button b=(Button)view;
                if(b.isSelected())selectedTabs++;
                assertFalse("Platform focus overlay can mimic a second active tab",b.getDefaultFocusHighlightEnabled());
                assertNotNull("Navigation icon must be above text",b.getCompoundDrawablesRelative()[1]);
                assertNull("Navigation icon must not be beside text",b.getCompoundDrawablesRelative()[0]);
                Rect visible=new Rect();
                assertTrue("Hidden navigation: "+name,b.getGlobalVisibleRect(visible));
                assertTrue("Navigation clipped horizontally: "+name,visible.width()+2>=b.getWidth());
                assertTrue("Navigation clipped vertically: "+name,visible.height()+2>=b.getHeight());
                assertNotNull("No text layout: "+name,b.getLayout());
                int lines=b.getLayout().getLineCount();
                assertTrue("Navigation text incomplete: "+name,lines>0&&b.getLayout().getLineEnd(lines-1)>=b.getText().length());
                for(int i=0;i<lines;i++)assertEquals("Ellipsized navigation: "+name,0,b.getLayout().getEllipsisCount(i));
            }
            assertEquals("Exactly one current navigation tab",1,selectedTabs);
        });
    }
    private static View tagged(View root,String tag){return find(root,x->tag.equals(x.getTag()));}
    private static View taggedIncludingHidden(View view,String tag){
        if(tag.equals(view.getTag()))return view;
        if(view instanceof ViewGroup){ViewGroup g=(ViewGroup)view;for(int i=0;i<g.getChildCount();i++){View hit=taggedIncludingHidden(g.getChildAt(i),tag);if(hit!=null)return hit;}}
        return null;
    }
    private static int countTagged(View view,String tag){int count=tag.equals(view.getTag())?1:0;if(view instanceof ViewGroup){ViewGroup g=(ViewGroup)view;for(int i=0;i<g.getChildCount();i++)count+=countTagged(g.getChildAt(i),tag);}return count;}
    private static void assertFullWidth(View root,String tag){View v=tagged(root,tag);assertNotNull("Missing restored field "+tag,v);View parent=(View)v.getParent();assertEquals("Unexpected narrow field "+tag,parent.getWidth()-parent.getPaddingLeft()-parent.getPaddingRight(),v.getWidth(),2);}
    private static void checkReferenceBack(View root){View back=tagged(root,"reference-settings-back");assertTrue(back instanceof Button);assertEquals("Back button rotated as a whole",0f,back.getRotation(),0.01f);assertEquals("Back button not square",back.getWidth(),back.getHeight(),1);assertNotNull(((Button)back).getCompoundDrawables()[1]);assertTrue("Wrong RTL back placement",back.getRight()>((View)back.getParent()).getWidth()/2);}
    private static void checkReferenceSwitch(View root){View toggle=tagged(root,"reference-switch");assertTrue("Original switch artwork missing",toggle instanceof ReferenceSwitch);assertTrue("Switch clipped",toggle.getWidth()>0&&toggle.getHeight()>0);}
    private static boolean inside(View child,View parent){
        for(View v=child;v!=null;v=v.getParent() instanceof View?(View)v.getParent():null)if(v==parent)return true;
        return false;
    }
    private static void completeText(TextView view){
        assertTrue("Zero-width control: "+view.getText(),view.getWidth()>0);
        Layout l=view.getLayout();
        assertNotNull("Unmeasured control: "+view.getText(),l);
        assertTrue("Incomplete text: "+view.getText(),l.getLineCount()>0&&l.getLineEnd(l.getLineCount()-1)>=view.length());
        for(int i=0;i<l.getLineCount();i++){
            assertEquals("Ellipsized text: "+view.getText(),0,l.getEllipsisCount(i));
            assertTrue("Text clipped horizontally: "+view.getText(),l.getLineLeft(i)>=-3&&l.getLineRight(i)<=l.getWidth()+3);
        }
        assertTrue("Text extends beyond control height: "+view.getText(),l.getHeight()<=view.getHeight()-view.getCompoundPaddingTop()-view.getCompoundPaddingBottom()+3);
    }
    private static void horizontalGroup(View root,String tag,int count){
        View view=tagged(root,tag);
        assertTrue("Missing group: "+tag,view instanceof LinearLayout);
        LinearLayout group=(LinearLayout)view;
        assertEquals("Vertical regression: "+tag,LinearLayout.HORIZONTAL,group.getOrientation());
        assertEquals("Missing fields: "+tag,count,group.getChildCount());
        int previousRight=0;
        ArrayList<Rect> bounds=new ArrayList<>();
        for(int i=0;i<count;i++){
            View child=group.getChildAt(i);assertTrue("Zero-width field: "+tag,child.getWidth()>0);
            Rect rect=new Rect(child.getLeft(),child.getTop(),child.getRight(),child.getBottom());
            assertTrue("Field outside row: "+tag,rect.left>=0&&rect.right<=group.getWidth()+1);
            for(Rect prior:bounds)assertFalse("Overlapping fields: "+tag,Rect.intersects(rect,prior));
            bounds.add(rect);
            checkButtons(child);
        }
    }
    private static void checkButtons(View view){
        if(!view.isShown())return;
        if(view instanceof Button&&!((Button)view).getText().toString().isEmpty())completeText((Button)view);
        if(view instanceof ViewGroup){ViewGroup group=(ViewGroup)view;for(int i=0;i<group.getChildCount();i++)checkButtons(group.getChildAt(i));}
    }
    private void checkScroll(MainActivity a,int screen){
        ins.runOnMainSync(()->{
            View root=a.getWindow().getDecorView();
            View body=tagged(root,"screen-body"),nav=tagged(root,"bottom-navigation"),heading=tagged(root,"screen-heading");
            View scroller=tagged(root,"screen-scroll");assertTrue("No screen scroll",scroller instanceof ScrollView);
            ScrollView scroll=(ScrollView)scroller;
            View content=tagged(root,"scroll-content");
            assertNotNull(content);
            assertFalse("Desktop focus paints whole scroll content",content.getDefaultFocusHighlightEnabled());
            assertFalse("Desktop focus paints whole scrolling viewport",scroll.getDefaultFocusHighlightEnabled());
            assertNotNull(body);assertNotNull(nav);
            assertEquals("Unused space in scroll viewport",body.getHeight(),scroll.getHeight());
            if(screen==4||screen==5){
                assertTrue("Short settings/source page leaves uncovered viewport",content.getHeight()>=scroll.getHeight());
            }
            assertFalse("Navigation must remain outside content",inside(nav,scroll));
            if(screen!=0){assertNotNull("Missing heading",heading);assertTrue("Heading pinned outside scrolling region",inside(heading,scroll));}
            int old=scroll.getScrollY();
            int[] navBefore=new int[2],navAfter=new int[2];nav.getLocationOnScreen(navBefore);
            scroll.scrollTo(0,0);
            if(scroll.getChildAt(0).getHeight()>scroll.getHeight()+4){
                scroll.scrollTo(0,Integer.MAX_VALUE);
                assertTrue("Long content cannot scroll",scroll.getScrollY()>0);
                nav.getLocationOnScreen(navAfter);assertArrayEquals("Navigation moved with content",navBefore,navAfter);
                scroll.scrollTo(0,0);
                // Point at the visible content, not at navigation or an
                // independently scrolling wide pane.
                Rect visible=new Rect();assertTrue(scroll.getGlobalVisibleRect(visible));
                int x=visible.left+Math.min(8,Math.max(1,visible.width()/4));
                int y=visible.top+Math.min(24,Math.max(1,visible.height()/4));
                sendWheel(a,x,y,-3f,android.view.InputDevice.SOURCE_MOUSE);
                assertTrue("Real mouse wheel did not move long screen "+screen,scroll.getScrollY()>0);
                sendWheel(a,x,y,3f,android.view.InputDevice.SOURCE_TOUCHPAD);
                assertEquals("Touchpad reverse wheel did not restore top",0,scroll.getScrollY());
                sendWheelAxis(a,0,0,-3f,android.view.InputDevice.SOURCE_TOUCHPAD,android.view.MotionEvent.AXIS_SCROLL,false);
                assertTrue("Coordinate-less touchpad did not scroll",scroll.getScrollY()>0);
                sendWheelAxis(a,0,0,3f,android.view.InputDevice.SOURCE_TOUCHPAD,android.view.MotionEvent.AXIS_SCROLL,true);
                assertEquals("Touch-dispatch wheel did not restore top",0,scroll.getScrollY());
                // A sub-wheel offset can remain after scrolling to a clamped
                // edge. Reverse dispatch must still consume it and reach zero.
                scroll.scrollTo(0,1);
                assertEquals("One-pixel scroll fixture",1,scroll.getScrollY());
                sendWheelAxis(a,0,0,3f,android.view.InputDevice.SOURCE_TOUCHPAD,android.view.MotionEvent.AXIS_SCROLL,true);
                assertEquals("Reverse wheel left a residual offset",0,scroll.getScrollY());
                sendMotionAxis(a,0,0,-3f,android.view.InputDevice.SOURCE_MOUSE,android.view.MotionEvent.AXIS_VSCROLL,android.view.MotionEvent.ACTION_SCROLL,false);
                assertTrue("Zero-coordinate mouse/trackpad scroll did not reach viewport",scroll.getScrollY()>0);
                sendMotionAxis(a,0,0,3f,android.view.InputDevice.SOURCE_TOUCHPAD,android.view.MotionEvent.AXIS_SCROLL,android.view.MotionEvent.ACTION_MOVE,false);
                assertEquals("Trackpad MOVE scroll axis did not restore top",0,scroll.getScrollY());
                sendMotionAxis(a,0,0,120f,android.view.InputDevice.SOURCE_TOUCHPAD,android.view.MotionEvent.AXIS_GESTURE_SCROLL_Y_DISTANCE,android.view.MotionEvent.ACTION_MOVE,false);
                assertTrue("Pixel-distance trackpad scroll did not reach viewport",scroll.getScrollY()>0);
                scroll.scrollTo(0,0);
                // 120 fine deltas must travel the same distance as one notch
                // (up to one pixel of rounding), not 120 separately rounded steps.
                int factor=Math.round(android.view.ViewConfiguration.get(a).getScaledVerticalScrollFactor());
                if(factor>0&&scroll.getChildAt(0).getHeight()-scroll.getHeight()>factor+3){
                    sendWheel(a,x,y,-1f,android.view.InputDevice.SOURCE_MOUSE);
                    int coarse=scroll.getScrollY();
                    scroll.scrollTo(0,0);
                    // New screen motion stream: use the same source and reset
                    // the fractional state via a different device/source.
                    sendWheel(a,x,y,1f,android.view.InputDevice.SOURCE_TOUCHPAD);
                    for(int step=0;step<120;step++)
                        sendWheel(a,x,y,-1f/120f,android.view.InputDevice.SOURCE_MOUSE);
                    assertEquals("Fine wheel packets must match one full notch",coarse,scroll.getScrollY(),1);
                    for(int step=0;step<120;step++)
                        sendWheel(a,x,y,1f/120f,android.view.InputDevice.SOURCE_MOUSE);
                    assertTrue("Fine reverse wheel must return to top",scroll.getScrollY()<=1);
                    scroll.scrollTo(0,0);
                }
                // Real Activity dispatch, not just a synthetic wheel axis.
                if(RuntimePlatform.isDesktopRuntime()){
                    sendRawPair(a,x,y,android.view.InputDevice.SOURCE_TOUCHSCREEN,false);
                    assertTrue("Desktop bridge touchscreen-labelled two-finger scroll did not move",scroll.getScrollY()>0);
                    sendRawPair(a,x,y,android.view.InputDevice.SOURCE_TOUCHSCREEN,true);
                    assertEquals("Two-finger reverse movement did not reach top",0,scroll.getScrollY());
                    sendRawPair(a,x,y,android.view.InputDevice.SOURCE_TOUCHPAD,false);
                    assertTrue("Raw touchpad pair did not move",scroll.getScrollY()>0);
                    int simultaneousTravel=scroll.getScrollY();
                    scroll.scrollTo(0,0);
                    sendRawPair(a,x,y,android.view.InputDevice.SOURCE_TOUCHPAD,false,true);
                    assertEquals("Staggered and reordered contacts must scroll once",simultaneousTravel,scroll.getScrollY());
                    scroll.scrollTo(0,0);
                }
            }
            scroll.scrollTo(0,old);
        });
    }
    private static void sendRawPair(MainActivity activity,int x,int y,int source,boolean reverse){
        sendRawPair(activity,x,y,source,reverse,false);
    }
    private static void sendRawPair(MainActivity activity,int x,int y,int source,boolean reverse,boolean stagger){
        long time=SystemClock.uptimeMillis();
        android.view.MotionEvent.PointerProperties[] pp=new android.view.MotionEvent.PointerProperties[2];
        android.view.MotionEvent.PointerCoords[] cc=new android.view.MotionEvent.PointerCoords[2];
        for(int k=0;k<2;k++){pp[k]=new android.view.MotionEvent.PointerProperties();pp[k].id=k;pp[k].toolType=android.view.MotionEvent.TOOL_TYPE_FINGER;cc[k]=new android.view.MotionEvent.PointerCoords();cc[k].x=x+10+k*30;cc[k].y=y+40;cc[k].pressure=1;cc[k].size=.1f;}
        int[] actions={android.view.MotionEvent.ACTION_DOWN,android.view.MotionEvent.ACTION_POINTER_DOWN|(1<<android.view.MotionEvent.ACTION_POINTER_INDEX_SHIFT),android.view.MotionEvent.ACTION_MOVE,android.view.MotionEvent.ACTION_POINTER_UP|(1<<android.view.MotionEvent.ACTION_POINTER_INDEX_SHIFT),android.view.MotionEvent.ACTION_UP};
        for(int k=0;k<actions.length;k++){
            if(k==2&&stagger){
                cc[0].y-=36;
                android.view.MotionEvent first=android.view.MotionEvent.obtain(time,time+24,actions[k],2,pp,cc,0,0,1f,1f,0,0,source,0);
                try{activity.dispatchTouchEvent(first);}finally{first.recycle();}
                cc[1].y-=36;
                java.util.Collections.swap(java.util.Arrays.asList(pp),0,1);
                java.util.Collections.swap(java.util.Arrays.asList(cc),0,1);
            }else if(k==2)for(android.view.MotionEvent.PointerCoords c:cc)c.y+=reverse?36:-36;
            android.view.MotionEvent ev=android.view.MotionEvent.obtain(time,time+k*15,actions[k],k==0||k==4?1:2,pp,cc,0,0,1f,1f,0,0,source,0);
            try{activity.dispatchTouchEvent(ev);}finally{ev.recycle();}
        }
    }
    private static void sendWheel(MainActivity activity,int x,int y,float vertical,int source){
        sendWheelAxis(activity,x,y,vertical,source,android.view.MotionEvent.AXIS_VSCROLL,false);
    }
    private static void sendWheelAxis(MainActivity activity,int x,int y,float vertical,int source,int axis,boolean touchDispatch){
        sendMotionAxis(activity,x,y,vertical,source,axis,android.view.MotionEvent.ACTION_SCROLL,touchDispatch);
    }
    private static void sendMotionAxis(MainActivity activity,int x,int y,float vertical,int source,int axis,int action,boolean touchDispatch){
        android.view.MotionEvent.PointerProperties property=new android.view.MotionEvent.PointerProperties();
        property.id=0;property.toolType=android.view.MotionEvent.TOOL_TYPE_MOUSE;
        android.view.MotionEvent.PointerCoords coordinate=new android.view.MotionEvent.PointerCoords();
        coordinate.x=x;coordinate.y=y;coordinate.setAxisValue(axis,vertical);
        long time=SystemClock.uptimeMillis();
        android.view.MotionEvent event=android.view.MotionEvent.obtain(time,time,action,1,
                new android.view.MotionEvent.PointerProperties[]{property},new android.view.MotionEvent.PointerCoords[]{coordinate},
                0,0,1f,1f,0,0,source,0);
        try{assertTrue("Wheel event not consumed: source="+source+" axis="+axis+" action="+action+" value="+vertical+" touch="+touchDispatch+" x="+x+" y="+y,
                touchDispatch?activity.dispatchTouchEvent(event):activity.dispatchGenericMotionEvent(event));}finally{event.recycle();}
    }
    private void checkHome(MainActivity a){
        ins.runOnMainSync(()->{
            View root=a.getWindow().getDecorView();
            horizontalGroup(root,"home-metrics",2);
            android.graphics.drawable.Drawable dot=context.getDrawable(R.drawable.status_dot).mutate();
            Bitmap dotBitmap=Bitmap.createBitmap(24,24,Bitmap.Config.ARGB_8888);
            try{
                dot.setBounds(0,0,24,24);dot.draw(new android.graphics.Canvas(dotBitmap));
                int opaque=0;for(int y=0;y<24;y++)for(int x=0;x<24;x++)if(android.graphics.Color.alpha(dotBitmap.getPixel(x,y))>=128)opaque++;
                assertTrue("Status indicator must be a filled dot",opaque>=260&&opaque<=350);
            }finally{dotBitmap.recycle();}
            View empty=taggedIncludingHidden(root,"home-empty-symbol");
            assertTrue("Missing Home empty-state artwork",empty instanceof android.widget.ImageView);
            android.graphics.drawable.Drawable actual=((android.widget.ImageView)empty).getDrawable();
            assertNotNull("Missing Home empty-state drawable",actual);
            // Both vectors must use the same density, bounds, layout direction,
            // state and opaque tint. Comparing a previously rendered high-density
            // vector cache against a newly rasterized 24-pixel reference can
            // produce a false mismatch despite identical path geometry.
            android.graphics.drawable.Drawable expectedNote=empty.getContext().getDrawable(R.drawable.track_note).mutate();
            android.graphics.drawable.Drawable wrongNote=empty.getContext().getDrawable(R.drawable.entry_shield).mutate();
            Rect originalBounds=new Rect(actual.getBounds());
            int width=Math.max(24,actual.getIntrinsicWidth()),height=Math.max(24,actual.getIntrinsicHeight());
            Bitmap actualBitmap=Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888);
            Bitmap noteBitmap=Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888);
            Bitmap wrongBitmap=Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888);
            try{
                String mode=AppSettings.load(context).theme;
                int tint="light".equals(mode)?0xff6844b3:"dim".equals(mode)?0xffc4b2ff:0xffb6a1ff;
                for(android.graphics.drawable.Drawable ref:new android.graphics.drawable.Drawable[]{expectedNote,wrongNote}){
                    ref.setTint(tint);ref.setState(actual.getState());ref.setLayoutDirection(actual.getLayoutDirection());
                    ref.setBounds(0,0,width,height);
                }
                actual.setBounds(0,0,width,height);actual.draw(new android.graphics.Canvas(actualBitmap));
                expectedNote.draw(new android.graphics.Canvas(noteBitmap));
                wrongNote.draw(new android.graphics.Canvas(wrongBitmap));
                int mismatch=0,negative=0,ink=0;
                for(int y=0;y<height;y++)for(int x=0;x<width;x++){
                    int aPixel=android.graphics.Color.alpha(actualBitmap.getPixel(x,y));
                    int refPixel=android.graphics.Color.alpha(noteBitmap.getPixel(x,y));
                    if(aPixel>=128)ink++;
                    if(Math.abs(aPixel-refPixel)>32)mismatch++;
                    if(Math.abs(android.graphics.Color.alpha(wrongBitmap.getPixel(x,y))-refPixel)>32)negative++;
                }
                assertTrue("Empty-state symbol has no visible artwork",ink>width*height/16);
                assertTrue("Reference comparison cannot distinguish different icons",negative>width*height*0.08);
                assertTrue("Home empty-state must show the reference music note; mismatch="+mismatch+"/"+(width*height),mismatch<width*height*0.035);
            }finally{actual.setBounds(originalBounds);actualBitmap.recycle();noteBitmap.recycle();wrongBitmap.recycle();}
            for(String tag:new String[]{"metric-daily-bytes","metric-month-bytes","metric-total-tracks","metric-month-tracks"}){
                View view=tagged(root,tag);assertTrue("Missing metric: "+tag,view instanceof TextView);
                completeText((TextView)view);
                if(tag.endsWith("bytes")&&!((TextView)view).getText().toString().equals("…"))
                    assertTrue("Separated or reversed numeric unit",((TextView)view).getText().toString().matches("\\u2066[0-9,.]+\\u00a0(MB|GB)\\u2069"));
            }
            Button update=(Button)taggedIncludingHidden(root,"home-action-update"),automatic=(Button)tagged(root,"home-action-automatic");
            assertNotNull(update);assertNotNull(automatic);
            assertNull("No download awaits manual cancellation",tagged(root,"home-action-cancel"));
            assertNotNull("Refresh button missing from update card",tagged(root,"home-action-refresh"));
            LinearLayout metrics=(LinearLayout)tagged(root,"home-metrics");
            for(int i=0;i<metrics.getChildCount();i++)assertTrue("Missing restrained card background",metrics.getChildAt(i).getBackground() instanceof CardSurfaceDrawable);
            // The interior varies, but the border is still neutral, and the
            // color shift from an existing surface never exceeds 7 percent.
            android.graphics.Bitmap bitmap=android.graphics.Bitmap.createBitmap(120,64,android.graphics.Bitmap.Config.ARGB_8888);
            try{
                int fill=0xff242d3d,border=0xff46546b;
                CardSurfaceDrawable sample=new CardSurfaceDrawable(fill,fill,border,8,2,0.055f);
                sample.setBounds(0,0,120,64);sample.draw(new android.graphics.Canvas(bitmap));
                int first=bitmap.getPixel(16,12),last=bitmap.getPixel(103,51);
                assertNotEquals("Card fill lost its subtle color transition",first,last);
                assertEquals("Unexpected colored border",border,bitmap.getPixel(24,0));
                assertEquals("Unexpected colored border",border,bitmap.getPixel(96,0));
                for(int c:new int[]{first,last})for(int shift:new int[]{0,8,16})
                    assertTrue("Excessive color tint",Math.abs(((c>>shift)&255)-((fill>>shift)&255))<=18);
            }finally{bitmap.recycle();}
            View picker=taggedIncludingHidden(root,"home-pick-destination");
            assertNotNull(picker);
            assertEquals("Home folder button must be visible only before a destination is saved",
                    AppSettings.load(context).treeUri.isEmpty()?View.VISIBLE:View.GONE,picker.getVisibility());
            assertEquals("Mismatched action heights",update.getMinimumHeight(),automatic.getMinimumHeight());
            for(Button b:new Button[]{update,automatic}){
                assertEquals("Uncentered action",android.view.Gravity.CENTER,b.getGravity());
                assertNotNull("Missing action icon",b.getCompoundDrawablesRelative()[0]);if(b.isShown())completeText(b);
            }
        });
    }
    private void checkClear(MainActivity a) throws Exception {
        EditText input=(EditText)waitView(a,v->v instanceof EditText);
        ins.runOnMainSync(()->input.setText("בדיקת ניקוי"));
        View clear=waitView(a,v->"clear-search-text".equals(v.getTag()));
        ins.runOnMainSync(()->{assertTrue(clear.performClick());assertEquals("",input.getText().toString());assertEquals(View.GONE,clear.getVisibility());});
        // The real X schedules a clear on the command executor. Do not inject
        // the next fixture until that command AND the UI acknowledgment finish.
        java.lang.reflect.Field commandsField=MainActivity.class.getDeclaredField("commands");commandsField.setAccessible(true);
        ((java.util.concurrent.ExecutorService)commandsField.get(a)).submit(()->{}).get(20,java.util.concurrent.TimeUnit.SECONDS);
        assertEquals("",Store.get(context).searchQuery());
        NativeUi nativeUi=actualUi(a);
        java.lang.reflect.Field clearing=NativeUi.class.getDeclaredField("clearingSearch");clearing.setAccessible(true);
        long until=SystemClock.elapsedRealtime()+20000;
        do{
            AtomicReference<Boolean> waiting=new AtomicReference<>();
            ins.runOnMainSync(()->{
                try{waiting.set(clearing.getBoolean(nativeUi));}
                catch(IllegalAccessException e){throw new AssertionError(e);}
            });
            if(Boolean.FALSE.equals(waiting.get()))return;
            SystemClock.sleep(100);
        }while(SystemClock.elapsedRealtime()<until);
        fail("Cleared search was not acknowledged by the native UI");
    }
    private void checkReversibleAlternateSelection(MainActivity activity) throws Exception {
        NativeUi ui=actualUi(activity);
        java.lang.reflect.Field chosen=NativeUi.class.getDeclaredField("selected"),choices=NativeUi.class.getDeclaredField("alternateChoices");chosen.setAccessible(true);choices.setAccessible(true);
        ins.runOnMainSync(()->{
            try{
                java.util.Map selected=(java.util.Map)chosen.get(ui),alternates=(java.util.Map)choices.get(ui);
                org.json.JSONObject original=new org.json.JSONObject().put("id","qa:primary").put("source","nigun").put("handledSequence",1);
                org.json.JSONObject option=new org.json.JSONObject().put("id","qa:alternative").put("source","bot").put("handledSequence",2);
                try{
                    assertTrue(ui.setAlternativeSelection("qa:primary",option,true));assertTrue(selected.containsKey("qa:alternative"));assertFalse(selected.containsKey("qa:primary"));assertEquals("qa:alternative",alternates.get("qa:primary"));
                    assertTrue(ui.setAlternativeSelection("qa:primary",option,false));assertFalse(selected.containsKey("qa:alternative"));assertFalse(alternates.containsKey("qa:primary"));
                    assertTrue(ui.setAlternativeSelection("qa:primary",original,true));assertTrue(selected.containsKey("qa:primary"));assertFalse(alternates.containsKey("qa:primary"));
                    assertTrue(ui.setAlternativeSelection("qa:primary",option,true));assertFalse(selected.containsKey("qa:primary"));assertTrue(selected.containsKey("qa:alternative"));
                    assertTrue(ui.setAlternativeSelection("qa:primary",original,true));assertTrue(selected.containsKey("qa:primary"));assertFalse(selected.containsKey("qa:alternative"));assertFalse(alternates.containsKey("qa:primary"));
                }finally{ui.setAlternativeSelection("qa:primary",original,false);ui.setAlternativeSelection("qa:primary",option,false);}
            }catch(Exception e){throw new AssertionError(e);}
        });
    }
    private void checkOriginalSongRows(MainActivity a,File dir) throws Exception {
        Store store=Store.get(context);
        String query="בדיקת תצוגת רשומות";
        java.util.List<Song> samples=new ArrayList<>();
        for(int i=0;i<42;i++){
            Song song=new Song();song.id="qa:row-display:"+i;song.source="nigun";
            song.artist="אברהם כהן";song.title="שירת המלך בע״מ "+i;
            song.url="https://example.com/test/"+i+".mp3";song.revision="fixture";
            song.size=2097152;song.durationMs=185000;song.date=CoreRules.startOfDay("2026-10-12",java.time.ZoneId.systemDefault());
            song.dateKind="publication";
            song.catalogAnalysis=new org.json.JSONObject().put("title","שירת המלכ בעמ "+i).put("artist","אברהמ כהנ");
            samples.add(song);
        }
        store.beginSearch(query);
        try{
            store.mergeSearchResults(query,samples,new org.json.JSONArray().put(new org.json.JSONObject().put("id","nigun").put("status","ok").put("count",42)));
            store.finishSearch(query,"complete","בדיקת רשומות");
            View titleView=waitView(a,v->v.getId()==R.id.native_result_title&&v instanceof TextView&&((TextView)v).getText().toString().equals("אברהם כהן - שירת המלך בע״מ 0"));
            waitView(a,v->"graphic-panel-count".equals(v.getTag())&&v instanceof TextView&&"42 שירים".contentEquals(((TextView)v).getText())&&((TextView)v).getLayout()!=null);
            waitView(a,v->"search-catalog-size".equals(v.getTag())&&v instanceof TextView&&((TextView)v).getText().toString().contains("84")&&((TextView)v).getText().toString().contains("MB"));
            final AtomicReference<View> rowRef=new AtomicReference<>();
            final NativeUi ui=actualUi(a);
            final java.util.concurrent.atomic.AtomicInteger expectedPageSize=new java.util.concurrent.atomic.AtomicInteger();
            ins.runOnMainSync(()->{
                View row=titleView;
                while(row.getParent() instanceof View&&!"result-row".equals(row.getTag()))row=(View)row.getParent();
                assertEquals("Missing result row","result-row",row.getTag());
                rowRef.set(row);
                assertFalse("Ordinary result row must not open a duplicate dialog",row.isClickable());
                assertFalse("Result row has a hidden click action",row.performClick());
                completeText((TextView)titleView);
                TextView details=(TextView)tagged(row,"result-details");assertNotNull(details);
                String text=details.getText().toString();
                assertTrue(text,text.contains("3:05")&&text.contains("2.0\u00a0MB")&&text.contains("12/10/2026"));
                assertFalse("Source duplicated in numeric metadata",text.contains("מקור:"));
                View sourceLine=tagged(row,"result-source-actions");
                View sourceLabel=tagged(row,"result-source-label");
                assertTrue("Missing separate source label",sourceLabel instanceof TextView);
                assertEquals("מקור: שיר חדש",((TextView)sourceLabel).getText().toString());
                assertSame("Source must be in the actions row",sourceLine,sourceLabel.getParent());
                assertEquals("Source row must be visible",View.VISIBLE,sourceLine.getVisibility());
                assertTrue("Source must appear below numeric metadata",sourceLine.getTop()>=details.getBottom());
                int[] detailPos=new int[2],sourcePos=new int[2];
                details.getLocationOnScreen(detailPos);sourceLabel.getLocationOnScreen(sourcePos);
                assertEquals("Right edge of source and metadata must match",
                        detailPos[0]+details.getWidth(),sourcePos[0]+sourceLabel.getWidth(),2);
                completeText((TextView)sourceLabel);
                assertTrue("Duration, size and date must be in that order",text.indexOf("3:05")<text.indexOf("MB")&&text.indexOf("MB")<text.indexOf("12/10/2026"));
                completeText(details);
                android.widget.ListView list=(android.widget.ListView)tagged(a.getWindow().getDecorView(),"bounded-results-list");
                assertTrue(list.getDivider() instanceof android.graphics.drawable.ColorDrawable);
                assertEquals(android.graphics.Color.TRANSPARENT,((android.graphics.drawable.ColorDrawable)list.getDivider()).getColor());
                assertTrue(list.getDividerHeight()>0);
                View play=find(row,v->label(v,"השמע"));
                assertNotNull("Requested preview action must remain present",play);
                View compactActions=tagged(row,"compact-result-actions");
                assertNotNull("Missing shared actions footer",compactActions);
                assertSame("Actions must share the source row",sourceLine,compactActions.getParent());
                assertSame("Preview must be in the shared footer",compactActions,play.getParent());
                assertTrue("Preview lost its touch target",play.getMeasuredWidth()>=Math.round(44*a.getResources().getDisplayMetrics().density*Float.parseFloat(AppSettings.load(context).displayScale)/100f)-1);
                checkAdjacentHeadingCount(a.getWindow().getDecorView());
                View sortGroup=tagged(a.getWindow().getDecorView(),"search-sort-reset-group");
                View selectionGroup=tagged(a.getWindow().getDecorView(),"search-selection-toolbar");
                assertNotNull("Missing unified sort/reset group",sortGroup);
                assertNotNull("Missing compact selection group",selectionGroup);
                assertEquals(LinearLayout.HORIZONTAL,((LinearLayout)sortGroup).getOrientation());
                checkButtons(sortGroup);checkButtons(selectionGroup);
                assertFalse("Remote preview must be disabled offline like download",play.isEnabled());
                assertFalse("Disabled preview must not start a remote player",play.performClick());
                View all=tagged(a.getWindow().getDecorView(),"search-download-all");
                assertNotNull("Missing all-results download control",all);
                assertFalse("Offline bulk download must be disabled",all.isEnabled());
                View single=tagged(row,"result-download-action");assertNotNull("Single-item download must be present at every viewport",single);assertFalse("Offline download must be disabled",single.isEnabled());
                expectedPageSize.set(ui.searchPageSize());
                assertEquals("Unexpected page size",expectedPageSize.get(),list.getAdapter().getCount());
                assertEquals("Every bounded page card must be laid out",list.getAdapter().getCount(),list.getChildCount());
                View finalRow=list.getChildAt(list.getChildCount()-1);assertNotNull(finalRow);assertTrue("Last card is cut by the ListView",finalRow.getBottom()<=list.getHeight()-list.getPaddingBottom()+1);
                Button more=(Button)tagged(a.getWindow().getDecorView(),"results-more");
                assertTrue(more.getBackground() instanceof android.graphics.drawable.ColorDrawable);
                assertEquals(android.graphics.Color.TRANSPARENT,((android.graphics.drawable.ColorDrawable)more.getBackground()).getColor());
                // ListView is inside the shared screen scroll surface on
                // phones, and a result pane on tablets. Scroll real ancestors
                // rather than capture the search controls above the rows.
                View parent=row;
                while(parent.getParent() instanceof View){
                    parent=(View)parent.getParent();
                    if(parent instanceof android.widget.ScrollView){
                        android.widget.ScrollView scroller=(android.widget.ScrollView)parent;
                        int[] rloc=new int[2],sloc=new int[2];
                        row.getLocationOnScreen(rloc);scroller.getLocationOnScreen(sloc);
                        scroller.scrollTo(0,Math.max(0,scroller.getScrollY()+rloc[1]-sloc[1]-8));
                    }
                }
            });
            ins.waitForIdleSync();
            ins.runOnMainSync(()->{
                Rect shown=new Rect();
                assertTrue("Evidence must contain the real result, not just the search form",rowRef.get().getGlobalVisibleRect(shown));
                assertTrue("Result title must be visible in the screenshot",titleView.getGlobalVisibleRect(new Rect()));
            });
            // The preceding typing scenario can leave an IME window active
            // even after the EditText loses focus. Require an unobscured actual
            // result in the application's accessibility window before capture.
            ins.runOnMainSync(()->{
                View decor=a.getWindow().getDecorView();
                android.view.inputmethod.InputMethodManager ime=(android.view.inputmethod.InputMethodManager)
                        a.getSystemService(android.content.Context.INPUT_METHOD_SERVICE);
                if(ime!=null)ime.hideSoftInputFromWindow(decor.getWindowToken(),0);
            });
            long visibleUntil=SystemClock.elapsedRealtime()+20000;
            boolean visibleResult=false;
            String diagnostic="no active window";
            final String expected="אברהם כהן - שירת המלך בע״מ 0";
            while(SystemClock.elapsedRealtime()<visibleUntil&&!visibleResult){
                if(dismissLauncherAnr(dir))continue;
                final AtomicReference<Rect> actualBounds=new AtomicReference<>();
                ins.runOnMainSync(()->{
                    // The asynchronous state refresh may replace the adapter's
                    // view. Always resolve the currently attached title.
                    View current=find(a.getWindow().getDecorView(),v->v.getId()==R.id.native_result_title
                            &&v instanceof TextView&&expected.contentEquals(((TextView)v).getText()));
                    if(current==null||!current.isAttachedToWindow())return;
                    View row=current;
                    while(row.getParent() instanceof View&&!"result-row".equals(row.getTag()))row=(View)row.getParent();
                    if(!"result-row".equals(row.getTag()))return;
                    rowRef.set(row);
                    current.requestRectangleOnScreen(new Rect(0,0,current.getWidth(),current.getHeight()),true);
                    Rect bounds=new Rect();
                    if(current.getGlobalVisibleRect(bounds)&&!bounds.isEmpty())actualBounds.set(bounds);
                });
                android.view.accessibility.AccessibilityNodeInfo window=ins.getUiAutomation().getRootInActiveWindow();
                // Older Android versions can lose the active accessibility window after dialog dismissal.
                if(window==null)ins.runOnMainSync(()->{
                    View decor=a.getWindow().getDecorView();
                    if(decor.hasWindowFocus())decor.sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED);
                });
                if(window!=null){
                    try{
                        diagnostic="package="+window.getPackageName()+", viewBounds="+actualBounds.get();
                        if(context.getPackageName().contentEquals(window.getPackageName())&&actualBounds.get()!=null){
                            for(android.view.accessibility.AccessibilityNodeInfo node:window.findAccessibilityNodeInfosByText(expected)){
                                try{
                                    Rect bounds=new Rect();node.getBoundsInScreen(bounds);
                                    if(node.isVisibleToUser()&&!bounds.isEmpty()&&Rect.intersects(bounds,actualBounds.get())
                                            &&node.getText()!=null&&expected.contentEquals(node.getText()))visibleResult=true;
                                }finally{node.recycle();}
                            }
                        }
                    }finally{window.recycle();}
                }
                if(!visibleResult)SystemClock.sleep(200);
            }
            assertTrue("Actual accessibility window does not show the result: "+diagnostic,visibleResult);
            // The accessibility tree can lead the displayed frame on slow emulators.
            ins.waitForIdleSync();
            SystemClock.sleep(350);
            ins.runOnMainSync(()->{
                View item=rowRef.get();
                if(item.isAttachedToWindow())item.requestRectangleOnScreen(
                        new Rect(0,0,item.getWidth(),item.getHeight()),true);
            });
            ins.waitForIdleSync();
            SystemClock.sleep(250);
            capture(a,dir,"search-real-result-rows");
            captureSurface(a.getWindow(),dir,"search-real-result-rows");
            ins.runOnMainSync(()->{
                View root=a.getWindow().getDecorView();View row=rowRef.get();
                Rect point=new Rect();assertTrue(row.getGlobalVisibleRect(point));
                ScrollView scroll=null;View parent=row;
                while(parent.getParent() instanceof View){
                    parent=(View)parent.getParent();
                    if(parent instanceof ScrollView&&parent.canScrollVertically(1)){scroll=(ScrollView)parent;break;}
                }
                assertNotNull("Results must have a real scrolling ancestor",scroll);
                int before=scroll.getScrollY();
                sendWheel(a,point.centerX(),point.centerY(),-2f,android.view.InputDevice.SOURCE_MOUSE);
                assertTrue("Wheel above a result row did not reach its ancestor",scroll.getScrollY()>before);
                int after=scroll.getScrollY();
                sendWheel(a,point.centerX(),point.centerY(),2f,android.view.InputDevice.SOURCE_TOUCHPAD);
                assertTrue("Touchpad above results did not reverse scroll",scroll.getScrollY()<after);
            });
            View more=waitView(a,v->"results-more".equals(v.getTag())&&v.isEnabled());
            ins.runOnMainSync(()->{more.requestRectangleOnScreen(new Rect(0,0,more.getWidth(),more.getHeight()),true);assertTrue(more.performClick());});
            View firstNext=waitView(a,v->v.getId()==R.id.native_result_title&&v instanceof TextView&&((TextView)v).getText().toString().equals("אברהם כהן - שירת המלך בע״מ "+expectedPageSize.get()));
            long pageDeadline=SystemClock.elapsedRealtime()+5000;boolean visible=false;
            while(SystemClock.elapsedRealtime()<pageDeadline){AtomicReference<Boolean> shown=new AtomicReference<>(false);ins.runOnMainSync(()->shown.set(firstNext.getGlobalVisibleRect(new Rect())));if(shown.get()){visible=true;break;}SystemClock.sleep(100);}
            assertTrue("The first row of a replacement page must become visible without a manual scroll",visible);
            ins.waitForIdleSync();
            SystemClock.sleep(350);
            captureWindow(dir,"search-next-page");
            ins.runOnMainSync(()->{
                Button previous=(Button)tagged(a.getWindow().getDecorView(),"results-previous");
                assertTrue(previous.getBackground() instanceof android.graphics.drawable.ColorDrawable);
                assertEquals(android.graphics.Color.TRANSPARENT,((android.graphics.drawable.ColorDrawable)previous.getBackground()).getColor());
                assertTrue(previous.performClick());
            });
            waitView(a,v->v.getId()==R.id.native_result_title&&v instanceof TextView&&((TextView)v).getText().toString().equals("אברהם כהן - שירת המלך בע״מ 0"));
            if(a.getResources().getConfiguration().screenWidthDp==320){
                captureControl(a,dir,"search-selection-frame");
                captureControl(a,dir,"search-sort-reset-group");
                View sort=waitView(a,v->"search-sort-field".equals(v.getTag()));
                ins.runOnMainSync(sort::performClick);
                ins.waitForIdleSync();SystemClock.sleep(300);
                captureWindow(dir,"search-sort-list");
                java.lang.reflect.Field field=NativeUi.class.getDeclaredField("referenceChoice");
                field.setAccessible(true);
                android.widget.ListPopupWindow popup=(android.widget.ListPopupWindow)field.get(ui);
                assertNotNull(popup);
                ins.runOnMainSync(popup::dismiss);
                ins.waitForIdleSync();
                verifySortGeometry(a,dir,(Button)sort);
            }
        }finally{store.clearSearch();}
        ins.waitForIdleSync();
    }
    private void verifySortGeometry(MainActivity a,File dir,Button field) throws Exception {
        java.lang.reflect.Field choices=NativeUi.class.getDeclaredField("SORT_LABELS");
        choices.setAccessible(true);
        String[] labels=(String[])choices.get(null);
        CharSequence original=field.getText();
        int left=field.getLeft(),top=field.getTop(),width=field.getWidth(),height=field.getHeight();
        try{
            for(String option:labels){
                ins.runOnMainSync(()->field.setText(option));
                ins.waitForIdleSync();SystemClock.sleep(60);
                ins.runOnMainSync(()->{
                    assertEquals(left,field.getLeft());assertEquals(top,field.getTop());
                    assertEquals(width,field.getWidth());assertEquals(height,field.getHeight());
                    assertEquals(field.getCompoundPaddingLeft(),field.getCompoundPaddingRight());
                    assertEquals(View.TEXT_ALIGNMENT_CENTER,field.getTextAlignment());
                    completeText(field);
                });
                if(option.equals(labels[5]))capture(a,dir,"sort-short");
                if(option.equals(labels[6]))capture(a,dir,"sort-long");
            }
        }finally{ins.runOnMainSync(()->field.setText(original));}
    }
    private void checkDates(MainActivity a,boolean range){
        ins.runOnMainSync(()->{
            View root=a.getWindow().getDecorView();assertNull(tagged(root,"calendar-choice"));
            checkDateFields(root,AppText.calendar_start);
            if(range)checkDateFields(root,AppText.calendar_end);
        });
    }
    private static void checkCalendarChoice(View root){
        horizontalGroup(root,"calendar-choice",2);
        LinearLayout selector=(LinearLayout)tagged(root,"calendar-choice");
        View heading=tagged(root,"date-heading:"+AppText.calendar_start);
        assertNotNull("Missing start-date heading",heading);
        assertSame("Calendar selector must occupy its own row above the start date",heading.getParent(),selector.getParent());
        View parent=(View)selector.getParent();
        assertEquals("Calendar selector must fill the date card width",parent.getWidth()-parent.getPaddingLeft()-parent.getPaddingRight(),selector.getWidth(),2);
        assertTrue("Calendar selector overlaps start-date heading",selector.getBottom()<=heading.getTop());
        Button hebrew=(Button)selector.getChildAt(0),gregorian=(Button)selector.getChildAt(1);
        assertEquals(AppText.calendar_hebrew,hebrew.getText().toString());
        assertEquals(AppText.calendar_gregorian,gregorian.getText().toString());
        assertEquals("Unequal calendar button widths",hebrew.getWidth(),gregorian.getWidth(),2);
        assertEquals("Unequal calendar button heights",hebrew.getHeight(),gregorian.getHeight(),2);
        assertTrue("Exactly one calendar must be selected",hebrew.isSelected()!=gregorian.isSelected());
        assertTrue("Calendar options are not RTL",hebrew.getLeft()>gregorian.getLeft());
        completeText(hebrew);completeText(gregorian);
        completeText((TextView)tagged(heading,"date-heading-label"));
    }
    private static void checkDateFields(View root,String label){
        horizontalGroup(root,"date-fields:"+label,3);
        LinearLayout group=(LinearLayout)tagged(root,"date-fields:"+label);
        String[] parts={AppText.day,AppText.month,AppText.year};
        for(int i=0;i<3;i++){
            View child=group.getChildAt(i);
            assertTrue("Date selector is not a button",child instanceof Button);
            assertEquals("date-part-choice",child.getTag());
            assertTrue("Missing accessible date field label",child.getContentDescription().toString().startsWith(label+" — "+parts[i]+" — "));
        }
        LinearLayout container=(LinearLayout)tagged(root,"date-heading:"+label);
        assertNotNull("Missing date container",container);
        View equivalent=tagged(container,"date-equivalent");
        assertNotNull("Equivalent calendar date disappeared",equivalent);
        assertEquals("date-equivalent",equivalent.getTag());
        assertEquals(android.view.Gravity.LEFT,((TextView)equivalent).getGravity()&android.view.Gravity.HORIZONTAL_GRAVITY_MASK);
        assertTrue(container.getPaddingLeft()>0&&container.getPaddingLeft()==container.getPaddingRight());
        assertTrue("Equivalent calendar date outside container",equivalent.getLeft()>=0&&equivalent.getRight()<=container.getWidth()+1);
        assertEquals(LinearLayout.HORIZONTAL,container.getOrientation());
        assertTrue("Date must be left of the heading",equivalent.getRight()<=tagged(container,"date-heading-label").getLeft());
        assertTrue("Equivalent date overlaps selectors",container.getBottom()<=group.getTop());
        assertTrue(equivalent instanceof TextView);
        assertFalse("Missing equivalent calendar date",((TextView)equivalent).getText().toString().isEmpty());
        completeText((TextView)equivalent);
    }
    private void checkGregorianOrder(MainActivity a){
        ins.runOnMainSync(()->{
            View root=a.getWindow().getDecorView();
            for(String label:new String[]{AppText.calendar_start,AppText.calendar_end}){
                LinearLayout group=(LinearLayout)tagged(root,"date-fields:"+label);
                assertNotNull(group);
                checkDateFields(root,label);
                assertTrue(group.getChildAt(0).getContentDescription().toString().contains(" — "+AppText.day+" — "));
                assertTrue(group.getChildAt(1).getContentDescription().toString().contains(" — "+AppText.month+" — "));
                assertTrue(group.getChildAt(2).getContentDescription().toString().contains(" — "+AppText.year+" — "));
                assertTrue("Gregorian day must be on right",group.getChildAt(0).getLeft()>group.getChildAt(1).getLeft());
                assertTrue("Gregorian year must be on left",group.getChildAt(2).getLeft()<group.getChildAt(1).getLeft());
            }
            assertEquals("\u206606/12/2026\u2069",NativeUi.gregorianLabel(java.time.LocalDate.of(2026,12,6)));
        });
    }
    private void checkWidePanes(MainActivity a,int tab){
        ins.runOnMainSync(()->{
            View root=a.getWindow().getDecorView();
            for(String tag:new String[]{"wide-home-columns","wide-search-columns","wide-source-columns","desktop-source-columns"}){
                View match=tagged(root,tag);
                if(!(match instanceof LinearLayout))continue;
                LinearLayout columns=(LinearLayout)match;
                assertEquals(2,columns.getChildCount());
                View first=columns.getChildAt(0),second=columns.getChildAt(1);
                if("desktop-source-columns".equals(tag)){
                    assertTrue("Desktop source groups not distributed 2:1",Math.abs(first.getWidth()-2*second.getWidth())<=3);
                    ViewGroup grid=(ViewGroup)tagged(first,"desktop-source-card-row").getParent();
                    assertEquals("Two built-in source rows",2,grid.getChildCount());
                    int width=((ViewGroup)grid.getChildAt(0)).getChildAt(0).getWidth();
                    assertTrue(width>0);
                    for(int i=0;i<2;i++){
                        ViewGroup row=(ViewGroup)grid.getChildAt(i);
                        assertEquals("desktop-source-card-row",row.getTag());
                        assertEquals(2,row.getChildCount());
                        assertEquals(View.VISIBLE,row.getChildAt(0).getVisibility());
                        assertTrue(Math.abs(width-row.getChildAt(0).getWidth())<=1);
                        assertEquals(View.VISIBLE,row.getChildAt(1).getVisibility());
                        assertTrue(Math.abs(width-row.getChildAt(1).getWidth())<=1);
                    }
                }else assertTrue("Unequal wide columns",Math.abs(first.getWidth()-second.getWidth())<=2);
                assertTrue("Wide column overlap",first.getLeft()>=second.getRight());
                if(!"wide-source-columns".equals(tag)&&!"desktop-source-columns".equals(tag)){
                    View outer=tagged(root,"screen-scroll"),nav=tagged(root,"bottom-navigation");
                    int full=outer.getHeight()+nav.getHeight();
                    float scale=Float.parseFloat(AppSettings.load(context).displayScale)/100f;
                    boolean shortSearch="wide-search-columns".equals(tag)&&full<=Math.round(460*scale*a.getResources().getDisplayMetrics().density);
                    if(shortSearch){
                        assertTrue("Short window result pane exceeds 70% of viewport",second.getHeight()<=Math.max(Math.round(80*scale*a.getResources().getDisplayMetrics().density),Math.round(full*.70f))+2);
                        assertEquals("Short window form clipped",((ScrollView)first).getChildAt(0).getHeight(),first.getHeight(),2);
                    }else assertEquals("Unaligned panes",first.getHeight(),second.getHeight(),2);
                    assertTrue("Missing independent result scrolling",second instanceof ScrollView);
                }
            }
        });
    }
    /** Exercise real row creation and measurement using three synthetic items.
     * No persistent library or journal data is changed. Restore the UI page
     * before the next main-thread event can observe the temporary fixtures. */
    private static void checkPanelIcon(View root,String title,int resource,java.util.Set<Integer> seen){
        View heading=find(root,v->{
            if(!"panel-title-row".equals(v.getTag())||!(v instanceof ViewGroup))return false;
            ViewGroup row=(ViewGroup)v;
            return row.getChildCount()>=2&&row.getChildAt(1) instanceof TextView&&
                    title.contentEquals(((TextView)row.getChildAt(1)).getText());
        });
        assertNotNull("Missing settings heading: "+title,heading);
        ViewGroup row=(ViewGroup)heading;
        View icon=row.getChildAt(0);
        TextView headingText=(TextView)row.getChildAt(1);
        if("מצב השימוש הכללי".equals(title)){
            assertEquals("Centered usage heading requires one balancing spacer",3,row.getChildCount());
            View balance=row.getChildAt(2);
            assertTrue("Expected a noninteractive balancing spacer",balance instanceof android.widget.Space&&!balance.isClickable());
            assertEquals("Usage heading is not centered",row.getWidth(),headingText.getLeft()+headingText.getRight(),2);
            assertEquals("Usage heading text is not centered",View.TEXT_ALIGNMENT_CENTER,headingText.getTextAlignment());
        }else assertEquals("Unexpected extra heading children: "+title,2,row.getChildCount());
        assertTrue("Missing settings icon: "+title,icon instanceof android.widget.ImageView);
        assertEquals("Wrong settings icon: "+title,Integer.valueOf(resource),icon.getTag());
        assertNotNull("Settings icon not rendered: "+title,((android.widget.ImageView)icon).getDrawable());
        assertTrue("Repeated icon among distinct settings groups: "+title,seen.add(resource));
        assertTrue("Zero-sized icon: "+title,icon.getWidth()>0&&icon.getHeight()>0);
    }
    private void checkCompactSettingsRows(View root,MainActivity activity,String tag,int cap){
        View row=tagged(root,tag);
        assertNotNull("Missing compact settings group "+tag,row);
        float density=activity.getResources().getDisplayMetrics().density;
        float scale=Float.parseFloat(AppSettings.load(context).displayScale)/100f;
        assertTrue("Unbounded settings row "+tag,row.getWidth()<=Math.round(cap*density*scale)+2);
        View parent=(View)row.getParent();
        assertEquals("Settings row not RTL aligned",parent.getWidth()-parent.getPaddingRight(),row.getRight(),2);
        if(row instanceof ViewGroup){
            ViewGroup children=(ViewGroup)row;
            for(int i=0;i<children.getChildCount();i++){
                View child=children.getChildAt(i);
                if(child.getVisibility()!=View.VISIBLE)continue;
                assertTrue("Settings control clipped outside row "+tag,child.getLeft()>=0&&child.getRight()<=row.getWidth()+1&&child.getWidth()>0);
                if(child instanceof TextView&&!(child instanceof EditText))completeText((TextView)child);
            }
        }
    }
    private void checkAttachedLibraryFilter(MainActivity a){
        ins.runOnMainSync(()->{
            View root=a.getWindow().getDecorView(),card=tagged(root,"library-results-card"),field=tagged(root,"library-filter-field");
            assertNotNull(card);assertNotNull(field);
            assertTrue("Library search floats outside its results",field.getParent()==card);
            assertEquals("Library filter not aligned with its results",card.getWidth()-card.getPaddingLeft()-card.getPaddingRight(),field.getWidth(),2);
        });
    }
    private void checkAdjacentHeadingCount(View root){
        View group=tagged(root,"heading-title-count");assertNotNull(group);
        LinearLayout pair=(LinearLayout)group;
        TextView title=(TextView)tagged(group,"graphic-panel-title"),count=(TextView)tagged(group,"graphic-panel-count");
        assertNotNull(title);assertNotNull(count);
        completeText(title);completeText(count);
        if(pair.getOrientation()==LinearLayout.HORIZONTAL){
            assertTrue("Count must follow the RTL title",title.getLeft()>=count.getRight());
            assertTrue("Count separated from title",title.getLeft()-count.getRight()<=Math.max(2,pair.getWidth()/8));
        }else{
            assertEquals("Wrapped count not aligned to its title",title.getRight(),count.getRight(),2);
            assertEquals("Wrapped badge must not keep a horizontal margin",0,((LinearLayout.LayoutParams)count.getLayoutParams()).rightMargin);
            assertTrue(count.getTop()>=title.getBottom());
        }
    }
    private void checkLocalLibraryRow(MainActivity a) throws Exception {
        NativeUi ui=actualUi(a);java.lang.reflect.Field rows=NativeUi.class.getDeclaredField("rows");rows.setAccessible(true);
        ins.runOnMainSync(()->{
            try{
                android.widget.ListView list=(android.widget.ListView)tagged(a.getWindow().getDecorView(),"bounded-results-list");
                org.json.JSONArray old=(org.json.JSONArray)rows.get(ui);
                try{
                    rows.set(ui,new org.json.JSONArray().put(new org.json.JSONObject().put("id","local:test").put("source","local").put("title","קובץ בדיקה.mp3").put("dateKind","unknown").put("durationMs",185000).put("size",2097152)));
                    View wrapper=list.getAdapter().getView(0,null,list);
                    wrapper.measure(View.MeasureSpec.makeMeasureSpec(Math.max(1,list.getWidth()),View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(0,View.MeasureSpec.UNSPECIFIED));wrapper.layout(0,0,wrapper.getMeasuredWidth(),wrapper.getMeasuredHeight());
                    View row=taggedIncludingHidden(wrapper,"result-row"),play=taggedIncludingHidden(wrapper,"library-play-action");assertNotNull(row);assertNotNull(play);
                    assertEquals("קובץ בדיקה",((TextView)row.findViewById(R.id.native_result_title)).getText().toString());
                    TextView metadata=(TextView)taggedIncludingHidden(row,"result-details");assertNotNull(metadata);assertFalse(metadata.getText().toString().contains("local"));assertFalse(metadata.getText().toString().contains("לא ידוע"));
                    int center=play.getHeight()/2;for(View v=play;v!=row&&v.getParent() instanceof View;v=(View)v.getParent())center+=v.getTop();
                    assertEquals("Library play button not vertically centered",row.getHeight()/2,center,2);
                    assertTrue(play.getBackground() instanceof android.graphics.drawable.RippleDrawable);
                    assertTrue(((android.graphics.drawable.RippleDrawable)play.getBackground()).getDrawable(0) instanceof android.graphics.drawable.InsetDrawable);assertEquals(View.VISIBLE,play.getVisibility());
                }finally{rows.set(ui,old);}
            }catch(Exception ex){throw new AssertionError(ex);}
        });
    }
    private void checkDesktopResultPairs(MainActivity a,int tab) throws Exception {
        NativeUi ui=actualUi(a);
        java.lang.reflect.Method grid=NativeUi.class.getDeclaredMethod(tab==2?"libraryGrid":"journalGrid");grid.setAccessible(true);
        java.lang.reflect.Field rowsField=NativeUi.class.getDeclaredField("rows");rowsField.setAccessible(true);
        ins.runOnMainSync(()->{
            try{
                if(!(Boolean)grid.invoke(ui))return;
                android.widget.ListView list=(android.widget.ListView)tagged(a.getWindow().getDecorView(),"bounded-results-list");
                assertNotNull(list);
                org.json.JSONArray old=(org.json.JSONArray)rowsField.get(ui);
                org.json.JSONArray items=new org.json.JSONArray();
                for(int i=0;i<3;i++){
                    String title=i==1?String.join(" ",java.util.Collections.nCopies(18,"כותרת ארוכה לבדיקה")):"כותרת קצרה "+i;
                    org.json.JSONObject item=new org.json.JSONObject().put("id","qa-desktop-"+i).put("title",title).put("source","nigun").put("size",2097152).put("durationMs",185000);
                    if(tab==3)item.put("eventId",i+1).put("existing",new org.json.JSONObject().put("title",title));
                    items.put(item);
                }
                try{
                    rowsField.set(ui,items);
                    android.widget.ListAdapter adapter=list.getAdapter();
                    assertEquals("Wrong number of paired rows",2,adapter.getCount());
                    ViewGroup pair=(ViewGroup)adapter.getView(0,null,list);
                    pair.measure(View.MeasureSpec.makeMeasureSpec(Math.max(1,list.getWidth()),View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(0,View.MeasureSpec.UNSPECIFIED));
                    pair.layout(0,0,pair.getMeasuredWidth(),pair.getMeasuredHeight());
                    View first=pair.getChildAt(0),second=pair.getChildAt(1);
                    assertEquals("Unequal result card heights",first.getHeight(),second.getHeight(),1);
                    assertEquals("Unequal result card widths",first.getWidth(),second.getWidth(),1);
                    assertTrue("Results are not RTL",first.getLeft()>=second.getRight());
                    completeText((TextView)first.findViewById(R.id.native_result_title));completeText((TextView)second.findViewById(R.id.native_result_title));
                    ViewGroup last=(ViewGroup)adapter.getView(1,pair,list);
                    last.measure(View.MeasureSpec.makeMeasureSpec(Math.max(1,list.getWidth()),View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(0,View.MeasureSpec.UNSPECIFIED));
                    assertEquals("Trailing placeholder not hidden",View.INVISIBLE,last.getChildAt(1).getVisibility());
                    assertEquals("Invisible stale row inflated the final card",last.getChildAt(0).getMeasuredHeight(),last.getMeasuredHeight(),1);
                }finally{rowsField.set(ui,old);}
            }catch(Exception ex){throw new AssertionError(ex);}
        });
    }
    private void checkSavedListBack(MainActivity activity,File dir) throws Exception {
        NativeUi ui=actualUi(activity);
        AtomicReference<android.app.AlertDialog> opened=new AtomicReference<>();
        try(android.database.MatrixCursor cursor=new android.database.MatrixCursor(new String[]{"id","name","query","sort"})){
            cursor.addRow(new Object[]{-1L,"י״א טבת תשפ״ו - י״ט טבת תשפ״ו","test","relevance"});
            cursor.moveToFirst();
            Store.SavedList list=new Store.SavedList(cursor);
            View panel=waitView(activity,v->"saved-list-panel".equals(v.getTag()));
            ins.runOnMainSync(()->{
                ViewGroup frame=(ViewGroup)panel;
                assertTrue(label(frame.getChildAt(0),AppText.saved_search_add));
                assertNull(find(panel,v->v instanceof TextView&&AppText.saved_searches.contentEquals(((TextView)v).getText())));
                ui.renderBookmarks(java.util.Collections.singletonList(list));
            });
            captureControl(activity,dir,"saved-list-items");
            ins.runOnMainSync(()->{
                ViewGroup items=(ViewGroup)find(panel,v->"saved-list-items".equals(v.getTag()));
                assertEquals(1,items.getChildCount());
                Button entry=(Button)items.getChildAt(0);
                assertTrue(entry.isClickable());
                assertEquals(View.TEXT_ALIGNMENT_CENTER,entry.getTextAlignment());
                assertEquals(list.name,entry.getText().toString());
                assertTrue(find(panel,v->"saved-searches".equals(v.getTag())).performClick());
                assertEquals(View.GONE,items.getVisibility());
                opened.set(ui.confirmBookmarkRemoval(list));
            });
            ins.waitForIdleSync();
            captureSurface(opened.get().getWindow(),dir,"saved-list-remove");
            ins.runOnMainSync(()->{
                android.app.AlertDialog remove=opened.get();
                assertEquals(AppText.saved_search_delete,remove.getButton(android.app.AlertDialog.BUTTON_POSITIVE).getText().toString());
                assertTrue(remove.getButton(android.app.AlertDialog.BUTTON_NEGATIVE).getWidth()>0);
                remove.onBackPressed();
                assertFalse(remove.isShowing());
                opened.set(ui.openBookmark(list));
            });
        }
        ins.waitForIdleSync();
        android.app.AlertDialog dialog=opened.get();
        try {
            captureWindow(dir,"saved-list-actions");
            captureSurface(dialog.getWindow(),dir,"saved-list-actions");
            ins.runOnMainSync(()->{
                assertEquals(AppText.close,dialog.getButton(android.app.AlertDialog.BUTTON_NEGATIVE).getText().toString());
                View delete=find(dialog.getWindow().getDecorView(),v->label(v,AppText.saved_search_delete));
                assertNotNull(delete);
                assertNotSame(delete,dialog.getButton(android.app.AlertDialog.BUTTON_NEGATIVE));
                dialog.onBackPressed();
            });
            ins.waitForIdleSync();
            assertFalse(dialog.isShowing());
        } finally {ins.runOnMainSync(dialog::dismiss);}
    }

    private void checkDestinationChoice(MainActivity a,File dir) throws Exception {
        View change=waitView(a,v->"settings-change-destination".equals(v.getTag()));
        String prior=AppSettings.load(context).treeUri;
        ins.runOnMainSync(()->assertTrue(change.performClick()));
        ins.waitForIdleSync();SystemClock.sleep(350);
        java.lang.reflect.Field chooser=MainActivity.class.getDeclaredField("destinationChoice");
        chooser.setAccessible(true);
        android.app.AlertDialog dialog=(android.app.AlertDialog)chooser.get(a);
        assertNotNull(dialog);
        ins.runOnMainSync(()->{
            View root=dialog.getWindow().getDecorView();
            completeText((TextView)tagged(root,"storage-local"));
            completeText((TextView)tagged(root,"storage-system"));
            View desktop=tagged(root,"storage-desktop");
            assertEquals(RuntimePlatform.isDesktopRuntime(),desktop!=null);
            if(desktop!=null)completeText((TextView)desktop);
        });
        captureWindow(dir,"storage-dialog");
        ins.runOnMainSync(dialog::cancel);
        ins.waitForIdleSync();
        assertEquals(prior,AppSettings.load(context).treeUri);
        { // Even the permission error must leave the entire footer visible.
            NativeUi ui=actualUi(a);
            AtomicReference<LocalFolderPicker> picker=new AtomicReference<>();
            ins.runOnMainSync(()->picker.set(LocalFolderPicker.show(a,ui,false,f->fail("Unexpected selection"))));
            try {
                ins.waitForIdleSync();SystemClock.sleep(600);captureWindow(dir,"local-directory-browser");
                java.lang.reflect.Field browser=LocalFolderPicker.class.getDeclaredField("dialog");
                browser.setAccessible(true);
                android.app.AlertDialog browserDialog=(android.app.AlertDialog)browser.get(picker.get());
                captureSurface(browserDialog.getWindow(),dir,"local-directory-browser");
                ins.runOnMainSync(()->{
                    View root=browserDialog.getWindow().getDecorView();
                    for(String title:new String[]{AppText.cancel,AppText.local_folder_picker_show_6,AppText.local_folder_picker_show_7}){
                        View action=find(root,v->v instanceof Button && title.contentEquals(((Button)v).getText()));
                        assertNotNull(title,action);
                        if(action.getVisibility()==View.GONE)continue;
                        Rect bounds=new Rect();
                        assertTrue(title,action.getGlobalVisibleRect(bounds));
                        assertTrue(title,bounds.height()>=action.getHeight()-1);
                    }
                });
            }
            finally { ins.runOnMainSync(()->picker.get().close()); }
        }
    }
    private void captureControl(MainActivity a,File dir,String tag) throws Exception {
        View target=waitView(a,v->tag.equals(v.getTag()));
        ins.runOnMainSync(()->target.requestRectangleOnScreen(new Rect(0,0,target.getWidth(),target.getHeight()),true));
        ins.waitForIdleSync();SystemClock.sleep(220);
        capture(a,dir,tag);
    }
    private void checkFirstDelete(MainActivity a,String tag){
        View parent=waitView(a,v->tag.equals(v.getTag()));
        EditText input=(EditText)find(parent,v->v instanceof EditText);
        assertNotNull(input);
        ins.runOnMainSync(()->{
            String before=input.getText().toString();
            assertFalse(before.isEmpty());
            input.clearFocus();
            long now=SystemClock.uptimeMillis();
            for(int action:new int[]{android.view.MotionEvent.ACTION_DOWN,android.view.MotionEvent.ACTION_UP}){
                android.view.MotionEvent event=android.view.MotionEvent.obtain(now,now,action,1,input.getHeight()/2f,0);
                try{input.dispatchTouchEvent(event);}finally{event.recycle();}
            }
            assertTrue(input.hasFocus());
            assertEquals(before.length(),input.getSelectionStart());
            assertEquals(before.length(),input.getSelectionEnd());
            input.dispatchKeyEvent(new android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN,android.view.KeyEvent.KEYCODE_DEL));
            input.dispatchKeyEvent(new android.view.KeyEvent(android.view.KeyEvent.ACTION_UP,android.view.KeyEvent.KEYCODE_DEL));
            assertEquals(before.substring(0,before.length()-1),input.getText().toString());
            input.setText(before);
            ((android.view.inputmethod.InputMethodManager)a.getSystemService(Context.INPUT_METHOD_SERVICE)).hideSoftInputFromWindow(input.getWindowToken(),0);
            input.clearFocus();
        });
        ins.waitForIdleSync();
    }
    private void capture(MainActivity a,File dir,String name) throws Exception {
        checkNav(a);captureWindow(dir,name);
    }
    // The API 34/35 Google APIs images can show a background Pixel Launcher
    // ANR after changing their display size. It is not the tested application.
    // Dismiss only this identified system dialog, retain evidence of it, and
    // never dismiss an ANR or error for Music Updater.
    private boolean dismissLauncherAnr(File dir) {
        android.view.accessibility.AccessibilityNodeInfo root=ins.getUiAutomation().getRootInActiveWindow();
        if(root==null)return false;
        try{
            if(!"android".contentEquals(root.getPackageName()))return false;
            boolean launcherAnr=false;
            for(android.view.accessibility.AccessibilityNodeInfo node:root.findAccessibilityNodeInfosByText("Pixel Launcher isn't responding")){
                try{if(node.getText()!=null&&"Pixel Launcher isn't responding".contentEquals(node.getText()))launcherAnr=true;}
                finally{node.recycle();}
            }
            if(!launcherAnr)return false;
            Bitmap evidence=ins.getUiAutomation().takeScreenshot();
            if(evidence!=null){
                try(FileOutputStream out=new FileOutputStream(new File(dir,"external-pixel-launcher-anr-"+SystemClock.elapsedRealtime()+".png"))){
                    if(!evidence.compress(Bitmap.CompressFormat.PNG,100,out))throw new AssertionError("Cannot save external ANR evidence");
                }catch(java.io.IOException error){throw new AssertionError(error);}
                finally{evidence.recycle();}
            }
            boolean closed=false;
            for(android.view.accessibility.AccessibilityNodeInfo node:root.findAccessibilityNodeInfosByViewId("android:id/aerr_close")){
                try{if(node.isEnabled()&&node.isClickable())closed|=node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK);}
                finally{node.recycle();}
            }
            if(!closed){
                for(android.view.accessibility.AccessibilityNodeInfo node:root.findAccessibilityNodeInfosByText("Close app")){
                    try{if(node.getText()!=null&&"Close app".contentEquals(node.getText())&&node.isEnabled()&&node.isClickable())closed|=node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK);}
                    finally{node.recycle();}
                }
            }
            assertTrue("Could not dismiss the identified external Pixel Launcher ANR",closed);
            android.util.Log.w("MusicUpdaterQA","Dismissed external Pixel Launcher ANR; app ANR checks remain enabled");
            SystemClock.sleep(350);
            return true;
        }finally{root.recycle();}
    }
    // Keep the full display screenshot and capture the app surface independently.
    // On older emulator images a forced display size can crop the compositor image.
    private void captureSurface(android.view.Window window,File dir,String name) throws Exception {
        ins.waitForIdleSync();
        java.util.concurrent.CompletableFuture<Integer> result=new java.util.concurrent.CompletableFuture<>();
        AtomicReference<Bitmap> target=new AtomicReference<>();
        ins.runOnMainSync(()->{
            View decor=window.getDecorView();
            assertTrue(decor.isShown()&&decor.getWidth()>0&&decor.getHeight()>0);
            Bitmap bitmap=Bitmap.createBitmap(decor.getWidth(),decor.getHeight(),Bitmap.Config.ARGB_8888);
            target.set(bitmap);
            android.view.PixelCopy.request(window,bitmap,result::complete,new android.os.Handler(android.os.Looper.getMainLooper()));
        });
        int status=result.get(5,java.util.concurrent.TimeUnit.SECONDS);
        Bitmap bitmap=target.get();
        try{
            assertEquals(name,android.view.PixelCopy.SUCCESS,status);
            try(FileOutputStream out=new FileOutputStream(new File(dir,name+"-surface.png"))){
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG,100,out));
            }
        }finally{bitmap.recycle();}
    }

    private void captureWindow(File dir,String name) throws Exception {
        dismissLauncherAnr(dir);
        Bitmap bitmap=ins.getUiAutomation().takeScreenshot();
        assertNotNull("Screenshot unavailable",bitmap);
        try(FileOutputStream out=new FileOutputStream(new File(dir,name+".png"))){assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG,100,out));}
        bitmap.recycle();
    }
    private NativeUi actualUi(MainActivity a) throws Exception {
        java.lang.reflect.Field field=MainActivity.class.getDeclaredField("nativeUi");field.setAccessible(true);
        NativeUi nativeUi=(NativeUi)field.get(a);assertNotNull(nativeUi);return nativeUi;
    }
    @Test public void resultMetadataOmitsUnknownAndApproximateMarkers() throws Exception {
        org.json.JSONObject item=new org.json.JSONObject();
        assertEquals("",NativeUi.resultDetails(item));
        item.put("sizeEstimate",2097152);
        String size=NativeUi.resultDetails(item);
        assertTrue(size.contains("2.0"));assertTrue(size.contains("MB"));
        assertFalse(size.contains("כ־"));assertFalse(size.contains("לא ידוע"));
        item.put("durationMs",185000);
        assertTrue(NativeUi.resultDetails(item).contains("3:05"));
        assertTrue(NativeUi.resultDetails(item).contains(" • "));
        org.json.JSONObject local=new org.json.JSONObject().put("source","local").put("sourceLabel","local").put("title","קובץ לדוגמה.MP3").put("dateKind","unknown").put("date",123456789L);
        assertEquals("קובץ לדוגמה",NativeUi.libraryResultTitle(local));assertEquals("",NativeUi.resultSourceLabel(local));assertEquals("",NativeUi.resultDetails(local));
        local.put("size",2097152).put("durationMs",185000);assertTrue(NativeUi.resultDetails(local).contains("3:05"));assertTrue(NativeUi.resultDetails(local).contains("MB"));
        local.put("source","news").put("sourceLabel","חדשות המוזיקה");assertEquals("חדשות המוזיקה",NativeUi.resultSourceLabel(local));assertEquals("קובץ לדוגמה",NativeUi.libraryResultTitle(local));
        assertEquals(63,new AppSettings().updateDays);
    }
    @Test public void nearlyCompleteSizeSummaryOmitsOnlyOneMissingFromLargeList(){
        assertFalse(NativeUi.showUnknownSizeCount(1,346,5000000));assertTrue(NativeUi.showUnknownSizeCount(1,3,5000));assertTrue(NativeUi.showUnknownSizeCount(2,346,5000000));assertTrue(NativeUi.showUnknownSizeCount(1,346,0));assertFalse(NativeUi.showUnknownSizeCount(0,346,5000000));
        assertEquals("קובץ",NativeUi.displayAudioTitle("קובץ.mp3"));assertEquals("אלבום.zip",NativeUi.displayAudioTitle("אלבום.zip"));
    }
    @Test public void compactDialogAndDropdownWidthRules(){
        assertEquals(1240,NativeUi.referencePopupWidth(1240,1336,220,420));
        assertEquals(80,NativeUi.referencePopupWidth(80,1336,220,420));
        assertEquals(150,NativeUi.referencePopupWidth(150,190,220,420));
        assertEquals(560,NativeDialogs.cappedWidth(728,1366,16,560));
        assertEquals(360,NativeDialogs.cappedWidth(360,1366,16,560));
        assertEquals(288,NativeDialogs.cappedWidth(600,320,16,560));
    }
    private void checkUniformSchedulePicker(MainActivity a,File dir,String key,String expected,boolean confirm) throws Exception {
        NativeUi nativeUi=actualUi(a);
        java.lang.reflect.Field pickerField=NativeUi.class.getDeclaredField("schedulePicker");pickerField.setAccessible(true);
        AtomicReference<android.app.TimePickerDialog> opened=new AtomicReference<>();
        ins.runOnMainSync(()->{
            View field=tagged(a.getWindow().getDecorView(),"schedule-time:"+key);
            assertTrue(field instanceof Button);
            field.requestRectangleOnScreen(new Rect(0,0,field.getWidth(),field.getHeight()),true);
            Rect visible=new Rect();assertTrue("Time field cannot be reached by scrolling",field.getGlobalVisibleRect(visible));
            assertTrue(field.performClick());
            try{opened.set((android.app.TimePickerDialog)pickerField.get(nativeUi));}
            catch(IllegalAccessException error){throw new AssertionError(error);}
        });
        ins.waitForIdleSync();SystemClock.sleep(250);
        android.app.TimePickerDialog dialog=opened.get();assertNotNull(dialog);
        ins.runOnMainSync(()->{
            assertTrue(dialog.isShowing());
            View decor=dialog.getWindow().getDecorView();
            View view=tagged(decor,"reference-schedule-time-picker");
            assertTrue("Missing shared native time picker",view instanceof android.widget.TimePicker);
            android.widget.TimePicker picker=(android.widget.TimePicker)view;
            assertTrue("Must use 24-hour mode",picker.is24HourView());
            assertEquals(View.LAYOUT_DIRECTION_LTR,picker.getLayoutDirection());
            assertNotNull("Must use hour/minute spinners on every width",find(picker,v->v instanceof android.widget.NumberPicker));
            assertTrue("Picker spans desktop window",decor.getWidth()<=Math.round(360*a.getResources().getDisplayMetrics().density)+2);
            java.time.LocalTime initial=java.time.LocalTime.parse(expected);
            assertEquals(initial.getHour(),picker.getHour());
            assertEquals(initial.getMinute(),picker.getMinute());
            picker.setHour(2);picker.setMinute(35);
        });
        if(confirm)captureWindow(dir,"schedule-unified-time-picker");
        ins.runOnMainSync(()->assertTrue(dialog.getButton(confirm?android.app.AlertDialog.BUTTON_POSITIVE:android.app.AlertDialog.BUTTON_NEGATIVE).performClick()));
        ins.waitForIdleSync();
        String wanted=confirm?"02:35":expected;
        long deadline=SystemClock.elapsedRealtime()+10000;
        boolean saved=false;
        do{
            AppSettings settings=AppSettings.load(context);
            if(wanted.equals("windowStart".equals(key)?settings.windowStart:settings.windowEnd)){saved=true;break;}
            SystemClock.sleep(100);
        }while(SystemClock.elapsedRealtime()<deadline);
        assertTrue("Schedule time not retained correctly: "+key,saved);
        waitView(a,v->("schedule-time:"+key).equals(v.getTag())&&v instanceof Button&&wanted.contentEquals(((Button)v).getText()));
    }
    private void checkOfflineCancelWaiting(MainActivity a,AppSettings chosen) throws Exception {
        verifyOffline();
        chosen.autoEnabled=true;chosen.save(context);
        NativeUi ui=actualUi(a);
        try{
            for(String phase:new String[]{"waiting","error","quota"}){
                SyncSession.writeState(context,phase,"בדיקת מצב המתנה ללא רשת",0,false,0,0);
                ins.runOnMainSync(ui::refresh);
                waitView(a,v->label(v,AppText.auto_pause));
                ins.runOnMainSync(()->{
                    View root=a.getWindow().getDecorView();
                    assertNull(tagged(root,"home-action-cancel"));
                    assertNull(tagged(root,"home-action-update"));
                    assertTrue(tagged(root,"home-action-refresh").isEnabled());
                });
            }
        }finally{
            SyncSession.writeState(context,"idle","",0,false,0,0);
            chosen.autoEnabled=false;chosen.save(context);Scheduler.configure(context);
        }
    }
    private void checkJournalDisclosure(MainActivity activity,File dir) throws Exception {
        // Use the actual three journal filters and test the collapsed and
        // expanded state. No special behavior at the desktop breakpoint.
        for(String filter:new String[]{"כפילויות","נכשלו","נחסמו"}){
            AtomicReference<View> before=new AtomicReference<>();ins.runOnMainSync(()->before.set(tagged(activity.getWindow().getDecorView(),"screen-scroll")));
            open(activity,filter,false);
            ins.runOnMainSync(()->assertSame("Journal kind rebuilt the scrolling surface",before.get(),tagged(activity.getWindow().getDecorView(),"screen-scroll")));
            ins.runOnMainSync(()->{
                View root=activity.getWindow().getDecorView();
                View raw=tagged(root,"journal-help-trigger");
                assertTrue("Missing journal explanation trigger",raw instanceof Button);
                Button trigger=(Button)raw;
                View detail=taggedIncludingHidden(root,"journal-help-content");
                assertNotNull(detail);
                assertEquals(View.GONE,detail.getVisibility());
                assertEquals(View.LAYOUT_DIRECTION_RTL,trigger.getLayoutDirection());
                assertEquals(View.TEXT_ALIGNMENT_VIEW_START,trigger.getTextAlignment());
                assertEquals(ViewGroup.LayoutParams.WRAP_CONTENT,trigger.getLayoutParams().width);
                View parent=(View)trigger.getParent();
                assertEquals("Disclosure must be at RTL start",parent.getWidth()-parent.getPaddingRight(),trigger.getRight(),2);
                assertNotNull("Disclosure arrow must sit on the right",trigger.getCompoundDrawables()[2]);
                assertNull("Unexpected far-left disclosure arrow",trigger.getCompoundDrawables()[0]);
                completeText(trigger);
                int intrinsic=(int)Math.ceil(Layout.getDesiredWidth(trigger.getText(),trigger.getPaint()))
                        +trigger.getCompoundPaddingLeft()+trigger.getCompoundPaddingRight();
                assertTrue("Text and arrow must not span entire panel",trigger.getWidth()<=Math.max(intrinsic,trigger.getMinimumWidth())+4);
                assertFalse(trigger.isSelected());
                trigger.requestRectangleOnScreen(new Rect(0,0,trigger.getWidth(),trigger.getHeight()),true);
                assertTrue(trigger.performClick());
                assertEquals(View.VISIBLE,detail.getVisibility());assertTrue(trigger.isSelected());
            });
            ins.waitForIdleSync();
            if("נחסמו".equals(filter))capture(activity,dir,"journal-filtered-explanation");
            ins.runOnMainSync(()->{
                View root=activity.getWindow().getDecorView();
                Button trigger=(Button)tagged(root,"journal-help-trigger");
                assertTrue(trigger.performClick());
                assertEquals(View.GONE,taggedIncludingHidden(root,"journal-help-content").getVisibility());
                assertFalse(trigger.isSelected());
            });
        }
        open(activity,"כפילויות",false);
    }
    private void checkOpenDateMenu(MainActivity a,File dir,String name,int part) throws Exception {
        NativeUi nativeUi=actualUi(a);
        java.lang.reflect.Field popupField=NativeUi.class.getDeclaredField("referenceChoice");popupField.setAccessible(true);
        AtomicReference<android.widget.ListPopupWindow> popupRef=new AtomicReference<>();
        java.util.concurrent.atomic.AtomicInteger expectedWidth=new java.util.concurrent.atomic.AtomicInteger();
        ins.runOnMainSync(()->{
            LinearLayout group=(LinearLayout)tagged(a.getWindow().getDecorView(),"date-fields:"+AppText.calendar_start);
            assertNotNull(group);
            View field=group.getChildAt(part);
            assertTrue(field instanceof Button);
            Button anchor=(Button)field;
            // Reset the real scroll ancestors before locating the start
            // selector. Verify it is visible, not just programmatically clickable.
            java.util.ArrayList<ScrollView> ancestors=new java.util.ArrayList<>();
            for(View parent=anchor;parent.getParent() instanceof View;){
                parent=(View)parent.getParent();
                if(parent instanceof ScrollView)ancestors.add((ScrollView)parent);
            }
            for(int i=ancestors.size()-1;i>=0;i--)ancestors.get(i).scrollTo(0,0);
            anchor.requestRectangleOnScreen(new Rect(0,0,anchor.getWidth(),anchor.getHeight()),true);
            Rect actual=new Rect();
            assertTrue("Start-date selector is outside the viewport",anchor.getGlobalVisibleRect(actual)&&actual.height()>=Math.min(anchor.getHeight(),Math.round(24*a.getResources().getDisplayMetrics().density)));
            Rect frame=new Rect();anchor.getWindowVisibleDisplayFrame(frame);
            float density=a.getResources().getDisplayMetrics().density;
            float scale=Float.parseFloat(AppSettings.load(a).displayScale)/100f;
            int margin=Math.round(12*density*scale);
            expectedWidth.set(Math.min(Math.max(1,frame.width()-2*margin),anchor.getWidth()));
            assertTrue(anchor.performClick());
        });
        ins.waitForIdleSync();SystemClock.sleep(500);
        ins.runOnMainSync(()->{
            try{popupRef.set((android.widget.ListPopupWindow)popupField.get(nativeUi));}catch(IllegalAccessException e){throw new AssertionError(e);}
            android.widget.ListPopupWindow popup=popupRef.get();assertNotNull("Reference dropdown missing",popup);
            assertTrue("Reference dropdown closed before selection",popup.isShowing());
            assertTrue("Date popup must not be narrower than its anchor",popup.getWidth()>=expectedWidth.get());
            assertTrue("Date popup must remain compact",popup.getWidth()<=Math.max(expectedWidth.get(),Math.round(240*a.getResources().getDisplayMetrics().density*Float.parseFloat(AppSettings.load(a).displayScale)/100f)));
            android.widget.ListView list=popup.getListView();assertNotNull(list);
            assertEquals(R.id.reference_choice_list,list.getId());
            assertTrue("Missing multiple options",list.getAdapter().getCount()>1);
            assertTrue("Current option not selected",list.getCheckedItemPosition()>=0);
            if(part==2)for(int index=0;index<list.getAdapter().getCount();index++)
                assertEquals(HebrewYearFormatter.format(NativeCalendar.MIN_YEAR+index),list.getAdapter().getItem(index));
            for(int i=0;i<list.getChildCount();i++){
                View option=list.getChildAt(i).findViewById(R.id.reference_choice_option);
                if(option instanceof TextView)completeText((TextView)option);
            }
            Rect visible=new Rect();assertTrue("Popup not visible",list.getGlobalVisibleRect(visible));
            int[] location=new int[2];list.getLocationOnScreen(location);
            Rect screen=new Rect();a.getWindow().getDecorView().getWindowVisibleDisplayFrame(screen);
            assertTrue("Popup outside visible window",location[0]>=screen.left-2&&location[1]>=screen.top-2&&location[0]+list.getWidth()<=screen.right+2&&location[1]+list.getHeight()<=screen.bottom+2);
        });
        captureWindow(dir,name);
        // Shell input reaches the actual focused popup window on all API levels.
        // Instrumentation-local key injection can be denied for a separate window.
        try (java.io.InputStream key = new android.os.ParcelFileDescriptor.AutoCloseInputStream(
                ins.getUiAutomation().executeShellCommand("input keyevent 4"))) {
            byte[] buffer=new byte[256]; while(key.read(buffer)!=-1){}
        }
        java.util.concurrent.atomic.AtomicBoolean showing=new java.util.concurrent.atomic.AtomicBoolean(true);
        long until=SystemClock.elapsedRealtime()+5000;
        do {
            ins.waitForIdleSync();
            ins.runOnMainSync(()->showing.set(popupRef.get().isShowing()));
            if(!showing.get())break;
            SystemClock.sleep(100);
        }while(SystemClock.elapsedRealtime()<until);
        assertFalse("Dropdown did not dismiss",showing.get());
        ins.runOnMainSync(()->assertNotNull("Back navigated away from date screen",
                tagged(a.getWindow().getDecorView(),"date-fields:"+AppText.calendar_start)));
    }
    private void checkNotices(MainActivity a,File dir) throws Exception {
        for(boolean error:new boolean[]{false,true}){
            String message=error?"בדיקת הודעת שגיאה":"בדיקת הודעת הצלחה";
            Bitmap bitmap=null;
            // Wait for the real rendered frame, not general UI idleness.
            // Keep the production timeout and all visible layout assertions.
            for(int attempt=0;attempt<2&&bitmap==null;attempt++){
                java.util.concurrent.CountDownLatch laidOut=new java.util.concurrent.CountDownLatch(1);
                AtomicReference<Throwable> layoutError=new AtomicReference<>();
                ins.runOnMainSync(()->{
                    try{
                        actualUi(a).message(message,error);
                        View root=a.getWindow().getDecorView();
                        assertNotNull("Fresh notice missing immediately after show",tagged(root,"reference-notice"));
                        assertNotNull("Bottom navigation missing",tagged(root,"bottom-navigation"));
                        root.getViewTreeObserver().addOnPreDrawListener(new android.view.ViewTreeObserver.OnPreDrawListener(){
                            @Override public boolean onPreDraw(){
                                if(root.getViewTreeObserver().isAlive())root.getViewTreeObserver().removeOnPreDrawListener(this);
                                try{
                                    View current=tagged(root,"reference-notice"),nav=tagged(root,"bottom-navigation");
                                    assertNotNull("Notice missing at first rendered frame",current);assertNotNull(nav);
                                    View icon=tagged(root,"reference-notice-icon");assertNotNull(icon);
                                    assertEquals(error?"שגיאה":"הצלחה",icon.getContentDescription());
                                    assertEquals(error?R.drawable.notice_error:R.drawable.notice_check,NativeUi.noticeIconResource(error));
                                    TextView text=(TextView)tagged(root,"reference-notice-text");assertNotNull(text);assertEquals(message,text.getText().toString());
                                    int[] pos=new int[2],navPos=new int[2];current.getLocationOnScreen(pos);nav.getLocationOnScreen(navPos);
                                    assertTrue("Notice overlaps navigation",pos[1]+current.getHeight()<navPos[1]);
                                    assertTrue("Notice outside window",pos[0]>=0&&pos[1]>=0);
                                    completeText(text);
                                }catch(Throwable failure){layoutError.set(failure);}finally{laidOut.countDown();}
                                return true;
                            }
                        });
                        root.invalidate();
                    }catch(Throwable failure){layoutError.set(failure);laidOut.countDown();}
                });
                assertTrue("Notice did not render",laidOut.await(10,java.util.concurrent.TimeUnit.SECONDS));
                if(layoutError.get()!=null)throw new AssertionError("Notice rendering failed",layoutError.get());
                Bitmap captured=ins.getUiAutomation().takeScreenshot();
                assertNotNull("Notice screenshot unavailable",captured);
                java.util.concurrent.atomic.AtomicBoolean visible=new java.util.concurrent.atomic.AtomicBoolean();
                ins.runOnMainSync(()->visible.set(tagged(a.getWindow().getDecorView(),"reference-notice")!=null));
                if(visible.get())bitmap=captured;
                else{captured.recycle();android.util.Log.i("MusicUpdaterQA","Notice timed out during screenshot; repeat fresh capture");}
            }
            assertNotNull("Notice expired during both screenshot captures",bitmap);
            try{
                ins.runOnMainSync(()->{
                    try{actualUi(a).message(message,error);}catch(Exception failure){throw new AssertionError(failure);}
                    View root=a.getWindow().getDecorView();View close=tagged(root,"reference-notice-close");
                    assertNotNull("Fresh notice close control missing",close);
                    assertTrue(close.performClick());assertNull(tagged(root,"reference-notice"));
                });
                try(FileOutputStream out=new FileOutputStream(new File(dir,(error?"notice-error":"notice-success")+".png"))){
                    assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG,100,out));
                }
            }finally{bitmap.recycle();}
        }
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
        settings.autoEnabled=false;settings.sourceBot=false;settings.treeUri="";settings.treeName="";
        settings.windowStart="01:00";settings.windowEnd="07:00";
        settings.dateMode="range";settings.dateCalendar="hebrew";
        settings.dateFrom=java.time.LocalDate.now().minusDays(10).toString();settings.dateTo=java.time.LocalDate.now().toString();
        settings.quotaMode="both";settings.generalQuotaMode="monthly";
        settings.excludedTitleWords=new ArrayList<>(java.util.Arrays.asList("ווקאלי","פורים","לייב","הופעה","רמיקס"));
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
                checkScroll(a,i);
                checkWidePanes(a,i);
                if(i==2||i==3)checkDesktopResultPairs(a,i);
                if(i==2){checkAttachedLibraryFilter(a);checkLocalLibraryRow(a);}
                capture(a,dir,"screen-"+i);
                if(i==3){
                    final MainActivity current=a;
                    ins.runOnMainSync(()->{
                        View heading=tagged(current.getWindow().getDecorView(),"journal-type-heading");
                        assertNotNull("Missing requested journal type heading",heading);
                        completeText((TextView)heading);TextView resultTitle=(TextView)tagged(current.getWindow().getDecorView(),"graphic-panel-title");assertTrue(((TextView)heading).getTextSize()>resultTitle.getTextSize());View resultHeading=tagged(current.getWindow().getDecorView(),"graphic-panel-heading");assertEquals("Journal result title has unnecessary art",1,((ViewGroup)resultHeading).getChildCount());
                        checkAdjacentHeadingCount(current.getWindow().getDecorView());
                    });
                    checkJournalDisclosure(a,dir);
                }
                if(i==0){
                    checkHome(a);checkNotices(a,dir);
                    // Simulate the persisted result of a real first selection,
                    // using the app's permitted, writable managed directory.
                    AppSettings chosen=AppSettings.load(context);
                    File destination=ManagedMusicDirectory.create(context);
                    chosen.treeUri=android.net.Uri.fromFile(destination).toString();
                    chosen.treeName=destination.getName();chosen.save(context);
                    open(a,NAV[1],true);open(a,NAV[0],true);
                    final MainActivity current=a;
                    long deadline=SystemClock.elapsedRealtime()+20000;
                    boolean hidden=false;
                    while(SystemClock.elapsedRealtime()<deadline){
                        AtomicReference<Boolean> result=new AtomicReference<>(false);
                        ins.runOnMainSync(()->{
                            View root=current.getWindow().getDecorView();
                            View picker=taggedIncludingHidden(root,"home-pick-destination");
                            result.set(picker!=null&&picker.getVisibility()==View.GONE
                                    &&find(root,x->x.isClickable()&&label(x,AppText.home_folder_select))==null
                                    &&find(root,x->x.isClickable()&&label(x,chosen.treeName))==null);
                        });
                        if(result.get()){hidden=true;break;}SystemClock.sleep(100);
                    }
                    assertTrue("A Home folder change remains after selecting the destination",hidden);
                    capture(a,dir,"home-with-destination");
                    checkOfflineCancelWaiting(a,chosen);
                }
                if(i==1){
                    captureControl(a,dir,"saved-list-panel");
                    View bookmark=waitView(a,v->"saved-searches".equals(v.getTag()));
                    ins.runOnMainSync(()->{
                        assertTrue(bookmark.isClickable());
                        assertEquals(AppText.saved_searches,bookmark.getContentDescription());
                        assertTrue(bookmark.getWidth()>=48*bookmark.getResources().getDisplayMetrics().density-1);
                    });
                    View modes=waitView(a,v->"reference-search-mode".equals(v.getTag()));
                    ins.runOnMainSync(()->{
                        assertTrue(((ViewGroup)modes).getChildAt(0).isSelected());
                        assertFalse(((ViewGroup)modes).getChildAt(1).isSelected());
                    });
                    EditText q=(EditText)waitView(a,v->v instanceof EditText);
                    ins.runOnMainSync(()->{q.requestFocus();q.setText("בדיקת חיפוש");});
                    assertTrue(q.getText().toString().contains("בדיקת"));
                    ins.runOnMainSync(()->q.clearFocus());
                    checkClear(a);checkReversibleAlternateSelection(a);checkOriginalSongRows(a,dir);checkSavedListBack(a,dir);open(a,AppText.search_mode_dates,false);
                    checkDates(a,true);
                    final MainActivity dateActivity=a;
                    ins.runOnMainSync(()->{
                        View root=dateActivity.getWindow().getDecorView();
                        View choice=taggedIncludingHidden(root,"bot-date-choice-panel");
                        assertNull("Removed monthly choice must not keep a hidden refresh target",choice);
                        View controls=tagged(root,"search-controls-card");
                        View action=tagged(root,"search-start-action");
                        assertNotNull(controls);assertNotNull(action);
                        assertTrue("Search action must remain inside scrollable form",action.getParent()==controls);
                    });
                    capture(a,dir,"search-dates");
                    checkOpenDateMenu(a,dir,"open-hebrew-month",1);
                    checkOpenDateMenu(a,dir,"open-hebrew-year",2);
                    NativeUi calendarUi=actualUi(a);ins.runOnMainSync(()->calendarUi.setSearchCalendar(false));ins.waitForIdleSync();checkDates(a,true);checkGregorianOrder(a);capture(a,dir,"search-dates-gregorian");
                    checkOpenDateMenu(a,dir,"open-gregorian-month",1);
                    ins.runOnMainSync(()->calendarUi.setSearchCalendar(true));ins.waitForIdleSync();
                }else if(i==2||i==3){
                    EditText field=(EditText)waitView(a,v->v instanceof EditText);
                    ins.runOnMainSync(()->field.setText("מסנן מקומי"));
                    NativeUi current=actualUi(a);
                    java.lang.reflect.Field filterState=NativeUi.class.getDeclaredField("filter");filterState.setAccessible(true);
                    long until=SystemClock.elapsedRealtime()+10000;
                    boolean applied=false;
                    while(SystemClock.elapsedRealtime()<until){
                        AtomicReference<String> value=new AtomicReference<>();
                        ins.runOnMainSync(()->{try{value.set((String)filterState.get(current));}catch(IllegalAccessException ex){throw new AssertionError(ex);}});
                        if("מסנן מקומי".equals(value.get())){applied=true;break;}SystemClock.sleep(100);
                    }
                    assertTrue("Reference live filter requires a search click",applied);
                    checkClear(a);
                }
            }
            for(int i=0;i<DETAILS.length;i++){
                open(a,DETAILS[i],false);
                waitView(a,v->label(v,AppText.settings_back_aria_label));
                if(i==0){
                    waitView(a,v->"schedule-automatic-card".equals(v.getTag()));
                    MainActivity scheduleActivity=a;
                    ins.runOnMainSync(()->assertNull(tagged(scheduleActivity.getWindow().getDecorView(),"schedule-window")));
                    if(width==320)capture(a,dir,"automatic-off");
                    AppSettings enabled=AppSettings.load(context);
                    enabled.autoEnabled=true;
                    enabled.save(context);
                    NativeUi scheduleUi=actualUi(a);
                    ins.runOnMainSync(scheduleUi::refresh);
                    waitView(a,v->"schedule-window".equals(v.getTag()));
                }
                checkScroll(a,5);
                final int section=i;final MainActivity current=a;
                ins.runOnMainSync(()->{
                    View root=current.getWindow().getDecorView();
                    checkReferenceBack(root);
                    java.util.HashSet<Integer> seen=new java.util.HashSet<>();
                    if(section==0){
                        checkPanelIcon(root,AppText.schedule_strong,R.drawable.entry_time,seen);
                        checkPanelIcon(root,AppText.schedule_h2_2,R.drawable.entry_date,seen);
                        checkPanelIcon(root,AppText.auto_conditions,R.drawable.entry_connection_power,seen);
                        if(!RuntimePlatform.isGesher())checkPanelIcon(root,AppText.auto_system_settings,R.drawable.entry_background_power,seen);
                    }
                    else if(section==1){
                        checkPanelIcon(root,AppText.quotas_h2,R.drawable.entry_download_quota,seen);
                        checkPanelIcon(root,AppText.quotas_h2_2,R.drawable.entry_network_quota,seen);
                        checkPanelIcon(root,AppText.traffic_dashboard_title,R.drawable.entry_usage,seen);
                        checkPanelIcon(root,AppText.settings_quota_daily,R.drawable.entry_quota_day,seen);
                        checkPanelIcon(root,AppText.settings_quota_monthly,R.drawable.entry_quota_month,seen);
                        checkPanelIcon(root,"מצב השימוש הכללי",R.drawable.entry_usage_overview,seen);
                    }
                    else if(section==2){
                        checkPanelIcon(root,AppText.settings_download_preferences,R.drawable.entry_download,seen);
                        checkPanelIcon(root,AppText.search_options,R.drawable.entry_date,seen);
                        checkPanelIcon(root,AppText.fallback_title,R.drawable.entry_switch_source,seen);
                        checkPanelIcon(root,AppText.file_metadata_title,R.drawable.entry_file_info,seen);
                        checkPanelIcon(root,AppText.schedule_h3,R.drawable.entry_file_filter,seen);
                        View merged=tagged(root,"version-and-size-preferences");
                        assertNotNull("Missing combined version/size settings card",merged);
                        assertEquals(1,countTagged(root,"version-and-size-preferences"));
                        assertNotNull("Version preference must be in combined card",tagged(merged,"reference-switch"));
                        assertNotNull("Queue size must be in combined card",find(merged,v->label(v,"דחייה לסוף התור מעל (MB)")));
                        assertNotNull("Maximum size must be in combined card",find(merged,v->label(v,AppText.quotas_max_file_mb+" (MB)")));
                        assertNull("Old independent size card remains",find(root,v->label(v,"סדר וסינון לפי נפח קובץ")));
                        checkPanelIcon(root,AppText.archive_title,R.drawable.entry_archive,seen);
                    }
                    else if(section==3){
                        checkPanelIcon(root,"תיקיית שמירה וגישה לאחסון",R.drawable.entry_folder,seen);assertEquals("Duplicate storage card",1,countTagged(root,"storage-destination-card"));
                        checkPanelIcon(root,"סידור הקבצים",R.drawable.entry_folder_tree,seen);
                        checkPanelIcon(root,AppText.storage_h2_2,R.drawable.entry_album_folders,seen);
                    }
                    else if(section==4){
                        checkPanelIcon(root,AppText.page_options,R.drawable.entry_list_rows,seen);
                        checkPanelIcon(root,AppText.settings_appearance,R.drawable.entry_theme,seen);
                        checkPanelIcon(root,AppText.settings_display_options,R.drawable.entry_display_scale,seen);
                    }
                    if(section==0){
                        assertFullWidth(root,"schedule-automatic-card");
                        assertFullWidth(root,"schedule-date-card");
                        checkReferenceSwitch(root);horizontalGroup(root,"schedule-window",2);checkCalendarChoice(root);
                        // No width-dependent alternate control is allowed.
                        assertNull(tagged(root,"schedule-time-parts:windowStart"));
                        assertNull(tagged(root,"schedule-time-parts:windowEnd"));
                        for(String key:new String[]{"windowStart","windowEnd"}){
                            View field=tagged(root,"schedule-time:"+key);
                            assertTrue("Missing uniform HH:mm control: "+key,field instanceof Button);
                            assertTrue(((Button)field).getText().toString().matches("[0-9]{2}:[0-9]{2}"));
                            assertEquals(View.TEXT_DIRECTION_LTR,field.getTextDirection());
                            completeText((Button)field);
                        }
                        View panel=tagged(root,"settings-content-width");
                        View body=tagged(root,"screen-body");
                        float density=current.getResources().getDisplayMetrics().density;
                        float textScale=Float.parseFloat(AppSettings.load(context).textScale)/100f;
                        float scale=Float.parseFloat(AppSettings.load(context).displayScale)/100f;
                        if(body.getWidth()/density/Math.max(.9f,scale)/Math.max(1f,textScale*current.getResources().getConfiguration().fontScale)>=1100)
                            assertTrue("Desktop schedule too wide",panel.getWidth()<=Math.round(1168*scale*density)+2);
                        checkDateFields(root,AppText.calendar_start);
                        View conditions=tagged(root,"schedule-conditions-card");
                        assertNotNull(conditions);
                        checkCompactSettingsRows(conditions,current,"compact-toggle-row",360);
                        assertNull("Time-window explanation under unrelated condition",find(conditions,v->label(v,AppText.schedule_p_2)));
                    }else if(section==1){
                        assertEquals("General usage summary duplicated or missing",1,countTagged(root,"general-usage-card"));
                        assertTrue("Usage total duplicated",countTagged(root,"general-usage-total")<=1);
                        assertTrue("Usage remaining duplicated",countTagged(root,"general-usage-remaining")<=1);
                        assertFullWidth(root,"full-width-numeric");assertTrue("Quota choices must be inline",countTagged(root,"quota-mode-segments")>=3);
                        View unitGroup=tagged(root,"numeric-value-unit");assertNotNull(unitGroup);
                        View unit=tagged(unitGroup,"numeric-unit");assertNotNull(unit);
                        View field=(View)unitGroup.getParent();
                        assertEquals("Quota and unit must stay centered",field.getWidth(),unitGroup.getLeft()+unitGroup.getRight(),2);
                        EditText compact=(EditText)find(tagged(root,"compact-numeric"),v->v instanceof EditText);
                        assertEquals(android.view.Gravity.CENTER_HORIZONTAL,compact.getGravity()&android.view.Gravity.HORIZONTAL_GRAVITY_MASK);
                        View number=find(unitGroup,v->v instanceof EditText);assertNotNull(number);
                        assertTrue("Number and unit must be adjacent",Math.abs(number.getRight()-unit.getLeft())<=2);
                    }else if(section==6){
                        assertNotNull(tagged(root,"catalog-update-button"));
                    }else if(section==2){
                        checkCompactSettingsRows(root,current,"compact-numeric-row",360);
                        horizontalGroup(root,"parallel-download-options",2);
                    }else if(section==7){
                        assertNotNull(find(root,v->label(v,AppText.guide_start)));
                        assertNotNull(find(root,v->label(v,AppText.guide_retry_body)));
                    }else if(section==5){
                        checkPanelIcon(root,AppText.settings_download_title_filter,R.drawable.entry_word_filter,seen);
                        checkPanelIcon(root,AppText.duplicate_checks,R.drawable.entry_shield,seen);
                        assertNotNull(find(root,v->label(v,AppText.duplicate_level)));
                        assertNotNull(find(root,v->label(v,AppText.duplicate_audio)));
                        checkPanelIcon(root,AppText.reference_scan_title,R.drawable.entry_folder_scan,seen);
                        View folder=tagged(root,"reference-folder-button");assertTrue(folder instanceof Button);completeText((Button)folder);
                        assertNotNull(tagged(root,"reference-scan-status"));
                        assertNotNull(tagged(root,"reference-scan-actions"));
                        ViewGroup actions=(ViewGroup)tagged(root,"reference-scan-actions");
                        assertTrue(actions.getChildCount()>=1&&actions.getChildCount()<=2);assertEquals(LinearLayout.VERTICAL,((LinearLayout)actions).getOrientation());if(actions.getChildCount()==2)assertEquals("reference-scan-button",actions.getChildAt(0).getTag());
                        if(actions.getChildCount()==1)assertNull(tagged(root,"reference-scan-reset"));
                    }else if(section==3){
                        View desktopColumns=tagged(root,"desktop-storage-columns");
                        if(desktopColumns!=null){
                            ViewGroup columns=(ViewGroup)desktopColumns;
                            assertEquals(2,columns.getChildCount());
                            assertEquals(1,((ViewGroup)columns.getChildAt(0)).getChildCount());
                            assertEquals(2,((ViewGroup)columns.getChildAt(1)).getChildCount());
                        }
                        View change=tagged(root,"settings-change-destination");
                        assertNotNull("Folder change must remain available in settings",change);
                        assertTrue(change.isClickable());
                        if(!RuntimePlatform.isDesktopRuntime())
                            assertNull("Windows folder exposed on a physical Android device",find(root,x->label(x,AppText.settings_storage_shared)));
                    }
                });
                capture(a,dir,"settings-"+i);
                if(width==320){
                    if(section==0)captureControl(a,dir,"compact-numeric-row");
                    if(section==5)captureControl(a,dir,"reference-scan-actions");
                    if(section==1)captureControl(a,dir,"monthly-presets");
                    if(section==3){
                        checkDestinationChoice(a,dir);
                        captureControl(a,dir,"month-folder-card");
                        captureControl(a,dir,"album-folder-card");
                    }
                    if(section==2)captureControl(a,dir,"version-and-size-preferences");
                    if(section==5){
                        captureControl(a,dir,"word-disclosure");
                        ViewGroup collapsed=(ViewGroup)waitView(a,v->"word-list".equals(v.getTag()));
                        assertEquals(3,collapsed.getChildCount());
                        for(int n=0;n<3;n++){
                            Button chip=(Button)collapsed.getChildAt(n);
                            completeText(chip);
                            assertTrue(chip.getWidth()<collapsed.getWidth()/2);
                            assertNotNull(chip.getCompoundDrawablesRelative()[2]);
                            if(n>0 && chip.getTop()==collapsed.getChildAt(n-1).getTop())
                                assertTrue(chip.getRight()<collapsed.getChildAt(n-1).getLeft());
                        }
                        if(a.getResources().getConfiguration().fontScale<=1f)
                            assertEquals(collapsed.getChildAt(0).getTop(),collapsed.getChildAt(2).getTop());
                        View disclosure=waitView(a,v->"word-disclosure".equals(v.getTag()));
                        assertEquals("הצגת עוד מילים",((TextView)disclosure).getText().toString());
                        ins.runOnMainSync(disclosure::performClick);
                        captureControl(a,dir,"word-list");
                        ViewGroup words=(ViewGroup)waitView(a,v->"word-list".equals(v.getTag()));
                        assertEquals(5,words.getChildCount());
                        assertEquals(words.getChildAt(0).getTop(),words.getChildAt(1).getTop());
                        ins.runOnMainSync(waitView(a,v->"word-disclosure".equals(v.getTag()))::performClick);

                    }
                }
                if(section==1||section==2){
                    String focusTag=section==1?"numeric-value-unit":"parallel-download-options";
                    ins.runOnMainSync(()->{
                        View focus=tagged(current.getWindow().getDecorView(),focusTag);
                        if(focus!=null)focus.requestRectangleOnScreen(new Rect(0,0,focus.getWidth(),focus.getHeight()),true);
                    });
                    ins.waitForIdleSync();SystemClock.sleep(300);
                    capture(a,dir,focusTag);
                }
                if(section==1&&width==320){
                    checkFirstDelete(a,"full-width-numeric");
                    checkFirstDelete(a,"compact-numeric");
                }
                if(i==0){
                    checkUniformSchedulePicker(a,dir,"windowEnd","07:00",false);
                    checkUniformSchedulePicker(a,dir,"windowStart","01:00",true);
                }
                open(a,AppText.settings_back_aria_label,false);
            }
        } finally{
            if(a!=null){MainActivity activity=a;ins.runOnMainSync(activity::finish);}
            previous.save(context);
        }
    }
}
