package com.musicupdater.app;

import android.content.Context;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.ScrollView;

/** Native wheel support also for desktop bridges using SOURCE_POSITION or AXIS_SCROLL. */
class DesktopScrollView extends ScrollView {
    DesktopScrollView(Context context){super(context);setDefaultFocusHighlightEnabled(false);}
    static int wheelPixels(Context context,MotionEvent event){
        if(event.getActionMasked()!=MotionEvent.ACTION_SCROLL)return 0;
        float vertical=event.getAxisValue(MotionEvent.AXIS_VSCROLL);
        if(vertical==0)vertical=event.getAxisValue(MotionEvent.AXIS_SCROLL);
        if(!Float.isFinite(vertical)||vertical==0)return 0;
        float factor=ViewConfiguration.get(context).getScaledVerticalScrollFactor();
        if(!Float.isFinite(factor)||factor<=0)factor=48*context.getResources().getDisplayMetrics().density;
        int delta=Math.round(Math.max(-10000f,Math.min(10000f,-vertical*factor)));
        return delta!=0?delta:vertical>0?-1:1;
    }
    static boolean move(View view,int delta){
        if(view==null||delta==0||!view.isShown()||!view.canScrollVertically(delta>0?1:-1))return false;
        int before=view.getScrollY();
        view.scrollBy(0,delta);
        return before!=view.getScrollY();
    }
    @Override public boolean onGenericMotionEvent(MotionEvent event){
        int delta=wheelPixels(getContext(),event);
        return delta!=0&&move(this,delta)||super.onGenericMotionEvent(event);
    }
}
