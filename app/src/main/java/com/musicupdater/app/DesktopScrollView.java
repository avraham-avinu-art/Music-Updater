package com.musicupdater.app;

import android.content.Context;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.ScrollView;

/** Native wheel support also for desktop bridges using SOURCE_POSITION or AXIS_SCROLL. */
class DesktopScrollView extends ScrollView {
    private int restoreY=-1;
    private final ScrollMotion motion=new ScrollMotion();
    DesktopScrollView(Context context){super(context);setDefaultFocusHighlightEnabled(false);}
    int retainedScrollY(){return restoreY>=0?restoreY:getScrollY();}
    void clearRetainedScroll(){restoreY=-1;}
    void restoreOnLayout(int y){restoreY=Math.max(0,y);requestLayout();}
    @Override protected void onLayout(boolean changed,int l,int t,int r,int b){
        super.onLayout(changed,l,t,r,b);
        if(restoreY>=0){int y=restoreY;restoreY=-1;scrollTo(0,y);}
    }
    // Explicit scroll axes are accepted even on MOVE/HOVER_MOVE from a bridge.
    // Gesture distance (Android axis 51) is already in display pixels.
    static float wheelDistance(Context context,MotionEvent event){
        int action=event.getActionMasked();
        if(action!=MotionEvent.ACTION_SCROLL&&action!=MotionEvent.ACTION_MOVE&&action!=MotionEvent.ACTION_HOVER_MOVE)return 0;
        float pixels=event.getAxisValue(MotionEvent.AXIS_GESTURE_SCROLL_Y_DISTANCE);
        for(int i=0;i<event.getHistorySize();i++)pixels+=event.getHistoricalAxisValue(MotionEvent.AXIS_GESTURE_SCROLL_Y_DISTANCE,0,i);
        if(Float.isFinite(pixels)&&pixels!=0){
            return pixels;
        }
        float vertical=event.getAxisValue(MotionEvent.AXIS_VSCROLL);
        for(int i=0;i<event.getHistorySize();i++)vertical+=event.getHistoricalAxisValue(MotionEvent.AXIS_VSCROLL,0,i);
        if(vertical==0){vertical=event.getAxisValue(MotionEvent.AXIS_SCROLL);for(int i=0;i<event.getHistorySize();i++)vertical+=event.getHistoricalAxisValue(MotionEvent.AXIS_SCROLL,0,i);}
        if(!Float.isFinite(vertical)||vertical==0)return 0;
        float factor=ViewConfiguration.get(context).getScaledVerticalScrollFactor();
        if(!Float.isFinite(factor)||factor<=0)factor=48*context.getResources().getDisplayMetrics().density;
        return -vertical*factor;
    }
    /** Some Windows bridges expose raw parallel two-finger POSITION motion,
     * not ACTION_SCROLL. Never treat single-finger mouse movement, pinch, or
     * ordinary touchscreen dragging as a scroll event. */
    static boolean rawTwoFingerSource(MotionEvent event,boolean desktop){
        if(event.isFromSource(android.view.InputDevice.SOURCE_TOUCHPAD))return true;
        // Some bridges send parallel touch contacts tagged as touchscreen,
        // mouse or generic position input. Limit fallback to desktop runtimes.
        return desktop&&(event.isFromSource(android.view.InputDevice.SOURCE_TOUCHSCREEN)
                ||event.isFromSource(android.view.InputDevice.SOURCE_MOUSE)
                ||event.isFromSource(android.view.InputDevice.SOURCE_CLASS_POSITION)
                ||event.getSource()==android.view.InputDevice.SOURCE_UNKNOWN);
    }
    static final class ScrollMotion {
        private int device=-1,id0=-1,id1=-1,streamDevice=-1,streamSource;
        private float x0,y0,x1,y1;
        private boolean recognized;
        private final ScrollDeltaAccumulator fraction=new ScrollDeltaAccumulator();
        private void resetPair(){device=id0=id1=-1;}
        void clearFraction(){fraction.reset();}
        void reset(){resetPair();streamDevice=-1;streamSource=0;recognized=false;clearFraction();}
        boolean recognized(){return recognized;}
        private int accept(float delta){
            recognized=Float.isFinite(delta)&&delta!=0;
            return recognized?fraction.add(delta):0;
        }
        int pixels(Context context,MotionEvent event){
            recognized=false;
            int source=event.getSource(),currentDevice=event.getDeviceId();
            if(streamDevice!=currentDevice||streamSource!=source){
                resetPair();clearFraction();streamDevice=currentDevice;streamSource=source;
            }
            int action=event.getActionMasked();
            float direct=wheelDistance(context,event);
            if(Float.isFinite(direct)&&direct!=0){resetPair();return accept(direct);}
            if(!rawTwoFingerSource(event,RuntimePlatform.isDesktopRuntime())||event.getPointerCount()!=2
                    ||action==MotionEvent.ACTION_CANCEL||action==MotionEvent.ACTION_UP||action==MotionEvent.ACTION_POINTER_UP){resetPair();if(action==MotionEvent.ACTION_CANCEL||action==MotionEvent.ACTION_UP||action==MotionEvent.ACTION_POINTER_UP)clearFraction();return 0;}
            int first=event.getPointerId(0),second=event.getPointerId(1),dev=event.getDeviceId();
            float a=event.getX(0),b=event.getY(0),c=event.getX(1),d=event.getY(1);
            // Android may reorder pointer indices between samples. Track contacts
            // by ID, including when only one of the two positions was updated.
            boolean prior=device==dev&&id0==first&&id1==second;
            if(device==dev&&id0==second&&id1==first){
                float tx=x0,ty=y0;
                x0=x1;y0=y1;x1=tx;y1=ty;
                id0=first;id1=second;prior=true;
            }
            if(!prior&&event.getHistorySize()>0){
                x0=event.getHistoricalX(0,0);y0=event.getHistoricalY(0,0);
                x1=event.getHistoricalX(1,0);y1=event.getHistoricalY(1,0);prior=true;
            }
            float spread=(a-c)-(x0-x1),dx=(a-x0+c-x1)/2f,dy0=b-y0,dy1=d-y1,dy=(dy0+dy1)/2f;
            // Keep the previous pair as the baseline for staggered reports.
            // A stationary finger alone cannot move the screen.
            if(prior&&(action==MotionEvent.ACTION_MOVE||action==MotionEvent.ACTION_HOVER_MOVE)
                    &&((a==x0&&b==y0)!=(c==x1&&d==y1))){
                device=dev;id0=first;id1=second;
                return 0;
            }
            device=dev;id0=first;id1=second;x0=a;y0=b;x1=c;y1=d;
            if(!prior||(action!=MotionEvent.ACTION_MOVE&&action!=MotionEvent.ACTION_HOVER_MOVE)||dy0*dy1<=0||Math.abs(dy)<Math.abs(dx)
                    ||Math.abs(dy0-dy1)>Math.abs(dy)||Math.abs(spread)>Math.abs(dy))return 0;
            return accept(-dy);
        }
    }
    static void installListWheel(android.widget.ListView list){
        ScrollMotion motion=new ScrollMotion();
        list.setOnGenericMotionListener((v,event)->{
            int delta=motion.pixels(list.getContext(),event);
            if(!motion.recognized())return false;
            if(delta!=0&&list.canScrollVertically(delta>0?1:-1))list.scrollListBy(delta);
            // Do not pass fractional or edge events to a second rounding path.
            return true;
        });
    }
    static boolean move(View view,int delta){
        if(view==null||delta==0||!view.isShown())return false;
        int before=view.getScrollY();
        // ScrollView.scrollTo clamps to its real child/viewport geometry.
        // canScrollVertically() uses estimated scroll range/offset; on some
        // layouts it rejects a reverse wheel even while the view is offset.
        if(view instanceof ScrollView){
            if(delta<0&&before<=0)return false;
            view.scrollTo(view.getScrollX(),Math.max(0,before+delta));
        }else{
            if(!view.canScrollVertically(delta>0?1:-1))return false;
            view.scrollBy(0,delta);
        }
        boolean moved=before!=view.getScrollY();
        // An actual user scroll supersedes a pending programmatic restore.
        if(moved&&view instanceof DesktopScrollView)((DesktopScrollView)view).clearRetainedScroll();
        return moved;
    }
    @Override public boolean onGenericMotionEvent(MotionEvent event){
        int delta=motion.pixels(getContext(),event);
        if(motion.recognized()){if(delta!=0)move(this,delta);return true;}
        return super.onGenericMotionEvent(event);
    }
}
