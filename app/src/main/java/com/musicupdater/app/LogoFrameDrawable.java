package com.musicupdater.app;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.GradientDrawable;

/**
 * A static, subtle brand gradient along existing rounded card outlines.
 * No animation, layout insets, or extra bitmap allocations per frame.
 * The normal GradientDrawable still supplies the fill and rounded outline.
 */
final class LogoFrameDrawable extends GradientDrawable {
    // Purple, blue, cyan and mint, sampled visually from the local brand icon.
    private static final int[] LOGO={0xffa540f7,0xff4486fa,0xff18d7ed,0xff0ee4a5};
    private final int[] colors=new int[LOGO.length];
    private final Paint edge=new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Rect cachedBounds=new Rect();
    private final RectF path=new RectF();
    private final float radius, thickness;

    LogoFrameDrawable(int[] fill,int neutralBorder,float radius,float thickness,float intensity){
        super(Orientation.TL_BR,fill);
        this.radius=radius;
        this.thickness=thickness;
        setCornerRadius(radius);
        for(int i=0;i<LOGO.length;i++)colors[i]=mix(neutralBorder,LOGO[i],intensity);
        edge.setStyle(Paint.Style.STROKE);
        edge.setStrokeWidth(thickness);
    }

    private static int mix(int base,int hue,float amount){
        float keep=1f-amount;
        return Color.argb(Color.alpha(base),
                Math.round(Color.red(base)*keep+Color.red(hue)*amount),
                Math.round(Color.green(base)*keep+Color.green(hue)*amount),
                Math.round(Color.blue(base)*keep+Color.blue(hue)*amount));
    }

    @Override public void draw(Canvas canvas){
        super.draw(canvas);
        Rect bounds=getBounds();
        if(bounds.width()<=thickness||bounds.height()<=thickness)return;
        if(!cachedBounds.equals(bounds)){
            cachedBounds.set(bounds);
            float half=thickness/2f;
            path.set(bounds.left+half,bounds.top+half,bounds.right-half,bounds.bottom-half);
            edge.setShader(new LinearGradient(bounds.left,bounds.top,bounds.right,bounds.bottom,colors,null,Shader.TileMode.CLAMP));
        }
        edge.setAlpha(getAlpha());
        float rounded=Math.max(0f,radius-thickness/2f);
        canvas.drawRoundRect(path,rounded,rounded,edge);
    }
}
