package com.musicupdater.app;

import android.app.AlertDialog;
import android.app.DatePickerDialog;
import android.app.TimePickerDialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.*;
import org.json.JSONArray;
import org.json.JSONObject;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;

/** Native, event-driven UI. One screen and one 40-row page exist at any time.
 * Domain validation, storage permissions, downloads and scheduling are still
 * handled by MainActivity's existing command controller. */
final class NativeUi {
    static final int PAGE = 40;
    private static final String[] TABS={"home","search","library","journal","sources","settings"};
    private static final String[] TAB_LABELS={"בית","חיפוש","ספרייה","יומן","מקורות","הגדרות"};
    private static final String[] SORTS={"relevance","title","artist","album","source","newest","oldest","smallest","largest","shortest","longest"};
    private static final String[] SORT_LABELS={"רלוונטיות","שם","אמן","אלבום","מקור","חדש תחילה","ישן תחילה","קטן תחילה","גדול תחילה","קצר תחילה","ארוך תחילה"};
    private static final String[] SOURCES={"nigun","news","shmil","bot","drive"};
    private static final String[] SOURCE_LABELS={"שיר חדש","חדשות המוזיקה","מיוזיק שמיל","שיר בוט","Google Drive"};
    private final MainActivity host;
    private final ExecutorService reader=MainActivity.shortExecutor("music-ui-read");
    private final LinearLayout root, header, body, nav;
    private final TextView title, connection;
    private int accentSoft, primaryInk, control, brandSurface;
    private LinearLayout searchSelection;
    private static final int[] NAV_ICONS = {R.drawable.nav_home, R.drawable.nav_search,
            R.drawable.nav_library, R.drawable.nav_journal, R.drawable.nav_sources, R.drawable.nav_settings};
    private final android.os.Handler handler=new android.os.Handler(android.os.Looper.getMainLooper());
    private AppSettings settings;
    private String screen="home", journal="duplicates", sort="relevance", filter="", requestKey="", settingsPage="";
    private String searchText="", dateFrom, dateTo, reviewToken="";
    private boolean dateMode, hebrew=true, active, destroyed, reading, pending, busy, connected, restoredSearch, pageLoading;
    private int epoch, offset, total;
    private int background, surface, foreground, muted, accent, border;
    private JSONArray rows=new JSONArray();
    private final LinkedHashMap<String,Long> selected=new LinkedHashMap<>();
    private JSONArray sourceDetails=new JSONArray();
    private ListView list;
    private RowAdapter adapter;
    private TextView homeUsage, homeLibrary, usageDetail, libraryDetail;
    private TextView homeEmpty;
    private ProgressBar usageComparison, libraryComparison;
    private TextView summary, pageLabel, searchStatus, selectedLabel, folderLabel;
    private Button previous, next, searchStart, searchStop, searchDownload, updateStart, updateStop, refreshHome, cancelWaiting;
    private EditText queryField;
    private AlertDialog alternativesDialog;
    private JSONObject traffic=new JSONObject(),reference=new JSONObject();
    private Switch auto;
    private LinearLayout detailsPanel;
    private AlertDialog reviewDialog;
    private ConnectivityManager cm;
    private ConnectivityManager.NetworkCallback networkCallback;
    private BroadcastReceiver dayReceiver;
    private String renderedSettings="";
    private final Runnable refreshLater=this::refresh;
    // One deferred reconciliation after an actual connectivity event. No idle polling.
    private final Runnable networkSettled=this::networkChanged;

    NativeUi(MainActivity host,AppSettings settings,Bundle saved){
        this.host=host; this.settings=settings;
        LocalDate now=LocalDate.now();
        dateFrom=NativeCalendar.monthStart(now,ZoneId.systemDefault()).toString();dateTo=now.toString();
        if(saved!=null){
            screen=saved.getString("nativeScreen","home"); if(!Arrays.asList(TABS).contains(screen))screen="home";
            journal=saved.getString("nativeJournal","duplicates"); sort=saved.getString("nativeSort","relevance");settingsPage=saved.getString("nativeSettingsPage","");
            filter=saved.getString("nativeFilter","");searchText=saved.getString("nativeSearchText","");
            dateFrom=saved.getString("nativeFrom",dateFrom);dateTo=saved.getString("nativeTo",dateTo);
            dateMode=saved.getBoolean("nativeDateMode");hebrew=saved.getBoolean("nativeHebrew",true);
            offset=Math.max(0,saved.getInt("nativeOffset",0));requestKey=saved.getString("nativeRequestKey","");
        }
        colors();
        root=column();root.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        header=column();
        LinearLayout heading=row();
        heading.setPadding(dp(20),dp(10),dp(20),dp(10));
        title=text("",27,true);
        connection=caption("");
        connection.setGravity(Gravity.END|Gravity.CENTER_VERTICAL);
        heading.addView(title,new LinearLayout.LayoutParams(-2,-2));
        LinearLayout.LayoutParams statusLayout=new LinearLayout.LayoutParams(0,-2,1);
        statusLayout.setMarginStart(dp(12));
        heading.addView(connection,statusLayout);
        header.addView(heading);
        root.addView(header);
        body=column();root.addView(body,new LinearLayout.LayoutParams(-1,0,1));
        nav=new LinearLayout(host);nav.setOrientation(LinearLayout.HORIZONTAL);nav.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        root.addView(nav,new LinearLayout.LayoutParams(-1,-2)); rebuildNav();buildScreen();
    }
    View root(){return root;}
    private ImageView brandBanner(){
        ImageView image=new ImageView(host);
        image.setImageDrawable(host.nativeBrand());
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        image.setPadding(dp(10),dp(6),dp(10),dp(6));
        image.setContentDescription("מעדכן music");
        image.setBackground(bg(brandSurface,false));
        image.setClipToOutline(true);
        return image;
    }
    private int dp(float n){float scale=100;try{scale=Float.parseFloat(settings.displayScale);}catch(Exception ignored){}return Math.round(n*host.getResources().getDisplayMetrics().density*scale/100);}
    private float sp(float n){try{return n*Float.parseFloat(settings.textScale)/100;}catch(Exception e){return n;}}
    private void colors(){
        boolean light="light".equals(settings.theme),dim="dim".equals(settings.theme);
        background=light?0xfff1f5f5:dim?0xff25313a:0xff0d1319;
        surface=light?0xffffffff:dim?0xff303e48:0xff151f28;
        control=light?0xffe8efef:dim?0xff3a4a54:0xff21313b;
        foreground=light?0xff14232b:0xfff1f7f6;
        muted=light?0xff475d65:0xffb1c2c9;
        border=light?0xffd2dede:dim?0xff52636e:0xff2b3e49;
        accent=light?0xff156855:0xffa1ead3;
        accentSoft=light?0xffd9efe8:dim?0xff34534f:0xff203d39;
        primaryInk=light?Color.WHITE:0xff142a24;
        brandSurface=0xff070329;
    }
    private GradientDrawable bg(int color,boolean outline){
        GradientDrawable d=new GradientDrawable();d.setColor(color);d.setCornerRadius(dp(16));
        if(outline)d.setStroke(dp(1),border);return d;
    }
    private LinearLayout column(){LinearLayout v=new LinearLayout(host);v.setOrientation(LinearLayout.VERTICAL);v.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);return v;}
    private LinearLayout row(){LinearLayout v=new LinearLayout(host);v.setOrientation(LinearLayout.HORIZONTAL);v.setGravity(Gravity.CENTER_VERTICAL);return v;}
    private TextView text(String label,int size,boolean bold){
        TextView t=new TextView(host);t.setText(label);t.setTextColor(foreground);t.setTextSize(sp(size));
        t.setGravity(Gravity.RIGHT|Gravity.CENTER_VERTICAL);t.setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG_RTL);
        t.setTypeface(bold?Typeface.create("sans-serif-medium",Typeface.NORMAL):Typeface.DEFAULT);return t;
    }
    private TextView caption(String label){TextView t=text(label,13,false);t.setTextColor(muted);return t;}
    private Button button(String label,Runnable action){
        Button b=new Button(host);b.setText(label);b.setTextSize(sp(13));b.setAllCaps(false);b.setTextColor(foreground);
        b.setMinHeight(dp(44));b.setMinimumHeight(dp(44));
        styleButton(b,control,foreground,false);
        b.setPadding(dp(10),dp(5),dp(10),dp(5));
        b.setOnClickListener(v->action.run());return b;
    }
    private void styleButton(Button button,int fill,int ink,boolean outline){
        button.setBackgroundTintList(null);
        button.setStateListAnimator(null);
        button.setElevation(0);
        android.graphics.drawable.StateListDrawable states=new android.graphics.drawable.StateListDrawable();
        int[][] enabledStates={{-android.R.attr.state_enabled},{}};
        states.addState(enabledStates[0],bg(outline?surface:background,outline));
        states.addState(enabledStates[1],bg(fill,outline));
        button.setTextColor(new ColorStateList(enabledStates,new int[]{muted,ink}));
        button.setBackground(new android.graphics.drawable.RippleDrawable(
                ColorStateList.valueOf((accent & 0x00ffffff) | 0x33000000),states,null));
    }
    private android.graphics.drawable.Drawable tintedIcon(int resource,int color,int size){
        android.graphics.drawable.Drawable icon=host.getDrawable(resource).mutate();
        icon.setTint(color);icon.setBounds(0,0,dp(size),dp(size));return icon;
    }
    private void card(View view){
        view.setBackground(bg(surface,false));
        view.setPadding(dp(16),dp(14),dp(16),dp(14));
    }
    private void weighted(LinearLayout row,View v){LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(0,-2,1);p.setMargins(dp(3),0,dp(3),0);row.addView(v,p);}
    private void line(LinearLayout parent,View v){LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(-1,-2);p.bottomMargin=dp(8);parent.addView(v,p);}
    private void section(LinearLayout parent,String label){TextView t=text(label,19,true);t.setPadding(0,dp(12),0,dp(4));line(parent,t);}
    private void hint(LinearLayout parent,String label){line(parent,caption(label));}
    private void rebuildNav(){
        root.setBackgroundColor(background);
        header.setBackgroundColor(background);
        title.setTextColor(foreground);
        title.setTextSize(sp(27));
        connection.setTextSize(sp(12));
        connection.setTextColor(muted);
        nav.removeAllViews();
        nav.setPadding(dp(8),dp(6),dp(8),dp(6));
        nav.setBackgroundColor(surface);
        for(int i=0;i<TABS.length;i++){final String dest=TABS[i];Button b=button(TAB_LABELS[i],()->navigate(dest));b.setTextSize(sp(11));
            boolean current=dest.equals(screen);
            int ink=current?accent:muted;
            styleButton(b,current?accentSoft:surface,ink,false);
            android.graphics.drawable.Drawable icon=host.getDrawable(NAV_ICONS[i]).mutate();
            icon.setTint(ink);icon.setBounds(0,0,dp(19),dp(19));
            b.setCompoundDrawables(null,icon,null,null);b.setCompoundDrawablePadding(dp(3));
            b.setSelected(current);b.setMinimumWidth(0);b.setMinWidth(0);
            b.setMinHeight(dp(50));b.setPadding(0,dp(4),0,dp(4));weighted(nav,b);}
    }
    private String tabLabel(){int i=Arrays.asList(TABS).indexOf(screen);return i<0?TAB_LABELS[0]:TAB_LABELS[i];}
    private void navigate(String dest){
        if(screen.equals(dest))return;
        if("search".equals(screen)&&"screen".equals(settings.searchRetention)){
            host.nativeCommand("clearSearch",obj());selected.clear();requestKey="";
        }
        screen=dest;offset=0;filter="";epoch++;rows=new JSONArray();sourceDetails=new JSONArray();total=0;renderedSettings="";settingsPage="";pageLoading=false;
        rebuildNav();buildScreen();refresh();
    }
    boolean back(){if("settings".equals(screen)&&!settingsPage.isEmpty()){openSettingsPage("");return true;}if(!"home".equals(screen)){navigate("home");return true;}return false;}
    void saveState(Bundle b){
        b.putString("nativeScreen",screen);b.putString("nativeJournal",journal);b.putString("nativeSort",sort);b.putString("nativeSettingsPage",settingsPage);
        b.putString("nativeFilter",filter);b.putString("nativeSearchText",searchText);b.putString("nativeFrom",dateFrom);b.putString("nativeTo",dateTo);
        b.putBoolean("nativeDateMode",dateMode);b.putBoolean("nativeHebrew",hebrew);b.putInt("nativeOffset",offset);b.putString("nativeRequestKey",requestKey);
    }
    void configurationChanged(){epoch++;rebuildNav();buildScreen();refresh();}
    void resume(){
        if(destroyed)return;active=true;connectivity();refresh();
    }
    void pause(){
        active=false;pending=false;epoch++;handler.removeCallbacks(refreshLater);handler.removeCallbacks(networkSettled);
        if(cm!=null&&networkCallback!=null){try{cm.unregisterNetworkCallback(networkCallback);}catch(RuntimeException ignored){}networkCallback=null;}
        if(dayReceiver!=null){try{host.unregisterReceiver(dayReceiver);}catch(RuntimeException ignored){}dayReceiver=null;}
        if(reviewDialog!=null){reviewDialog.dismiss();reviewDialog=null;reviewToken="";}
        if(alternativesDialog!=null){alternativesDialog.dismiss();alternativesDialog=null;}
        pageLoading=false;
        rows=new JSONArray();if(adapter!=null)adapter.notifyDataSetChanged();
        if(!"keep".equals(settings.searchRetention)){selected.clear();requestKey="";}
    }
    void destroy(){pause();destroyed=true;reader.shutdownNow();body.removeAllViews();}
    private void connectivity(){
        cm=host.getSystemService(ConnectivityManager.class);
        if(cm!=null&&networkCallback==null){
            networkCallback=new ConnectivityManager.NetworkCallback(){
                @Override public void onAvailable(Network n){host.runOnUiThread(()->networkEvent());}
                @Override public void onLost(Network n){host.runOnUiThread(()->networkEvent());}
                @Override public void onCapabilitiesChanged(Network n,NetworkCapabilities c){host.runOnUiThread(()->networkEvent());}
            };
            try{cm.registerDefaultNetworkCallback(networkCallback);}catch(RuntimeException e){networkCallback=null;}
        }
        if(dayReceiver==null){
            dayReceiver=new BroadcastReceiver(){@Override public void onReceive(Context c,Intent i){
                if(!active)return;
                String action=i.getAction();
                if(Intent.ACTION_AIRPLANE_MODE_CHANGED.equals(action)||ConnectivityManager.CONNECTIVITY_ACTION.equals(action))networkEvent();
                else refresh();
            }};
            IntentFilter f=new IntentFilter(Intent.ACTION_DATE_CHANGED);f.addAction(Intent.ACTION_TIME_CHANGED);f.addAction(Intent.ACTION_TIMEZONE_CHANGED);
            f.addAction(Intent.ACTION_AIRPLANE_MODE_CHANGED);f.addAction(ConnectivityManager.CONNECTIVITY_ACTION);
            if(Build.VERSION.SDK_INT>=33)host.registerReceiver(dayReceiver,f,Context.RECEIVER_NOT_EXPORTED);else host.registerReceiver(dayReceiver,f);
        }
        networkEvent();
    }
    private void networkEvent(){
        if(!active)return;
        networkChanged();
        handler.removeCallbacks(networkSettled);
        handler.postDelayed(networkSettled,1200);
    }
    private boolean online(){
        try{NetworkCapabilities c=cm==null?null:cm.getNetworkCapabilities(cm.getActiveNetwork());return c!=null&&c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);}
        catch(RuntimeException e){return false;}
    }
    private void networkChanged(){
        if(!active)return;
        connected=online();
        String label=connected?"חיבור לרשת זמין":"אין חיבור לרשת";
        connection.setCompoundDrawablesRelative(null,null,tintedIcon(R.drawable.status_dot,connected?accent:muted,14),null);
        connection.setCompoundDrawablePadding(dp(6));
        if(!label.contentEquals(connection.getText()))connection.setText(label);
        if(updateStart!=null)updateStart.setEnabled(!busy);
        if(searchDownload!=null)searchDownload.setEnabled(connected&&!selected.isEmpty()&&!busy);
    }
    void message(String message,boolean error){if(active)Toast.makeText(host,message, error?Toast.LENGTH_LONG:Toast.LENGTH_SHORT).show();}
    private void buildScreen(){
        usageComparison=null;libraryComparison=null;
        homeEmpty=null;homeUsage=null;homeLibrary=null;usageDetail=null;libraryDetail=null;
        searchSelection=null;
        int available=host.getResources().getDisplayMetrics().widthPixels;
        int gutter=Math.max(dp(16),(available-dp(760))/2);
        body.removeAllViews();body.setPadding(gutter,dp(4),gutter,dp(4));
        header.setPadding(Math.max(0,gutter-dp(16)),0,Math.max(0,gutter-dp(16)),0);
        title.setText(tabLabel());
        list=null;adapter=null;summary=null;pageLabel=null;searchStatus=null;selectedLabel=null;folderLabel=null;previous=null;next=null;
        searchStart=null;searchStop=null;searchDownload=null;updateStart=null;updateStop=null;refreshHome=null;cancelWaiting=null;queryField=null;auto=null;detailsPanel=null;
        switch(screen){
            case "home":buildHome();break;
            case "search":buildSearch();break;
            case "library":buildLibrary();break;
            case "journal":buildJournal();break;
            default:buildSettingsShell();break;
        }
    }
    private TextView metric(LinearLayout parent,String label,boolean usage){
        LinearLayout tile=column();
        card(tile);
        TextView heading=caption(label);
        heading.setTextColor(accent);
        heading.setCompoundDrawablesRelative(tintedIcon(usage?R.drawable.entry_usage:R.drawable.nav_library,accent,17),null,null,null);
        heading.setCompoundDrawablePadding(dp(6));
        tile.addView(heading);
        TextView value=text("…",27,true);
        value.setPadding(0,dp(5),0,dp(2));
        tile.addView(value);
        TextView detail=caption("");tile.addView(detail);
        ProgressBar ratio=new ProgressBar(host,null,android.R.attr.progressBarStyleHorizontal);
        ratio.setMax(1000);
        ratio.setProgressTintList(ColorStateList.valueOf(accent));
        ratio.setProgressBackgroundTintList(ColorStateList.valueOf(border));
        String graphHelp=usage?AppText.graphic_volume_comparison:AppText.graphic_song_comparison;
        ratio.setContentDescription(graphHelp);
        ratio.setTooltipText(graphHelp);
        LinearLayout.LayoutParams rail=new LinearLayout.LayoutParams(-1,dp(6));
        rail.topMargin=dp(8);
        tile.addView(ratio,rail);
        if(usage){usageDetail=detail;usageComparison=ratio;}
        else{libraryDetail=detail;libraryComparison=ratio;}
        LinearLayout.LayoutParams layout=new LinearLayout.LayoutParams(0,-1,1);
        layout.setMargins(dp(2),0,dp(2),0);
        parent.addView(tile,layout);
        return value;
    }
    private void buildHome(){
        ImageView lockup=brandBanner();
        LinearLayout.LayoutParams brandLayout=new LinearLayout.LayoutParams(-1,dp(82));
        brandLayout.bottomMargin=dp(12);
        body.addView(lockup,brandLayout);

        LinearLayout panel=column();
        card(panel);
        line(body,panel);
        TextView heading=text("עדכון מוזיקה",22,true);
        heading.setCompoundDrawablesRelative(tintedIcon(R.drawable.action_refresh,accent,23),null,null,null);
        heading.setCompoundDrawablePadding(dp(9));
        line(panel,heading);
        summary=caption("טוען נתונים מקומיים…");
        line(panel,summary);
        folderLabel=caption("");
        line(panel,folderLabel);

        LinearLayout actions=row();
        updateStart=button("עדכן עכשיו",()->command(connected?"sync":"refresh"));
        styleButton(updateStart,accent,primaryInk,false);
        refreshHome=button("רענן רשימה",()->command("refresh"));
        updateStop=button("עצור",()->command("stop"));
        updateStop.setVisibility(View.GONE);
        weighted(actions,updateStart);
        weighted(actions,refreshHome);
        weighted(actions,updateStop);
        line(panel,actions);

        View divider=new View(host);
        divider.setBackgroundColor(border);
        panel.addView(divider,new LinearLayout.LayoutParams(-1,dp(1)));
        auto=settingSwitch("עדכון אוטומטי",settings.autoEnabled);
        auto.setTextSize(sp(14));
        auto.setPadding(0,dp(8),0,0);
        auto.setMinHeight(dp(40));
        auto.setOnCheckedChangeListener((v,value)->{
            if(value&&settings.treeUri.isEmpty()){
                auto.setOnCheckedChangeListener(null);
                auto.setChecked(false);
                host.nativeCommand("pickFolder",obj());
            }else host.nativeCommand("toggleAutomatic",obj("enabled",value));
        });
        panel.addView(auto);
        cancelWaiting=button("בטל המתנה לעדכון",()->command("cancelWaiting"));
        cancelWaiting.setVisibility(View.GONE);
        line(panel,cancelWaiting);
        LinearLayout metrics=row();
        homeUsage=metric(metrics,"הורדות היום",true);
        homeLibrary=metric(metrics,"שירים בספרייה",false);
        line(body,metrics);
        section(body,"עדכונים זמינים");
        buildList();
    }
    private void buildSearch(){
        LinearLayout panel=column();card(panel);line(body,panel);
        help(panel,AppText.search_purpose);
        LinearLayout mode=row();
        mode.setBackground(bg(background,false));
        Button names=button("לפי שם",()->switchDateMode(false));
        Button datesTab=button("לפי תאריך",()->switchDateMode(true));
        styleButton(names,dateMode?background:accentSoft,dateMode?muted:accent,false);
        styleButton(datesTab,dateMode?accentSoft:background,dateMode?accent:muted,false);
        names.setSelected(!dateMode);
        datesTab.setSelected(dateMode);
        weighted(mode,names);
        weighted(mode,datesTab);
        line(panel,mode);
        searchStart=button("חפש",this::startSearch);
        styleButton(searchStart,accent,primaryInk,false);
        searchStop=button("עצור חיפוש",()->{
            searchStop.setEnabled(false);
            searchStatus.setText("עוצר חיפוש…");
            command("stopSearch");
        });
        searchStop.setVisibility(View.GONE);
        if(!dateMode){
            EditText q=edit(searchText,false);
            queryField=q;
            q.setHint("שם שיר או אמן");
            q.setSingleLine(true);
            q.setMinHeight(dp(48));
            q.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
            q.addTextChangedListener(new android.text.TextWatcher(){
                public void beforeTextChanged(CharSequence s,int start,int count,int after){}
                public void onTextChanged(CharSequence s,int start,int before,int count){searchText=s.toString();}
                public void afterTextChanged(android.text.Editable e){}
            });
            q.setOnEditorActionListener((v,id,event)->{
                if(id!=android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH)return false;
                startSearch();
                return true;
            });
            LinearLayout query=row();
            LinearLayout.LayoutParams field=new LinearLayout.LayoutParams(0,-2,1);
            field.setMarginEnd(dp(8));
            query.addView(q,field);
            query.addView(searchStart,new LinearLayout.LayoutParams(-2,dp(48)));
            line(panel,query);
        }else{
            LinearLayout dates=row();
            weighted(dates,button("מ־ "+dateLabel(dateFrom,hebrew),()->pickDate(dateFrom,hebrew,v->{
                dateFrom=v;buildScreen();applyRows();
            })));
            weighted(dates,button("עד "+dateLabel(dateTo,hebrew),()->pickDate(dateTo,hebrew,v->{
                dateTo=v;buildScreen();applyRows();
            })));
            line(panel,dates);
            LinearLayout dateActions=row();
            weighted(dateActions,button(hebrew?"לוח לועזי":"לוח עברי",()->{
                hebrew=!hebrew;buildScreen();applyRows();
            }));
            weighted(dateActions,searchStart);
            line(panel,dateActions);
            help(panel,AppText.search_date_fields);
        }
        line(panel,searchStop);
        searchStatus=caption(connected?"חיפוש במאגר המקומי":"חיפוש זמין במאגר המקומי ללא רשת");
        searchStatus.setMaxLines(3);
        panel.addView(searchStatus);
        LinearLayout searchTools=row();
        TextView resultsTitle=text("תוצאות החיפוש",19,true);
        searchTools.addView(resultsTitle,new LinearLayout.LayoutParams(0,-2,1));
        Button overflow=button("אפשרויות",()->{});
        overflow.setOnClickListener(v->showSearchOptions(overflow));
        overflow.setCompoundDrawablesRelative(null,null,tintedIcon(R.drawable.action_more,accent,16),null);
        overflow.setCompoundDrawablePadding(dp(6));
        searchTools.addView(overflow);
        line(body,searchTools);
        buildList();
        searchSelection=row();
        selectedLabel=caption("");
        searchSelection.addView(selectedLabel,new LinearLayout.LayoutParams(0,-2,1));
        searchDownload=button("הורדת נבחרים",this::downloadSelected);
        styleButton(searchDownload,accent,primaryInk,false);
        searchSelection.addView(searchDownload);
        line(body,searchSelection);
        applyRows();
    }
    private void switchDateMode(boolean dates){
        if(dateMode==dates)return;
        dateMode=dates;
        buildScreen();
        applyRows();
        refresh();
    }
    private void showSearchOptions(View anchor){
        PopupMenu options=new PopupMenu(host,anchor);
        options.getMenu().add(0,1,0,"מיון תוצאות");
        options.getMenu().add(0,2,1,"פירוט מקורות החיפוש");
        options.getMenu().add(0,3,2,"בחר תוצאות בעמוד").setEnabled(rows.length()>0);
        options.getMenu().add(0,4,3,"בטל בחירה").setEnabled(!selected.isEmpty());
        options.getMenu().add(0,5,4,"ניקוי תוצאות").setEnabled(!requestKey.isEmpty());
        options.getMenu().add(0,6,5,"הסבר על שמירת שירים");
        options.setOnMenuItemClickListener(item->{
            switch(item.getItemId()){
                case 1:
                    new AlertDialog.Builder(host).setTitle("מיון תוצאות")
                            .setSingleChoiceItems(SORT_LABELS,Arrays.asList(SORTS).indexOf(sort),(d,i)->{
                                d.dismiss();
                                if(SORTS[i].equals(sort))return;
                                sort=SORTS[i];offset=0;epoch++;refresh();
                            }).setNegativeButton("בטל",null).show();
                    break;
                case 2:showSourceDetails();break;
                case 3:
                    for(int i=0;i<rows.length()&&selected.size()<DownloadSelection.MAX_IDS;i++){
                        JSONObject result=rows.optJSONObject(i);
                        if(result!=null&&result.optBoolean("selectionEligible"))
                            selected.put(result.optString("id"),result.optLong("handledSequence"));
                    }
                    applyRows();
                    break;
                case 4:selected.clear();applyRows();break;
                case 5:confirm("לנקות את רשימת התוצאות?\n\n"+AppText.search_retention_help,()->{
                    selected.clear();requestKey="";offset=0;total=0;rows=new JSONArray();
                    applyRows();command("clearSearch");
                });break;
                case 6:showHelp("שמירת שירים",searchDestination());break;
                default:return false;
            }
            return true;
        });
        options.show();
    }
    private String searchDestination(){
        boolean dateResults=requestKey.isEmpty()?dateMode:SongSearch.isDateRequest(requestKey);
        if(!dateResults)return AppText.search_destination_text;
        return "none".equals(settings.folderMode)?AppText.search_destination_text_3:AppText.search_destination_text_4;
    }
    private void showSourceDetails(){
        StringBuilder text=new StringBuilder();
        for(int i=0;i<sourceDetails.length();i++){
            JSONObject source=sourceDetails.optJSONObject(i);
            if(source==null||"disabled".equals(source.optString("status")))continue;
            if(text.length()>0)text.append('\n');
            text.append(source.optString("label",sourceLabel(source.optString("id")))).append(": ").append(source.optString("message")).append(" (").append(source.optInt("count")).append(")");
        }
        new AlertDialog.Builder(host).setTitle("מקורות החיפוש").setMessage(text.length()==0?"אין עדיין נתוני חיפוש":text.toString()).setPositiveButton("סגור",null).show();
    }
    private void startSearch(){
        if(busy)return;
        try{
            JSONObject payload=dateMode?obj("mode","dates","dateFrom",dateFrom,"dateTo",dateTo):obj("mode","name","query",searchText);
            SongSearch.parseRequest(payload);restoredSearch=true;offset=0;epoch++;selected.clear();rows=new JSONArray();total=0;busy=true;applyRows();searchStart.setEnabled(false);searchStop.setVisibility(View.VISIBLE);searchStop.setEnabled(true);
            if(searchStatus!=null)searchStatus.setText("מתחיל חיפוש…");
            ((android.view.inputmethod.InputMethodManager)host.getSystemService(Context.INPUT_METHOD_SERVICE)).hideSoftInputFromWindow(root.getWindowToken(),0);
            host.nativeCommand("searchSongs",payload);
        }catch(Exception e){message(SyncWorker.friendly(e),true);}
    }
    private void downloadSelected(){
        if(selected.isEmpty()||requestKey.isEmpty()||!connected||busy)return;
        final JSONObject payload=obj("ids",new JSONArray(selected.keySet()),"requestKey",requestKey);
        confirm("להוריד את "+selected.size()+" הפריטים שנבחרו?\n\n"+searchDestination(),()->host.nativeCommand("downloadSearchSelected",payload));
    }
    private void buildLibrary(){
        help(body,AppText.library_p);
        summary=text("הספרייה המקומית",16,true);
        card(summary);
        line(body,summary);
        filterField("חיפוש בספרייה");
        LinearLayout actions=row();
        weighted(actions,button("סרוק תיקייה",()->command("indexFolder")));
        weighted(actions,button("ניהול הספרייה",this::showLibraryOptions));
        line(body,actions);
        buildList();
    }
    private void showLibraryOptions(){
        new AlertDialog.Builder(host).setTitle("ניהול הספרייה")
                .setItems(new String[]{"בחירת תיקייה",AppText.library_reset,"איך הרשימה פועלת?"},(d,i)->{
                    if(i==0)command("pickFolder");
                    if(i==1)command("resetLibrary");
                    if(i==2)showHelp("רשימת הספרייה",AppText.library_files_panel_2);
                }).setNegativeButton("סגור",null).show();
    }
    private void buildJournal(){
        help(body,AppText.journal_p);
        LinearLayout tabs=row();
        for(String[] entry:new String[][]{{"duplicates","כפילויות"},{"failures","כשלים"},{"filtered","סינון"}}){
            String k=entry[0];
            Button button=button(entry[1],()->{
                journal=k;offset=0;epoch++;rows=new JSONArray();buildScreen();refresh();
            });
            if(k.equals(journal))styleButton(button,accentSoft,accent,true);
            weighted(tabs,button);
        }
        line(body,tabs);
        String explanation="duplicates".equals(journal)?AppText.journal_activity_log_intro:
                "failures".equals(journal)?AppText.journal_activity_log:AppText.journal_activity_log_2;
        help(body,explanation);
        filterField("חיפוש ביומן הפעילות");
        buildList();
    }
    private void filterField(String hint){
        LinearLayout r=row();EditText q=edit(filter,false);q.setSingleLine(true);q.setHint(hint);r.addView(q,new LinearLayout.LayoutParams(0,-2,1));
        r.addView(button("סנן",()->{filter=q.getText().toString().trim();if(filter.length()>256)filter=filter.substring(0,256);offset=0;epoch++;refresh();}));line(body,r);
    }
    private void buildList(){
        LinearLayout controls=column();
        while(body.getChildCount()>0){
            View control=body.getChildAt(0);
            body.removeViewAt(0);
            controls.addView(control);
        }
        boolean scrollTogether="home".equals(screen);
        list=new ListView(host);
        list.setDivider(new android.graphics.drawable.ColorDrawable(background));
        list.setDividerHeight(dp(6));
        list.setCacheColorHint(Color.TRANSPARENT);
        list.setItemsCanFocus(true);
        if(scrollTogether){
            list.addHeaderView(controls,null,false);
            TextView empty=emptyResults("אין כרגע עדכונים ברשימה");
            LinearLayout footer=column();
            footer.addView(empty);
            list.addFooterView(footer,null,false);
            homeEmpty=empty;
            body.addView(list,new LinearLayout.LayoutParams(-1,0,1));
        }else{
            ScrollView form=new ScrollView(host){
                @Override protected void onMeasure(int width,int height){
                    int available=MeasureSpec.getSize(height);
                    int reserved=Math.min(dp(175),available/3);
                    super.onMeasure(width,MeasureSpec.makeMeasureSpec(available-reserved,MeasureSpec.AT_MOST));
                }
            };
            form.setFocusableInTouchMode(true);
            form.setVerticalScrollBarEnabled(false);
            form.addView(controls);
            body.addView(form,new LinearLayout.LayoutParams(-1,-2));
            FrameLayout results=new FrameLayout(host);
            results.addView(list,new FrameLayout.LayoutParams(-1,-1));
            String label;
            if("library".equals(screen))label="אין שירים להצגה";
            else if("journal".equals(screen)){
                if(!filter.isEmpty())label=AppText.journal_activity_log_5+"\n"+AppText.journal_activity_log_10;
                else if("failures".equals(journal))label=AppText.journal_activity_log_6;
                else if("filtered".equals(journal))label=AppText.journal_activity_log_7;
                else label=AppText.journal_activity_log_8;
            }else label="אין תוצאות להצגה";
            TextView empty=emptyResults(label);
            results.addView(empty,new FrameLayout.LayoutParams(-1,-2,Gravity.CENTER));
            list.setEmptyView(empty);
            body.addView(results,new LinearLayout.LayoutParams(-1,0,1));
        }
        adapter=new RowAdapter();
        list.setAdapter(adapter);
        LinearLayout p=row();previous=button("הקודם",()->page(-PAGE));next=button("הבא",()->page(PAGE));pageLabel=caption("");
        pageLabel.setGravity(Gravity.CENTER);weighted(p,previous);weighted(p,pageLabel);weighted(p,next);line(body,p);applyRows();
    }
    private TextView emptyResults(String label){
        TextView empty=caption(label);
        empty.setGravity(Gravity.CENTER);
        empty.setPadding(dp(12),dp(20),dp(12),dp(20));
        int icon=NAV_ICONS[Arrays.asList(TABS).indexOf(screen)];
        empty.setCompoundDrawables(null,tintedIcon(icon,accent,23),null,null);
        empty.setCompoundDrawablePadding(dp(8));
        return empty;
    }
    private void updateSelection(){
        if(searchSelection==null)return;
        searchSelection.setVisibility(selected.isEmpty()?View.GONE:View.VISIBLE);
        selectedLabel.setText("נבחרו "+selected.size()+" פריטים");
        searchDownload.setEnabled(connected&&!selected.isEmpty()&&!busy);
    }
    private void page(int delta){int value=Math.max(0,offset+delta);if(pageLoading||value==offset||delta>0&&value>=total)return;offset=value;epoch++;pageLoading=true;rows=new JSONArray();applyRows();if(list!=null)list.setSelection(0);refresh();}
    private void applyRows(){
        if(adapter!=null)adapter.notifyDataSetChanged();
        if(pageLabel!=null)pageLabel.setText(pageLoading?"טוען…":total==0?"0 תוצאות":rows.length()==0?total+" תוצאות":(offset+1)+"–"+Math.min(offset+rows.length(),total)+" מתוך "+total);
        if(previous!=null)previous.setVisibility(total>PAGE?View.VISIBLE:View.GONE);
        if(next!=null)next.setVisibility(total>PAGE?View.VISIBLE:View.GONE);
        if(previous!=null)previous.setEnabled(!pageLoading&&offset>0);
        if(next!=null)next.setEnabled(!pageLoading&&offset+PAGE<total&&rows.length()>0);
        if(homeEmpty!=null)homeEmpty.setVisibility(rows.length()==0?View.VISIBLE:View.GONE);
        if(pageLabel!=null)pageLabel.setVisibility(total>0||pageLoading?View.VISIBLE:View.GONE);
        updateSelection();
    }
    private final class RowView extends LinearLayout{
        final TextView name,meta;final CheckBox check;final ImageView icon;
        RowView(){super(host);setOrientation(HORIZONTAL);setGravity(Gravity.CENTER_VERTICAL);setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
            int vertical=dp("compact".equals(settings.listDensity)?5:"spacious".equals(settings.listDensity)?14:10);
            setPadding(dp(12),vertical,dp(12),vertical);
            setBackground(bg(surface,false));
            icon=new ImageView(host);
            icon.setImageDrawable(tintedIcon("journal".equals(screen)?R.drawable.nav_journal:R.drawable.track_note,accent,19));
            icon.setBackground(bg(accentSoft,false));
            icon.setScaleType(ImageView.ScaleType.CENTER);
            LinearLayout.LayoutParams iconLayout=new LinearLayout.LayoutParams(dp(36),dp(36));
            iconLayout.setMarginEnd(dp(10));
            addView(icon,iconLayout);
            check=new CheckBox(host);check.setButtonTintList(ColorStateList.valueOf(accent));addView(check);
            LinearLayout content=column();name=text("",15,true);meta=caption("");name.setMaxLines(2);meta.setMaxLines(3);name.setEllipsize(TextUtils.TruncateAt.END);meta.setEllipsize(TextUtils.TruncateAt.END);
            content.addView(name);content.addView(meta);addView(content,new LinearLayout.LayoutParams(0,-2,1));}
    }
    private final class RowAdapter extends BaseAdapter{
        public int getCount(){return rows.length();}
        public Object getItem(int index){return rows.optJSONObject(index);}
        public long getItemId(int index){return index;}
        public View getView(int index,View reused,ViewGroup parent){
            RowView r=reused instanceof RowView?(RowView)reused:new RowView();JSONObject item=rows.optJSONObject(index);
            if(item==null)return r;
            String id=item.optString("id");r.name.setText(item.optString("title",item.optString("fileName","")));
            r.meta.setText(rowText(item));r.check.setOnCheckedChangeListener(null);
            boolean selectable="search".equals(screen)&&item.optBoolean("selectionEligible");
            r.icon.setVisibility(selectable?View.GONE:View.VISIBLE);r.check.setVisibility(selectable?View.VISIBLE:View.GONE);r.check.setChecked(selected.containsKey(id));
            r.check.setOnCheckedChangeListener((b,checked)->{if(checked){if(selected.size()>=DownloadSelection.MAX_IDS){b.setChecked(false);return;}selected.put(id,item.optLong("handledSequence"));}else selected.remove(id);updateSelection();});
            r.setOnClickListener(v->showItem(item));return r;
        }
    }
    private String rowText(JSONObject item){
        ArrayList<String> parts=new ArrayList<>();
        for(String key:new String[]{"artist","album"})if(!item.optString(key).isEmpty())parts.add(item.optString(key));
        String source=item.optString("sourceLabel",sourceLabel(item.optString("source")));if(!source.isEmpty())parts.add(source);
        long duration=item.optLong("durationMs"),size=item.optLong("size"),date=item.optLong("date");
        if(duration>0){long seconds=duration/1000;parts.add(String.format(Locale.ROOT,"%d:%02d",seconds/60,seconds%60));}
        if(size>0)parts.add(bytes(size));else if(item.optLong("sizeEstimate")>0)parts.add("כ־"+bytes(item.optLong("sizeEstimate")));
        if(!item.optString("archiveMonthLabel").isEmpty())parts.add(item.optString("archiveMonthLabel"));
        else if(date>0)parts.add(Instant.ofEpochMilli(date).atZone(ZoneId.systemDefault()).toLocalDate().toString());
        if(!item.optString("reason").isEmpty())parts.add(item.optString("reason"));
        if(!item.optString("duplicateReason").isEmpty())parts.add(item.optString("duplicateReason"));
        JSONObject existing=item.optJSONObject("existing");if(existing!=null)parts.add("קיים: "+existing.optString("title",existing.optString("name")));
        return String.join(" • ",parts);
    }
    private static String sourceLabel(String key){int n=Arrays.asList(SOURCES).indexOf(key);return n<0?key:SOURCE_LABELS[n];}
    private void showItem(JSONObject item){
        String id=item.optString("id");AlertDialog.Builder d=new AlertDialog.Builder(host).setTitle(item.optString("title")).setMessage(rowText(item));
        d.setNegativeButton("סגור",null);
        if("search".equals(screen)){
            final String key=requestKey;
            if(!item.optString("localUri").isEmpty())d.setNeutralButton("פתח קובץ",(x,w)->host.nativeCommand("openFile",obj("id",id)));
            else if(connected)d.setNeutralButton("השמע", (x,w)->host.nativeCommand("previewSong",obj("id",id,"requestKey",key)));
            if(connected&&!busy&&item.optBoolean("selectionEligible"))d.setPositiveButton("הורד",(x,w)->host.nativeCommand("downloadSearchSelected",obj("ids",new JSONArray(Collections.singletonList(id)),"requestKey",key)));
            int alternatives=item.optInt("catalogAlternativeCount");
            if(alternatives>0){
                LinearLayout content=column();content.setPadding(dp(12),0,dp(12),0);hint(content,rowText(item));
                line(content,button("מקורות חלופיים ("+alternatives+")",()->showAlternatives(key,id,0)));
                d.setMessage(null).setView(content);
            }
        }else if("library".equals(screen))d.setPositiveButton("פתח קובץ",(x,w)->host.nativeCommand("openFile",obj("id",id)));
        else if("home".equals(screen)&&connected&&!busy&&item.optBoolean("selectionEligible"))d.setPositiveButton("הורד",(x,w)->host.nativeCommand("download",obj("id",id)));
        else if("journal".equals(screen)&&connected&&!busy&&item.optBoolean("retryAvailable")){
            String action="duplicates".equals(journal)?"retryDuplicate":"filtered".equals(journal)?"retryFiltered":"retryFailure";
            d.setPositiveButton("נסה להוריד שוב",(x,w)->host.nativeCommand(action,obj("eventId",item.optLong("eventId"))));
        }
        d.show();
    }
    private void showAlternatives(String key,String id,int at){
        if(!active||!key.equals(requestKey))return;
        if(alternativesDialog!=null)alternativesDialog.dismiss();
        final AppSettings snapshot=settings;
        LinearLayout panel=column();hint(panel,"טוען מקורות חלופיים…");
        AlertDialog dialog=new AlertDialog.Builder(host).setTitle("מקורות חלופיים").setView(panel).setNegativeButton("סגור",null).create();
        alternativesDialog=dialog;dialog.show();
        reader.execute(()->{
            try{
                Store.SongPage data=Store.get(host).nativeSearchAlternatives(snapshot,key,id,at);
                host.runOnUiThread(()->{
                    if(!active||!dialog.isShowing()||!key.equals(requestKey))return;
                    panel.removeAllViews();
                    ListView alternatives=new ListView(host);ArrayList<String> labels=new ArrayList<>();
                    for(int i=0;i<data.rows.length();i++){JSONObject item=data.rows.optJSONObject(i);labels.add(item==null?"":item.optString("title")+"\n"+rowText(item));}
                    alternatives.setAdapter(new ArrayAdapter<>(host,android.R.layout.simple_list_item_1,labels));
                    alternatives.setOnItemClickListener((p,v,index,n)->{
                        JSONObject item=data.rows.optJSONObject(index);if(item==null)return;
                        String alternative=item.optString("id");
                        AlertDialog.Builder detail=new AlertDialog.Builder(host).setTitle(item.optString("title")).setMessage(rowText(item)).setNegativeButton("סגור",null);
                        if(connected){detail.setNeutralButton("השמע",(d,w)->host.nativeCommand("previewSong",obj("id",alternative,"requestKey",key)));
                            if(!busy)detail.setPositiveButton("הורד",(d,w)->host.nativeCommand("downloadSearchSelected",obj("ids",new JSONArray(Collections.singletonList(alternative)),"requestKey",key)));}
                        detail.show();
                    });
                    panel.addView(alternatives,new LinearLayout.LayoutParams(-1,dp(280)));
                    LinearLayout paging=row();Button prev=button("הקודם",()->showAlternatives(key,id,Math.max(0,at-PAGE)));Button next=button("הבא",()->showAlternatives(key,id,at+PAGE));
                    prev.setEnabled(at>0);next.setEnabled(at+PAGE<data.info.optInt("total"));weighted(paging,prev);weighted(paging,next);line(panel,paging);
                });
            }catch(Exception e){host.runOnUiThread(()->{if(dialog.isShowing()){panel.removeAllViews();hint(panel,SyncWorker.friendly(e));}});}
        });
    }
    private void openSettingsPage(String page){
        settingsPage=page;renderedSettings="";epoch++;
        renderSettings();
        ((ScrollView)detailsPanel.getParent()).scrollTo(0,0);
        refresh();
    }
    private void buildSettingsShell(){
        ScrollView scroll=new ScrollView(host);scroll.setFillViewport(true);detailsPanel=column();scroll.addView(detailsPanel);
        body.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));renderSettings();
    }
    private void renderSettings(){
        if(detailsPanel==null)return;
        detailsPanel.removeAllViews();LinearLayout p=detailsPanel;
        if("sources".equals(screen)){renderSourceSettings(p);return;}
        if(settingsPage.isEmpty()){
            settingsEntry(p,"schedule",AppText.settings_schedule_title,AppText.settings_schedule,R.drawable.entry_time);
            settingsEntry(p,"quotas",AppText.traffic_settings_title,AppText.traffic_settings_menu,R.drawable.entry_usage);
            settingsEntry(p,"filter",AppText.filters_settings_title,AppText.filters_settings_menu,R.drawable.nav_search);
            settingsEntry(p,"storage",AppText.settings_storage_title,AppText.settings_storage,R.drawable.entry_folder);
            settingsEntry(p,"appearance",AppText.settings_appearance_title,AppText.settings_appearance,R.drawable.entry_theme);
            hint(p,"גרסה "+BuildConfig.VERSION_NAME);
            p.addView(brandBanner(),new LinearLayout.LayoutParams(-1,dp(70)));
            return;
        }
        Button back=settingButton("חזרה להגדרות",()->openSettingsPage(""));
        back.setCompoundDrawablesRelative(tintedIcon(R.drawable.entry_back,accent,16),null,null,null);
        line(p,back);
        if("storage".equals(settingsPage)){
            p=settingsGroup(p,"מיקום הקבצים");
            hint(p,settings.treeName.isEmpty()?"לא נבחרה תיקייה":settings.treeName);
            line(p,button("בחר תיקיית הורדה",()->command("pickFolder")));
            line(p,button("השתמש בתיקיית האפליקציה",()->command("useAppFolder")));
            help(p,AppText.storage_p);
            line(p,button("תיקיות משותפות",()->command("browseSharedFolders")));
            help(p,RuntimePlatform.isGesher()?AppText.storage_access_8:AppText.storage_shared_folder_help);
            if(RuntimePlatform.isGesher())line(p,button("עיון בתיקיות המחשב",()->command("browseFolders")));
            boolean storageAccess=SharedMusicDirectory.hasAccess(host);
            line(p,settingButton(storageAccess?AppText.storage_access_6:AppText.storage_access_button,
                    ()->command("requestStorageAccess")));
            help(p,storageAccess?AppText.storage_access_3:AppText.storage_access_4);
            choice(p,"ארגון תיקיות","folderMode",settings.folderMode,new String[]{"hebrew","gregorian","none"},new String[]{"חודשים עבריים","חודשים לועזיים","ללא תיקיות חודשיות"});
            help(p,AppText.storage_p_2);
            line(p,button("סריקת ספרייה",()->command("indexFolder")));
            line(p,button("אפס רשימת ספרייה",()->command("resetLibrary")));
        }
        if("appearance".equals(settingsPage)){
            p=settingsGroup(p,"מראה ותצוגה");
            choice(p,"ערכת נושא","theme",settings.theme,new String[]{"dark","dim","light"},new String[]{"כהה","ביניים","בהיר"});
            choice(p,"גודל טקסט","textScale",settings.textScale,new String[]{"90","100","110","120"},new String[]{"90%","100%","110%","120%"});
            help(p,AppText.settings_text_scale_help);
            choice(p,"גודל תצוגה","displayScale",settings.displayScale,new String[]{"90","100","110"},new String[]{"90%","100%","110%"});
            help(p,AppText.settings_display_scale_help);
            choice(p,"צפיפות רשימות","listDensity",settings.listDensity,new String[]{"compact","normal","spacious"},new String[]{"צפוף","רגיל","מרווח"});
            help(p,AppText.settings_list_density_help);
        }
        if("schedule".equals(settingsPage)){
            p=settingsGroup(p,"עדכונים אוטומטיים");
            toggle(p,"עדכון אוטומטי",settings.autoEnabled,v->{if(v&&settings.treeUri.isEmpty())command("pickFolder");else host.nativeCommand("toggleAutomatic",obj("enabled",v));});
            toggle(p,"רק בזמן טעינה",settings.chargingOnly,v->save("chargingOnly",v));
            toggle(p,"רשת Wi-Fi בלבד",settings.wifiOnly,v->save("wifiOnly",v));
            line(p,button("תחילת חלון: "+settings.windowStart,()->time("windowStart",settings.windowStart)));
            line(p,button("סיום חלון: "+settings.windowEnd,()->time("windowEnd",settings.windowEnd)));
            line(p,button("ימי עדכון",this::days));
            choose(p,"תדירות בדיקה",new String[]{"30 דקות","שעה","שעתיים","4 שעות","יממה"},Arrays.asList(30,60,120,240,1440).indexOf(settings.scanIntervalMinutes),i->save("scanIntervalMinutes",new int[]{30,60,120,240,1440}[i]));
            choice(p,"טווח עדכונים","dateMode",settings.dateMode,new String[]{"new","hebrewMonth","recent","range"},new String[]{"חדשים","מתחילת החודש העברי","ימים אחרונים","מתאריך נבחר"});
            if("new".equals(settings.dateMode))help(p,AppText.schedule_new_updates_help);
            if("recent".equals(settings.dateMode))number(p,"מספר ימים אחורה","lookbackDays",settings.lookbackDays,1,36500);
            if("range".equals(settings.dateMode))line(p,button("מתאריך: "+dateLabel(settings.dateFrom,"hebrew".equals(settings.dateCalendar)),()->pickDate(settings.dateFrom,"hebrew".equals(settings.dateCalendar),v->save("dateFrom",v))));
            if("range".equals(settings.dateMode))help(p,AppText.schedule_date_range_fields);
            if("recent".equals(settings.dateMode))help(p,"היום נספר כיום אחד.");
            choice(p,"לוח שנה","dateCalendar",settings.dateCalendar,new String[]{"hebrew","gregorian"},new String[]{"עברי","לועזי"});
            help(p,AppText.schedule_p_4);
            line(p,button("הגדרות סוללה",()->command("openBatterySettings")));
            help(p,AppText.auto_system_help);
        }
        if("quotas".equals(settingsPage)){
            p=settingsGroup(p,"מכסות הורדה");
            help(p,AppText.quotas_p_2);
            choice(p,"סוג מכסה","quotaMode",settings.quotaMode,new String[]{"none","daily","monthly","both"},new String[]{"ללא","יומית","חודשית","יומית וחודשית"});
            number(p,"מכסה יומית (MB)","dailyLimitMb",settings.dailyLimitMb,1,1024000);
            gigabytes(p,"מכסה חודשית (GB)","monthlyLimitMb",settings.monthlyLimitMb);
            number(p,"יום איפוס מכסה","quotaResetDay",settings.quotaResetDay,1,31);
            help(p,AppText.quotas_monthly_quota_fields);
            help(p,AppText.quotas_quota_renewal_help);
            if("both".equals(settings.quotaMode))help(p,AppText.quotas_quota_combined_help);
            p=settingsGroup(detailsPanel,"מכסת גלישה כללית");
            help(p,AppText.quotas_p_3);
            choice(p,"מכסת תעבורה כללית","generalQuotaMode",settings.generalQuotaMode,new String[]{"none","monthly"},new String[]{"ללא","חודשית"});
            gigabytes(p,"מכסת תעבורה (GB)","generalMonthlyLimitMb",settings.generalMonthlyLimitMb);
            number(p,"יום איפוס תעבורה","generalQuotaResetDay",settings.generalQuotaResetDay,1,31);
            help(p,AppText.quotas_general_monthly_fields);
            help(p,AppText.quotas_general_monthly_fields_2);
            p=settingsGroup(detailsPanel,"צריכת תעבורה");
            help(p,AppText.traffic_measurement_help);
            if(traffic.length()>0){
                hint(p,traffic.optString("from")+" עד "+traffic.optString("through"));
                for(String[] period:new String[][]{{"today","היום"},{"cycle","המחזור הנוכחי"}}){
                    JSONObject use=traffic.optJSONObject(period[0]);if(use==null)continue;
                    section(p,period[1]+": "+bytes(use.optLong("total")));JSONObject breakdown=use.optJSONObject("breakdown");if(breakdown==null)continue;
                    String[][] purposes={{"saved","הורדות שנשמרו"},{"scan","סריקת מקורות"},{"search","חיפוש"},{"metadata","פרטי קבצים"},{"preview","תצוגה מקדימה"},{"failed","כשלים"},{"duplicate","כפילויות"},{"interrupted","פעולות שנעצרו"},{"filtered","סינון"},{"transfer","העברה"},{"unclassified","אחר"}};
                    for(String[] purpose:purposes)hint(p,purpose[1]+": "+bytes(breakdown.optLong(purpose[0])));
                }
            }
        }
        if("filter".equals(settingsPage)){
            p=settingsGroup(p,"חיפוש וסינון");
            toggle(p,"בדיקת נפח קבצים בחיפוש",settings.lookupSearchSizes,v->save("lookupSearchSizes",v));
            help(p,AppText.lookup_search_sizes_hint);
            choice(p,"שמירת תוצאות","searchRetention",settings.searchRetention,new String[]{"keep","screen","close"},new String[]{"שמור תמיד","עד מעבר מסך","עד יציאה מהאפליקציה"});
            help(p,AppText.search_retention_help);
            toggle(p,"העדף קובץ קטן",settings.preferSmaller,v->save("preferSmaller",v));
            help(p,AppText.schedule_small_4);
            choice(p,"עדיפות לכפילויות","duplicatePriority",settings.duplicatePriority,new String[]{"hebrew","size"},new String[]{"שם עברי","נפח קובץ"});
            choice(p,"סדר עדכון","freshUpdatesPolicy",settings.freshUpdatesPolicy,new String[]{"newFirst","continue"},new String[]{"חדשים תחילה","המשך רשימה"});
            help(p,AppText.schedule_p_5);
            number(p,"נפח מרבי לקובץ (MB, 0 ללא הגבלה)","maxFileMb",settings.maxFileMb,0,1024);
            help(p,AppText.quotas_p_4);
            number(p,"דחה קבצים מעל (MB, 0 ללא הגבלה)","deferFileMb",settings.deferFileMb,0,1024);
            help(p,AppText.schedule_p_6);
            line(p,button("מילים לסינון ("+settings.excludedTitleWords.size()+")",this::words));
            help(p,AppText.quotas_p_5);
            help(p,AppText.quotas_p_6);
            p=settingsGroup(detailsPanel,"השוואה חיצונית");
            help(p,AppText.reference_help);
            hint(p,reference.optString("name","לא נבחרה תיקייה")+" • "+reference.optLong("count")+" קבצים");
            line(p,button("בחר תיקיית השוואה חיצונית",()->command("pickReferenceFolder")));
            line(p,button("סרוק תיקיית השוואה",()->command("scanReferenceFolder")));
            line(p,button("אפס אינדקס השוואה",()->command("resetReferenceIndex")));
            line(p,button("נקה שגיאות",()->confirm("לנקות שגיאות?",()->command("clearErrors"))));
        }
        hint(detailsPanel,"גרסה "+BuildConfig.VERSION_NAME);
    }
    private void help(LinearLayout parent,String description){
        TextView note=caption(description);
        note.setLineSpacing(dp(2),1);
        line(parent,note);
    }
    private void showHelp(String label,String description){
        new AlertDialog.Builder(host).setTitle(label).setMessage(description)
                .setPositiveButton("סגור",null).show();
    }
    private LinearLayout settingsGroup(LinearLayout parent,String label){
        LinearLayout group=column();
        card(group);
        line(group,text(label,19,true));
        line(parent,group);
        return group;
    }
    private void settingsEntry(LinearLayout parent,String page,String label,String description,int resource){
        LinearLayout tile=row();
        card(tile);
        tile.setForeground(new android.graphics.drawable.RippleDrawable(
                ColorStateList.valueOf(0x22009e80),null,bg(Color.WHITE,false)));
        tile.setOnClickListener(v->openSettingsPage(page));
        tile.setFocusable(true);
        ImageView icon=new ImageView(host);
        icon.setImageDrawable(tintedIcon(resource,accent,22));
        icon.setScaleType(ImageView.ScaleType.CENTER);
        icon.setBackground(bg(accentSoft,false));
        LinearLayout.LayoutParams iconLayout=new LinearLayout.LayoutParams(dp(44),dp(44));
        iconLayout.setMarginEnd(dp(12));
        tile.addView(icon,iconLayout);
        LinearLayout copy=column();
        copy.addView(text(label,17,true));
        copy.addView(caption(description));
        tile.addView(copy,new LinearLayout.LayoutParams(0,-2,1));
        ImageView chevron=new ImageView(host);
        chevron.setImageDrawable(tintedIcon(R.drawable.entry_back,muted,16));
        chevron.setScaleType(ImageView.ScaleType.CENTER);
        tile.addView(chevron,new LinearLayout.LayoutParams(dp(25),dp(28)));
        line(parent,tile);
    }
    private void renderSourceSettings(LinearLayout p){
        help(p,AppText.sources_p);
        LinearLayout group=settingsGroup(p,AppText.sources_p_3);
        toggle(group,"שיר חדש",settings.sourceNigun,v->save("sourceNigun",v));
        toggle(group,"חדשות המוזיקה",settings.sourceNews,v->save("sourceNews",v));
        toggle(group,"מיוזיק שמיל",settings.sourceShmil,v->save("sourceShmil",v));
        toggle(group,"שיר בוט",settings.sourceBot,v->save("sourceBot",v));
        toggle(group,"Google Drive",settings.driveEnabled,v->save("driveEnabled",v));
        line(group,button("סדר עדיפות מקורות",this::sourceOrder));
        help(group,AppText.sources_p_2);
        p=settingsGroup(p,AppText.sources_p_4);
        help(p,AppText.sources_p_5);
        List<DriveSource> drives=settings.effectiveDriveSources();
        if(drives.isEmpty())help(p,AppText.sources_drive_sources_empty);
        for(int i=0;i<drives.size();i++){final int index=i;DriveSource d=drives.get(i);line(p,button((d.enabled?"פעיל: ":"מושהה: ")+(d.name.isEmpty()?d.url:d.name),()->editDrive(index)));}
        line(p,button("הוסף תיקייה",()->editDrive(-1)));
        help(p,AppText.sources_drive_source_limit);
        toggle(p,"כלול תיקיות משנה",settings.driveRecursive,v->save("driveRecursive",v));
        help(p,AppText.storage_small_2);
        toggle(p,"כלול אלבומים",settings.driveAlbums,v->save("driveAlbums",v));
        help(p,AppText.storage_small);
        line(p,button("מפתח API (מוגן)",()->textEdit("מפתח API",settings.driveApiKey,true,v->save("driveApiKey",v))));
        help(p,AppText.sources_p_6);
    }
    private void sourceOrder(){
        ArrayList<String> order=new ArrayList<>(settings.sourceOrder);
        LinearLayout content=column();Runnable[] render=new Runnable[1];
        render[0]=()->{content.removeAllViews();for(int i=0;i<order.size();i++){final int n=i;LinearLayout r=row();TextView t=text(sourceLabel(order.get(i)),15,true);r.addView(t,new LinearLayout.LayoutParams(0,-2,1));r.addView(button("↑",()->{if(n>0){Collections.swap(order,n,n-1);render[0].run();}}));r.addView(button("↓",()->{if(n+1<order.size()){Collections.swap(order,n,n+1);render[0].run();}}));line(content,r);}};render[0].run();
        new AlertDialog.Builder(host).setTitle("סדר עדיפות").setView(content).setNegativeButton("בטל",null).setPositiveButton("שמור",(d,w)->save("sourceOrder",new JSONArray(order))).show();
    }
    private void editDrive(int index){
        List<DriveSource> current=new ArrayList<>(settings.effectiveDriveSources());DriveSource old=index<0?null:current.get(index);
        LinearLayout p=column();p.setPadding(dp(16),0,dp(16),0);EditText name=edit(old==null?"":old.name,false),url=edit(old==null?"":old.url,false);
        name.setHint("שם התיקייה");url.setHint("קישור או מזהה תיקייה");line(p,name);line(p,url);Switch enabled=settingSwitch("פעיל",old==null||old.enabled);line(p,enabled);
        AlertDialog.Builder d=new AlertDialog.Builder(host).setTitle("תיקיית Google Drive").setView(p).setNegativeButton("בטל",null).setPositiveButton("שמור",(a,w)->{
            try{DriveSource item=new DriveSource(url.getText().toString(),name.getText().toString(),enabled.isChecked());if(index<0)current.add(item);else current.set(index,item);saveDrives(current);}
            catch(Exception e){message(SyncWorker.friendly(e),true);}
        });
        if(index>=0)d.setNeutralButton("מחק",(a,w)->{current.remove(index);saveDrives(current);});d.show();
    }
    private void saveDrives(List<DriveSource> drives){JSONArray a=new JSONArray();for(DriveSource d:drives)a.put(d.toJson());save("driveSources",a);}
    private void days(){
        String[] labels={"ראשון","שני","שלישי","רביעי","חמישי","שישי","שבת"};boolean[] checks=new boolean[7];
        for(int i=0;i<7;i++)checks[i]=(settings.updateDays&(1<<i))!=0;
        new AlertDialog.Builder(host).setTitle("ימי עדכון").setMultiChoiceItems(labels,checks,(d,n,v)->checks[n]=v).setNegativeButton("בטל",null).setPositiveButton("שמור",(d,w)->{int mask=0;for(int i=0;i<7;i++)if(checks[i])mask|=1<<i;save("updateDays",mask);}).show();
    }
    private void words(){textEdit("מילים לסינון, אחת בכל שורה",String.join("\n",settings.excludedTitleWords),false,v->{JSONArray a=new JSONArray();for(String s:v.split("\\r?\\n"))if(!s.trim().isEmpty())a.put(s.trim());save("excludedTitleWords",a);});}
    private void time(String key,String value){LocalTime t=LocalTime.parse(value);new TimePickerDialog(host,(v,h,m)->save(key,String.format(Locale.ROOT,"%02d:%02d",h,m)),t.getHour(),t.getMinute(),true).show();}
    private Switch settingSwitch(String label,boolean value){
        Switch control=new Switch(host);
        control.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        control.setGravity(Gravity.RIGHT|Gravity.CENTER_VERTICAL);
        control.setText(label);
        control.setTextColor(foreground);
        control.setTextSize(sp(15));
        control.setMinimumHeight(dp(48));
        control.setPadding(dp(6),dp(4),dp(6),dp(4));
        control.setSwitchPadding(dp(12));
        int[][] states={{android.R.attr.state_checked},{}};
        control.setThumbTintList(new ColorStateList(states,new int[]{accent,muted}));
        control.setTrackTintList(new ColorStateList(states,new int[]{accent,muted}));
        control.setChecked(value);
        return control;
    }
    private void toggle(LinearLayout parent,String label,boolean value,Consumer<Boolean> change){
        Switch control=settingSwitch(label,value);
        control.setOnCheckedChangeListener((v,checked)->change.accept(checked));
        line(parent,control);
    }
    private void choice(LinearLayout p,String label,String key,String value,String[] values,String[] labels){choose(p,label,labels,Arrays.asList(values).indexOf(value),i->save(key,values[i]));}
    private Button settingButton(String label,Runnable action){
        Button control=button(label,action);
        control.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);
        control.setTextSize(sp(14));
        control.setPadding(dp(12),dp(7),dp(12),dp(7));
        control.setCompoundDrawablesRelative(null,null,tintedIcon(R.drawable.entry_back,muted,16),null);
        return control;
    }
    private void choose(LinearLayout p,String label,String[] labels,int index,java.util.function.IntConsumer chosen){line(p,settingButton(label+(index>=0&&index<labels.length?": "+labels[index]:""),()->new AlertDialog.Builder(host).setTitle(label).setSingleChoiceItems(labels,index,(d,n)->{d.dismiss();chosen.accept(n);}).setNegativeButton("בטל",null).show()));}
    private void number(LinearLayout p,String label,String key,int value,int min,int max){line(p,settingButton(label+": "+value,()->{
        EditText e=edit(Integer.toString(value),false);e.setInputType(InputType.TYPE_CLASS_NUMBER);
        new AlertDialog.Builder(host).setTitle(label).setView(e).setNegativeButton("בטל",null).setPositiveButton("שמור",(d,w)->{try{int n=Integer.parseInt(e.getText().toString());if(n<min||n>max)throw new IllegalArgumentException();save(key,n);}catch(Exception invalid){message("ערך מחוץ לטווח "+min+"–"+max,true);}}).show();}));}
    private void gigabytes(LinearLayout p,String label,String key,int value){
        String shown=java.math.BigDecimal.valueOf(value).divide(java.math.BigDecimal.valueOf(1024)).stripTrailingZeros().toPlainString();
        line(p,settingButton(label+": "+shown,()->{
            EditText e=edit(shown,false);e.setInputType(InputType.TYPE_CLASS_NUMBER|InputType.TYPE_NUMBER_FLAG_DECIMAL);
            new AlertDialog.Builder(host).setTitle(label).setView(e).setNegativeButton("בטל",null).setPositiveButton("שמור",(d,w)->{
                try{int mb=new java.math.BigDecimal(e.getText().toString().replace(',','.')).multiply(java.math.BigDecimal.valueOf(1024)).setScale(0,java.math.RoundingMode.HALF_UP).intValueExact();
                    if(mb<1||mb>1024000)throw new IllegalArgumentException();save(key,mb);
                }catch(Exception invalid){message("ערך מחוץ לטווח",true);}
            }).show();
        }));
    }
    private EditText edit(String value,boolean secret){EditText e=new EditText(host);e.setBackground(bg(background,true));e.setPadding(dp(12),dp(7),dp(12),dp(7));e.setText(value);e.setTextColor(foreground);e.setHintTextColor(muted);e.setTextSize(sp(15));e.setGravity(Gravity.RIGHT);if(secret)e.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_PASSWORD);return e;}
    private void textEdit(String label,String value,boolean secret,Consumer<String> save){EditText e=edit(value,secret);new AlertDialog.Builder(host).setTitle(label).setView(e).setNegativeButton("בטל",null).setPositiveButton("שמור",(d,w)->save.accept(e.getText().toString())).show();}
    private void save(String key,Object value){host.nativeCommand("saveSettings",obj(key,value));}
    private void command(String action){host.nativeCommand(action,obj());}
    private void confirm(String message,Runnable action){new AlertDialog.Builder(host).setMessage(message).setNegativeButton("בטל",null).setPositiveButton("אישור",(d,w)->action.run()).show();}
    private static JSONObject obj(Object... values){JSONObject j=new JSONObject();try{for(int i=0;i<values.length;i+=2)j.put((String)values[i],values[i+1]);return j;}catch(Exception e){throw new IllegalArgumentException(e);}}
    private static String bytes(long b){if(b>=1073741824L)return String.format(Locale.ROOT,"%.2f GB",b/1073741824.0);return String.format(Locale.ROOT,"%.1f MB",b/1048576.0);}
    private static String dateLabel(String iso,boolean hebrew){return hebrew?NativeCalendar.calendarDate(iso).optString("label",iso):iso;}
    private void pickDate(String iso,boolean hebrew,Consumer<String> result){
        LocalDate d;try{d=LocalDate.parse(iso);}catch(Exception e){d=LocalDate.now();}
        if(!hebrew){new DatePickerDialog(host,(p,y,m,day)->result.accept(LocalDate.of(y,m+1,day).toString()),d.getYear(),d.getMonthValue()-1,d.getDayOfMonth()).show();return;}
        JSONObject current=NativeCalendar.calendarDate(d.toString());
        if(!current.optBoolean("ok")){message("תאריך אינו נתמך",true);return;}
        LinearLayout row=row();NumberPicker year=new NumberPicker(host),month=new NumberPicker(host),day=new NumberPicker(host);
        year.setMinValue(NativeCalendar.MIN_YEAR);year.setMaxValue(NativeCalendar.MAX_YEAR);year.setFormatter(HebrewYearFormatter::format);year.setValue(current.optInt("year"));
        day.setMinValue(1);day.setMaxValue(30);day.setFormatter(HebrewYearFormatter::format);day.setValue(current.optInt("day",1));
        final JSONArray[] months={current.optJSONArray("months")};
        Runnable adjust=()->{JSONObject m=months[0].optJSONObject(month.getValue());if(m!=null)day.setMaxValue(m.optInt("days",30));};
        java.util.function.IntConsumer load=preferred->{JSONArray a=NativeCalendar.resolveHebrewDate(year.getValue(),0,1).optJSONArray("months");if(a==null||a.length()==0)return;months[0]=a;String[] labels=new String[a.length()];int selected=0;for(int i=0;i<a.length();i++){JSONObject m=a.optJSONObject(i);labels[i]=m.optString("label");if(m.optInt("value")==preferred)selected=i;}month.setDisplayedValues(null);month.setMinValue(0);month.setMaxValue(a.length()-1);month.setDisplayedValues(labels);month.setValue(selected);adjust.run();};
        load.accept(current.optInt("month"));year.setOnValueChangedListener((p,old,n)->{JSONObject m=months[0].optJSONObject(month.getValue());load.accept(m==null?0:m.optInt("value"));});
        month.setOnValueChangedListener((p,old,n)->adjust.run());weighted(row,day);weighted(row,month);weighted(row,year);
        new AlertDialog.Builder(host).setTitle("בחירת תאריך עברי").setView(row).setNegativeButton("בטל",null).setPositiveButton("בחר",(p,w)->{
            JSONObject m=months[0].optJSONObject(month.getValue());JSONObject chosen=NativeCalendar.resolveHebrewDate(year.getValue(),m.optInt("value"),day.getValue());if(chosen.optBoolean("ok"))result.accept(chosen.optString("iso"));else message(chosen.optString("error"),true);
        }).show();
    }
    private static final class Data{
        AppSettings settings;JSONArray rows=new JSONArray(),sources=new JSONArray();JSONObject info=new JSONObject(),sync=new JSONObject(),review=new JSONObject(),sizes=new JSONObject(),traffic=new JSONObject(),reference=new JSONObject();
        Set<String> handled=new HashSet<>();Map<String,Long> selectionBaseline=Collections.emptyMap();
        long today,month,library,monthCount;boolean busy,searching;String schedulerError="";
    }
    void refresh(){
        if(!active||destroyed)return;
        if(reading){pending=true;return;}reading=true;pending=false;
        final int generation=epoch,at=offset;final String tab=screen,kind=journal,order=sort,q=filter,subpage=settingsPage;
        final Map<String,Long> selection=new LinkedHashMap<>(selected);
        reader.execute(()->{
            Data data=null;Exception failure=null;
            try{
                App.prepareData(host.getApplicationContext());
                Data out=new Data();out.settings=AppSettings.load(host);Store store=Store.get(host);
                out.busy=App.running||ManualUpdateService.isRequested();out.searching=ManualUpdateService.isSearchRequested();
                out.schedulerError=Scheduler.error(host);out.review=DuplicateReview.snapshot();
                store.releaseInactiveUiPages(tab,kind);
                if("home".equals(tab)){
                    out.today=store.downloadTodayBytes();out.month=store.downloadMonthBytes(out.settings);out.library=store.visibleLibrarySavedCount();
                    out.monthCount=store.downloadedThisMonth(System.currentTimeMillis(),ZoneId.systemDefault());
                    out.sync=new JSONObject(store.readState("sync","{}"));
                    // Do not queue a full regrouping against an in-progress search.
                    if(!out.searching){Store.SongPage p=store.nativeSongPage(false,out.settings,"",at);out.rows=p.rows;out.info=p.info;}
                }else if("search".equals(tab)){
                    JSONObject state=store.nativeSearchState();out.info=state;
                    String key=state.optString("query");out.sizes=SearchSizeResolver.info(key);out.sources=store.searchSourceStates();
                    if(!out.searching&&!"running".equals(state.optString("status"))){
                        Store.SongPage p=store.nativeSearchPage(out.settings,at,order);out.rows=p.rows;out.info=p.info;
                    }else{out.info.put("requestKey",key).put("total",store.searchResultCount());}
                    if(!selection.isEmpty()){out.selectionBaseline=selection;out.handled=store.nativeHandledSelections(key,selection); }
                }else if("library".equals(tab)){
                    out.library=store.visibleLibrarySavedCount();out.monthCount=store.downloadedThisMonth(System.currentTimeMillis(),ZoneId.systemDefault());
                    Store.SongPage p=store.nativeSongPage(true,out.settings,q,at);out.rows=p.rows;out.info=p.info;
                }else if("journal".equals(tab)){
                    if("duplicates".equals(kind)){DuplicateLog.Page p=store.nativeDuplicateLogPage(out.settings,q,at);out.rows=p.rows;out.info=p.info;}
                    else if("filtered".equals(kind)){FilteredLog.Page p=store.nativeFilteredLogPage(out.settings,q,at);out.rows=p.rows;out.info=p.info;}
                    else{FailureLog.Page p=store.nativeFailureLogPage(out.settings,q,at);out.rows=p.rows;out.info=p.info;}
                }else if("sources".equals(tab))out.sources=store.sourceStates(out.settings);
                else if("settings".equals(tab)&&"quotas".equals(subpage))out.traffic=store.networkUsage(out.settings);
                else if("settings".equals(tab)&&"filter".equals(subpage))out.reference=store.referenceStatus();
                data=out;
            }catch(Exception e){failure=e;}
            final Data value=data;final Exception error=failure;
            host.runOnUiThread(()->{
                reading=false;if(destroyed||!active)return;
                if(generation==epoch){pageLoading=false;if(value!=null)receive(value);else if(error!=null){busy=false;applyRows();message(SyncWorker.friendly(error),true);}}
                if(pending||generation!=epoch)refresh();
            });
        });
    }
    private static int comparison(long part,long total){
        return total<=0?0:(int)Math.round(Math.min(1.0,(double)part/total)*1000);
    }

    private void receive(Data d){
        String oldAppearance=settings.theme+"|"+settings.textScale+"|"+settings.displayScale+"|"+settings.listDensity;
        settings=d.settings;busy=d.busy;traffic=d.traffic;reference=d.reference;
        boolean appearanceChanged=!oldAppearance.equals(settings.theme+"|"+settings.textScale+"|"+settings.displayScale+"|"+settings.listDensity);
        if(appearanceChanged){colors();rebuildNav();buildScreen();}
        rows=d.rows;total=d.info.optInt("total",rows.length());
        if(total>0&&offset>=total){offset=Math.max(0,((total-1)/PAGE)*PAGE);epoch++;refresh();return;}
        if("home".equals(screen)){
            String usage="החודש: "+bytes(d.month);
            long daily=settings.activeDailyLimit(),monthly=settings.activeMonthlyLimit();
            if(daily>0&&daily<Long.MAX_VALUE&&d.today>daily*.75)usage+="\nמכסה יומית: "+bytes(daily);
            if(monthly>0&&monthly<Long.MAX_VALUE&&d.month>monthly*.75)usage+=" / חודשית "+bytes(monthly);
            homeUsage.setText(bytes(d.today));usageDetail.setText(usage);
            homeLibrary.setText(String.valueOf(d.library));libraryDetail.setText(d.monthCount+" נוספו החודש");
            usageComparison.setProgress(comparison(d.today,d.month));
            libraryComparison.setProgress(comparison(d.monthCount,d.library));
            summary.setText(d.sync.optString("message","מוכן")+(d.schedulerError.isEmpty()?"":"\n"+d.schedulerError));
            folderLabel.setText(settings.treeName.isEmpty()?AppText.home_hero_message:settings.treeName);
            auto.setOnCheckedChangeListener(null);auto.setChecked(settings.autoEnabled);auto.setOnCheckedChangeListener((v,b)->{if(b&&settings.treeUri.isEmpty()){command("pickFolder");}else host.nativeCommand("toggleAutomatic",obj("enabled",b));});
            updateStart.setEnabled(!d.busy);refreshHome.setEnabled(!d.busy);updateStop.setEnabled(d.busy&&!d.searching);updateStop.setVisibility(d.busy&&!d.searching?View.VISIBLE:View.GONE);
            cancelWaiting.setVisibility(!d.busy&&Arrays.asList("waiting","quota","queued","error","stopped","partial").contains(d.sync.optString("phase"))?View.VISIBLE:View.GONE);
        }else if("search".equals(screen)){
            String newKey=d.info.optString("requestKey");
            if(!newKey.equals(requestKey)){selected.clear();requestKey=newKey;}
            if(!restoredSearch&&!requestKey.isEmpty()){
                restoredSearch=true;
                if(SongSearch.isDateRequest(requestKey)){dateMode=true;dateFrom=SongSearch.dateFrom(requestKey);dateTo=SongSearch.dateTo(requestKey);buildScreen();}
                else if(searchText.isEmpty()){searchText=requestKey;if(queryField!=null)queryField.setText(searchText);}
            }
            for(String id:d.handled)if(Objects.equals(selected.get(id),d.selectionBaseline.get(id)))selected.remove(id);
            String status=d.info.optString("message","");if(status.isEmpty())status="חיפוש במאגר המקומי";
            if(d.sizes.optBoolean("active"))status+="\nבדיקת נפח: "+d.sizes.optInt("checked")+" / "+d.sizes.optInt("total");
            sourceDetails=d.sources;
            searchStatus.setText(status);searchStart.setEnabled(!d.busy);searchStop.setEnabled(d.searching||d.sizes.optBoolean("active"));searchStop.setVisibility(searchStop.isEnabled()?View.VISIBLE:View.GONE);
        }else if("library".equals(screen))summary.setText("בספרייה: "+d.library+"  •  החודש: "+d.monthCount);
        else if(detailsPanel!=null){
            JSONObject visibleSettings=settings.toJson();visibleSettings.remove("driveApiKey");
            String signature=visibleSettings.toString()+settingsPage+d.traffic.toString()+d.reference.toString()+("sources".equals(screen)?d.sources.toString():"");
            if(!signature.equals(renderedSettings)){renderedSettings=signature;renderSettings();if("sources".equals(screen)){
                section(detailsPanel,"מצב המקורות");help(detailsPanel,AppText.sources_p_7);for(int i=0;i<d.sources.length();i++){JSONObject source=d.sources.optJSONObject(i);if(source!=null)hint(detailsPanel,source.optString("label",sourceLabel(source.optString("id")))+" • "+source.optString("message")+" • "+source.optInt("eligibleCount")+" זמינים");}
            }}
        }
        applyRows();showReview(d.review);
    }
    private void showReview(JSONObject review){
        String token=review.optString("token");
        if(token.isEmpty()){if(reviewDialog!=null)reviewDialog.dismiss();reviewDialog=null;reviewToken="";return;}
        if(token.equals(reviewToken))return;reviewToken=token;
        JSONObject incoming=review.optJSONObject("song"),existing=review.optJSONObject("existing");
        String message="קובץ חדש: "+(incoming==null?"":incoming.optString("title"))+"\nקובץ קיים: "+(existing==null?"":existing.optString("title",existing.optString("name")))+"\n"+review.optString("reason");
        reviewDialog=new AlertDialog.Builder(host).setTitle(AppText.dialog_duplicate_review_title)
                .setMessage(AppText.dialog_duplicate_review_description+"\n\n"+message).setCancelable(false)
                .setPositiveButton("הורד בכל זאת",(d,w)->host.nativeCommand("resolveDuplicate",obj("token",token,"decision","download")))
                .setNegativeButton("דלג",(d,w)->host.nativeCommand("resolveDuplicate",obj("token",token,"decision","skip")))
                .setNeutralButton("עצור", (d,w)->command("stop")).create();reviewDialog.show();
    }
}
