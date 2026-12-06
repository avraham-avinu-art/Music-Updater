package com.musicupdater.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.view.View;
import android.widget.Switch;

/** Pixel-stable native switch matching the final 1.0.38 CSS geometry.
 * Android Switch retains its checked state, accessible switch role, focus and
 * touch handling. Only its artwork is replaced; RTL does not invert artwork. */
final class ReferenceSwitch extends Switch {
    private final int width,height,thumb,inset,offTrack,offLine,onTrack,offThumb,onThumb;
    private final boolean light;
    private final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);

    ReferenceSwitch(Context context,int width,int height,int thumb,int inset,
                    int offTrack,int offLine,int onTrack,int offThumb,int onThumb,boolean light){
        super(context);
        this.width=width;this.height=height;this.thumb=thumb;this.inset=inset;
        this.offTrack=offTrack;this.offLine=offLine;this.onTrack=onTrack;this.offThumb=offThumb;this.onThumb=onThumb;this.light=light;
        GradientDrawable rail=new GradientDrawable(){
            @Override public boolean getPadding(Rect rect){rect.set(inset,0,inset,0);return true;}
        };
        rail.setSize(width,height);rail.setColor(Color.TRANSPARENT);
        GradientDrawable knob=new GradientDrawable();knob.setSize(thumb,thumb);knob.setColor(Color.TRANSPARENT);
        setTrackTintList(null);setThumbTintList(null);setTrackDrawable(rail);setThumbDrawable(knob);
        setSwitchMinWidth(width);setSplitTrack(false);setShowText(false);
    }

    @Override protected void onDraw(Canvas canvas){
        super.onDraw(canvas);
        float x=length()==0?(getWidth()-width)/2f:getLayoutDirection()==View.LAYOUT_DIRECTION_RTL?getPaddingLeft():getWidth()-getPaddingRight()-width;
        float y=(getHeight()-height)/2f;
        float radius=height/2f, stroke=Math.max(1f,height/28f);
        paint.setStyle(Paint.Style.FILL);paint.setColor(isChecked()?onTrack:offTrack);
        canvas.drawRoundRect(x,y,x+width,y+height,radius,radius,paint);
        if(!isChecked()){
            paint.setStyle(Paint.Style.STROKE);paint.setStrokeWidth(stroke);paint.setColor(offLine);
            canvas.drawRoundRect(x+stroke/2,y+stroke/2,x+width-stroke/2,y+height-stroke/2,radius-stroke/2,radius-stroke/2,paint);
        }
        float centerX=isChecked()?x+width-inset-thumb/2f:x+inset+thumb/2f;
        paint.setStyle(Paint.Style.FILL);paint.setColor(isChecked()?onThumb:offThumb);
        canvas.drawCircle(centerX,y+height/2f,thumb/2f,paint);
        // The original light theme uses white on white. A thin existing
        // control-color outline keeps the unchecked thumb distinguishable.
        if(light&&!isChecked()){
            paint.setStyle(Paint.Style.STROKE);paint.setStrokeWidth(stroke);paint.setColor(offLine);
            canvas.drawCircle(centerX,y+height/2f,thumb/2f-stroke/2,paint);
        }
        if(isFocused()&&!isInTouchMode()){
            paint.setStyle(Paint.Style.STROKE);paint.setStrokeWidth(2*stroke);paint.setColor(onTrack);
            canvas.drawRoundRect(x-stroke,y-stroke,x+width+stroke,y+height+stroke,radius,radius,paint);
        }
        paint.setStyle(Paint.Style.FILL);
    }
}
