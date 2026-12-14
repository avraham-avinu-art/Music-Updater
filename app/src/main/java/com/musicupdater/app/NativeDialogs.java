package com.musicupdater.app;

import android.app.AlertDialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.view.View;
import android.view.Window;
import android.widget.Button;
import android.widget.ListView;

/** One native dialog surface across screens and current theme. Keep the
 * platform's accessibility, focus, scrolling, keyboard and cancel semantics. */
final class NativeDialogs {
    private NativeDialogs(){}
    static AlertDialog.Builder builder(Context context){return builder(context,true);}
    static AlertDialog.Builder builder(Context context,boolean deferredStyle){
        String theme=AppSettings.load(context).theme;
        int resource="light".equals(theme)?R.style.AppDialogThemeLight:"dim".equals(theme)?R.style.AppDialogThemeDim:R.style.AppDialogTheme;
        return new AlertDialog.Builder(context,resource){
            @Override public AlertDialog create(){
                AlertDialog dialog=super.create();
                Window window=dialog.getWindow();
                if(window!=null&&deferredStyle){
                    View decor=window.getDecorView();
                    decor.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener(){
                        @Override public void onViewAttachedToWindow(View v){v.post(()->style(dialog,theme));}
                        @Override public void onViewDetachedFromWindow(View v){}
                    });
                }
                return dialog;
            }
        };
    }
    private static void installListWheel(View view){
        if(view instanceof ListView)DesktopScrollView.installListWheel((ListView)view);
        if(view instanceof android.view.ViewGroup){android.view.ViewGroup group=(android.view.ViewGroup)view;for(int i=0;i<group.getChildCount();i++)installListWheel(group.getChildAt(i));}
    }
    private static void styleTimePicker(View view,int ink,float density){
        if(view instanceof android.widget.NumberPicker){android.widget.NumberPicker picker=(android.widget.NumberPicker)view;picker.setPadding(0,0,0,0);if(android.os.Build.VERSION.SDK_INT>=29){picker.setTextColor(ink);picker.setTextSize(18*density);}}
        if(view instanceof android.widget.EditText){android.widget.EditText input=(android.widget.EditText)view;input.setTypeface(android.graphics.Typeface.DEFAULT);input.setTextColor(ink);input.setTextSize(18);input.setGravity(android.view.Gravity.CENTER);}
        if(view instanceof android.view.ViewGroup){android.view.ViewGroup group=(android.view.ViewGroup)view;for(int i=0;i<group.getChildCount();i++)styleTimePicker(group.getChildAt(i),ink,density);}
    }
    static int pickerTheme(String theme){return "light".equals(theme)?R.style.AppPickerDialogThemeLight:"dim".equals(theme)?R.style.AppPickerDialogThemeDim:R.style.AppPickerDialogTheme;}
    static int cappedWidth(int current,int visible,int margin,int cap){
        int maximum=Math.max(1,Math.min(cap,visible-2*margin));
        return current>0?Math.min(current,maximum):maximum;
    }
    static void style(AlertDialog dialog,String theme){
        Window window=dialog.getWindow();if(window==null||!dialog.isShowing())return;
        View decor=window.getDecorView();decor.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        boolean light="light".equals(theme),dim="dim".equals(theme);
        int accent=light?0xff6844b3:dim?0xffc4b2ff:0xffb6a1ff;
        int muted=light?0xff46546a:dim?0xffc2cddd:0xffb3bdcc;
        int raised=light?0xffeee8fa:dim?0xff423d5f:0xff2a2740;
        int line=light?0xffdce3ee:dim?0xff46546b:0xff293444;
        float density=decor.getResources().getDisplayMetrics().density;
        int surface=light?0xfff8f9fc:dim?0xff414c60:0xff263244;
        int end=light?0xfff0f3f9:dim?0xff36465a:0xff243744;
        GradientDrawable background=new GradientDrawable(GradientDrawable.Orientation.TL_BR,new int[]{surface,end});background.setCornerRadius(18*density);background.setStroke(Math.max(1,Math.round(density)),line);
        window.setBackgroundDrawable(new android.graphics.drawable.InsetDrawable(background,Math.round(7*density),Math.round(7*density),Math.round(7*density),Math.round(7*density)));
        android.graphics.Rect viewport=new android.graphics.Rect();
        decor.getWindowVisibleDisplayFrame(viewport);
        // Native themes use a percentage of the display for dialogs. On
        // desktop this creates oversized, sparsely populated modal windows.
        if(dialog instanceof android.app.TimePickerDialog&&viewport.width()>0){
            // One compact 24-hour picker at every width, including narrow
            // phones and very wide resizable desktop windows.
            int width=Math.max(1,Math.min(Math.round(300*density),viewport.width()-Math.round(24*density)));
            if(window.getAttributes().width!=width)window.setLayout(width,android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        }else if(viewport.width()>=Math.round(760*density)){
            int cap=Math.round((dialog instanceof android.app.DatePickerDialog?600:560)*density);
            int width=cappedWidth(decor.getWidth(),viewport.width(),Math.round(16*density),cap);
            if(decor.getWidth()>width||decor.getWidth()==0)window.setLayout(width,android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        AppSettings settings=AppSettings.load(dialog.getContext());
        float textScale=1f;try{textScale=Float.parseFloat(settings.textScale)*Float.parseFloat(settings.displayScale)/10000f;}catch(Exception ignored){}
        {
            int titleId=decor.getResources().getIdentifier("alertTitle","id","android");
            View title=titleId==0?null:decor.findViewById(titleId);
            if(title instanceof android.widget.TextView){android.widget.TextView t=(android.widget.TextView)title;t.setTextSize(18*textScale);t.setTypeface(android.graphics.Typeface.DEFAULT,android.graphics.Typeface.BOLD);t.setGravity(android.view.Gravity.CENTER);t.setTextAlignment(View.TEXT_ALIGNMENT_CENTER);t.setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG_RTL);if(t.getLayoutParams()!=null){t.getLayoutParams().width=android.view.ViewGroup.LayoutParams.MATCH_PARENT;t.setLayoutParams(t.getLayoutParams());}}
            View message=decor.findViewById(android.R.id.message);
            if(message instanceof android.widget.TextView){android.widget.TextView t=(android.widget.TextView)message;t.setTextSize(15*textScale);t.setGravity(android.view.Gravity.CENTER);t.setTextAlignment(View.TEXT_ALIGNMENT_CENTER);t.setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG_RTL);t.setLineSpacing(2*density,1.12f);if(android.os.Build.VERSION.SDK_INT>=29)t.setBreakStrategy(android.graphics.text.LineBreaker.BREAK_STRATEGY_SIMPLE);t.setHyphenationFrequency(android.text.Layout.HYPHENATION_FREQUENCY_NONE);}
        }
        for(int which:new int[]{AlertDialog.BUTTON_POSITIVE,AlertDialog.BUTTON_NEGATIVE,AlertDialog.BUTTON_NEUTRAL}){
            Button button=dialog.getButton(which);if(button==null)continue;
            button.setStateListAnimator(null);button.setElevation(0);button.setTranslationY(0);button.setBackgroundTintList(null);button.setIncludeFontPadding(true);button.setAllCaps(false);button.setTextColor(which==AlertDialog.BUTTON_POSITIVE?accent:muted);
            button.setSingleLine(false);button.setHorizontallyScrolling(false);button.setMinHeight(Math.round(44*density));
            button.setTextSize(14*textScale);button.setPadding(Math.round(12*density),Math.round(8*density),Math.round(12*density),Math.round(8*density));button.setGravity(android.view.Gravity.CENTER);button.setMinimumHeight(Math.round(44*density));
            GradientDrawable fill=new GradientDrawable();fill.setColor(which==AlertDialog.BUTTON_POSITIVE?raised:light?0xfff4f6fa:dim?0xff343c4c:0xff1b2430);fill.setCornerRadius(10*density);fill.setStroke(Math.max(1,Math.round(density)),which==AlertDialog.BUTTON_POSITIVE?accent:line);
            button.setBackground(new android.graphics.drawable.RippleDrawable(ColorStateList.valueOf((accent&0xffffff)|0x22000000),fill,null));
            if(button.getLayoutParams() instanceof android.view.ViewGroup.MarginLayoutParams){android.view.ViewGroup.MarginLayoutParams slot=(android.view.ViewGroup.MarginLayoutParams)button.getLayoutParams();slot.height=android.view.ViewGroup.LayoutParams.WRAP_CONTENT;slot.setMargins(Math.round(4*density),Math.round(4*density),Math.round(4*density),Math.round(4*density));button.setLayoutParams(slot);}
            button.setPadding(Math.round(12*density),Math.round(8*density),Math.round(12*density),Math.round(8*density));
            if(button.getParent() instanceof android.view.ViewGroup){android.view.ViewGroup bar=(android.view.ViewGroup)button.getParent();bar.setClipChildren(false);bar.setClipToPadding(false);bar.setPadding(Math.round(12*density),Math.round(10*density),Math.round(12*density),Math.round(10*density));bar.requestLayout();}
        }
        if(dialog instanceof android.app.TimePickerDialog)styleTimePicker(decor,light?0xff1b2434:0xfff4f7fc,density);
        installListWheel(decor);
        ListView list=dialog.getListView();if(list!=null){
            list.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);list.setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG_RTL);list.setTextAlignment(View.TEXT_ALIGNMENT_VIEW_START);
            list.setDivider(new android.graphics.drawable.ColorDrawable(line));list.setDividerHeight(Math.max(1,Math.round(density)));list.setCacheColorHint(Color.TRANSPARENT);
        }
    }
}
