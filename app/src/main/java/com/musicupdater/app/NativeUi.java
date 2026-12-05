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
    private final ImageView banner;
    private int accentSoft;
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
        banner=brandBanner();
        header.addView(banner,new LinearLayout.LayoutParams(-1,dp(84)));
        LinearLayout heading=row();
        heading.setPadding(dp(18),dp(8),dp(18),dp(8));
        title=text("",20,true);connection=caption("");
        heading.addView(title,new LinearLayout.LayoutParams(-2,-2));
        connection.setGravity(Gravity.CENTER);connection.setMaxWidth(host.getResources().getDisplayMetrics().widthPixels*2/3);
        View space=new View(host);heading.addView(space,new LinearLayout.LayoutParams(0,1,1));
        heading.addView(connection,new LinearLayout.LayoutParams(-2,-2));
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
        image.setPadding(dp(8),dp(10),dp(8),dp(10));
        image.setContentDescription("מעדכן music");
        image.setBackgroundResource(R.drawable.brand_stage);
        return image;
    }
    private int dp(float n){float scale=100;try{scale=Float.parseFloat(settings.displayScale);}catch(Exception ignored){}return Math.round(n*host.getResources().getDisplayMetrics().density*scale/100);}
    private float sp(float n){try{return n*Float.parseFloat(settings.textScale)/100;}catch(Exception e){return n;}}
    private void colors(){
        boolean light="light".equals(settings.theme),dim="dim".equals(settings.theme);
        background=Color.parseColor(light?"#F5F6FA":dim?"#242D3D":"#0E1019");
        surface=Color.parseColor(light?"#FFFFFF":dim?"#303B4D":"#1B1E2C");
        foreground=Color.parseColor(light?"#182536":"#F1F5F9");
        muted=Color.parseColor(light?"#506176":"#B3B2C5");
        border=Color.parseColor(light?"#DCE3EE":dim?"#46546B":"#333547");
        accentSoft=Color.parseColor(light?"#EEE8FA":dim?"#423D5F":"#302843");
        accent=Color.parseColor(light?"#6844B3":dim?"#C4B2FF":"#C8AEFF");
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
        if(bold)t.setTypeface(Typeface.DEFAULT,Typeface.BOLD);return t;
    }
    private TextView caption(String label){TextView t=text(label,13,false);t.setTextColor(muted);return t;}
    private Button button(String label,Runnable action){
        Button b=new Button(host);b.setText(label);b.setTextSize(sp(13));b.setAllCaps(false);b.setTextColor(foreground);
        b.setMinHeight(dp(40));b.setMinimumHeight(dp(40));b.setPadding(dp(7),dp(3),dp(7),dp(3));
        styleButton(b,surface,foreground,false);
        b.setOnClickListener(v->action.run());return b;
    }
    private void styleButton(Button button,int fill,int ink,boolean outline){
        button.setBackgroundTintList(null);
        button.setStateListAnimator(null);
        button.setElevation(0);
        android.graphics.drawable.StateListDrawable states=new android.graphics.drawable.StateListDrawable();
        int[][] enabledStates={{-android.R.attr.state_enabled},{}};
        states.addState(enabledStates[0],bg(background,false));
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
        view.setBackground(bg(surface,true));
        view.setPadding(dp(12),dp(8),dp(12),dp(8));
    }
    private void weighted(LinearLayout row,View v){LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(0,-2,1);p.setMargins(dp(2),0,dp(2),0);row.addView(v,p);}
    private void line(LinearLayout parent,View v){LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(-1,-2);p.bottomMargin=dp(5);parent.addView(v,p);}
    private void section(LinearLayout parent,String label){TextView t=text(label,17,true);t.setTextColor(accent);t.setPadding(0,dp(8),0,dp(3));line(parent,t);}
    private void hint(LinearLayout parent,String label){line(parent,caption(label));}
    private void rebuildNav(){
        root.setBackgroundColor(background);header.setBackgroundColor(background);title.setTextColor(foreground);title.setTextSize(sp(22));connection.setTextColor(accent);connection.setBackground(bg(accentSoft,false));connection.setPadding(dp(9),dp(4),dp(9),dp(4));
        nav.removeAllViews();nav.setPadding(dp(4),dp(5),dp(4),dp(5));nav.setBackgroundColor(surface);
        for(int i=0;i<TABS.length;i++){final String dest=TABS[i];Button b=button(TAB_LABELS[i],()->navigate(dest));b.setTextSize(sp(11));
            boolean current=dest.equals(screen);
            int ink=current?accent:muted;
            styleButton(b,current?accentSoft:surface,ink,false);
            android.graphics.drawable.Drawable icon=host.getDrawable(NAV_ICONS[i]).mutate();
            icon.setTint(ink);icon.setBounds(0,0,dp(19),dp(19));
            b.setCompoundDrawables(null,icon,null,null);b.setCompoundDrawablePadding(dp(2));
            b.setSelected(current);b.setMinimumWidth(0);b.setMinWidth(0);
            b.setMinHeight(dp(48));b.setPadding(0,dp(3),0,dp(3));weighted(nav,b);}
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
        String label=connected?"חיבור לרשת זמין":"אין חיבור לרשת • ניתן לחפש במאגר המקומי";
        if(!label.contentEquals(connection.getText()))connection.setText(label);
        if(updateStart!=null)updateStart.setEnabled(!busy);
        if(searchDownload!=null)searchDownload.setEnabled(connected&&!selected.isEmpty()&&!busy);
    }
    void message(String message,boolean error){if(active)Toast.makeText(host,message, error?Toast.LENGTH_LONG:Toast.LENGTH_SHORT).show();}
    private void buildScreen(){
        homeUsage=null;homeLibrary=null;
        body.removeAllViews();body.setPadding(dp(14),dp(8),dp(14),dp(4));
        title.setText(tabLabel());
        banner.setVisibility("home".equals(screen)?View.VISIBLE:View.GONE);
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
        int tone=usage?accent:("light".equals(settings.theme)?0xff226951:0xff91dfc5);
        GradientDrawable fill=new GradientDrawable(GradientDrawable.Orientation.TR_BL,
                new int[]{android.graphics.Color.rgb((Color.red(surface)*7+Color.red(tone))/8,
                        (Color.green(surface)*7+Color.green(tone))/8,(Color.blue(surface)*7+Color.blue(tone))/8),surface});
        fill.setCornerRadius(dp(18));tile.setBackground(fill);
        TextView heading=caption(label);heading.setTextColor(tone);tile.addView(heading);
        TextView value=text("…",26,true);
        value.setTextColor(foreground);
        tile.addView(value);
        TextView detail=caption("");tile.addView(detail);
        if(usage)usageDetail=detail;else libraryDetail=detail;
        LinearLayout.LayoutParams layout=new LinearLayout.LayoutParams(0,-1,1);
        layout.setMargins(dp(2),0,dp(2),0);
        parent.addView(tile,layout);
        return value;
    }
    private void buildHome(){
        LinearLayout metrics=row();
        homeUsage=metric(metrics,"הורדות היום",true);
        homeLibrary=metric(metrics,"שירים בספרייה",false);
        line(body,metrics);
        LinearLayout panel=column();card(panel);line(body,panel);
        summary=text("טוען נתונים מקומיים…",15,true);summary.setMaxLines(5);summary.setEllipsize(TextUtils.TruncateAt.END);line(panel,summary);
        folderLabel=caption("");line(panel,folderLabel);
        auto=new Switch(host);auto.setText("עדכון אוטומטי");auto.setTextColor(foreground);auto.setChecked(settings.autoEnabled);
        auto.setOnCheckedChangeListener((v,value)->{
            if(value&&settings.treeUri.isEmpty()){auto.setOnCheckedChangeListener(null);auto.setChecked(false);host.nativeCommand("pickFolder",obj());}
            else host.nativeCommand("toggleAutomatic",obj("enabled",value));
        });line(panel,auto);
        LinearLayout actions=row();updateStart=button("עדכן עכשיו",()->command(connected?"sync":"refresh"));updateStop=button("עצור",()->command("stop"));
        refreshHome=button("רענן רשימה",()->command("refresh"));
        styleButton(updateStart,accent,background,false);weighted(actions,updateStart);weighted(actions,refreshHome);weighted(actions,updateStop);line(panel,actions);
        updateStart.setEnabled(!busy);refreshHome.setEnabled(!busy);
        cancelWaiting=button("בטל המתנה לעדכון",()->command("cancelWaiting"));cancelWaiting.setVisibility(View.GONE);line(body,cancelWaiting);
        section(body,"עדכונים זמינים");buildList();
    }
    private void buildSearch(){
        LinearLayout panel=column();card(panel);line(body,panel);
        hint(panel,"חיפוש לפי שם, אמן או תאריך, גם ללא רשת.");
        LinearLayout mode=row();weighted(mode,button(dateMode?"חיפוש לפי שם":"חיפוש לפי תאריכים",()->{dateMode=!dateMode;buildScreen();applyRows();}));
        weighted(mode,button("ניקוי תוצאות",()->confirm("לנקות את רשימת התוצאות?",()->{selected.clear();requestKey="";offset=0;rows=new JSONArray();applyRows();command("clearSearch");})));line(panel,mode);
        if(!dateMode){
            EditText q=edit(searchText,false);queryField=q;q.setHint("שם או אמן");q.setSingleLine(true);q.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
            q.addTextChangedListener(new android.text.TextWatcher(){public void beforeTextChanged(CharSequence s,int st,int c,int a){}public void onTextChanged(CharSequence s,int st,int before,int count){searchText=s.toString();}public void afterTextChanged(android.text.Editable e){}});
            q.setOnEditorActionListener((v,id,event)->{if(id==android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH){startSearch();return true;}return false;});line(panel,q);
        }else{
            LinearLayout dates=row();weighted(dates,button("מ־ "+dateLabel(dateFrom,hebrew),()->pickDate(dateFrom,hebrew,v->{dateFrom=v;buildScreen();applyRows();})));
            weighted(dates,button("עד "+dateLabel(dateTo,hebrew),()->pickDate(dateTo,hebrew,v->{dateTo=v;buildScreen();applyRows();})));line(panel,dates);
            line(panel,button(hebrew?"החלף לתאריך לועזי":"החלף לתאריך עברי",()->{hebrew=!hebrew;buildScreen();applyRows();}));
        }
        LinearLayout actions=row();searchStart=button("חפש",this::startSearch);searchStop=button("עצור חיפוש",()->{searchStop.setEnabled(false);searchStatus.setText("עוצר חיפוש…");command("stopSearch");});styleButton(searchStart,accent,background,false);weighted(actions,searchStart);weighted(actions,searchStop);line(panel,actions);
        searchStatus=caption("חיפוש במאגר המקומי");searchStatus.setMaxLines(3);line(panel,searchStatus);
        line(panel,button("פירוט מקורות החיפוש",this::showSourceDetails));
        LinearLayout ordering=row();TextView label=caption("מיון: ");ordering.addView(label);
        Spinner spinner=new Spinner(host);ArrayAdapter<String> choices=new ArrayAdapter<>(host,android.R.layout.simple_spinner_dropdown_item,SORT_LABELS);
        spinner.setAdapter(choices);spinner.setSelection(Math.max(0,Arrays.asList(SORTS).indexOf(sort)));
        spinner.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener(){
            public void onNothingSelected(AdapterView<?> p){}
            public void onItemSelected(AdapterView<?> p,View v,int index,long id){if(!SORTS[index].equals(sort)){sort=SORTS[index];offset=0;epoch++;refresh();}}
        });ordering.addView(spinner,new LinearLayout.LayoutParams(0,-2,1));line(body,ordering);
        selectedLabel=caption("");searchDownload=button("הורדת נבחרים",this::downloadSelected);
        LinearLayout select=row();weighted(select,button("בחר עמוד",()->{for(int i=0;i<rows.length()&&selected.size()<DownloadSelection.MAX_IDS;i++){JSONObject item=rows.optJSONObject(i);if(item!=null&&item.optBoolean("selectionEligible"))selected.put(item.optString("id"),item.optLong("handledSequence"));}applyRows();}));
        weighted(select,button("בטל בחירה",()->{selected.clear();applyRows();}));weighted(select,searchDownload);line(body,select);line(body,selectedLabel);buildList();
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
        confirm("להוריד את "+selected.size()+" הפריטים שנבחרו?",()->host.nativeCommand("downloadSearchSelected",payload));
    }
    private void buildLibrary(){
        summary=text("הספרייה המקומית",16,true);card(summary);line(body,summary);filterField("חיפוש בספרייה");
        LinearLayout a=row();weighted(a,button("סרוק תיקייה",()->command("indexFolder")));weighted(a,button("בחר תיקייה",()->command("pickFolder")));line(body,a);
        buildList();
    }
    private void buildJournal(){
        LinearLayout tabs=row();
        for(String[] entry:new String[][]{{"duplicates","כפילויות"},{"failures","כשלים"},{"filtered","סינון"}}){
            String k=entry[0];Button b=button(entry[1],()->{journal=k;offset=0;epoch++;rows=new JSONArray();buildScreen();refresh();});
            if(k.equals(journal))styleButton(b,accentSoft,accent,true);weighted(tabs,b);}
        line(body,tabs);filterField("חיפוש ביומן הפעילות");buildList();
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
        ScrollView form=new ScrollView(host){
            @Override protected void onMeasure(int width,int height){
                int available=MeasureSpec.getSize(height);
                int limit=Math.max(0,available-Math.min(dp(125),available/3));
                super.onMeasure(width,MeasureSpec.makeMeasureSpec(limit,MeasureSpec.AT_MOST));
            }
        };
        form.setFocusableInTouchMode(true);
        form.addView(controls);body.addView(form,new LinearLayout.LayoutParams(-1,-2));
        list=new ListView(host);list.setDivider(new android.graphics.drawable.ColorDrawable(background));list.setDividerHeight(dp(3));
        list.setCacheColorHint(Color.TRANSPARENT);list.setItemsCanFocus(true);adapter=new RowAdapter();list.setAdapter(adapter);
        FrameLayout results=new FrameLayout(host);
        results.addView(list,new FrameLayout.LayoutParams(-1,-1));
        TextView empty=caption("home".equals(screen)?"אין כרגע עדכונים ברשימה":"library".equals(screen)?"אין שירים להצגה":"journal".equals(screen)?"אין רשומות להצגה":"אין תוצאות להצגה");
        empty.setGravity(Gravity.CENTER);
        empty.setCompoundDrawablesWithIntrinsicBounds(null,tintedIcon(NAV_ICONS[Arrays.asList(TABS).indexOf(screen)],accent,24),null,null);
        FrameLayout.LayoutParams center=new FrameLayout.LayoutParams(-2,-2,Gravity.CENTER);
        results.addView(empty,center);list.setEmptyView(empty);
        body.addView(results,new LinearLayout.LayoutParams(-1,0,1));
        LinearLayout p=row();previous=button("הקודם",()->page(-PAGE));next=button("הבא",()->page(PAGE));pageLabel=caption("");
        pageLabel.setGravity(Gravity.CENTER);weighted(p,previous);weighted(p,pageLabel);weighted(p,next);line(body,p);applyRows();
    }
    private void page(int delta){int value=Math.max(0,offset+delta);if(pageLoading||value==offset||delta>0&&value>=total)return;offset=value;epoch++;pageLoading=true;rows=new JSONArray();applyRows();if(list!=null)list.setSelection(0);refresh();}
    private void applyRows(){
        if(adapter!=null)adapter.notifyDataSetChanged();
        if(pageLabel!=null)pageLabel.setText(pageLoading?"טוען…":total==0?"0 תוצאות":rows.length()==0?total+" תוצאות":(offset+1)+"–"+Math.min(offset+rows.length(),total)+" מתוך "+total);
        if(previous!=null)previous.setVisibility(total>PAGE?View.VISIBLE:View.GONE);
        if(next!=null)next.setVisibility(total>PAGE?View.VISIBLE:View.GONE);
        if(previous!=null)previous.setEnabled(!pageLoading&&offset>0);
        if(next!=null)next.setEnabled(!pageLoading&&offset+PAGE<total&&rows.length()>0);
        if(selectedLabel!=null)selectedLabel.setText("נבחרו "+selected.size()+" פריטים");
        if(searchDownload!=null)searchDownload.setEnabled(connected&&!selected.isEmpty()&&!busy);
    }
    private final class RowView extends LinearLayout{
        final TextView name,meta;final CheckBox check;
        RowView(){super(host);setOrientation(HORIZONTAL);setGravity(Gravity.CENTER_VERTICAL);setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
            setPadding(dp(6),dp("compact".equals(settings.listDensity)?3:"spacious".equals(settings.listDensity)?12:7),dp(6),dp("compact".equals(settings.listDensity)?3:"spacious".equals(settings.listDensity)?12:7));
            setBackground(bg(surface,true));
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
            r.check.setVisibility(selectable?View.VISIBLE:View.GONE);r.check.setChecked(selected.containsKey(id));
            r.check.setOnCheckedChangeListener((b,checked)->{if(checked){if(selected.size()>=DownloadSelection.MAX_IDS){b.setChecked(false);return;}selected.put(id,item.optLong("handledSequence"));}else selected.remove(id);if(selectedLabel!=null)selectedLabel.setText("נבחרו "+selected.size()+" פריטים");if(searchDownload!=null)searchDownload.setEnabled(connected&&!selected.isEmpty()&&!busy);});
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
        settingsPage=page;renderedSettings="";epoch++;renderSettings();refresh();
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
            section(p,"הגדרות האפליקציה");
            for(String[] page:new String[][]{{"schedule","זמן ותזמון עדכונים"},{"quotas","מכסות וצריכת נתונים"},{"filter","חיפוש, סינון וכפילויות"},{"storage","תיקיות ואחסון"},{"appearance","מראה ותצוגה"}}){
                Button entry=button(page[1],()->openSettingsPage(page[0]));
                int icon;
                switch(page[0]){
                    case "schedule":icon=R.drawable.entry_time;break;
                    case "quotas":icon=R.drawable.entry_usage;break;
                    case "filter":icon=R.drawable.nav_settings;break;
                    case "storage":icon=R.drawable.entry_folder;break;
                    default:icon=R.drawable.entry_theme;
                }
                entry.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);
                entry.setTextSize(sp(16));entry.setMinHeight(dp(58));
                entry.setPadding(dp(16),dp(8),dp(16),dp(8));
                entry.setCompoundDrawablePadding(dp(14));
                entry.setCompoundDrawablesRelative(tintedIcon(icon,accent,22),null,tintedIcon(R.drawable.entry_back,muted,16),null);
                line(p,entry);
            }
            hint(p,"גרסה "+BuildConfig.VERSION_NAME);
            p.addView(brandBanner(),new LinearLayout.LayoutParams(-1,dp(70)));
            return;
        }
        line(p,button("חזרה להגדרות",()->openSettingsPage("")));
        if("storage".equals(settingsPage)){
        section(p,"מיקום הקבצים");
        hint(p,settings.treeName.isEmpty()?"לא נבחרה תיקייה":settings.treeName);
        line(p,button("בחר תיקיית הורדה",()->command("pickFolder")));
        line(p,button("השתמש בתיקיית האפליקציה",()->command("useAppFolder")));
        line(p,button("תיקיות משותפות",()->command("browseSharedFolders")));
        if(RuntimePlatform.isGesher())line(p,button("עיון בתיקיות המחשב",()->command("browseFolders")));
        line(p,button("הרשאת גישה לאחסון",()->command("requestStorageAccess")));
        choice(p,"ארגון תיקיות","folderMode",settings.folderMode,new String[]{"hebrew","gregorian","none"},new String[]{"חודשים עבריים","חודשים לועזיים","ללא תיקיות חודשיות"});
        line(p,button("סריקת ספרייה",()->command("indexFolder")));
        line(p,button("אפס רשימת ספרייה",()->command("resetLibrary")));
        }
        if("appearance".equals(settingsPage)){
        section(p,"מראה ותצוגה");
        choice(p,"ערכת נושא","theme",settings.theme,new String[]{"dark","dim","light"},new String[]{"כהה","ביניים","בהיר"});
        choice(p,"גודל טקסט","textScale",settings.textScale,new String[]{"90","100","110","120"},new String[]{"90%","100%","110%","120%"});
        choice(p,"גודל תצוגה","displayScale",settings.displayScale,new String[]{"90","100","110"},new String[]{"90%","100%","110%"});
        choice(p,"צפיפות רשימות","listDensity",settings.listDensity,new String[]{"compact","normal","spacious"},new String[]{"צפוף","רגיל","מרווח"});
        }
        if("schedule".equals(settingsPage)){
        section(p,"עדכונים אוטומטיים");
        toggle(p,"עדכון אוטומטי",settings.autoEnabled,v->{if(v&&settings.treeUri.isEmpty())command("pickFolder");else host.nativeCommand("toggleAutomatic",obj("enabled",v));});
        toggle(p,"רק בזמן טעינה",settings.chargingOnly,v->save("chargingOnly",v));
        toggle(p,"רשת Wi-Fi בלבד",settings.wifiOnly,v->save("wifiOnly",v));
        line(p,button("תחילת חלון: "+settings.windowStart,()->time("windowStart",settings.windowStart)));
        line(p,button("סיום חלון: "+settings.windowEnd,()->time("windowEnd",settings.windowEnd)));
        line(p,button("ימי עדכון",this::days));
        choose(p,"תדירות בדיקה",new String[]{"30 דקות","שעה","שעתיים","4 שעות","יממה"},Arrays.asList(30,60,120,240,1440).indexOf(settings.scanIntervalMinutes),i->save("scanIntervalMinutes",new int[]{30,60,120,240,1440}[i]));
        choice(p,"טווח עדכונים","dateMode",settings.dateMode,new String[]{"new","hebrewMonth","recent","range"},new String[]{"חדשים","מתחילת החודש העברי","ימים אחרונים","מתאריך נבחר"});
        if("recent".equals(settings.dateMode))number(p,"מספר ימים אחורה","lookbackDays",settings.lookbackDays,1,36500);
        if("range".equals(settings.dateMode))line(p,button("מתאריך: "+dateLabel(settings.dateFrom,"hebrew".equals(settings.dateCalendar)),()->pickDate(settings.dateFrom,"hebrew".equals(settings.dateCalendar),v->save("dateFrom",v))));
        choice(p,"לוח שנה","dateCalendar",settings.dateCalendar,new String[]{"hebrew","gregorian"},new String[]{"עברי","לועזי"});
        line(p,button("הגדרות סוללה",()->command("openBatterySettings")));
        }
        if("quotas".equals(settingsPage)){
        section(p,"מכסות הורדה");
        choice(p,"סוג מכסה","quotaMode",settings.quotaMode,new String[]{"none","daily","monthly","both"},new String[]{"ללא","יומית","חודשית","יומית וחודשית"});
        number(p,"מכסה יומית (MB)","dailyLimitMb",settings.dailyLimitMb,1,1024000);
        gigabytes(p,"מכסה חודשית (GB)","monthlyLimitMb",settings.monthlyLimitMb);
        number(p,"יום איפוס מכסה","quotaResetDay",settings.quotaResetDay,1,31);
        choice(p,"מכסת תעבורה כללית","generalQuotaMode",settings.generalQuotaMode,new String[]{"none","monthly"},new String[]{"ללא","חודשית"});
        gigabytes(p,"מכסת תעבורה (GB)","generalMonthlyLimitMb",settings.generalMonthlyLimitMb);
        number(p,"יום איפוס תעבורה","generalQuotaResetDay",settings.generalQuotaResetDay,1,31);
        section(p,"צריכת תעבורה");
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
        section(p,"חיפוש וסינון");
        toggle(p,"בדיקת נפח קבצים בחיפוש",settings.lookupSearchSizes,v->save("lookupSearchSizes",v));
        choice(p,"שמירת תוצאות","searchRetention",settings.searchRetention,new String[]{"keep","screen","close"},new String[]{"שמור תמיד","עד מעבר מסך","עד יציאה מהאפליקציה"});
        toggle(p,"העדף קובץ קטן",settings.preferSmaller,v->save("preferSmaller",v));
        choice(p,"עדיפות לכפילויות","duplicatePriority",settings.duplicatePriority,new String[]{"hebrew","size"},new String[]{"שם עברי","נפח קובץ"});
        choice(p,"סדר עדכון","freshUpdatesPolicy",settings.freshUpdatesPolicy,new String[]{"newFirst","continue"},new String[]{"חדשים תחילה","המשך רשימה"});
        number(p,"נפח מרבי לקובץ (MB, 0 ללא הגבלה)","maxFileMb",settings.maxFileMb,0,1024);
        number(p,"דחה קבצים מעל (MB, 0 ללא הגבלה)","deferFileMb",settings.deferFileMb,0,1024);
        line(p,button("מילים לסינון ("+settings.excludedTitleWords.size()+")",this::words));
        section(p,"השוואה חיצונית");
        hint(p,reference.optString("name","לא נבחרה תיקייה")+" • "+reference.optLong("count")+" קבצים");
        line(p,button("בחר תיקיית השוואה חיצונית",()->command("pickReferenceFolder")));
        line(p,button("סרוק תיקיית השוואה",()->command("scanReferenceFolder")));
        line(p,button("אפס אינדקס השוואה",()->command("resetReferenceIndex")));
        line(p,button("נקה שגיאות",()->confirm("לנקות שגיאות?",()->command("clearErrors"))));
        }
        hint(p,"גרסה "+BuildConfig.VERSION_NAME);
    }
    private void renderSourceSettings(LinearLayout p){
        section(p,"מקורות חיפוש ועדכון");
        toggle(p,"שיר חדש",settings.sourceNigun,v->save("sourceNigun",v));
        toggle(p,"חדשות המוזיקה",settings.sourceNews,v->save("sourceNews",v));
        toggle(p,"מיוזיק שמיל",settings.sourceShmil,v->save("sourceShmil",v));
        toggle(p,"שיר בוט",settings.sourceBot,v->save("sourceBot",v));
        toggle(p,"Google Drive",settings.driveEnabled,v->save("driveEnabled",v));
        line(p,button("סדר עדיפות מקורות",this::sourceOrder));
        section(p,"תיקיות Google Drive");
        List<DriveSource> drives=settings.effectiveDriveSources();
        for(int i=0;i<drives.size();i++){final int index=i;DriveSource d=drives.get(i);line(p,button((d.enabled?"פעיל: ":"מושהה: ")+(d.name.isEmpty()?d.url:d.name),()->editDrive(index)));}
        line(p,button("הוסף תיקייה",()->editDrive(-1)));
        toggle(p,"כלול תיקיות משנה",settings.driveRecursive,v->save("driveRecursive",v));
        toggle(p,"כלול אלבומים",settings.driveAlbums,v->save("driveAlbums",v));
        line(p,button("מפתח API (מוגן)",()->textEdit("מפתח API",settings.driveApiKey,true,v->save("driveApiKey",v))));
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
        name.setHint("שם התיקייה");url.setHint("קישור או מזהה תיקייה");line(p,name);line(p,url);Switch enabled=new Switch(host);enabled.setText("פעיל");enabled.setChecked(old==null||old.enabled);line(p,enabled);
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
    private void toggle(LinearLayout p,String label,boolean value,Consumer<Boolean> change){Switch s=new Switch(host);card(s);s.setText(label);s.setTextColor(foreground);s.setTextSize(sp(15));s.setChecked(value);s.setOnCheckedChangeListener((v,b)->change.accept(b));line(p,s);}
    private void choice(LinearLayout p,String label,String key,String value,String[] values,String[] labels){choose(p,label,labels,Arrays.asList(values).indexOf(value),i->save(key,values[i]));}
    private void choose(LinearLayout p,String label,String[] labels,int index,java.util.function.IntConsumer chosen){line(p,button(label+(index>=0&&index<labels.length?": "+labels[index]:""),()->new AlertDialog.Builder(host).setTitle(label).setSingleChoiceItems(labels,index,(d,n)->{d.dismiss();chosen.accept(n);}).setNegativeButton("בטל",null).show()));}
    private void number(LinearLayout p,String label,String key,int value,int min,int max){line(p,button(label+": "+value,()->{
        EditText e=edit(Integer.toString(value),false);e.setInputType(InputType.TYPE_CLASS_NUMBER);
        new AlertDialog.Builder(host).setTitle(label).setView(e).setNegativeButton("בטל",null).setPositiveButton("שמור",(d,w)->{try{int n=Integer.parseInt(e.getText().toString());if(n<min||n>max)throw new IllegalArgumentException();save(key,n);}catch(Exception invalid){message("ערך מחוץ לטווח "+min+"–"+max,true);}}).show();}));}
    private void gigabytes(LinearLayout p,String label,String key,int value){
        String shown=java.math.BigDecimal.valueOf(value).divide(java.math.BigDecimal.valueOf(1024)).stripTrailingZeros().toPlainString();
        line(p,button(label+": "+shown,()->{
            EditText e=edit(shown,false);e.setInputType(InputType.TYPE_CLASS_NUMBER|InputType.TYPE_NUMBER_FLAG_DECIMAL);
            new AlertDialog.Builder(host).setTitle(label).setView(e).setNegativeButton("בטל",null).setPositiveButton("שמור",(d,w)->{
                try{int mb=new java.math.BigDecimal(e.getText().toString().replace(',','.')).multiply(java.math.BigDecimal.valueOf(1024)).setScale(0,java.math.RoundingMode.HALF_UP).intValueExact();
                    if(mb<1||mb>1024000)throw new IllegalArgumentException();save(key,mb);
                }catch(Exception invalid){message("ערך מחוץ לטווח",true);}
            }).show();
        }));
    }
    private EditText edit(String value,boolean secret){EditText e=new EditText(host);card(e);e.setText(value);e.setTextColor(foreground);e.setHintTextColor(muted);e.setTextSize(sp(15));e.setGravity(Gravity.RIGHT);if(secret)e.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_PASSWORD);return e;}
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
            if(daily>0&&daily<Long.MAX_VALUE&&d.today>daily*.75)usage+=" / יומית "+bytes(daily);
            if(monthly>0&&monthly<Long.MAX_VALUE&&d.month>monthly*.75)usage+=" / חודשית "+bytes(monthly);
            homeUsage.setText(bytes(d.today));usageDetail.setText(usage);
            homeLibrary.setText(String.valueOf(d.library));libraryDetail.setText(d.monthCount+" נוספו החודש");
            summary.setText(d.sync.optString("message","מוכן")+(d.schedulerError.isEmpty()?"":"\n"+d.schedulerError));
            folderLabel.setText(settings.treeName.isEmpty()?"טרם נבחרה תיקייה":settings.treeName);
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
                section(detailsPanel,"מצב המקורות");for(int i=0;i<d.sources.length();i++){JSONObject source=d.sources.optJSONObject(i);if(source!=null)hint(detailsPanel,source.optString("label",sourceLabel(source.optString("id")))+" • "+source.optString("message")+" • "+source.optInt("eligibleCount")+" זמינים");}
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
        reviewDialog=new AlertDialog.Builder(host).setTitle("נמצא קובץ תואם").setMessage(message).setCancelable(false)
                .setPositiveButton("הורד בכל זאת",(d,w)->host.nativeCommand("resolveDuplicate",obj("token",token,"decision","download")))
                .setNegativeButton("דלג",(d,w)->host.nativeCommand("resolveDuplicate",obj("token",token,"decision","skip")))
                .setNeutralButton("עצור", (d,w)->command("stop")).create();reviewDialog.show();
    }
}
