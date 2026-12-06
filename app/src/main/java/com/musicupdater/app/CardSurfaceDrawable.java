package com.musicupdater.app;

import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;

/** Restrained static logo tints in card backgrounds, never in their borders. */
final class CardSurfaceDrawable extends GradientDrawable {
    private static final int[] LOGO={0xffa540f7,0xff4486fa,0xff18d7ed,0xff0ee4a5};

    CardSurfaceDrawable(int start,int finish,int border,float radius,int thickness,float intensity){
        super(Orientation.TL_BR,colors(start,finish,intensity));
        setCornerRadius(radius);
        setStroke(thickness,border);
    }

    private static int[] colors(int start,int finish,float intensity){
        int[] result=new int[LOGO.length];
        float amount=Math.max(0f,Math.min(0.07f,intensity));
        for(int i=0;i<result.length;i++)
            result[i]=mix(mix(start,finish,i/(float)(result.length-1)),LOGO[i],amount);
        return result;
    }

    private static int mix(int base,int hue,float amount){
        float keep=1f-amount;
        return Color.argb(Color.alpha(base),
                Math.round(Color.red(base)*keep+Color.red(hue)*amount),
                Math.round(Color.green(base)*keep+Color.green(hue)*amount),
                Math.round(Color.blue(base)*keep+Color.blue(hue)*amount));
    }
}
