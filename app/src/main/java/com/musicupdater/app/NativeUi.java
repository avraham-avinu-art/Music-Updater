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
    static final int SEARCH_PAGE = 20;
    private int searchOffset,searchOuterY,searchResultsY,searchControlsY;
    private boolean restoreSearchPosition,canStopSearch;
    static final int LIBRARY_PAGE = 24;
    static final int COMPACT_LIBRARY_PAGE = 24;
    static int libraryPageForViewport(int width,int height){
        // A nested ListView measures all rows of its current page. Limit
        // retained phone views without reducing the desktop page capacity.
        return width<=420&&height<900?COMPACT_LIBRARY_PAGE:LIBRARY_PAGE;
    }
    private int effectiveViewportHeight(){
        int height=host.getResources().getConfiguration().screenHeightDp;
        try{height=Math.round(height/Math.max(.9f,Float.parseFloat(settings.displayScale)/100f));}catch(Exception ignored){}
        return height;
    }
    int searchPageSize(){
        return Integer.parseInt(settings.searchPageSize);
    }
    private int resultPageSize(){return ("home".equals(screen)||"search".equals(screen))?searchPageSize():"library".equals(screen)?libraryPageForViewport(layoutWidth(),effectiveViewportHeight()):PAGE;}
    private static final String[] TABS={"home","search","library","sources","journal","settings"};
    private static final String[] TAB_LABELS={AppText.main_home,AppText.search_title,AppText.main_library,AppText.main_sources_2,AppText.journal_title,AppText.settings_title};
    private static final String[] SORTS={"relevance","newest","oldest","title","artist","source","longest","shortest","largest","smallest"};
    private static final String[] SORT_LABELS={AppText.search_sort_received,AppText.search_sort_newest,AppText.search_sort_oldest,AppText.search_sort_title,AppText.search_sort_artist,AppText.search_sort_source,AppText.search_sort_longest,AppText.search_sort_shortest,AppText.search_sort_largest,AppText.search_sort_smallest};
    static {for(int i=0;i<SORT_LABELS.length;i++)SORT_LABELS[i]=SORT_LABELS[i].replace('—','-').replace('–','-');}
    private static final String[] SOURCES={"nigun","news","shmil","bot","drive"};
    private static final String[] SOURCE_LABELS={AppText.source_nigun,AppText.source_news,AppText.source_shmil,AppText.source_bot,AppText.source_drive};
    private final MainActivity host;
    private final ExecutorService reader=MainActivity.shortExecutor("music-ui-read");
    private final LinearLayout root, header, body, nav, repairPanel;
    private final FrameLayout frame;
    private final TextView repairText;
    private final LinearLayout notice;
    private final TextView noticeText;
    private final ImageView noticeIcon;
    private final Button noticeClose;
    private final ScrollView noticeScroll;
    private final Runnable hideNotice=()->{if(noticeView()!=null)noticeView().setVisibility(View.GONE);};
    private final TextView title, subtitle;
    private final ImageView screenIcon;
    private final Button settingsBack;
    private int accentSoft, primaryInk, control, raised, navy, controlLine, mint, mintSoft;
    private LinearLayout searchSelection,searchResultActions,searchDownloadArea;
    private TextView catalogSize,catalogRange,searchResultSummary,searchCatalogSize,searchTransferStatus;
    private LinearLayout searchTransferPanel;
    private ProgressBar searchTransferProgress;
    private Button searchTransferStop;
    private boolean searchDownloading,scanCounting,awaitingPage=true;
    // Retain bounded idle snapshots only, not view trees. A Store revision
    // change invalidates them before navigation can redisplay old records.
    private final Map<String,Data> idlePages=new LinkedHashMap<>();
    private LinearLayout searchSourcePanel;
    private boolean searchSourcesExpanded;
    private String shownSearchSources="";
    private Button clearSelection,selectVisible,clearResults,sourceDetailsButton,searchSortButton;
    private ScrollView searchScroll, screenScroll, resultsPaneScroll, controlsPaneScroll;
    private final DesktopScrollView.ScrollMotion touchpadMotion=new DesktopScrollView.ScrollMotion();
    private int gesherScrollDiagnostics;
    private boolean loadingReplacementPage;
    private int screenViewportHeight, renderedWindowWidth;
    private int lastPointerX=Integer.MIN_VALUE,lastPointerY=Integer.MIN_VALUE;
    private java.lang.ref.WeakReference<ScrollView> lastWheelTarget=new java.lang.ref.WeakReference<>(null);
    private final Runnable reflowWindow=this::reflowWindowIfNeeded;
    private View pageAnchor;
    private boolean scrollPageAfterLoad;
    private int screenGutter;
    private LinearLayout searchResultsPanel,searchFormFields,searchFormMode;
    private Button homePickDestination;
    private boolean clearingSearch;
    private static final int[] NAV_ICONS = {R.drawable.nav_home, R.drawable.nav_search,
            R.drawable.nav_library, R.drawable.nav_sources, R.drawable.nav_journal, R.drawable.nav_settings};
    private final android.os.Handler handler=new android.os.Handler(android.os.Looper.getMainLooper());
    private AppSettings settings;
    private String screen="home", journal="duplicates", sort="relevance", filter="", requestKey="", settingsPage="";
    private String searchText="", dateFrom, dateTo, reviewToken="";
    private boolean resultHebrew=true;
    private boolean dateMode, hebrew=true, active, destroyed, reading, pending, busy, connected, restoredSearch, pageLoading;
    private volatile int epoch;
    private int offset, total;
    // Reader-thread only: do not trim on every UI revision.
    private String lastReadScreen="";
    private int background, surface, foreground, muted, accent, border;
    // Tiny density-correct copies of repeated static vector glyphs.
    // Each button owns its drawable wrapper, not a native vector tree.
    private final LinkedHashMap<String,android.graphics.Bitmap> rowIcons=new LinkedHashMap<String,android.graphics.Bitmap>(12,0.75f,true){
        @Override protected boolean removeEldestEntry(Map.Entry<String,android.graphics.Bitmap> entry){return size()>12;}
    };
    private JSONArray rows=new JSONArray();
    private final LinkedHashMap<String,Long> selected=new LinkedHashMap<>();
    // Keep one physical download choice per displayed result group.
    private final LinkedHashMap<String,String> alternateChoices=new LinkedHashMap<>();
    private final LinkedHashMap<String,String> alternateLabels=new LinkedHashMap<>();
    private final LinkedHashMap<String,Long> alternateSequences=new LinkedHashMap<>();
    private Button downloadAllResults,driveFallback;
    private String fallbackViewer="",fallbackBotId="";
    private void addDriveFallback(LinearLayout parent){
        driveFallback=button(AppText.open_browser,()->InlinePlayer.openSource(host,fallbackViewer,fallbackBotId));
        driveFallback.setVisibility(View.GONE);
        LinearLayout.LayoutParams slot=new LinearLayout.LayoutParams(-2,-2);slot.gravity=Gravity.CENTER_HORIZONTAL;slot.bottomMargin=dp(8);parent.addView(driveFallback,slot);
    }
    private void bindDriveFallback(JSONObject state){
        String viewer=SourceRepository.driveViewer(state.optString("driveViewer"));
        fallbackViewer=viewer;
        fallbackBotId=state.optString("botId");
        textIfChanged(driveFallback,AppText.open_browser);
        driveFallback.setVisibility(!viewer.isEmpty()&&!state.optBoolean("running")&&"partial".equals(state.optString("phase"))?View.VISIBLE:View.GONE);
    }
    private boolean referenceScanning,libraryScanning,homeRunning,wordFiltersExpanded;
    private TextView libraryScanStatus;
    private boolean libraryScanSeenOnScreen;
    private Button libraryScanButton,libraryResetButton;
    private JSONArray sourceDetails=new JSONArray();
    private ListView list;
    private RowAdapter adapter;
    private TextView homeUsage, homeLibrary, usageDetail, libraryDetail, dailyLimitNote, monthlyLimitNote;
    private EmptyState homeEmpty;
    private TextView heroTitle;
    private ProgressBar usageComparison, libraryComparison, monthUsageBar, allSongsBar, updateProgress;
    private long librarySummaryRevision=-1,librarySummaryCount;
    private TextView libraryCount, libraryMonth, libraryMonthValue, screenCount, homeMode, lastSync;
    private Button homeAutomatic;
    private boolean sourceOrderOpen;
    private String trafficPeriod="cycle";
    private TextView summary, pageLabel, searchStatus, selectedLabel;
    private Button previous, next, searchStart, searchDownload, updateStart, updateStop, refreshHome;
    private EditText queryField;
    private AlertDialog alternativesDialog;
    private TimePickerDialog schedulePicker;
    private ListPopupWindow referenceChoice;
    private JSONObject traffic=new JSONObject(),catalogState=new JSONObject(),reference=new JSONObject();
    private LinearLayout detailsPanel,datePolicyControls;
    private AlertDialog reviewDialog;
    private ConnectivityManager cm;
    private ConnectivityManager.NetworkCallback networkCallback;
    private BroadcastReceiver dayReceiver;
    private String renderedSettings="";
    private Runnable filterDebounce;
    private int displayedResultCount;
    private final Runnable countTick=this::advanceResultCount;
    private final Runnable refreshLater=this::refresh;
    // One deferred reconciliation after an actual connectivity event. No idle polling.
    private final Runnable networkSettled=this::networkChanged;

    NativeUi(MainActivity host,AppSettings settings,Bundle saved){
        this.host=host; this.settings=settings;
        hebrew=host.getSharedPreferences("native_search",0).getBoolean("useHebrewDates",true);
        sort=host.getSharedPreferences("native_search",0).getString("sort","relevance");
        if(!Arrays.asList(SORTS).contains(sort))sort="relevance";
        LocalDate now=LocalDate.now();
        dateFrom=NativeCalendar.monthStart(now,ZoneId.systemDefault()).toString();dateTo=now.toString();
        if(saved!=null){
            screen=saved.getString("nativeScreen","home"); if(!Arrays.asList(TABS).contains(screen))screen="home";
            journal=saved.getString("nativeJournal","duplicates"); settingsPage=saved.getString("nativeSettingsPage","");
            filter=saved.getString("nativeFilter","");searchText=saved.getString("nativeSearchText","");
            dateFrom=saved.getString("nativeFrom",dateFrom);dateTo=saved.getString("nativeTo",dateTo);
            dateMode=saved.getBoolean("nativeDateMode");hebrew=saved.getBoolean("nativeHebrew",true);resultHebrew=saved.getBoolean("nativeResultHebrew",hebrew);
            searchOffset=saved.getInt("returnOffset");
            searchOuterY=saved.getInt("returnY");
            searchResultsY=saved.getInt("resultsY");
            searchControlsY=saved.getInt("controlsY");
            restoreSearchPosition="search".equals(screen);
            offset=Math.max(0,saved.getInt("nativeOffset",0));requestKey=saved.getString("nativeRequestKey","");
        }
        colors();
        root=column();root.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        frame=new FrameLayout(host);frame.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);frame.addView(root,new FrameLayout.LayoutParams(-1,-1));
        repairPanel=column();repairText=caption("");repairPanel.addView(repairText);Button repair=button(AppText.main_sources,()->navigate("sources"));repairPanel.addView(repair);repairPanel.setVisibility(View.GONE);root.addView(repairPanel,new LinearLayout.LayoutParams(-1,-2));
        header=column();header.setTag("screen-heading");
        LinearLayout heading=row();
        heading.setPadding(0,dp(16),0,dp(12));
        heading.setGravity(Gravity.TOP);
        settingsBack=iconButton(R.drawable.settings_back_right,AppText.settings_back_aria_label,()->openSettingsPage(""));
        settingsBack.setTag("reference-settings-back");settingsBack.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams backLayout=new LinearLayout.LayoutParams(dp(44),dp(44));
        backLayout.setMarginEnd(dp(14));backLayout.gravity=Gravity.CENTER_VERTICAL;
        heading.addView(settingsBack,backLayout);
        LinearLayout labels=column();
        title=text("",26,true);
        title.setMinimumHeight(dp(35));
        subtitle=caption("");
        labels.addView(title);
        LinearLayout.LayoutParams subLayout=new LinearLayout.LayoutParams(-1,-2);
        subLayout.topMargin=dp(4);
        subtitle.setTag("full-width-screen-subtitle");
        heading.addView(labels,new LinearLayout.LayoutParams(0,-2,1));
        screenIcon=new ImageView(host);
        screenIcon.setScaleType(ImageView.ScaleType.CENTER);
        LinearLayout.LayoutParams symbol=new LinearLayout.LayoutParams(dp(44),dp(44));
        symbol.setMarginStart(dp(12));
        heading.addView(screenIcon,symbol);
        header.addView(heading);
        header.addView(subtitle,subLayout);
        body=column();body.setTag("screen-body");root.addView(body,new LinearLayout.LayoutParams(-1,0,1));
        nav=new LinearLayout(host);nav.setTag("bottom-navigation");nav.setOrientation(LinearLayout.HORIZONTAL);nav.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        root.addView(nav,new LinearLayout.LayoutParams(-1,-2));
        notice=row();notice.setTag("reference-notice");notice.setGravity(Gravity.CENTER_VERTICAL);
        noticeIcon=new ImageView(host);noticeIcon.setTag("reference-notice-icon");
        noticeIcon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        noticeIcon.setScaleType(ImageView.ScaleType.CENTER);
        LinearLayout.LayoutParams iconSlot=new LinearLayout.LayoutParams(dp(24),dp(24));
        iconSlot.setMarginEnd(dp(9));notice.addView(noticeIcon,iconSlot);
        noticeText=text("",15,false);noticeText.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        noticeText.setTag("reference-notice-text");noticeText.setLineSpacing(dp(3),1.28f);
        // Long notices remain readable on short or landscape windows.
        noticeScroll=new DesktopScrollView(host){
            @Override protected void onMeasure(int w,int h){
                int available=frame.getHeight()-nav.getHeight()-dp(75);
                int cap=Math.max(dp(40),Math.min(dp(220),available>0?available:dp(220)));
                int limit=MeasureSpec.getMode(h)==MeasureSpec.UNSPECIFIED?cap:Math.min(cap,MeasureSpec.getSize(h));
                super.onMeasure(w,MeasureSpec.makeMeasureSpec(limit,MeasureSpec.AT_MOST));
            }
        };
        noticeScroll.setFillViewport(false);noticeScroll.addView(noticeText,new ScrollView.LayoutParams(-1,-2));
        notice.addView(noticeScroll,new LinearLayout.LayoutParams(0,-2,1));
        noticeClose=iconButton(R.drawable.action_clear,AppText.main_toast_aria_label,()->{handler.removeCallbacks(hideNotice);notice.setVisibility(View.GONE);});
        noticeClose.setTag("reference-notice-close");
        LinearLayout.LayoutParams closeSlot=new LinearLayout.LayoutParams(dp(44),dp(44));closeSlot.setMarginStart(dp(4));notice.addView(noticeClose,closeSlot);
        notice.setVisibility(View.GONE);
        FrameLayout.LayoutParams noticeLayout=new FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM|Gravity.CENTER_HORIZONTAL);
        frame.addView(notice,noticeLayout);
        frame.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->{
            positionNotice();
            if(r-l>0&&r-l!=renderedWindowWidth){
                handler.removeCallbacks(reflowWindow);
                handler.postDelayed(reflowWindow,100);
            }
        });
        nav.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->positionNotice());
        rebuildNav();buildScreen();updateRepairNotice();
    }
    private LinearLayout noticeView(){return notice;}
    View root(){return frame;}
    private void updateRepairNotice(){
        String warning=settings.repairWarning;repairPanel.setVisibility(warning.isEmpty()?View.GONE:View.VISIBLE);repairText.setText(warning);repairText.setTextColor(foreground);
        repairPanel.setPadding(dp(14),dp(10),dp(14),dp(8));repairPanel.setBackground(gradient(raised,surface,border,14));
        Button action=(Button)repairPanel.getChildAt(1);styleButton(action,Color.TRANSPARENT,accent,false);action.setGravity(Gravity.CENTER);
    }
    private void addBrand(LinearLayout parent){
        ImageView banner=brandBanner();
        boolean narrow=layoutWidth()<=540;
        LinearLayout.LayoutParams layout=new LinearLayout.LayoutParams(narrow?-1:dp(280),-2);
        layout.gravity=Gravity.CENTER_HORIZONTAL;
        layout.bottomMargin=dp("home".equals(screen)?0:14);
        parent.addView(banner,layout);
    }
    private ImageView brandBanner(){
        ImageView image=new ImageView(host){
            @Override protected void onMeasure(int width,int height){
                int w=MeasureSpec.getSize(width);
                setMeasuredDimension(w,Math.round(w*141f/420f));
            }
        };
        image.setImageDrawable(host.nativeBrand());
        image.setScaleType(ImageView.ScaleType.FIT_XY);
        image.setPadding(0,0,0,0);
        image.setContentDescription("home".equals(screen)?AppText.brand_home_accessibility:AppText.app_name);
        image.setBackground(gradient(0xff08042e,0xff08042e,0,16));
        image.setClipToOutline(true);
        return image;
    }
    // Breakpoints use the current window, not physical device size. Large user text/display scales need more room.
    private int layoutWidth(){
        android.content.res.Configuration c=host.getResources().getConfiguration();
        float display=1f,text=1f;
        try{display=Math.max(.9f,Float.parseFloat(settings.displayScale)/100f);text=Math.max(1f,Float.parseFloat(settings.textScale)/100f*c.fontScale);}catch(Exception ignored){}
        float density=host.getResources().getDisplayMetrics().density;
        return Math.max(1,(int)(windowPixels()/Math.max(.01f,density)/(display*text)));
    }
    private int wideGap(){return dp(layoutWidth()>=1100?28:24);}
    private boolean compactPhone(){return layoutWidth()<=420;}
    private boolean shortPhone(){
        int height=frame!=null&&frame.getHeight()>0?frame.getHeight():Math.round(host.getResources().getConfiguration().screenHeightDp*host.getResources().getDisplayMetrics().density);
        return compactPhone()&&height<=dp(540);
    }
    private boolean compactDesktopHome(){
        int height=frame!=null&&frame.getHeight()>0?frame.getHeight():Math.round(host.getResources().getConfiguration().screenHeightDp*host.getResources().getDisplayMetrics().density);
        return "home".equals(screen)&&layoutWidth()>=1100&&height<=dp(700);
    }
    private boolean desktopSourceGrid(){return layoutWidth()>=1200;}
    private boolean compactDesktopSearch(){return "search".equals(screen)&&layoutWidth()>=1100;}
    private int windowPixels(){
        android.util.DisplayMetrics m=host.getResources().getDisplayMetrics();
        // Configuration.screenWidthDp and display metrics can describe the
        // virtual display instead of the resized desktop window. The inset
        // content frame is the authoritative width after layout.
        if(frame!=null&&frame.getWidth()>0)return frame.getWidth();
        if(frame!=null&&frame.getMeasuredWidth()>0)return frame.getMeasuredWidth();
        int configured=Math.round(host.getResources().getConfiguration().screenWidthDp*m.density);
        return Math.max(1,configured>0?Math.min(m.widthPixels,configured):m.widthPixels);
    }
    private int dp(float n){float scale=100;try{scale=Float.parseFloat(settings.displayScale);}catch(Exception ignored){}return Math.round(n*host.getResources().getDisplayMetrics().density*scale/100);}
    private float sp(float n){try{return n*Float.parseFloat(settings.textScale)*Float.parseFloat(settings.displayScale)/10000;}catch(Exception e){return n;}}
    private void colors(){
        rowIcons.clear();
        boolean light="light".equals(settings.theme),dim="dim".equals(settings.theme);
        background=light?0xfff5f6fa:dim?0xff242d3d:0xff0b1017;
        surface=light?0xffffffff:dim?0xff354155:0xff202a39;
        raised=light?0xffedf0f6:dim?0xff414e64:0xff2a3546;
        control=light?Color.WHITE:dim?0xff202938:0xff101722;
        navy=light?Color.WHITE:dim?0xff273142:0xff111a25;
        foreground=light?0xff1b2434:dim?0xfff4f7fc:0xfff4f5fa;
        muted=light?0xff46546a:dim?0xffc2cddd:0xffb3bdcc;
        border=light?0xffa9b8ce:dim?0xff718198:0xff46566b;
        controlLine=light?0xff7385a0:dim?0xff98a8bf:0xff667b96;
        accent=light?0xff6844b3:dim?0xffc4b2ff:0xffb6a1ff;
        accentSoft=light?0xffeee8fa:dim?0xff423d5f:0xff2a2740;
        primaryInk=light?Color.WHITE:0xff201534;
        mint=light?0xff177761:dim?0xff8bdac3:0xff79d8bd;
        mintSoft=light?0xffe3f2ec:dim?0xff294b46:0xff19332f;
    }
    private GradientDrawable bg(int color,boolean outline){
        return gradient(color,color,outline?controlLine:0,12);
    }
    private GradientDrawable gradient(int start,int finish,int stroke,int radius){
        GradientDrawable shape=new GradientDrawable(GradientDrawable.Orientation.TL_BR,new int[]{start,finish});
        shape.setCornerRadius(dp(radius));
        if(stroke!=0)shape.setStroke(dp(1),stroke);
        return shape;
    }
    private GradientDrawable cardSurface(int start,int finish,int radius){
        // Very restrained color transitions in the card fill itself, as
        // requested. Keep the neutral outline and the semantic colors intact.
        float intensity="light".equals(settings.theme)?0.020f:"dim".equals(settings.theme)?0.030f:0.040f;
        return new CardSurfaceDrawable(start,finish,border,dp(radius),Math.max(1,dp(1)),intensity);
    }
    private LinearLayout column(){LinearLayout v=new LinearLayout(host);v.setOrientation(LinearLayout.VERTICAL);v.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);return v;}
    private LinearLayout row(){LinearLayout v=new LinearLayout(host);v.setOrientation(LinearLayout.HORIZONTAL);v.setGravity(Gravity.CENTER_VERTICAL);return v;}
    private TextView text(String label,int size,boolean bold){
        TextView t=new TextView(host);t.setText(label);t.setTextColor(foreground);t.setTextSize(sp(size));
        t.setGravity(Gravity.RIGHT|Gravity.CENTER_VERTICAL);t.setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG_RTL);
        t.setTypeface(bold?Typeface.create("sans-serif",Typeface.BOLD):Typeface.DEFAULT);
        t.setIncludeFontPadding(false);
        t.setLineSpacing(dp(2),1.10f);
        return t;
    }
    private TextView caption(String label){TextView t=text(label,14,false);t.setTextColor(muted);t.setLineSpacing(dp(3),1.13f);return t;}
    private void destinationNote(LinearLayout panel,String note){
        TextView label=caption(note);
        if(shortPhone())label.setLineSpacing(0,1.04f);
        lineGap(panel,label,shortPhone()?5:10);
    }
    AlertDialog destinationDialog(boolean automatic,Runnable browse,Runnable system,Runnable shared,Runnable cancel){
        LinearLayout panel=column();
        panel.setPadding(dp(18),dp(6),dp(18),dp(4));
        if(automatic){
            TextView why=text(AppText.automatic_destination_required,15,false);
            lineGap(panel,why,14);
        }
        ScrollView scroll=new DesktopScrollView(host);
        scroll.addView(panel,new ScrollView.LayoutParams(-1,-2));
        AlertDialog dialog=NativeDialogs.builder(host).setTitle(AppText.storage_choose_destination)
                .setView(scroll).setNegativeButton(AppText.cancel,(d,w)->cancel.run())
                .setOnCancelListener(d->cancel.run()).create();
        Button local=button(AppText.storage_span,()->{dialog.dismiss();browse.run();});
        local.setTag("storage-local");lineGap(panel,local,5);
        String permission=android.os.Build.VERSION.SDK_INT>=30?AppText.storage_access:AppText.main_activity_browse_folders;
        destinationNote(panel,AppText.format(AppText.storage_permission_summary,permission));
        divider(panel,0,shortPhone()?5:12);
        Button external=button(AppText.storage_system_picker,()->{dialog.dismiss();system.run();});
        destinationNote(panel,AppText.storage_system_access);
        external.setTag("storage-system");lineGap(panel,external,5);
        if(RuntimePlatform.isDesktopRuntime()){
            divider(panel,0,12);
            Button computer=button(AppText.settings_storage_shared,()->{dialog.dismiss();shared.run();});
            computer.setTag("storage-desktop");lineGap(panel,computer,5);
        }
        return dialog;
    }
    android.graphics.drawable.Drawable folderGlyph(){return tintedIcon(R.drawable.entry_folder,accent,18);}
    private Button button(String label,Runnable action){
        Button b=new Button(host);b.setText(label);b.setTextSize(sp(15));b.setLetterSpacing(0);b.setAllCaps(false);b.setTextColor(foreground);
        b.setMinHeight(dp(44));b.setMinimumHeight(dp(44));
        b.setIncludeFontPadding(false);b.setTypeface(Typeface.DEFAULT_BOLD);b.setMinWidth(0);b.setMinimumWidth(0);b.setSingleLine(false);b.setHorizontallyScrolling(false);
        styleButton(b,control,foreground,true);
        b.setPadding(dp(10),dp(5),dp(10),dp(5));
        b.setOnClickListener(v->action.run());return b;
    }
    private void centerCompoundButton(Button b,int iconWidth,int gap){
        b.setGravity(Gravity.CENTER);b.setPadding(dp(8),dp(5),dp(8),dp(5));
        android.graphics.drawable.Drawable[] icons=b.getCompoundDrawablesRelative();
        if(icons[0]!=null&&icons[2]==null){
            android.graphics.drawable.ColorDrawable spacer=new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT);
            spacer.setBounds(0,0,dp(iconWidth),dp(iconWidth));b.setCompoundDrawablesRelative(icons[0],icons[1],spacer,icons[3]);
        }
        b.setCompoundDrawablePadding(dp(gap));
        // Keep the text centered and bring the visible icon next to it.
        // Reserve sufficient space for the longest line and both drawables;
        // on narrow screens use only the original padding, allowing wrapping.
        Runnable align=()->{
            if(b.getWidth()<=0||b.getAutoSizeTextType()!=TextView.AUTO_SIZE_TEXT_TYPE_NONE)return;
            float width=android.text.Layout.getDesiredWidth(b.getText(),b.getPaint());
            int reserved=2*(dp(iconWidth)+b.getCompoundDrawablePadding())+dp(4);
            int inset=Math.max(dp(8),(b.getWidth()-(int)Math.ceil(width)-reserved)/2);
            if(b.getPaddingLeft()!=inset||b.getPaddingRight()!=inset)
                b.setPadding(inset,b.getPaddingTop(),inset,b.getPaddingBottom());
        };
        b.addOnLayoutChangeListener((v,left,top,right,bottom,oldLeft,oldTop,oldRight,oldBottom)->align.run());
        b.addTextChangedListener(new android.text.TextWatcher(){
            public void beforeTextChanged(CharSequence s,int start,int count,int after){}
            public void onTextChanged(CharSequence s,int start,int before,int count){}
            public void afterTextChanged(android.text.Editable e){align.run();}
        });
    }
    private void heroAction(Button b,int icon,int ink){
        b.setTextSize(sp(15));b.setTypeface(Typeface.DEFAULT,Typeface.BOLD);
        int actionHeight=compactDesktopHome()?44:48;
        b.setMinHeight(dp(actionHeight));b.setMinimumHeight(dp(actionHeight));
        b.setCompoundDrawablesRelative(tintedIcon(icon,ink,20),null,null,null);
        b.setCompoundDrawablePadding(dp(7));centerCompoundButton(b,20,7);
    }
    private void segment(Button b,boolean selected){
        styleButton(b,selected?accentSoft:Color.TRANSPARENT,selected?accent:muted,false);
        android.graphics.drawable.StateListDrawable choices=new android.graphics.drawable.StateListDrawable();
        choices.addState(new int[]{-android.R.attr.state_enabled},gradient(surface,surface,selected?border:0,7));
        choices.addState(new int[]{},gradient(selected?accentSoft:Color.TRANSPARENT,selected?accentSoft:Color.TRANSPARENT,selected?accent:0,7));
        b.setBackground(new android.graphics.drawable.RippleDrawable(ColorStateList.valueOf((accent&0xffffff)|0x22000000),choices,null));
        b.setMinHeight(dp(44));b.setMinimumHeight(dp(44));b.setSelected(selected);
        b.setPadding(dp(6),dp(5),dp(6),dp(5));
    }
    private void segmentItem(LinearLayout parent,Button b){
        parent.addView(b,new LinearLayout.LayoutParams(0,-2,1));
    }
    private void styleButton(Button button,int fill,int ink,boolean outline){
        button.setBackgroundTintList(null);
        if(fill==accent&&ink==primaryInk){button.setMinHeight(dp(50));button.setMinimumHeight(dp(50));button.setTypeface(Typeface.DEFAULT,Typeface.BOLD);}
        button.setStateListAnimator(null);
        button.setElevation(0);
        android.graphics.drawable.StateListDrawable states=new android.graphics.drawable.StateListDrawable();
        int[][] enabledStates={{-android.R.attr.state_enabled},{}};
        states.addState(enabledStates[0],bg(fill==Color.TRANSPARENT?Color.TRANSPARENT:outline?surface:background,outline));
        states.addState(enabledStates[1],gradient(fill,fill,outline?(fill==accentSoft&&ink==accent?accent:controlLine):0,12));
        button.setTextColor(new ColorStateList(enabledStates,new int[]{muted,ink}));
        button.setBackground(new android.graphics.drawable.RippleDrawable(
                ColorStateList.valueOf((accent & 0x00ffffff) | 0x33000000),states,null));
    }
    android.graphics.drawable.Drawable tintedIcon(int resource,int color,int size){
        android.graphics.drawable.Drawable icon=host.getDrawable(resource).mutate();
        icon.setTint(color);icon.setBounds(0,0,dp(size),dp(size));return icon;
    }
    private android.graphics.drawable.Drawable repeatedRowIcon(int resource,int color,int size){
        int pixels=Math.max(1,dp(size));
        int density=host.getResources().getDisplayMetrics().densityDpi;
        String key=resource+":"+color+":"+pixels+":"+density;
        android.graphics.Bitmap bitmap=rowIcons.get(key);
        if(bitmap==null){
            android.graphics.drawable.Drawable source=tintedIcon(resource,color,size);
            bitmap=android.graphics.Bitmap.createBitmap(pixels,pixels,android.graphics.Bitmap.Config.ARGB_8888);
            bitmap.setDensity(density);
            source.setBounds(0,0,pixels,pixels);
            source.draw(new android.graphics.Canvas(bitmap));
            rowIcons.put(key,bitmap);
        }
        android.graphics.drawable.BitmapDrawable copy=new android.graphics.drawable.BitmapDrawable(host.getResources(),bitmap);
        copy.setFilterBitmap(true);copy.setBounds(0,0,pixels,pixels);return copy;
    }
    private static void textIfChanged(TextView view,CharSequence next){
        if(!TextUtils.equals(view.getText(),next))view.setText(next);
    }
    private void card(View view){
        view.setBackground(cardSurface(raised,surface,20));
        int padding=layoutWidth()>=760?22:layoutWidth()<=330?12:layoutWidth()<=420?16:18;
        view.setPadding(dp(padding),dp(padding),dp(padding),dp(padding));
    }
    Button iconButton(int icon,String label,Runnable action){
        Button button=button("",action);
        button.setContentDescription(label);
        button.setCompoundDrawables(null,tintedIcon(icon,accent,18),null,null);
        button.setMinWidth(0);button.setMinimumWidth(0);
        button.setPadding(0,dp(10),0,dp(6));
        return button;
    }
    private void panelTitle(LinearLayout parent,String label,int icon){
        panelTitle(parent,label,icon,compactPhone()?36:40,compactPhone()?18:20,compactPhone()?18:19,compactPhone()?9:12);
    }
    private void panelTitle(LinearLayout parent,String label,int icon,int boxSize,int glyphSize,int textSize,int gap){
        LinearLayout heading=row();
        heading.setTag("panel-title-row");
        heading.setMinimumHeight(dp(boxSize));
        ImageView symbol=new ImageView(host);
        symbol.setScaleType(ImageView.ScaleType.CENTER);
        symbol.setImageDrawable(tintedIcon(icon,accent,glyphSize));
        symbol.setTag(icon);
        symbol.setBackground(bg(control,true));
        symbol.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams iconSize=new LinearLayout.LayoutParams(dp(boxSize),dp(boxSize));
        iconSize.setMarginEnd(dp(boxSize>=40?12:8));
        heading.addView(symbol,iconSize);
        heading.addView(text(label,textSize,true),new LinearLayout.LayoutParams(0,-2,1));
        LinearLayout.LayoutParams headingSize=new LinearLayout.LayoutParams(-1,-2);
        headingSize.bottomMargin=dp(gap);
        parent.addView(heading,headingSize);
    }
    private ProgressBar rail(LinearLayout parent,int ink,String description){
        ProgressBar progress=new ProgressBar(host,null,android.R.attr.progressBarStyleHorizontal);
        progress.setMax(1000);
        progress.setProgressTintList(ColorStateList.valueOf(ink));
        progress.setProgressBackgroundTintList(ColorStateList.valueOf("light".equals(settings.theme)?0xffdbe2ee:"dim".equals(settings.theme)?0xff475369:0xff293343));
        progress.setContentDescription(description);
        progress.setTooltipText(description);
        LinearLayout.LayoutParams size=new LinearLayout.LayoutParams(-1,dp(6));
        size.topMargin=dp(5);
        size.bottomMargin=dp(6);
        parent.addView(progress,size);
        return progress;
    }
    private void weighted(LinearLayout row,View v){LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(0,-2,1);p.setMargins(dp(3),0,dp(3),0);row.addView(v,p);}
    private void line(LinearLayout parent,View v){lineGap(parent,v,8);}
    private void lineGap(LinearLayout parent,View v,int gap){LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(-1,-2);p.bottomMargin=dp(gap);parent.addView(v,p);}
    /** Measure against the actual containing card, not the display's width.
     * Keep short setting labels and their fields together in RTL. */
    private LinearLayout boundedRow(int maxDp,String tag){
        LinearLayout group=new LinearLayout(host){
            @Override protected void onMeasure(int width,int height){
                int cap=dp(maxDp);
                int target=MeasureSpec.getMode(width)==MeasureSpec.UNSPECIFIED?cap:Math.min(cap,MeasureSpec.getSize(width));
                // All callers use WRAP_CONTENT, so an AT_MOST constraint can
                // legitimately be reduced to the content's practical width.
                if("compact-numeric-row".equals(tag)&&getChildCount()==2){
                    LinearLayout.LayoutParams slot=(LinearLayout.LayoutParams)getChildAt(1).getLayoutParams();
                    TextView label=(TextView)getChildAt(0);
                    int limit=Math.max(1,target-slot.width-slot.getMarginStart());
                    if(label.getMaxWidth()!=limit)label.setMaxWidth(limit);
                }
                super.onMeasure(MeasureSpec.makeMeasureSpec(Math.max(1,target),MeasureSpec.EXACTLY),height);
            }
        };
        group.setOrientation(LinearLayout.HORIZONTAL);group.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        group.setGravity(Gravity.RIGHT|Gravity.CENTER_VERTICAL);group.setTag(tag);
        return group;
    }
    private void lineAtStart(LinearLayout parent,View child,int gap){
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-2,-2);
        lp.gravity=Gravity.RIGHT;lp.bottomMargin=dp(gap);parent.addView(child,lp);
    }
    private int desiredTextWidth(View view){
        if(!(view instanceof TextView))return view.getMinimumWidth();
        TextView text=(TextView)view;
        return Math.max(text.getMinimumWidth(),(int)Math.ceil(android.text.Layout.getDesiredWidth(text.getText(),text.getPaint()))+
                text.getCompoundPaddingLeft()+text.getCompoundPaddingRight());
    }
    /** A label/action pair is compact on desktop and wraps as a unit on a
     * narrow card (including narrow panes on a large physical display). */
    private LinearLayout adaptivePair(View first,View second,boolean stretchFirst,int minimumFirst,int maxDp,String tag){
        LinearLayout pair=new LinearLayout(host){
            @Override protected void onMeasure(int width,int height){
                int mode=MeasureSpec.getMode(width),available=mode==MeasureSpec.UNSPECIFIED?Integer.MAX_VALUE:MeasureSpec.getSize(width);
                int firstWidth=Math.max(dp(minimumFirst),desiredTextWidth(first));
                int secondWidth=second.getVisibility()==View.GONE?0:desiredTextWidth(second)+dp(8);
                int desired=firstWidth+secondWidth;
                int target=Math.max(1,Math.min(available,maxDp>0?Math.min(dp(maxDp),Math.max(desired,stretchFirst?dp(200):0)):available==Integer.MAX_VALUE?desired:available));
                if(mode==MeasureSpec.EXACTLY)target=available;
                boolean horizontal=second.getVisibility()==View.GONE||desired<=target;
                setOrientation(horizontal?HORIZONTAL:VERTICAL);
                setGravity(Gravity.RIGHT|(horizontal?Gravity.CENTER_VERTICAL:Gravity.TOP));
                LinearLayout.LayoutParams a=(LinearLayout.LayoutParams)first.getLayoutParams(),b=(LinearLayout.LayoutParams)second.getLayoutParams();
                a.width=stretchFirst?(horizontal?0:-1):-2;a.weight=stretchFirst&&horizontal?1:0;
                // This pair is explicitly RTL. Use physical margins here
                // instead of mutable relative margins: Android can retain a
                // resolved rightMargin when switching to vertical mid-measure.
                a.gravity=horizontal?Gravity.CENTER_VERTICAL:Gravity.RIGHT;
                b.width=-2;b.weight=0;b.gravity=horizontal?Gravity.CENTER_VERTICAL:Gravity.RIGHT;
                b.setMargins(0,horizontal?0:dp(4),horizontal&&secondWidth>0?dp(8):0,0);
                super.onMeasure(MeasureSpec.makeMeasureSpec(target,MeasureSpec.EXACTLY),height);
            }
        };
        pair.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);pair.setTag(tag);
        pair.addView(first,new LinearLayout.LayoutParams(-2,-2));
        pair.addView(second,new LinearLayout.LayoutParams(-2,-2));
        return pair;
    }
    /** A compact RTL disclosure, not a full-width button with its compound
     * icon stranded at the opposite edge of the panel. Keep the same
     * geometry and touch target on phones, tablets and desktop. */
    private void addInlineDisclosure(LinearLayout parent,Button trigger,int gap){
        trigger.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        trigger.setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG_RTL);
        trigger.setTextAlignment(View.TEXT_ALIGNMENT_VIEW_START);
        trigger.setGravity(Gravity.RIGHT|Gravity.CENTER_VERTICAL);
        trigger.setPadding(dp(2),dp(5),dp(2),dp(5));
        trigger.setMinimumHeight(dp(44));trigger.setMinHeight(dp(44));
        trigger.setMinimumWidth(dp(44));trigger.setMinWidth(dp(44));
        LinearLayout.LayoutParams slot=new LinearLayout.LayoutParams(-2,-2);
        slot.gravity=Gravity.RIGHT;slot.bottomMargin=dp(gap);
        parent.addView(trigger,slot);
    }
    private void inlineDisclosureState(Button trigger,boolean expanded,int ink){
        if(trigger.isSelected()!=expanded||trigger.getCompoundDrawablesRelative()[0]==null){
            trigger.setCompoundDrawablesRelative(tintedIcon(expanded?R.drawable.entry_expand:R.drawable.entry_back,ink,14),null,null,null);
            trigger.setCompoundDrawablePadding(dp(6));
        }
        trigger.setSelected(expanded);
        if(Build.VERSION.SDK_INT>=30)trigger.setStateDescription(expanded?AppText.disclosure_open:AppText.disclosure_closed);
    }
    private void plainDisclosureState(Button trigger,boolean expanded){
        trigger.setCompoundDrawablesRelative(null,null,null,null);
        trigger.setSelected(expanded);
        if(Build.VERSION.SDK_INT>=30)trigger.setStateDescription(expanded?AppText.disclosure_open:AppText.disclosure_closed);
    }
    private void divider(LinearLayout parent,int above,int below){
        View rule=new View(host);rule.setBackgroundColor(border);
        LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(-1,Math.max(1,dp(1)));p.topMargin=dp(above);p.bottomMargin=dp(below);parent.addView(rule,p);
    }
    private View stateArt(int resource,int width,int height,int tone,int iconSize){
        final android.graphics.Paint paint=new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        final android.graphics.drawable.Drawable glyph=tintedIcon(resource,tone,iconSize);
        final int w=dp(width),h=dp(height),size=dp(iconSize),gap=dp(5),barWidth=dp(5);
        View art=new View(host){
            final int[] bars={9,19,32,19,9};
            @Override protected void onDraw(android.graphics.Canvas canvas){
                super.onDraw(canvas);float cx=getWidth()/2f,cy=getHeight()/2f;
                canvas.save();canvas.rotate(-10,cx,cy);paint.setColor((tone&0xffffff)|0x38000000);
                for(int i=0;i<bars.length;i++){float x=cx+(i-2)*gap-barWidth/2f,y=dp(bars[i])/2f;canvas.drawRoundRect(x,cy-y,x+barWidth,cy+y,barWidth/2f,barWidth/2f,paint);}
                canvas.restore();glyph.setBounds(Math.round(cx-size/2f),Math.round(cy-size/2f),Math.round(cx+size/2f),Math.round(cy+size/2f));glyph.draw(canvas);
            }
        };
        art.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);art.setLayoutParams(new LinearLayout.LayoutParams(w,h));return art;
    }
    private void graphicHeading(LinearLayout parent,String label,int icon,boolean count){
        LinearLayout heading=row();
        heading.setTag("graphic-panel-heading");
        boolean narrow=layoutWidth()<=390;
        TextView name=text(label,19,true);name.setTag("graphic-panel-title");
        if(count){
            screenCount=countBadge();
            LinearLayout copy=adaptivePair(name,screenCount,false,0,0,"heading-title-count");
            heading.addView(copy,new LinearLayout.LayoutParams(0,-2,1));
        }else heading.addView(name,new LinearLayout.LayoutParams(0,-2,1));
        heading.addView(stateArt(icon,narrow?32:64,narrow?36:52,muted,narrow?18:24));
        lineGap(parent,heading,8);
    }
    private void section(LinearLayout parent,String label){TextView t=text(label,19,true);t.setPadding(0,dp(12),0,dp(4));line(parent,t);}
    private void hint(LinearLayout parent,String label){line(parent,caption(label));}
    private void rebuildNav(){
        root.setBackgroundColor(background);
        frame.setBackgroundColor(background);
        body.setBackgroundColor(background);
        root.setDefaultFocusHighlightEnabled(false);
        frame.setDefaultFocusHighlightEnabled(false);
        body.setDefaultFocusHighlightEnabled(false);
        header.setBackgroundColor(background);
        title.setTextColor(foreground);
        title.setTextSize(sp(26));
        subtitle.setTextColor(muted);subtitle.setTextSize(sp(15));
        nav.removeAllViews();nav.setContentDescription(AppText.main_nav_aria_label);
        boolean wide=layoutWidth()>=760;
        boolean inlineNav=false; // All window sizes keep icons above labels.
        boolean stackedWide=wide&&!inlineNav;
        boolean shortNav=shortPhone();
        nav.setPadding(dp(wide?8:2),dp(stackedWide?10:shortNav?4:6),dp(wide?8:2),dp(stackedWide?8:shortNav?4:6));
        nav.setMinimumHeight(dp(stackedWide?82:wide?72:shortNav?66:80));
        nav.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams navLayout=(LinearLayout.LayoutParams)nav.getLayoutParams();
        navLayout.width=wide?Math.min(dp(1168),Math.max(dp(300),windowPixels()-dp(48))):-1;
        navLayout.gravity=Gravity.CENTER_HORIZONTAL;
        nav.setLayoutParams(navLayout);
        if(wide){
            GradientDrawable navBackground=gradient(navy,navy,border,0);
            float radius=dp(20);navBackground.setCornerRadii(new float[]{radius,radius,radius,radius,0,0,0,0});
            nav.setBackground(navBackground);
        }else{
            android.graphics.drawable.LayerDrawable topRule=new android.graphics.drawable.LayerDrawable(new android.graphics.drawable.Drawable[]{
                new android.graphics.drawable.ColorDrawable(border),new android.graphics.drawable.ColorDrawable(navy)});
            topRule.setLayerInset(1,0,Math.max(1,dp(1)),0,0);nav.setBackground(topRule);
        }
        for(int i=0;i<TABS.length;i++){final String dest=TABS[i];Button b=button(TAB_LABELS[i],()->navigate(dest));b.setTextSize(Math.max(11,Math.min(sp(13),layoutWidth()*.038f)));b.setMaxLines(2);
            boolean current=dest.equals(screen);
            int ink=current?accent:muted;
            styleButton(b,wide&&current?accentSoft:navy,ink,false);
            android.graphics.drawable.Drawable icon=host.getDrawable(NAV_ICONS[i]).mutate();
            icon.setTint(ink);icon.setBounds(0,0,dp(22),dp(22));
            if(inlineNav){
                styleButton(b,current?accentSoft:navy,ink,false);
                b.setCompoundDrawablesRelative(icon,null,null,null);
                b.setGravity(Gravity.CENTER);
            }else if(current&&!wide){
                GradientDrawable pill=gradient(accentSoft,accentSoft,0,11);
                android.graphics.drawable.LayerDrawable marker=new android.graphics.drawable.LayerDrawable(new android.graphics.drawable.Drawable[]{pill,icon});
                marker.setLayerInset(1,dp(10),dp(3),dp(10),dp(3));
                marker.setBounds(0,0,dp(44),dp(30));
                b.setCompoundDrawables(null,marker,null,null);
            }else{
                android.graphics.drawable.InsetDrawable slot=new android.graphics.drawable.InsetDrawable(icon,dp(10),dp(3),dp(10),dp(3));
                slot.setBounds(0,0,dp(44),dp(30));
                b.setCompoundDrawables(null,slot,null,null);
            }
            b.setCompoundDrawablePadding(dp(2));
            // Gesher sends keyboard/pointer focus to a second navigation
            // item. Focus is an outline, not another selected-color tile.
            b.setDefaultFocusHighlightEnabled(false);
            int navFill=wide&&current?accentSoft:navy;
            android.graphics.drawable.StateListDrawable navStates=new android.graphics.drawable.StateListDrawable();
            navStates.addState(new int[]{android.R.attr.state_focused},gradient(navFill,navFill,accent,12));
            navStates.addState(new int[]{},gradient(navFill,navFill,0,12));
            ColorStateList pressOnly=new ColorStateList(new int[][]{{android.R.attr.state_pressed},{}},new int[]{(accent&0xffffff)|0x22000000,Color.TRANSPARENT});
            b.setBackground(new android.graphics.drawable.RippleDrawable(pressOnly,navStates,null));
            b.setSelected(current);b.setMinimumWidth(0);b.setMinWidth(0);
            int buttonHeight=stackedWide?64:wide?52:shortNav?52:56;
            b.setMinHeight(dp(buttonHeight));b.setMinimumHeight(dp(buttonHeight));b.setPadding(dp(wide?6:0),dp(4),dp(wide?6:0),dp(4));
            if(inlineNav){centerCompoundButton(b,22,6);b.setTag("inline-nav-item");}
            weighted(nav,b);}
    }
    private void renderTitle(){
        boolean home="home".equals(screen);
        boolean detail="settings".equals(screen)&&!settingsPage.isEmpty();
        header.setVisibility(home?View.GONE:View.VISIBLE);
        settingsBack.setVisibility(detail?View.VISIBLE:View.GONE);
        screenIcon.setVisibility(detail?View.GONE:View.VISIBLE);
        int index=Arrays.asList(TABS).indexOf(screen);
        String heading=TAB_LABELS[index];
        String description="";
        switch(screen){
            case "search":description=AppText.search_purpose;break;
            case "library":heading=AppText.library_title;description=AppText.library_p;break;
            case "journal":description=AppText.journal_p;break;
            case "sources":heading=AppText.sources_title;description=AppText.sources_p;break;
            case "settings":
                switch(settingsPage){
                    case "schedule":heading=AppText.settings_schedule_title;break;
                    case "quotas":heading=AppText.traffic_settings_title;break;
                    case "catalog":heading=BuildConfig.PERSONAL_EDITION?AppText.apk_title:AppText.catalog_preferences;break;
                    case "guide":heading=AppText.guide_title;break;
                    case "duplicates":heading=AppText.duplicate_settings;break;
                    case "filter":heading=AppText.filters_settings_title;break;
                    case "storage":heading=AppText.settings_storage_title;break;
                    case "appearance":heading=AppText.settings_appearance_title;break;
                    default:break;
                }
        }
        title.setText(heading);
        subtitle.setText(description);
        subtitle.setVisibility(description.isEmpty()?View.GONE:View.VISIBLE);
        ((LinearLayout)title.getParent().getParent()).setPadding(0,dp(shortPhone()?10:16),0,dp(detail||description.isEmpty()?(shortPhone()?8:12):2));
        subtitle.setPadding(0,0,0,dp(shortPhone()?9:14));
        title.setMinimumHeight(dp(35));
        screenIcon.setImageDrawable(tintedIcon(NAV_ICONS[index],accent,22));
        screenIcon.setBackground(gradient(accentSoft,accentSoft,0,13));
        if(detail){
            LinearLayout headingRow=(LinearLayout)settingsBack.getParent();headingRow.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams backSize=(LinearLayout.LayoutParams)settingsBack.getLayoutParams();backSize.width=dp(40);backSize.height=dp(40);backSize.setMarginEnd(dp(10));settingsBack.setLayoutParams(backSize);
            styleButton(settingsBack,control,accent,true);settingsBack.setMinHeight(0);settingsBack.setMinimumHeight(0);settingsBack.setMinWidth(0);settingsBack.setMinimumWidth(0);
            settingsBack.setCompoundDrawables(null,tintedIcon(R.drawable.settings_back_right,accent,23),null,null);settingsBack.setPadding(0,dp(8),0,dp(8));
        }else ((LinearLayout)settingsBack.getParent()).setGravity(Gravity.TOP);
    }
    private void navigate(String dest){
        closeSchedulePicker();
        if(screen.equals(dest)){
            if("settings".equals(dest)&&!settingsPage.isEmpty())openSettingsPage("");
            return;
        }
        if("search".equals(screen)&&"screen".equals(settings.searchRetention)){
            clearingSearch=true;host.nativeCommand("clearSearch",obj());selected.clear();alternateChoices.clear();alternateLabels.clear();alternateSequences.clear();requestKey="";
        }
        scrollPageAfterLoad=false;loadingReplacementPage=false;touchpadMotion.reset();
        libraryScanSeenOnScreen=false;
        if("search".equals(screen)){
            boolean retain=!"screen".equals(settings.searchRetention)&&!clearingSearch;
            searchOffset=retain?offset:0;
            searchOuterY=retain?retainedY(screenScroll):0;
            searchResultsY=retain?retainedY(resultsPaneScroll):0;
            searchControlsY=retain?retainedY(controlsPaneScroll):0;
        }
        screen=dest;
        restoreSearchPosition="search".equals(dest);
        offset=restoreSearchPosition?(searchOffset/searchPageSize())*searchPageSize():0;filter="";epoch++;rows=new JSONArray();sourceDetails=new JSONArray();total=0;displayedResultCount=0;renderedSettings="";settingsPage="";pageLoading=false;awaitingPage=true;scanCounting=false;
        rebuildNav();buildScreen();
        Data cached=idlePages.get(idlePageKey(screen,journal,sort,filter,offset,resultPageSize()));
        if(cached!=null&&cached.revision==Store.uiRevision()&&!clearingSearch&&selected.isEmpty()
                &&cached.settings.toJson().toString().equals(settings.toJson().toString())){
            receive(cached);
        }
        refresh();
    }
    boolean back(){if(referenceChoice!=null&&referenceChoice.isShowing()){closeReferenceChoice();return true;}if("settings".equals(screen)&&!settingsPage.isEmpty()){openSettingsPage("");return true;}if(!"home".equals(screen)){navigate("home");return true;}return false;}
    void saveState(Bundle b){
        boolean searching="search".equals(screen);
        b.putInt("returnOffset",searching?offset:searchOffset);
        b.putInt("returnY",searching?retainedY(screenScroll):searchOuterY);
        b.putInt("resultsY",searching?retainedY(resultsPaneScroll):searchResultsY);
        b.putInt("controlsY",searching?retainedY(controlsPaneScroll):searchControlsY);
        b.putString("nativeScreen",screen);b.putString("nativeJournal",journal);b.putString("nativeSort",sort);b.putString("nativeSettingsPage",settingsPage);
        b.putString("nativeFilter",filter);b.putString("nativeSearchText",searchText);b.putString("nativeFrom",dateFrom);b.putString("nativeTo",dateTo);
        b.putBoolean("nativeDateMode",dateMode);b.putBoolean("nativeHebrew",hebrew);b.putBoolean("nativeResultHebrew",resultHebrew);b.putInt("nativeOffset",offset);b.putString("nativeRequestKey",requestKey);
    }
    private void reflowWindowIfNeeded(){
        if(active&&!destroyed&&frame.getWidth()>0&&frame.getWidth()!=renderedWindowWidth)configurationChanged();
    }
    private static int retainedY(ScrollView scroll){return scroll instanceof DesktopScrollView?((DesktopScrollView)scroll).retainedScrollY():scroll==null?0:scroll.getScrollY();}
    private static void keepY(ScrollView scroll,int y){if(scroll instanceof DesktopScrollView)((DesktopScrollView)scroll).restoreOnLayout(y);}
    private void rebuildPreservingScroll(){
        int outer=retainedY(screenScroll),results=retainedY(resultsPaneScroll),controls=retainedY(controlsPaneScroll);
        buildScreen();keepY(screenScroll,outer);keepY(resultsPaneScroll,results);keepY(controlsPaneScroll,controls);
    }
    void configurationChanged(){
        handler.removeCallbacks(reflowWindow);
        View focused=host.getCurrentFocus();
        boolean editFocused=focused==queryField&&queryField!=null;
        int cursor=editFocused?queryField.getSelectionStart():0;
        epoch++;renderedSettings="";rebuildNav();rebuildPreservingScroll();refresh();
        ScrollView outer=screenScroll;
        if(outer!=null)outer.post(()->{
            if(outer!=screenScroll)return;
            if(editFocused&&queryField!=null){
                queryField.requestFocus();
                queryField.setSelection(Math.max(0,Math.min(cursor,queryField.length())));
            }
        });
    }
    void resume(){
        if(destroyed)return;active=true;connectivity();refresh();reflowWindowIfNeeded();
    }
    void pause(){
        View focused=host.getCurrentFocus();
        if(focused instanceof EditText&&AppText.range_days_label.contentEquals(focused.getContentDescription()==null?"":focused.getContentDescription())){
            ((android.view.inputmethod.InputMethodManager)host.getSystemService(Context.INPUT_METHOD_SERVICE)).hideSoftInputFromWindow(focused.getWindowToken(),0);
            focused.clearFocus();
        }
        if(filterDebounce!=null){handler.removeCallbacks(filterDebounce);filterDebounce=null;}
        handler.removeCallbacks(countTick);
        closeReferenceChoice();closeSchedulePicker();active=false;pending=false;epoch++;handler.removeCallbacks(reflowWindow);handler.removeCallbacks(refreshLater);handler.removeCallbacks(networkSettled);handler.removeCallbacks(hideNotice);notice.setVisibility(View.GONE);
        if(cm!=null&&networkCallback!=null){try{cm.unregisterNetworkCallback(networkCallback);}catch(RuntimeException ignored){}networkCallback=null;}
        if(dayReceiver!=null){try{host.unregisterReceiver(dayReceiver);}catch(RuntimeException ignored){}dayReceiver=null;}
        if(reviewDialog!=null){reviewDialog.dismiss();reviewDialog=null;reviewToken="";}
        if(alternativesDialog!=null){alternativesDialog.dismiss();alternativesDialog=null;}
        pageLoading=false;
        rows=new JSONArray();if(adapter!=null)adapter.refreshIfChanged();
        if(!"keep".equals(settings.searchRetention)){idlePages.remove(idlePageKey("search",journal,sort,"",0,searchPageSize()));selected.clear();alternateChoices.clear();alternateLabels.clear();alternateSequences.clear();requestKey="";}
    }
    void destroy(){pause();destroyed=true;siteWorker.shutdownNow();reader.shutdownNow();body.removeAllViews();rowIcons.clear();idlePages.clear();}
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
        boolean online=online();
        boolean changed=connected!=online;
        connected=online;
        updateConnectionDescription();
        if(changed&&updateStart!=null){if(!homeRunning)updateStart.setEnabled(false);refresh();}
        updateBulkActions();
        if(changed&&adapter!=null)adapter.refreshIfChanged();
    }
    private boolean manualAvailable(){
        return settings.showManualUpdate(online(),java.time.LocalDateTime.now());
    }
    private String networkLabel(){return connected?AppText.network_available:AppText.network_unavailable;}
    private void updateConnectionDescription(){
        if(homeMode!=null){
            String description=homeMode.getText()+" — "+networkLabel();
            if(!description.contentEquals(homeMode.getContentDescription()==null?"":homeMode.getContentDescription()))
                homeMode.setContentDescription(description);
            homeMode.setTooltipText(null);
        }
    }
    private void positionNotice(){
        int width=frame.getWidth();if(width<=0)width=windowPixels();
        int target=Math.max(1,Math.min(dp(614),width-dp(36)));
        int bottom=(nav.getHeight()>0?nav.getHeight():dp(layoutWidth()>=760?72:80))+dp(14);
        FrameLayout.LayoutParams lp=(FrameLayout.LayoutParams)notice.getLayoutParams();
        if(lp.width!=target||lp.bottomMargin!=bottom){
            lp.width=target;lp.bottomMargin=bottom;notice.setLayoutParams(lp);
        }
    }
    static int noticeIconResource(boolean error){return error?R.drawable.notice_error:R.drawable.notice_check;}
    void message(String message,boolean error){
        if(!active||message==null||message.isEmpty())return;
        if(modalShowing()){
            // Activity overlays are behind modal windows. Show the actual
            // failure in a dialog above the alternatives instead.
            NativeDialogs.builder(host).setTitle(error?AppText.notice_error:AppText.notice_message).setMessage(message)
                    .setPositiveButton(AppText.confirm_ok,null).show();
            return;
        }
        handler.removeCallbacks(hideNotice);
        boolean light="light".equals(settings.theme),dim="dim".equals(settings.theme);
        // Final reference 1.0.38 toast colors; success and error stay distinct.
        int fill=error?(light?0xfffff0f1:dim?0xff533640:0xff3e282c):(light?0xffe5f4ec:dim?mintSoft:0xff263a34);
        int edge=error?(light?0xffe1afb7:dim?0xffc88c9a:0xff81474c):(light?0xff98cbb2:dim?0xff6bb39d:0xff417962);
        int ink=error?(light?0xff8c2538:dim?0xffffe3e7:0xffffdfe0):(light?0xff164f3c:dim?0xffddfff0:0xffdbfff1);
        int iconColor=error?(light?0xffb3455a:0xffff9ca6):mint;
        notice.setPadding(dp(12),dp(13),dp(12),dp(13));notice.setBackground(gradient(fill,fill,edge,13));
        notice.setElevation(dp(8));noticeText.setText(message);noticeText.setTextColor(ink);noticeScroll.scrollTo(0,0);
        noticeIcon.setImageDrawable(tintedIcon(noticeIconResource(error),iconColor,21));
        noticeIcon.setContentDescription(error?AppText.notice_error:AppText.notice_success);
        styleButton(noticeClose,Color.TRANSPARENT,ink,false);
        noticeClose.setCompoundDrawables(null,tintedIcon(R.drawable.action_clear,ink,16),null,null);
        noticeClose.setGravity(Gravity.CENTER);noticeClose.setPadding(0,dp(14),0,dp(14));
        positionNotice();notice.setVisibility(View.VISIBLE);handler.postDelayed(hideNotice,error?7000:4000);
    }
    private void buildScreen(){
        lastWheelTarget.clear();lastPointerX=lastPointerY=Integer.MIN_VALUE;touchpadMotion.reset();
        if(filterDebounce!=null){handler.removeCallbacks(filterDebounce);filterDebounce=null;}
        handler.removeCallbacks(countTick);displayedResultCount=Math.min(displayedResultCount,total);
        closeReferenceChoice();usageComparison=null;libraryComparison=null;monthUsageBar=null;allSongsBar=null;
        updateProgress=null;screenCount=null;libraryCount=null;libraryMonth=null;libraryMonthValue=null;
        homeEmpty=null;homeUsage=null;homeLibrary=null;usageDetail=null;libraryDetail=null;
        // Detached views still retain their entire ancestor tree; release every
        // screen-specific reference.
        dailyLimitNote=null;monthlyLimitNote=null;heroTitle=null;homeMode=null;lastSync=null;homeAutomatic=null;libraryScanStatus=null;libraryScanButton=null;libraryResetButton=null;
        datePolicyControls=null;
        if(list!=null)list.setAdapter(null);
        savedRows=null;saveResults=null;searchSelection=null;searchScroll=null;resultsPaneScroll=null;controlsPaneScroll=null;searchResultsPanel=null;searchResultActions=null;searchDownloadArea=null;
        catalogSize=null;catalogRange=null;searchCatalogSize=null;searchTransferStatus=null;searchTransferPanel=null;searchTransferProgress=null;searchTransferStop=null;clearSelection=null;selectVisible=null;clearResults=null;sourceDetailsButton=null;searchSortButton=null;downloadAllResults=null;
        searchResultSummary=null;searchSourcePanel=null;searchFormFields=null;searchFormMode=null;shownSearchSources="";
        int available=windowPixels();renderedWindowWidth=available;
        int width=layoutWidth();
        int gutter=Math.max(dp(width>=1100?36:width>=760?28:width<=330?10:width<=420?14:16),(available-dp(1600))/2);
        if(header.getParent() instanceof ViewGroup)((ViewGroup)header.getParent()).removeView(header);
        body.removeAllViews();body.setContentDescription(null);body.setPadding(0,0,0,0);
        if(width>=1100&&("library".equals(screen)||"journal".equals(screen)))gutter=Math.max(gutter,(available-dp(1168))/2);
        screenGutter=gutter;screenScroll=null;screenViewportHeight=0;pageAnchor=null;homePickDestination=null;
        header.setPadding(0,0,0,0);
        renderTitle();
        list=null;adapter=null;summary=null;pageLabel=null;searchStatus=null;selectedLabel=null;previous=null;next=null;
        searchStart=null;searchDownload=null;updateStart=null;updateStop=null;refreshHome=null;queryField=null;detailsPanel=null;
        switch(screen){
            case "home":buildHome();break;
            case "search":buildSearch();break;
            case "library":buildLibrary();break;
            case "journal":buildJournal();break;
            default:buildSettingsShell();break;
        }
    }
    private void fitMetric(TextView value,int maximum){
        value.setMaxLines(1);value.setHorizontallyScrolling(false);
        value.setAutoSizeTextTypeUniformWithConfiguration(11,Math.max(11,(int)sp(maximum)),1,android.util.TypedValue.COMPLEX_UNIT_SP);
    }
    private void metric(LinearLayout parent,boolean usage){
        LinearLayout tile=column();
        card(tile);
        int inset=layoutWidth()<=330?8:14;
        int vertical=compactDesktopHome()?9:14;
        tile.setPadding(dp(inset),dp(vertical),dp(inset),dp(vertical));
        int tone=usage?accent:mint;
        TextView label=text(usage?AppText.home_quota_downloads:AppText.home_span,layoutWidth()<=330?17:18,true);
        label.setTextColor(tone);label.setCompoundDrawablePadding(dp(4));
        label.setCompoundDrawablesRelative(null,null,tintedIcon(usage?R.drawable.entry_download:R.drawable.track_note,tone,16),null);
        lineGap(tile,label,compactDesktopHome()?4:8);
        tile.addView(caption(usage?AppText.today:AppText.home_span_2));
        TextView current=text("…",layoutWidth()<=330?17:24,true);
        current.setTag(usage?"metric-daily-bytes":"metric-total-tracks");fitMetric(current,layoutWidth()<=330?17:24);
        tile.addView(current);
        if(usage){dailyLimitNote=caption("");dailyLimitNote.setVisibility(View.GONE);tile.addView(dailyLimitNote);}
        ProgressBar first=rail(tile,tone,usage?AppText.graphic_volume_comparison:AppText.graphic_song_comparison);
        tile.addView(caption(usage?AppText.this_month:AppText.home_span_3));
        TextView month=text("…",layoutWidth()<=330?17:22,true);
        month.setTag(usage?"metric-month-bytes":"metric-month-tracks");fitMetric(month,layoutWidth()<=330?17:22);
        tile.addView(month);
        if(usage){monthlyLimitNote=caption("");monthlyLimitNote.setVisibility(View.GONE);tile.addView(monthlyLimitNote);}
        ProgressBar second=rail(tile,tone,usage?AppText.graphic_volume_comparison:AppText.graphic_song_comparison);
        if(usage){
            homeUsage=current;usageDetail=month;usageComparison=first;monthUsageBar=second;
        }else{
            homeLibrary=current;libraryDetail=month;allSongsBar=first;libraryComparison=second;
        }
        LinearLayout.LayoutParams weight=parent.getOrientation()==LinearLayout.VERTICAL?new LinearLayout.LayoutParams(-1,-2):new LinearLayout.LayoutParams(0,-1,1);
        if(parent.getOrientation()==LinearLayout.VERTICAL)weight.bottomMargin=dp(8);else weight.setMargins(dp(3),0,dp(3),0);
        parent.addView(tile,weight);
    }
    private void buildHome(){
        boolean wide=layoutWidth()>=760;
        boolean horizontalBrand=layoutWidth()>540;
        boolean compact=compactDesktopHome();
        body.setContentDescription(AppText.home_title);
        if(!horizontalBrand)addBrand(body);
        if(horizontalBrand){
            LinearLayout topbar=column();topbar.setGravity(Gravity.CENTER_HORIZONTAL);
            topbar.setTag("home-centered-brand");
            LinearLayout.LayoutParams banner=new LinearLayout.LayoutParams(dp(layoutWidth()>=1100?400:340),-2);
            banner.gravity=Gravity.CENTER_HORIZONTAL;
            topbar.addView(brandBanner(),banner);
            lineGap(body,topbar,0);
        }

        LinearLayout panel=new LinearLayout(host){
            final android.graphics.Paint bars=new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
            final int[] heights={13,29,50,77,46,101,46,77,50,29,13};
            @Override protected void dispatchDraw(android.graphics.Canvas canvas){
                canvas.save();
                canvas.rotate(-10,dp(56),dp(108));
                bars.setColor((accent & 0xffffff)|0x1f000000);
                for(int i=0;i<heights.length;i++){
                    float x=dp(i*12-5), half=dp(heights[i])/2f, mid=dp(106);
                    canvas.drawRoundRect(x,mid-half,x+dp(7),mid+half,dp(4),dp(4),bars);
                }
                canvas.restore();
                super.dispatchDraw(canvas);
            }
        };
        panel.setOrientation(LinearLayout.VERTICAL);
        card(panel);
        boolean light="light".equals(settings.theme),dim="dim".equals(settings.theme);
        // Preserve the two existing reference gradients without adding a colored outline.
        GradientDrawable hero=new GradientDrawable(GradientDrawable.Orientation.TL_BR,new int[]{
                light?0xffeee6fb:dim?0xff363344:0xff292239,light?0xfff3eefc:dim?0xff302c40:0xff211b32,
                light?0xffe7edf8:dim?0xff343042:0xff252034});
        hero.setCornerRadius(dp(22));
        hero.setStroke(dp(1),light?0xffd6cce9:dim?0xff656581:0xff494261);
        panel.setBackground(hero);
        int heroPadding=dp(compact||shortPhone()?14:wide?22:20);
        panel.setPadding(heroPadding,heroPadding,heroPadding,dp(compact?8:14));
        panel.setTag("home-update-card");
        panel.setClipToOutline(true);
        line(body,panel);
        homeMode=caption(AppText.home_update_manual);
        homeMode.setClickable(false);homeMode.setLongClickable(false);
        updateConnectionDescription();
        homeMode.setCompoundDrawablesRelative(tintedIcon(R.drawable.status_dot,mint,7),null,null,null);
        homeMode.setCompoundDrawablePadding(dp(6));
        homeMode.setPadding(0,0,0,0);
        LinearLayout heroHeader=row();heroHeader.setGravity(Gravity.CENTER_VERTICAL);
        heroHeader.addView(homeMode,new LinearLayout.LayoutParams(0,-2,1));
        refreshHome=iconButton(R.drawable.action_refresh,AppText.home_refresh_accessibility,()->command("refresh"));
        refreshHome.setTag("home-action-refresh");styleButton(refreshHome,Color.TRANSPARENT,accent,false);refreshHome.setCompoundDrawables(null,tintedIcon(R.drawable.action_refresh,accent,26),null,null);refreshHome.setPadding(0,dp(9),0,dp(9));
        heroHeader.addView(refreshHome,new LinearLayout.LayoutParams(dp(44),dp(44)));lineGap(panel,heroHeader,4);
        heroTitle=text("",22,true);heroTitle.setGravity(Gravity.CENTER);
        line(panel,heroTitle);
        summary=caption(AppText.home_hero_message);summary.setGravity(Gravity.CENTER);
        summary.setLineSpacing(dp(compact||shortPhone()?2:4),compact||shortPhone()?1.15f:1.28f);
        lineGap(panel,summary,compact?5:shortPhone()?10:20);
        addDriveFallback(panel);
        updateProgress=rail(panel,accent,AppText.update_progress);
        updateProgress.setVisibility(View.GONE);
        updateStart=button(AppText.home_update_now,()->{
            if(homeRunning)command("stop");
            else if(!busy&&manualAvailable())command("sync");
            else refresh();
        });
        updateStart.setVisibility(View.GONE);
        styleButton(updateStart,accent,primaryInk,false);
        heroAction(updateStart,R.drawable.entry_download,primaryInk);updateStart.setTag("home-action-update");
        lineGap(panel,updateStart,compact?4:8);
        homeAutomatic=button(AppText.auto_enable,()->host.nativeCommand("toggleAutomatic",obj("enabled",!settings.autoEnabled)));
        heroAction(homeAutomatic,R.drawable.entry_time,accent);homeAutomatic.setTag("home-action-automatic");
        lineGap(panel,homeAutomatic,compact?4:8);
        homePickDestination=button(AppText.home_folder_select,()->{
            // A folder can only be selected on Home when there is no saved
            // destination. Check persisted state as well as the visible state.
            if(AppSettings.load(host).treeUri.isEmpty())host.chooseDestination(false);
            else{homePickDestination.setVisibility(View.GONE);refresh();}
        });
        heroAction(homePickDestination,R.drawable.entry_folder,accent);homePickDestination.setTag("home-pick-destination");
        homePickDestination.setVisibility(settings.treeUri.isEmpty()?View.VISIBLE:View.GONE);lineGap(panel,homePickDestination,compact?4:8);
        lastSync=caption(AppText.home_never_updated);
        lastSync.setCompoundDrawablesRelative(tintedIcon(R.drawable.entry_time,muted,13),null,null,null);
        lastSync.setCompoundDrawablePadding(dp(6));
        lastSync.setGravity(Gravity.RIGHT|Gravity.CENTER_VERTICAL);
        View heroDivider=new View(host);
        heroDivider.setBackgroundColor(light?0xffd6cce9:dim?0xff656581:0xff494261);
        LinearLayout.LayoutParams dividerLayout=new LinearLayout.LayoutParams(-1,Math.max(1,dp(1)));
        dividerLayout.setMargins(0,dp(compact?3:6),0,dp(compact?7:13));
        panel.addView(heroDivider,dividerLayout);
        lineGap(panel,lastSync,compact?3:8);
        LinearLayout metrics=row();metrics.setTag("home-metrics");
        metric(metrics,true);
        metric(metrics,false);
        line(body,metrics);
        LinearLayout catalog=column();card(catalog);catalog.setTag("home-catalog-card");
        if(compact)catalog.setPadding(dp(16),dp(16),dp(16),dp(16));
        graphicHeading(catalog,AppText.home_catalog_title,R.drawable.entry_download,true);
        catalogSize=caption("");catalogRange=caption(AppText.home_catalog_range);lineGap(catalog,catalogSize,8);lineGap(catalog,catalogRange,12);
        if(!wide)line(body,catalog);buildList(catalog);
    }
    private String bookmarkLabel(String key){
        return SongSearch.isDateRequest(key)
                ?AppText.format(AppText.saved_search_range,dateLabel(SongSearch.dateFrom(key),hebrew),dateLabel(SongSearch.dateTo(key),hebrew))
                :SongSearch.displayQuery(key);
    }
    private void listAction(java.util.function.Predicate<Store> operation,Runnable success){
        if(destroyed)return;
        reader.execute(()->{
            boolean done;
            try{done=operation.test(Store.get(host));}
            catch(RuntimeException failure){done=false;}
            final boolean ok=done;
            host.runOnUiThread(()->{
                if(destroyed||!active||!"search".equals(screen))return;
                if(ok)success.run();else message(AppText.saved_list_error,true);
            });
        });
    }
    private void openBookmark(Store.SavedList item){
        NativeDialogs.builder(host).setTitle(item.name)
            .setPositiveButton(AppText.saved_search_restore,(dialog,which)->{
                if(busy||searchDownloading||clearingSearch){message(AppText.saved_list_busy,true);return;}
                Runnable load=()->listAction(db->db.restoreList(item.id),()->{
                    dateMode=SongSearch.isDateRequest(item.query);
                    if(dateMode){
                        dateFrom=SongSearch.dateFrom(item.query);
                        dateTo=SongSearch.dateTo(item.query);
                    }else searchText=item.query;
                    sort=Arrays.asList(SORTS).contains(item.sort)?item.sort:"relevance";
                    host.getSharedPreferences("native_search",0).edit().putString("sort",sort).apply();
                    selected.clear();alternateChoices.clear();alternateLabels.clear();alternateSequences.clear();
                    restoredSearch=true;offset=0;searchOffset=0;epoch++;requestKey=item.query;
                    rows=new JSONArray();idlePages.clear();renderSearchFormFields();refresh();
                });
                if(total>0)confirm(AppText.saved_list_replace,load);else load.run();
            })
            .setNeutralButton(AppText.saved_list_rename,(d,w)->textEdit(AppText.saved_list_name,item.name,false,
                    name->listAction(db->db.changeList(item.id,name),this::showBookmarks)))
            .setNegativeButton(AppText.saved_search_delete,(dialog,which)->
                confirm(AppText.format(AppText.saved_search_confirm,item.name),
                    ()->listAction(db->db.changeList(item.id,null),this::showBookmarks)))
            .show();
    }
    private LinearLayout savedRows;
    private Button saveResults;
    private void buildSavedLists(LinearLayout parent){
        LinearLayout card=settingsGroup(parent,AppText.saved_searches,R.drawable.action_bookmark);
        lineGap(card,caption(AppText.saved_search_empty),6);
        card.setTag("saved-list-panel");
        saveResults=settingButton(AppText.saved_search_add,this::saveCurrentList);
        line(card,saveResults);
        Button expand=settingButton(AppText.saved_search_open,()->{
            if(savedRows.getVisibility()==View.VISIBLE)savedRows.setVisibility(View.GONE);
            else showBookmarks();
        });
        expand.setContentDescription(AppText.saved_searches);
        expand.setTag("saved-searches");line(card,expand);
        savedRows=column();savedRows.setTag("saved-list-items");savedRows.setVisibility(View.GONE);lineGap(card,savedRows,4);
    }
    private void showBookmarks(){
        LinearLayout target=savedRows;
        java.util.List<Store.SavedList> lists=new java.util.ArrayList<>();
        listAction(db->{lists.addAll(db.savedLists());return true;},()->{
            if(target!=savedRows)return;
            target.removeAllViews();
            if(lists.isEmpty())line(target,caption(AppText.saved_list_none));
            for(Store.SavedList item:lists)line(target,settingButton(item.name,()->openBookmark(item)));
            target.setVisibility(View.VISIBLE);
        });
    }
    private boolean canSaveResults(){
        return total>0&&!requestKey.isEmpty()&&!busy&&!clearingSearch&&!searchDownloading;
    }
    private void saveCurrentList(){
        if(!canSaveResults())return;
        String key=requestKey,order=sort;
        java.util.Set<String> names=new java.util.HashSet<>();
        listAction(db->{for(Store.SavedList list:db.savedLists())names.add(list.name);return true;},()->{
            if(!canSaveResults()||!key.equals(requestKey))return;
            String suggestion=SavedSearches.suggestion(bookmarkLabel(key),names);
            textEdit(AppText.saved_list_name,suggestion,false,
                name->listAction(db->db.saveList(name,key,order),this::showBookmarks));
        });
    }
    private void buildSearch(){
        boolean compact=compactDesktopSearch();
        LinearLayout panel=column();card(panel);panel.setTag("search-controls-card");
        boolean light="light".equals(settings.theme),dim="dim".equals(settings.theme);
        GradientDrawable searchHero=new GradientDrawable(GradientDrawable.Orientation.TR_BL,
                light?new int[]{0xffeee6fb,0xffedf0fc,0xffe3f2ec}:
                dim?new int[]{0xff403951,0xff2f394f,0xff28474a}:
                    new int[]{0xff302443,0xff202a41,0xff163438});
        searchHero.setCornerRadius(dp(22));
        searchHero.setStroke(dp(1),light?0xffc6cce5:dim?0xff626987:0xff475779);
        panel.setBackground(searchHero);
        if(compact)panel.setPadding(dp(16),dp(16),dp(16),dp(16));
        line(body,panel);
        panelTitle(panel,AppText.search_form_title,R.drawable.nav_search);
        LinearLayout mode=row();searchFormMode=mode;
        mode.setBackground(gradient(control,control,controlLine,12));
        mode.setTag("reference-search-mode");
        mode.setContentDescription(AppText.search_mode);mode.setPadding(dp(4),dp(4),dp(4),dp(4));
        Button names=button(AppText.search_mode_name,()->switchDateMode(false));
        Button datesTab=button(AppText.search_mode_dates,()->switchDateMode(true));
        segment(names,!dateMode);segment(datesTab,dateMode);segmentItem(mode,names);segmentItem(mode,datesTab);
        lineGap(panel,mode,compact?8:shortPhone()?12:20);
        searchStart=button(AppText.search_start,()->{
            if(!canStopSearch){startSearch();return;}
            searchStart.setEnabled(false);
            searchStatus.setText(AppText.search_stopping);
            command("stopSearch");
        });
        searchStart.setTag("search-start-action");
        styleButton(searchStart,accent,primaryInk,false);
        updateSearchAction(false,false,false);
        centerCompoundButton(searchStart,18,8);
        searchFormFields=column();line(panel,searchFormFields);renderSearchFormFields();
        lineGap(panel,searchStart,compact?4:8);

        searchStatus=caption("");searchStatus.setMaxLines(4);searchStatus.setVisibility(View.GONE);
        searchStatus.setGravity(Gravity.CENTER);searchStatus.setPadding(dp(4),dp(6),dp(4),dp(8));
        panel.addView(searchStatus);

        searchTransferPanel=column();searchTransferPanel.setTag("search-download-progress");
        searchTransferPanel.setBackground(gradient(surface,surface,border,12));searchTransferPanel.setPadding(dp(12),dp(10),dp(12),dp(10));
        lineGap(searchTransferPanel,text(AppText.search_download_results,16,true),6);
        searchTransferStatus=caption("");lineGap(searchTransferPanel,searchTransferStatus,8);
        addDriveFallback(searchTransferPanel);
        searchTransferProgress=rail(searchTransferPanel,accent,AppText.search_download_progress);
        searchTransferStop=button(AppText.stop_download,()->command("stopSearchDownload"));line(searchTransferPanel,searchTransferStop);
        searchTransferPanel.setVisibility(View.GONE);lineGap(panel,searchTransferPanel,8);
        sourceDetailsButton=settingButton(AppText.search_music_search_source_details,this::showSourceDetails);
        styleButton(sourceDetailsButton,Color.TRANSPARENT,accent,false);
        sourceDetailsButton.setGravity(Gravity.CENTER);
        sourceDetailsButton.setTextAlignment(View.TEXT_ALIGNMENT_CENTER);
        sourceDetailsButton.setCompoundDrawablesRelative(null,null,null,null);
        sourceDetailsButton.setTag("search-source-disclosure");
        sourceDetailsButton.setVisibility(View.GONE);
        sourceDetailsButton.setTextSize(sp(14));
        plainDisclosureState(sourceDetailsButton,searchSourcesExpanded);
        lineGap(panel,sourceDetailsButton,0);
        searchSourcePanel=column();searchSourcePanel.setTag("search-source-results");
        searchSourcePanel.setVisibility(View.GONE);lineGap(panel,searchSourcePanel,6);
        LinearLayout resultPanel=column();
        card(resultPanel);resultPanel.setTag("search-results-card");
        if(compact)resultPanel.setPadding(dp(16),dp(16),dp(16),dp(16));
        graphicHeading(resultPanel,AppText.search_results_title,R.drawable.nav_search,true);
        searchResultSummary=caption("");searchResultSummary.setTag("search-result-summary");
        searchResultSummary.setVisibility(View.GONE);lineGap(resultPanel,searchResultSummary,6);
        searchCatalogSize=caption("");searchCatalogSize.setTag("search-catalog-size");searchCatalogSize.setVisibility(View.GONE);lineGap(resultPanel,searchCatalogSize,8);
        searchResultActions=column();searchResultActions.setTag("search-result-actions");
        searchSortButton=settingButton(SORT_LABELS[Math.max(0,Arrays.asList(SORTS).indexOf(sort))],()->{});
        searchSortButton.setOnClickListener(v->openReferenceChoice(v,SORT_LABELS,Arrays.asList(SORTS).indexOf(sort),this::selectSearchSort));
        searchSortButton.setTag("search-sort-field");
        searchSortButton.setMinHeight(dp(42));searchSortButton.setMinimumHeight(dp(42));
        searchSortButton.setSingleLine(false);searchSortButton.setHorizontallyScrolling(false);
        searchSortButton.setEllipsize(null);
        clearResults=button(AppText.search_reset_results,()->confirm(AppText.search_clear_question,()->{
            clearNameSearch();
        }));
        styleButton(clearResults,Color.TRANSPARENT,accent,false);clearResults.setGravity(Gravity.CENTER);
        clearResults.setTag("search-reset-action");
        clearResults.setTextAlignment(View.TEXT_ALIGNMENT_CENTER);
        lineGap(resultPanel,clearResults,4);
        TextView sortLabel=text(AppText.search_sort_label,15,true);
        Button sortField=searchSortButton;
        sortField.setGravity(Gravity.CENTER);
        sortField.setTextAlignment(View.TEXT_ALIGNMENT_CENTER);
        sortField.setTextSize(sp(14));
        sortField.setPadding(dp(4),dp(3),dp(4),dp(3));
        sortField.setCompoundDrawablePadding(dp(2));
        android.graphics.drawable.ColorDrawable spacer=new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT);
        spacer.setBounds(0,0,dp(16),dp(16));
        sortField.setCompoundDrawablesRelative(spacer,null,tintedIcon(R.drawable.entry_expand,muted,16),null);
        LinearLayout.LayoutParams sortSlot=new LinearLayout.LayoutParams(0,dp(42),1);
        sortSlot.setMarginStart(dp(8));
        // Measure the complete set once per available width. The selected
        // value never participates in sizing the field or placing the label.
        LinearLayout sortRow=new LinearLayout(host){
            int lastWidth=-1;
            @Override protected void onMeasure(int width,int height){
                int available=MeasureSpec.getSize(width);
                if(available!=lastWidth&&available>0){
                    lastWidth=available;
                    int space=available-getPaddingLeft()-getPaddingRight()-sortSlot.getMarginStart();
                    int reserve=Math.min(desiredTextWidth(sortLabel),Math.max(0,space*2/5));
                    sortLabel.setMaxWidth(reserve);
                    super.onMeasure(width,height);
                    // Use the Android Button layout with the resolved width, including
                    // fallback font metrics and system text scaling on this device.
                    Button probe=button("",()->{});
                    probe.setLayoutParams(new LinearLayout.LayoutParams(sortField.getMeasuredWidth(),ViewGroup.LayoutParams.WRAP_CONTENT));
                    probe.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,sortField.getTextSize());
                    probe.setTextDirection(sortField.getTextDirection());
                    probe.setLayoutDirection(sortField.getLayoutDirection());
                    probe.setMinHeight(dp(42));probe.setMinimumHeight(dp(42));
                    probe.setPadding(sortField.getCompoundPaddingLeft(),sortField.getPaddingTop(),
                            sortField.getCompoundPaddingRight(),sortField.getPaddingBottom());
                    int exact=MeasureSpec.makeMeasureSpec(sortField.getMeasuredWidth(),MeasureSpec.EXACTLY);
                    int tallest=dp(42);
                    for(String option:SORT_LABELS){
                        probe.setText(option);
                        probe.measure(exact,MeasureSpec.makeMeasureSpec(0,MeasureSpec.UNSPECIFIED));
                        tallest=Math.max(tallest,probe.getMeasuredHeight());
                    }
                    if(sortSlot.height==tallest)return;
                    sortSlot.height=tallest;
                    sortField.forceLayout();
                }
                super.onMeasure(width,height);
            }
        };
        sortRow.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        sortRow.setOrientation(LinearLayout.HORIZONTAL);
        sortRow.setTag("search-sort-reset-group");
        // Reallocate the unused 10dp equally outside the pair, keeping the field width.
        sortRow.setPadding(dp(5),0,dp(5),0);
        sortRow.setGravity(Gravity.CENTER);
        sortRow.addView(sortLabel,new LinearLayout.LayoutParams(-2,-2));
        sortRow.addView(sortField,sortSlot);
        lineGap(searchResultActions,sortRow,4);
        searchSelection=column();searchSelection.setTag("search-selection-frame");searchSelection.setBackground(gradient(surface,surface,border,12));searchSelection.setPadding(dp(10),dp(4),dp(10),dp(10));
        selectedLabel=caption(AppText.search_selection);selectedLabel.setTag("search-selection-label");
        selectVisible=button(AppText.search_select_visible,()->{if(selected.isEmpty())selectDisplayedResults();else clearSearchSelection();});selectVisible.setTag("search-select-visible");
        styleButton(selectVisible,Color.TRANSPARENT,accent,false);
        LinearLayout selectionToolbar=row();selectionToolbar.setTag("search-selection-toolbar");
        selectionToolbar.setGravity(Gravity.CENTER_VERTICAL);
        selectionToolbar.addView(selectedLabel,new LinearLayout.LayoutParams(0,-2,1));
        selectVisible.setPadding(dp(6),0,dp(6),0);
        selectionToolbar.addView(selectVisible);
        lineGap(searchSelection,selectionToolbar,4);
        searchDownloadArea=column();searchDownload=button(AppText.search_download_selected_label,this::downloadSelected);
        styleButton(searchDownload,accent,primaryInk,false);searchDownload.setCompoundDrawablesRelative(tintedIcon(R.drawable.entry_download,primaryInk,18),null,null,null);searchDownload.setCompoundDrawablePadding(dp(8));centerCompoundButton(searchDownload,18,8);
        lineGap(searchDownloadArea,searchDownload,8);searchSelection.addView(searchDownloadArea);
        downloadAllResults=button(AppText.search_download_all,this::downloadAllSearch);
        downloadAllResults.setTag("search-download-all");styleButton(downloadAllResults,control,accent,true);
        lineGap(searchSelection,downloadAllResults,0);lineGap(resultPanel,searchSelection,8);
        lineGap(resultPanel,searchResultActions,compact?3:6);
        buildList(resultPanel);
        applyRows();
    }
    // Rebuild only the editable inputs; the previous results, status, scroll,
    // summary, counts and selection remain intact until the next real search.
    private void renderSearchFormFields(){
        if(searchFormFields==null)return;
        LinearLayout panel=searchFormFields;panel.removeAllViews();queryField=null;
        if(searchFormMode!=null&&searchFormMode.getChildCount()==2){
            for(int i=0;i<2;i++){
                Button tab=(Button)searchFormMode.getChildAt(i);
                boolean chosen=(i==1)==dateMode;
                tab.setSelected(chosen);
                tab.setTypeface(Typeface.DEFAULT,Typeface.BOLD);
                tab.setTextColor(chosen?accent:muted);
                int fill=chosen?accentSoft:Color.TRANSPARENT;
                tab.setBackground(new android.graphics.drawable.RippleDrawable(
                        ColorStateList.valueOf((accent&0xffffff)|0x22000000),
                        gradient(fill,fill,chosen?accent:0,7),null));
            }
        }
        if(!dateMode){
            EditText q=edit(searchText,false);
            queryField=q;
            q.setHint(AppText.search_query_placeholder);
            q.setSingleLine(true);
            q.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(256)});
            q.setMinHeight(dp(48));
            q.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
            q.addTextChangedListener(new android.text.TextWatcher(){
                public void beforeTextChanged(CharSequence s,int start,int count,int after){}
                public void onTextChanged(CharSequence s,int start,int before,int count){searchText=s.toString();}
                public void afterTextChanged(android.text.Editable e){}
            });
            q.setOnEditorActionListener((v,id,event)->{
                boolean enter=event!=null&&event.getKeyCode()==android.view.KeyEvent.KEYCODE_ENTER;
                if(id!=android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH&&!enter)return false;
                if(!enter||event.getAction()==android.view.KeyEvent.ACTION_DOWN)startSearch();
                return true;
            });
            LinearLayout query=row();
            query.setBackground(bg(control,true));
            q.setOnFocusChangeListener((v,focused)->query.setBackground(gradient(control,control,focused?accent:controlLine,12)));
            q.setBackgroundColor(Color.TRANSPARENT);
            q.setCompoundDrawablesRelative(tintedIcon(R.drawable.nav_search,muted,17),null,null,null);
            q.setCompoundDrawablePadding(dp(8));
            query.addView(q,new LinearLayout.LayoutParams(0,-2,1));
            clearTextButton(query,q,null);
            lineGap(panel,query,12);
        }else{
            dateEndpoint(panel,true);
            dateEndpoint(panel,false);
            // Exact dates are the default; no permanent month-only warning.
        }
    }
    private void dateEndpoint(LinearLayout panel,boolean start){
        dateEndpoint(panel,start?AppText.calendar_start:AppText.calendar_end,start?dateFrom:dateTo,hebrew,chosen->{
            if(start)dateFrom=chosen;else dateTo=chosen;
            renderSearchFormFields();
        });
    }
    /** One calendar selector applies to the entire date range. Match the
     * other two-option controls and give each option an equal, readable area. */
    void setSearchCalendar(boolean value){
        if(hebrew==value)return;
        hebrew=value;
        host.getSharedPreferences("native_search",0).edit().putBoolean("useHebrewDates",value).apply();
        if("settings".equals(screen))renderSettings();
        else if("search".equals(screen))rebuildPreservingScroll();
    }
    private LinearLayout calendarChoice(boolean heb,String description,Consumer<Boolean> change){
        LinearLayout group=new AlignedPair("calendar-choice");
        group.setContentDescription(description);
        group.setGravity(Gravity.CENTER_VERTICAL);
        group.setBackground(gradient(control,control,controlLine,12));
        group.setPadding(dp(2),dp(2),dp(2),dp(2));
        for(boolean choice:new boolean[]{true,false}){
            Button option=button(choice?AppText.calendar_hebrew:AppText.calendar_gregorian,()->change.accept(choice));
            segment(option,choice==heb);
            option.setTextSize(sp(14));option.setGravity(Gravity.CENTER);
            option.setMinHeight(dp(40));option.setMinimumHeight(dp(40));
            option.setMinWidth(0);option.setMinimumWidth(0);
            option.setPadding(dp(6),dp(5),dp(6),dp(5));
            option.setSingleLine(false);option.setHorizontallyScrolling(false);option.setEllipsize(null);
            option.setTypeface(Typeface.DEFAULT,Typeface.BOLD);
            segmentItem(group,option);
        }
        return group;
    }
    private void dateEndpoint(LinearLayout panel,String label,String iso,boolean useHebrew,Consumer<String> chosen){
        dateEndpoint(panel,label,iso,useHebrew,chosen,null);
    }
    private void dateEndpoint(LinearLayout panel,String label,String iso,boolean useHebrew,Consumer<String> chosen,Consumer<Boolean> changeCalendar){
        LocalDate date=LocalDate.parse(iso);
        JSONObject parts=NativeCalendar.calendarDate(iso);
        boolean compact=compactDesktopSearch();
        LinearLayout box=column();
        // A shared calendar mode belongs before both date endpoints, not
        // squeezed into the remaining space next to "From date".
        if(changeCalendar!=null)
            lineGap(box,calendarChoice(useHebrew,AppText.schedule_date_range_fields_aria_label,changeCalendar),10);
        TextView heading=text(label,18,true);heading.setTag("date-heading-label");
        LinearLayout title=row();title.setPaddingRelative(dp(4),0,dp(4),0);title.setTag("date-heading:"+label);title.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        title.addView(heading,new LinearLayout.LayoutParams(-2,-2));
        lineGap(box,title,6);
        LinearLayout fields=new AlignedPair("date-parts");fields.setGravity(Gravity.CENTER_VERTICAL);
        String[] names={AppText.day,AppText.month,AppText.year};
        String[] values=useHebrew&&parts.optBoolean("ok")
                ?new String[]{HebrewYearFormatter.format(parts.optInt("day")),parts.optString("monthLabel"),parts.optString("yearLabel")}
                :new String[]{String.valueOf(date.getDayOfMonth()),date.getMonth().getDisplayName(java.time.format.TextStyle.FULL,new Locale("he")),String.valueOf(date.getYear())};
        fields.setTag("date-fields:"+label);
        fields.setContentDescription(useHebrew?AppText.calendar_hebrew:AppText.calendar_gregorian);
        int preferredFields=0;
        // Preserve the original day/month/year RTL order in both calendars.
        for(int visual=0;visual<names.length;visual++){
            final int i=visual;
            final int part=i;
            Button value=settingButton(values[i],()->{});
            value.setOnClickListener(v->pickDatePart(v,iso,useHebrew,part,chosen));
            value.setCompoundDrawablesRelative(null,null,tintedIcon(R.drawable.entry_expand,muted,10),null);value.setTag("date-part-choice");
            value.setMinimumWidth(0);value.setMinWidth(0);value.setMinHeight(dp(44));value.setMinimumHeight(dp(44));
            value.setGravity(Gravity.CENTER);value.setPadding(dp(3),dp(5),dp(3),dp(5));value.setTextSize(sp(14));
            value.setSingleLine(false);value.setHorizontallyScrolling(false);value.setEllipsize(null);
            value.setContentDescription(label+" — "+names[i]+" — "+values[i]);
            int preferred=dp(i==0?48:i==1?84:70);
            LinearLayout.LayoutParams fp=new LinearLayout.LayoutParams(0,-2,preferred);
            if(visual>0){fp.setMarginStart(dp(3));preferredFields+=dp(3);}
            fields.addView(value,fp);preferredFields+=preferred;
        }
        String equivalent=useHebrew?ltrToken(date.format(java.time.format.DateTimeFormatter.ofPattern("dd/MM/uuuu",Locale.ROOT))):parts.optString("label",iso);
        fields.setMinimumWidth(preferredFields);
        TextView equivalentDate=caption(equivalent);
        equivalentDate.setTag("date-equivalent");
        equivalentDate.setGravity(Gravity.LEFT|Gravity.CENTER_VERTICAL);
        equivalentDate.setTextSize(sp(15));
        LinearLayout.LayoutParams slot=new LinearLayout.LayoutParams(0,-2,1);
        slot.setMarginStart(dp(6));title.addView(equivalentDate,slot);
        lineGap(box,fields,0);lineGap(panel,box,8);
    }
    private void pickDatePart(View anchor,String iso,boolean useHebrew,int part,Consumer<String> result){
        LocalDate d=LocalDate.parse(iso);ArrayList<String> labels=new ArrayList<>();ArrayList<Integer> values=new ArrayList<>();
        int selected;
        if(useHebrew){
            JSONObject info=NativeCalendar.calendarDate(iso);if(!info.optBoolean("ok")){message(info.optString("error"),true);return;}
            int y=info.optInt("year"),m=info.optInt("month"),day=info.optInt("day");selected=part==0?day:part==1?m:y;
            if(part==0){for(int n=1;n<=info.optInt("monthLength");n++){values.add(n);labels.add(HebrewYearFormatter.format(n));}}
            else if(part==1){JSONArray months=info.optJSONArray("months");for(int i=0;i<months.length();i++){JSONObject item=months.optJSONObject(i);values.add(item.optInt("value"));labels.add(item.optString("label"));}}
            else for(int n=NativeCalendar.MIN_YEAR;n<=NativeCalendar.MAX_YEAR;n++){values.add(n);labels.add(HebrewYearFormatter.format(n));}
            openReferenceChoice(anchor,labels.toArray(new String[0]),values.indexOf(selected),index->{
                int yy=part==2?values.get(index):y,mm=part==1?values.get(index):m,dd=part==0?values.get(index):day;
                JSONObject month=NativeCalendar.resolveHebrewDate(yy,mm,1);
                if(!month.optBoolean("ok")&&mm==5){mm=6;month=NativeCalendar.resolveHebrewDate(yy,mm,1);}
                if(month.optBoolean("ok")){JSONObject chosen=NativeCalendar.resolveHebrewDate(yy,mm,Math.min(dd,month.optInt("monthLength")));if(chosen.optBoolean("ok"))result.accept(chosen.optString("iso"));}
            });
        }else{
            selected=part==0?d.getDayOfMonth():part==1?d.getMonthValue():d.getYear();
            int first=part==0?1:part==1?1:1740,last=part==0?d.lengthOfMonth():part==1?12:2440;
            for(int n=first;n<=last;n++){values.add(n);labels.add(part==1?java.time.Month.of(n).getDisplayName(java.time.format.TextStyle.FULL,new Locale("he")):Integer.toString(n));}
            openReferenceChoice(anchor,labels.toArray(new String[0]),values.indexOf(selected),index->{
                int n=values.get(index);LocalDate chosen=part==0?d.withDayOfMonth(n):part==1?d.withMonth(n):d.withYear(n);result.accept(chosen.toString());
            });
        }
    }
    private void switchDateMode(boolean dates){
        if(dateMode==dates)return;
        dateMode=dates;
        renderSearchFormFields();
    }
    private void selectSearchSort(int index){
        if(index<0||index>=SORTS.length||SORTS[index].equals(sort))return;
        sort=SORTS[index];offset=0;epoch++;
        host.getSharedPreferences("native_search",0).edit().putString("sort",sort).apply();
        if(searchSortButton!=null)searchSortButton.setText(SORT_LABELS[index]);refresh();
    }
    private void showSourceDetails(){
        searchSourcesExpanded=!searchSourcesExpanded;
        renderSearchSourceDetails();
    }
    /** Restore the original inline source disclosure, without opening
     * another dialog or constructing rows when the disclosure is closed. */
    private void renderSearchSourceDetails(){
        if(sourceDetailsButton==null||searchSourcePanel==null)return;
        ArrayList<JSONObject> visible=new ArrayList<>();
        for(int i=0;i<sourceDetails.length();i++){
            JSONObject source=sourceDetails.optJSONObject(i);
            if(source!=null&&!"disabled".equals(source.optString("status")))visible.add(source);
        }
        sourceDetailsButton.setVisibility(visible.isEmpty()?View.GONE:View.VISIBLE);
        plainDisclosureState(sourceDetailsButton,searchSourcesExpanded);
        boolean expanded=searchSourcesExpanded&&!visible.isEmpty();
        searchSourcePanel.setVisibility(expanded?View.VISIBLE:View.GONE);
        if(!expanded){searchSourcePanel.removeAllViews();shownSearchSources="";return;}
        String signature=visible.toString();
        if(signature.equals(shownSearchSources))return;
        shownSearchSources=signature;searchSourcePanel.removeAllViews();
        for(JSONObject source:visible){
            LinearLayout entry=column();entry.setBackground(gradient(surface,surface,border,10));entry.setPadding(dp(10),dp(8),dp(10),dp(8));
            LinearLayout heading=row();
            heading.addView(text(source.optString("id").startsWith("site:")?displaySource(source.optString("id")):source.optString("label",sourceLabel(source.optString("id"))),15,true),new LinearLayout.LayoutParams(0,-2,1));
            if(source.has("count"))heading.addView(caption(AppText.format(AppText.song_count_many,source.optInt("count"))));
            lineGap(entry,heading,4);
            String status=SourceRepository.DATE_LIMIT.equals(source.optString("message"))?SourceRepository.DATE_LIMIT:recordedStatus(source,false);
            if(!status.isEmpty()&&!AppText.sources_available.equals(status))help(entry,status);
            lineGap(searchSourcePanel,entry,6);
        }
    }
    private void updateSearchAction(boolean searching,boolean sizes,boolean busy){
        canStopSearch=searching||sizes;
        String label=searching?AppText.search_stop:sizes?AppText.search_stop_sizes:AppText.search_start;
        if(!label.contentEquals(searchStart.getText())||searchStart.getCompoundDrawablesRelative()[0]==null){
            searchStart.setText(label);
            android.graphics.drawable.Drawable[] icons=searchStart.getCompoundDrawablesRelative();
            searchStart.setCompoundDrawablesRelative(tintedIcon(canStopSearch?R.drawable.action_clear:R.drawable.nav_search,primaryInk,18),null,icons[2],null);
        }
        searchStart.setEnabled(canStopSearch||!busy);
    }
    private void startSearch(){
        if(busy)return;
        try{
            JSONObject payload=dateMode?obj("mode","dates","dateFrom",dateFrom,"dateTo",dateTo,
                    "includeUncertainBotMonths",false):obj("mode","name","query",searchText);
            SongSearch.parseRequest(payload);resultHebrew=hebrew;restoreSearchPosition=false;clearingSearch=false;loadingReplacementPage=false;restoredSearch=true;offset=0;epoch++;selected.clear();alternateChoices.clear();alternateLabels.clear();alternateSequences.clear();rows=new JSONArray();total=0;displayedResultCount=0;busy=true;applyRows();updateSearchAction(true,false,true);
            if(searchStatus!=null){searchStatus.setText(AppText.search_music_search_notice);searchStatus.setVisibility(View.VISIBLE);}
            ((android.view.inputmethod.InputMethodManager)host.getSystemService(Context.INPUT_METHOD_SERVICE)).hideSoftInputFromWindow(root.getWindowToken(),0);
            if(queryField!=null)queryField.clearFocus();
            host.nativeCommand("searchSongs",payload);
        }catch(Exception e){message(SyncWorker.friendly(e),true);}
    }
    private void clearNameSearch(){
        clearingSearch=true;loadingReplacementPage=false;restoredSearch=true;scrollPageAfterLoad=false;pageLoading=false;
        offset=0;total=0;epoch++;selected.clear();alternateChoices.clear();alternateLabels.clear();alternateSequences.clear();requestKey="";rows=new JSONArray();sourceDetails=new JSONArray();displayedResultCount=0;
        if(searchStatus!=null){searchStatus.setText("");searchStatus.setVisibility(View.GONE);}
        searchSourcesExpanded=false;renderSearchSourceDetails();
        if(searchResultSummary!=null){searchResultSummary.setText("");searchResultSummary.setVisibility(View.GONE);}
        applyRows();command("clearSearch");
    }
    private void clearSearchSelection(){selected.clear();alternateChoices.clear();alternateLabels.clear();alternateSequences.clear();if(adapter!=null)adapter.notifyDataSetChanged();applyRows();}
    private void selectDisplayedResults(){
        for(int i=0;i<rows.length()&&selected.size()<DownloadSelection.MAX_IDS;i++){
            JSONObject item=rows.optJSONObject(i);
            if(item==null||!item.optBoolean("selectionEligible"))continue;
            String representative=item.optString("id"),id=alternateChoices.getOrDefault(representative,representative);
            if(!selected.containsKey(id))selected.put(id,alternateSequences.getOrDefault(representative,item.optLong("handledSequence")));
        }
        applyRows();
    }
    private void downloadAllSearch(){
        if(requestKey.isEmpty()||total<=0||busy||!connected)return;
        JSONArray replacements=new JSONArray();
        for(Map.Entry<String,String> choice:alternateChoices.entrySet())
            replacements.put(obj("representative",choice.getKey(),"id",choice.getValue()));
        JSONObject payload=obj("requestKey",requestKey,"alternatives",replacements);
        confirm(AppText.search_confirm_all,
                ()->host.nativeCommand("downloadAllSearch",payload));
    }
    private void downloadSelected(){
        if(selected.isEmpty()||requestKey.isEmpty()||!connected||busy)return;
        final JSONObject payload=obj("ids",new JSONArray(selected.keySet()),"requestKey",requestKey);
        confirm(AppText.format(AppText.search_confirm_selected,selected.size()),()->host.nativeCommand("downloadSearchSelected",payload));
    }
    private void buildLibrary(){
        LinearLayout hero=row(),copy=column();hero.setContentDescription(AppText.library_files_panel_aria_label);
        card(hero);hero.setPadding(dp(20),dp(20),dp(20),dp(20));
        hero.setBackground(gradient(mintSoft,surface,border,20));
        libraryCount=text(librarySummaryRevision>=0&&librarySummaryRevision==Store.uiRevision()?String.format(Locale.US,"%,d",librarySummaryCount):"…",32,true);libraryCount.setTextColor(mint);lineGap(copy,libraryCount,2);
        TextView libraryTitle=text(AppText.library_files_panel,15,false);lineGap(copy,libraryTitle,10);
        allSongsBar=rail(copy,mint,AppText.graphic_song_comparison);
        LinearLayout month=row();libraryMonth=caption(AppText.home_span_3);libraryMonthValue=text("0",13,true);
        month.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);month.addView(libraryMonth,new LinearLayout.LayoutParams(-2,-2));LinearLayout.LayoutParams monthSlot=new LinearLayout.LayoutParams(-2,-2);monthSlot.setMarginStart(dp(8));month.addView(libraryMonthValue,monthSlot);
        copy.addView(month);libraryComparison=rail(copy,mint,AppText.graphic_song_comparison);
        hero.addView(copy,new LinearLayout.LayoutParams(0,-2,1));
        hero.addView(stateArt(R.drawable.nav_library,layoutWidth()<=390?64:80,68,muted,36));
        // The filter belongs to the list it filters; do not leave it
        // floating alone in the middle of the other desktop overview column.
        hero.setTag("library-summary-card");lineGap(body,hero,14);
        LinearLayout results=column();card(results);results.setTag("library-results-card");
        graphicHeading(results,AppText.library_files_panel,R.drawable.entry_time,false);
        filterField(results,AppText.library_find);line(body,results);
        buildList(results);
    }
    private void libraryNote(LinearLayout footer){
        LinearLayout note=column();
        card(note);
        TextView noteText=caption(AppText.library_files_panel_2);noteText.setGravity(Gravity.CENTER);noteText.setTextAlignment(View.TEXT_ALIGNMENT_CENTER);noteText.setPadding(dp(8),dp(3),dp(8),dp(3));lineGap(note,noteText,10);
        LinearLayout actions=row();
        libraryScanButton=button(libraryScanning?AppText.scan_stop:AppText.library_index,()->command(libraryScanning?"stopLibraryScan":"indexFolder"));
        libraryResetButton=button(AppText.library_reset,()->command("resetLibrary"));
        libraryScanButton.setTag("library-scan-button");libraryScanButton.setEnabled(libraryScanning||!busy);libraryResetButton.setEnabled(!busy);
        actions.setPadding(dp(8),0,dp(8),0);weighted(actions,libraryScanButton);weighted(actions,libraryResetButton);
        line(note,actions);
        libraryScanStatus=caption("");libraryScanStatus.setTag("library-scan-status");libraryScanStatus.setGravity(Gravity.CENTER);libraryScanStatus.setTextAlignment(View.TEXT_ALIGNMENT_CENTER);libraryScanStatus.setVisibility(View.GONE);lineGap(note,libraryScanStatus,0);
        line(footer,note);
    }
    private void buildJournal(){
        LinearLayout panel=column();
        card(panel);
        line(body,panel);
        // Explicitly requested label above the three journal filters.
        LinearLayout kindHeading=row();TextView journalType=text(AppText.journal_activity_log_panel_aria_label,19,true);
        journalType.setTag("journal-type-heading");ImageView kindIcon=new ImageView(host);kindIcon.setScaleType(ImageView.ScaleType.CENTER);kindIcon.setImageDrawable(tintedIcon(R.drawable.nav_journal,accent,20));kindIcon.setBackground(gradient(accentSoft,raised,border,10));LinearLayout.LayoutParams kindSlot=new LinearLayout.LayoutParams(dp(34),dp(34));kindSlot.setMarginEnd(dp(8));kindHeading.addView(kindIcon,kindSlot);kindHeading.addView(journalType,new LinearLayout.LayoutParams(0,-2,1));lineGap(panel,kindHeading,10);
        LinearLayout tabs=row();tabs.setTag("journal-kind-tabs");tabs.setContentDescription(AppText.journal_activity_log_panel_aria_label);
        String[][] entries={{"duplicates",AppText.journal_duplicates},{"failures",AppText.journal_failed},{"filtered",AppText.journal_blocked}};
        for(String[] entry:entries){
            String k=entry[0];
            Button button=button(entry[1],()->{
                if(k.equals(journal))return;
                journal=k;offset=0;epoch++;
                for(int n=0;n<tabs.getChildCount();n++){
                    Button tab=(Button)tabs.getChildAt(n);boolean current=entries[n][0].equals(journal);
                    styleButton(tab,current?accentSoft:control,current?accent:foreground,true);tab.setTypeface(Typeface.DEFAULT_BOLD);tab.setSelected(current);
                }
                TextView heading=panel.findViewWithTag("graphic-panel-title");
                if(heading!=null)heading.setText("duplicates".equals(k)?AppText.journal_duplicates_title:"failures".equals(k)?AppText.journal_failures_title:AppText.journal_filtered_title);
                TextView detail=panel.findViewWithTag("journal-help-content");
                Button disclosure=panel.findViewWithTag("journal-help-trigger");
                if(detail!=null){detail.setText("duplicates".equals(k)?AppText.journal_activity_log_intro:"failures".equals(k)?AppText.journal_activity_log:AppText.journal_activity_log_2);detail.setVisibility(View.GONE);}
                if(disclosure!=null)inlineDisclosureState(disclosure,false,muted);
                // Keep the actual form and scrolling container attached. Old rows
                // are hidden, not relabelled as a different kind of journal event.
                beginReplacementPage();refresh();
            });
            if(k.equals(journal))styleButton(button,accentSoft,accent,true);
            button.setTypeface(Typeface.DEFAULT_BOLD);button.setSelected(k.equals(journal));button.setMinimumHeight(dp(40));button.setMinHeight(dp(40));button.setPadding(dp(6),dp(3),dp(6),dp(3));button.setTextSize(sp(14));
            weighted(tabs,button);
        }
        lineGap(panel,tabs,14);
        boolean duplicates="duplicates".equals(journal),failures="failures".equals(journal);
        LinearLayout journalHeading=row();journalHeading.setTag("graphic-panel-heading");TextView journalTitle=text(duplicates?AppText.journal_duplicates_title:failures?AppText.journal_failures_title:AppText.journal_filtered_title,16,true);journalTitle.setTag("graphic-panel-title");screenCount=countBadge();journalHeading.addView(adaptivePair(journalTitle,screenCount,false,0,0,"heading-title-count"),new LinearLayout.LayoutParams(0,-2,1));lineGap(panel,journalHeading,8);
        String explanation=duplicates?AppText.journal_activity_log_intro:failures?AppText.journal_activity_log:AppText.journal_activity_log_2;
        TextView detail=caption(explanation);
        detail.setTag("journal-help-content");
        Button disclose=button(AppText.journal_activity_log_panel,()->{});
        disclose.setTag("journal-help-trigger");
        disclose.setTextSize(sp(14));
        styleButton(disclose,Color.TRANSPARENT,muted,false);
        inlineDisclosureState(disclose,false,muted);
        disclose.setOnClickListener(v->{
            boolean expanded=detail.getVisibility()!=View.VISIBLE;
            detail.setVisibility(expanded?View.VISIBLE:View.GONE);
            inlineDisclosureState(disclose,expanded,muted);
        });
        addInlineDisclosure(panel,disclose,0);line(panel,detail);detail.setVisibility(View.GONE);
        filterField(panel,AppText.journal_query_placeholder);
        buildList(panel);
    }
    private TextView countBadge(){
        TextView badge=caption("journal".equals(screen)?AppText.journal_activity_log_count:AppText.home_catalog_count);
        badge.setTag("graphic-panel-count");badge.setTextColor(accent);
        badge.setBackground(bg(accentSoft,false));
        badge.setPadding(dp(8),dp(5),dp(8),dp(5));
        return badge;
    }
    private void filterField(LinearLayout parent,String hint){
        LinearLayout controls=row();
        controls.setTag("library".equals(screen)?"library-filter-field":"journal-filter-field");
        controls.setBackground(bg(control,true));
        EditText input=edit(filter,false);
        input.setBackgroundColor(Color.TRANSPARENT);
        input.setMinHeight(dp(46));
        input.setSingleLine(true);
        input.setHint(hint);
        if("journal".equals(screen))input.setContentDescription(AppText.journal_query_label);
        input.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
        input.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(256)});
        final String owner=screen;
        Runnable apply=()->{
            if(filterDebounce!=null){handler.removeCallbacks(filterDebounce);filterDebounce=null;}
            if(!input.isAttachedToWindow()||!owner.equals(screen))return;
            String query=input.getText().toString().trim();
            if(query.equals(filter))return;
            filter=query;offset=0;epoch++;refresh();
        };
        // Reference 1.0.38 filtered Library/Journal while typing.
        // One short, cancellable debounce; no idle worker or polling.
        input.addTextChangedListener(new android.text.TextWatcher(){
            public void beforeTextChanged(CharSequence s,int start,int count,int after){}
            public void onTextChanged(CharSequence s,int start,int before,int count){
                if(filterDebounce!=null)handler.removeCallbacks(filterDebounce);
                filterDebounce=apply;handler.postDelayed(apply,250);
            }
            public void afterTextChanged(android.text.Editable e){}
        });
        input.setOnEditorActionListener((v,action,event)->{
            boolean enter=event!=null&&event.getKeyCode()==android.view.KeyEvent.KEYCODE_ENTER;
            if(action!=android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH&&!enter)return false;
            if(!enter||event.getAction()==android.view.KeyEvent.ACTION_DOWN)apply.run();
            return true;
        });
        ImageButton run=new ImageButton(host);run.setContentDescription(AppText.journal_filter);run.setImageDrawable(tintedIcon(R.drawable.nav_search,muted,20));
        run.setScaleType(ImageView.ScaleType.CENTER);run.setPadding(0,0,0,0);
        run.setOnClickListener(v->apply.run());run.setBackgroundColor(Color.TRANSPARENT);
        controls.addView(run,new LinearLayout.LayoutParams(dp(44),dp(48)));controls.addView(input,new LinearLayout.LayoutParams(0,-2,1));
        clearTextButton(controls,input,apply);lineGap(parent,controls,12);
    }
    private void clearTextButton(LinearLayout container,EditText input,Runnable afterClear){
        ImageButton clear=new ImageButton(host,null,0);
        clear.setContentDescription(AppText.search_clear);
        clear.setPadding(0,0,0,0);clear.setImageDrawable(tintedIcon(R.drawable.action_clear,muted,18));
        clear.setScaleType(ImageView.ScaleType.CENTER);
        clear.setOnClickListener(v->{input.setText("");if(afterClear!=null)afterClear.run();});
        clear.setTag("clear-search-text");clear.setVisibility(input.length()==0?View.GONE:View.VISIBLE);
        container.addView(clear,new LinearLayout.LayoutParams(dp(44),dp(44)));
        input.addTextChangedListener(new android.text.TextWatcher(){
            public void beforeTextChanged(CharSequence s,int start,int count,int after){}
            public void onTextChanged(CharSequence s,int start,int before,int count){clear.setVisibility(s.length()==0?View.GONE:View.VISIBLE);}
            public void afterTextChanged(android.text.Editable value){}
        });
    }
    private LinearLayout scrollContent(){
        screenScroll=new DesktopScrollView(host){
            @Override protected void onMeasure(int w,int h){
                // The real body height includes keyboard, split-window and inset changes.
                screenViewportHeight=MeasureSpec.getMode(h)==MeasureSpec.UNSPECIFIED?0:MeasureSpec.getSize(h);
                super.onMeasure(w,h);
            }
        };screenScroll.setTag("screen-scroll");screenScroll.setId(R.id.native_screen_scroll);
        // The scroll container stays a focus sink for keyboard and wheel
        // routing, but must never paint Android's full-view focus overlay.
        // On a short settings page the actual content covers the viewport.
        screenScroll.setFillViewport("settings".equals(screen)||"sources".equals(screen));
        screenScroll.setBackgroundColor(background);
        screenScroll.setVerticalScrollBarEnabled(RuntimePlatform.isDesktopRuntime());
        LinearLayout content=column();content.setTag("scroll-content");
        content.setBackgroundColor(background);
        content.setDefaultFocusHighlightEnabled(false);
        content.setPadding(screenGutter,dp("home".equals(screen)?(layoutWidth()>=760?16:12):0),screenGutter,dp(12));content.setFocusableInTouchMode(true);
        screenScroll.addView(content,new ScrollView.LayoutParams(-1,-2));body.addView(screenScroll,new LinearLayout.LayoutParams(-1,-1));
        if(header.getParent() instanceof ViewGroup)((ViewGroup)header.getParent()).removeView(header);
        content.addView(header,new LinearLayout.LayoutParams(-1,-2));return content;
    }
    /** Android desktop bridges may deliver wheel events as pointer, position,
     * rotary, or coordinate-less generic motion. Route the actual event to a
     * visible native scrolling ancestor, without converting normal drags. */
    boolean dispatchWheel(android.view.MotionEvent event){
        if(!active||screenScroll==null)return false;
        int action=event.getActionMasked();
        boolean pointer=event.isFromSource(android.view.InputDevice.SOURCE_CLASS_POINTER);
        boolean pad=event.isFromSource(android.view.InputDevice.SOURCE_TOUCHPAD);
        boolean rawPair=event.getPointerCount()==2&&DesktopScrollView.rawTwoFingerSource(event,RuntimePlatform.isDesktopRuntime());
        int x=Math.round(event.getX()),y=Math.round(event.getY());
        boolean usable=Float.isFinite(event.getX())&&Float.isFinite(event.getY())&&(x!=0||y!=0)&&pointInside(frame,x,y);
        if(modalShowing()){touchpadMotion.reset();lastWheelTarget.clear();return false;}
        boolean positionEvent=usable&&(pointer||rawPair)&&!pad;
        if(positionEvent&&pointer&&(action==android.view.MotionEvent.ACTION_HOVER_MOVE
                ||action==android.view.MotionEvent.ACTION_HOVER_ENTER||action==android.view.MotionEvent.ACTION_DOWN
                ||action==android.view.MotionEvent.ACTION_MOVE||action==android.view.MotionEvent.ACTION_SCROLL)){
            if(pointInside(body,x,y)){lastPointerX=x;lastPointerY=y;}
            else{lastPointerX=lastPointerY=Integer.MIN_VALUE;lastWheelTarget.clear();touchpadMotion.reset();}
        }
        // A real pointer chooses exactly one innermost scroll surface.
        // At its edge, only an enclosing surface may continue the scroll;
        // never move the sibling pane that received a previous gesture.
        ScrollView target=null;
        if(positionEvent){
            if(!pointInside(body,x,y))return false;
            target=wheelTargetAt(frame,x,y);
        }else{
            // Precision/position bridges can report pad-local or no coordinates.
            if(pointInside(body,lastPointerX,lastPointerY))target=wheelTargetAt(frame,lastPointerX,lastPointerY);
            if(target==null){
                ScrollView previous=lastWheelTarget.get();
                if(previous!=null&&previous.isAttachedToWindow()&&previous.isShown())target=previous;
            }
            if(target==null){
                for(View v=host.getCurrentFocus();v!=null;v=v.getParent() instanceof View?(View)v.getParent():null)
                    if(v instanceof ScrollView&&v.isAttachedToWindow()&&v.isShown()){target=(ScrollView)v;break;}
            }
            if(target==null||target==screenScroll&&!screenScroll.canScrollVertically(1)&&!screenScroll.canScrollVertically(-1)){
                // With no usable pointer or prior target, a split screen can
                // have a fixed outer viewport but independently scrollable panes.
                if(resultsPaneScroll!=null&&resultsPaneScroll.isShown()&&(resultsPaneScroll.canScrollVertically(1)||resultsPaneScroll.canScrollVertically(-1)))target=resultsPaneScroll;
                else if(controlsPaneScroll!=null&&controlsPaneScroll.isShown()&&(controlsPaneScroll.canScrollVertically(1)||controlsPaneScroll.canScrollVertically(-1)))target=controlsPaneScroll;
                else target=screenScroll;
            }
        }
        if(target==null)return false;
        ScrollView previous=lastWheelTarget.get();
        if(previous!=target)touchpadMotion.clearFraction();
        int delta=touchpadMotion.pixels(host,event);
        if(!touchpadMotion.recognized())return false;
        lastWheelTarget=new java.lang.ref.WeakReference<>(target);
        boolean moved=false;
        if(delta!=0){
            for(View v=target;v!=null;v=v.getParent() instanceof View?(View)v.getParent():null){
                if(v instanceof ScrollView&&DesktopScrollView.move(v,delta)){moved=true;break;}
            }
        }
        if(RuntimePlatform.isGesher()&&gesherScrollDiagnostics++<80)
            android.util.Log.d("MusicUpdaterInput","scroll source="+event.getSource()+" action="+action+" pointers="+event.getPointerCount()+" delta="+delta+" handled="+moved);
        // Consume subpixel and clamped events too. The same event must not be
        // rounded or routed again by ViewGroup or a different scrolling pane.
        return true;
    }
    private ScrollView wheelTargetAt(View view,int x,int y){
        if(!pointInside(view,x,y))return null;
        if(view instanceof ViewGroup){
            ViewGroup group=(ViewGroup)view;
            for(int i=group.getChildCount()-1;i>=0;i--){
                ScrollView found=wheelTargetAt(group.getChildAt(i),x,y);
                if(found!=null)return found;
            }
        }
        return view instanceof ScrollView?(ScrollView)view:null;
    }
    private boolean modalShowing(){
        return referenceChoice!=null&&referenceChoice.isShowing()
                ||reviewDialog!=null&&reviewDialog.isShowing()
                ||alternativesDialog!=null&&alternativesDialog.isShowing()
                ||schedulePicker!=null&&schedulePicker.isShowing();
    }
    boolean dispatchPageKey(android.view.KeyEvent event){
        if(!active||screenScroll==null||modalShowing()||event.getAction()!=android.view.KeyEvent.ACTION_DOWN
                ||host.getCurrentFocus() instanceof EditText)return false;
        int key=event.getKeyCode();
        if(key!=android.view.KeyEvent.KEYCODE_PAGE_UP&&key!=android.view.KeyEvent.KEYCODE_PAGE_DOWN)return false;
        int amount=Math.max(dp(48),screenScroll.getHeight()-dp(56));
        return scrollFocusedOrPrimary(key==android.view.KeyEvent.KEYCODE_PAGE_UP?-amount:amount);
    }
    private boolean moveWheelTarget(View view,int delta){
        if(!(view instanceof ScrollView)||!DesktopScrollView.move(view,delta))return false;
        lastWheelTarget=new java.lang.ref.WeakReference<>((ScrollView)view);
        return true;
    }
    private boolean scrollFocusedOrPrimary(int delta){
        for(View v=host.getCurrentFocus();v!=null;v=v.getParent() instanceof View?(View)v.getParent():null)
            if(moveWheelTarget(v,delta))return true;
        if(moveWheelTarget(screenScroll,delta))return true;
        if(moveWheelTarget(resultsPaneScroll,delta))return true;
        return scrollFirstVisible(screenScroll,delta);
    }
    private boolean scrollFirstVisible(View view,int delta){
        if(view==null||!view.isShown())return false;
        if(moveWheelTarget(view,delta))return true;
        if(view instanceof ViewGroup){
            ViewGroup group=(ViewGroup)view;
            for(int i=0;i<group.getChildCount();i++)
                if(scrollFirstVisible(group.getChildAt(i),delta))return true;
        }
        return false;
    }
    private boolean pointInside(View view,int x,int y){
        if(view==null||!view.isShown())return false;
        android.graphics.Rect visible=new android.graphics.Rect();
        return view.getGlobalVisibleRect(visible)&&visible.contains(x,y);
    }
    private void scrollTo(View target){
        if(target==null)return;
        ScrollView scroller=null;
        for(View v=target;v.getParent() instanceof View;){
            v=(View)v.getParent();if(v instanceof ScrollView){scroller=(ScrollView)v;break;}
        }
        if(scroller==null)return;
        final ScrollView pane=scroller;
        pane.post(()->{
            if(!pane.isAttachedToWindow()||!target.isAttachedToWindow())return;
            android.graphics.Rect rect=new android.graphics.Rect(0,0,target.getWidth(),target.getHeight());
            pane.offsetDescendantRectToMyCoords(target,rect);
            if(pane instanceof DesktopScrollView)((DesktopScrollView)pane).clearRetainedScroll();
            pane.scrollTo(0,rect.top);
        });
    }
    /** Native counterpart of the 1.0.38 desktop layout. The Home catalog
     * stretches to its overview; the Search panes share a real viewport height.
     * The outer screen remains scrollable on short windows. No WebView or
     * unbounded database page is introduced. */
    private final class ReferenceColumns extends LinearLayout {
        final LinearLayout controls,results;
        final boolean home;
        ReferenceColumns(LinearLayout controls,LinearLayout results,boolean home){
            super(host);this.controls=controls;this.results=results;this.home=home;
            setOrientation(HORIZONTAL);setLayoutDirection(View.LAYOUT_DIRECTION_RTL);setGravity(Gravity.TOP);
            setTag(home?"wide-home-columns":"wide-search-columns");
            if(!home&&controls.getChildCount()==1){
                // Stretch the search card itself, not only the transparent wrapper.
                controls.getChildAt(0).setLayoutParams(new LinearLayout.LayoutParams(-1,-2,1));
            }
            View first=home?controls:pane(controls,"wide-search-controls-scroll");
            if(!home)controlsPaneScroll=(ScrollView)first;
            resultsPaneScroll=pane(results,"wide-results-scroll");
            LinearLayout.LayoutParams right=new LinearLayout.LayoutParams(0,-1,1);right.setMarginEnd(wideGap());
            addView(first,right);addView(resultsPaneScroll,new LinearLayout.LayoutParams(0,-1,1));
        }
        @Override protected void onMeasure(int width,int height){
            int available=Math.max(2,MeasureSpec.getSize(width)-getPaddingLeft()-getPaddingRight()-wideGap());
            int target;
            int columnWidth=MeasureSpec.makeMeasureSpec(Math.max(1,available/2),MeasureSpec.EXACTLY);
            int natural=MeasureSpec.makeMeasureSpec(0,MeasureSpec.UNSPECIFIED);
            LinearLayout.LayoutParams first=(LinearLayout.LayoutParams)getChildAt(0).getLayoutParams();
            LinearLayout.LayoutParams second=(LinearLayout.LayoutParams)getChildAt(1).getLayoutParams();
            first.height=-1;second.height=-1;
            int viewport=screenViewportHeight+nav.getMeasuredHeight();
            boolean shortSearch=!home&&screenViewportHeight>0&&viewport<=dp(460);
            if(home){
                controls.measure(columnWidth,natural);
                target=Math.max(dp(210),controls.getMeasuredHeight());
            }else if(shortSearch){
                // 1.0.38 short-landscape rule: the form expands naturally and
                // the result pane remains bounded. No forced shared height or
                // dead space when a desktop window or keyboard reduces height.
                controls.measure(columnWidth,natural);
                results.measure(columnWidth,natural);
                first.height=Math.max(1,controls.getMeasuredHeight());
                second.height=Math.max(dp(80),Math.min(results.getMeasuredHeight(),Math.max(dp(80),Math.round(viewport*.70f))));
                target=Math.max(first.height,second.height);
            }else{
                int heading=header.getVisibility()==View.GONE?0:header.getMeasuredHeight();
                target=Math.max(dp(210),screenViewportHeight-heading-dp(12));
            }
            super.onMeasure(width,MeasureSpec.makeMeasureSpec(target,MeasureSpec.EXACTLY));
        }
    }
    private ScrollView pane(LinearLayout content,String tag){
        ScrollView pane=new DesktopScrollView(host);
        pane.setTag(tag);pane.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        pane.setId("wide-search-controls-scroll".equals(tag)?R.id.native_search_controls_scroll:R.id.native_results_scroll);
        pane.setFillViewport(true);pane.setVerticalScrollBarEnabled(true);
        pane.setDefaultFocusHighlightEnabled(false);
        pane.setNestedScrollingEnabled(true);
        pane.addView(content,new ScrollView.LayoutParams(-1,-2));return pane;
    }
    private void buildList(){buildList(null);}
    private void buildList(LinearLayout resultPanel){
        LinearLayout controls=column();
        while(body.getChildCount()>0){View child=body.getChildAt(0);ViewGroup.LayoutParams lp=child.getLayoutParams();body.removeViewAt(0);controls.addView(child,lp);}
        boolean twoColumns=resultPanel!=null&&resultPanel.getParent()==null&&layoutWidth()>=760&&("search".equals(screen)||"home".equals(screen));
        LinearLayout content=scrollContent();
        if(twoColumns){
            if("home".equals(screen)&&controls.getChildCount()>0){
                View topbar=controls.getChildAt(0);controls.removeViewAt(0);
                topbar.setTag("wide-home-topbar");lineGap(content,topbar,4);
            }
            ReferenceColumns columns=new ReferenceColumns(controls,resultPanel,"home".equals(screen));
            lineGap(content,columns,0);
        }else{
            content.addView(controls,new LinearLayout.LayoutParams(-1,-2));
            if(resultPanel!=null&&resultPanel.getParent()==null)lineGap(controls,resultPanel,12);
        }
        LinearLayout destination=resultPanel==null?controls:resultPanel;pageAnchor=destination;
        if("search".equals(screen)){searchScroll=resultsPaneScroll==null?screenScroll:resultsPaneScroll;searchResultsPanel=destination;}
        previous=resultLink(AppText.results_previous,()->page(-resultPageSize()));
        next=resultLink(AppText.results_more,()->page(resultPageSize()));
        previous.setTag("results-previous");next.setTag("results-more");
        pageLabel=caption("");pageLabel.setTag("results-loading");pageLabel.setGravity(Gravity.CENTER);
        lineGap(destination,previous,0);lineGap(destination,pageLabel,0);
        homeEmpty=emptyResults(emptyLabel());lineGap(destination,homeEmpty,0);
        // One scrolling surface with viewport-aware bounded search and library pages; other screens 40.
        // No database materialization beyond the existing bounded page.
        list=new ListView(host){
            @Override public boolean dispatchGenericMotionEvent(android.view.MotionEvent event){
                if(DesktopScrollView.wheelDistance(host,event)!=0)return false;
                return super.dispatchGenericMotionEvent(event);
            }
            private int measuredWidth=-1,measuredRevision=-1,measuredPageHeight;
            private RowAdapter measuredAdapter;
            @Override protected void onMeasure(int width,int height){
                // Only one bounded page is measured; the parent owns scrolling.
                // Use the actual width so wrapping and the final row are counted.
                RowAdapter current=adapter;
                int inner=MeasureSpec.getSize(width)-getPaddingLeft()-getPaddingRight();
                if(current==null||inner<=0){super.onMeasure(width,height);return;}
                if(current!=measuredAdapter||inner!=measuredWidth||current.measureRevision!=measuredRevision){
                    int rowWidth=MeasureSpec.makeMeasureSpec(inner,MeasureSpec.EXACTLY);
                    int total=getPaddingTop()+getPaddingBottom();
                    View measuredRow=null;
                    for(int position=0;position<current.getCount();position++){
                        measuredRow=current.getView(position,measuredRow,this);
                        measuredRow.measure(rowWidth,MeasureSpec.makeMeasureSpec(0,MeasureSpec.UNSPECIFIED));
                        total+=measuredRow.getMeasuredHeight();
                        if(position>0)total+=getDividerHeight();
                    }
                    measuredAdapter=current;measuredWidth=inner;measuredRevision=current.measureRevision;
                    measuredPageHeight=total;
                }
                super.onMeasure(width,MeasureSpec.makeMeasureSpec(measuredPageHeight,MeasureSpec.EXACTLY));
            }
        };
        list.setTag("bounded-results-list");list.setBackgroundColor(Color.TRANSPARENT);
        list.setDivider(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));list.setDividerHeight(dp(6));
        list.setSelector(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
        list.setCacheColorHint(Color.TRANSPARENT);list.setItemsCanFocus(true);list.setVerticalScrollBarEnabled(false);list.setNestedScrollingEnabled(false);
        list.setClipToPadding(false);list.setPadding(0,0,0,dp(6));
        adapter=new RowAdapter();list.setAdapter(adapter);destination.addView(list,new LinearLayout.LayoutParams(-1,-2));lineGap(destination,next,8);
        if("search".equals(screen))buildSavedLists(twoColumns?controls:content);
        if("library".equals(screen))libraryNote(content);
        content.requestFocus();applyRows();
    }
    private String emptyLabel(){
        switch(screen){
            case "home":return AppText.home_catalog_empty+"\n"+AppText.home_catalog_empty_hint;
            case "library":return filter.isEmpty()?AppText.library_library_3+"\n"+AppText.library_library_6:AppText.library_library_2+"\n"+AppText.library_library_5;
            case "journal":
                if(!filter.isEmpty())return AppText.journal_activity_log_5+"\n"+AppText.journal_activity_log_10;
                if("failures".equals(journal))return AppText.journal_activity_log_6+"\n"+AppText.journal_activity_log_11;
                if("filtered".equals(journal))return AppText.journal_activity_log_7+"\n"+AppText.journal_activity_log_12;
                return AppText.journal_activity_log_8+"\n"+AppText.journal_activity_log_13;
            default:return requestKey.isEmpty()?AppText.search_music_search_11+"\n"+AppText.search_music_search_16:AppText.search_music_search_14+"\n"+AppText.search_music_search_18;
        }
    }
    private final class EmptyState extends LinearLayout {
        final TextView headline,description;
        EmptyState(String label){
            super(host);setOrientation(VERTICAL);setGravity(Gravity.CENTER_HORIZONTAL);setPadding(dp(18),dp(26),dp(18),dp(26));
            setBackground(gradient(surface,surface,border,18));
            ImageView symbol=new ImageView(host);int icon="journal".equals(screen)?("duplicates".equals(journal)?R.drawable.entry_shield:R.drawable.entry_info):"home".equals(screen)?R.drawable.track_note:NAV_ICONS[Arrays.asList(TABS).indexOf(screen)];
            if("home".equals(screen))symbol.setTag("home-empty-symbol");
            symbol.setScaleType(ImageView.ScaleType.CENTER);symbol.setImageResource(icon);symbol.setImageTintList(android.content.res.ColorStateList.valueOf(accent));symbol.setBackground(gradient(accentSoft,accentSoft,0,14));symbol.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            LinearLayout.LayoutParams art=new LinearLayout.LayoutParams(dp(54),dp(54));art.bottomMargin=dp(16);addView(symbol,art);
            headline=text("",17,true);headline.setGravity(Gravity.CENTER);lineGap(this,headline,8);
            description=text("",16,false);description.setTextColor(muted);description.setGravity(Gravity.CENTER);description.setLineSpacing(dp(4),1.18f);lineGap(this,description,0);
            setText(label);
        }
        void setText(String label){String[] lines=label.split("\\n",2);textIfChanged(headline,lines[0]);textIfChanged(description,lines.length>1?lines[1]:"");description.setVisibility(lines.length>1?View.VISIBLE:View.GONE);}
    }
    private EmptyState emptyResults(String label){return new EmptyState(label);}
    private void preserveVisibleRow(View anchor){
        ScrollView scroll=null;for(View v=anchor;v.getParent() instanceof View;){v=(View)v.getParent();if(v instanceof ScrollView){scroll=(ScrollView)v;break;}}
        if(scroll==null||!anchor.isAttachedToWindow()||!anchor.getGlobalVisibleRect(new android.graphics.Rect()))return;
        final ScrollView target=scroll;final int before=target.getScrollY();int[] location=new int[2];anchor.getLocationOnScreen(location);final int y=location[1];
        final android.view.ViewTreeObserver observer=target.getViewTreeObserver();
        observer.addOnPreDrawListener(new android.view.ViewTreeObserver.OnPreDrawListener(){
            public boolean onPreDraw(){
                if(observer.isAlive())observer.removeOnPreDrawListener(this);
                if(anchor.isAttachedToWindow()&&target.isAttachedToWindow()&&target.getScrollY()==before){int[] after=new int[2];anchor.getLocationOnScreen(after);target.scrollBy(0,after[1]-y);}
                return true;
            }
        });
    }
    private void updateSelection(){
        if(searchSelection==null)return;
        boolean hasResults=total>0||!requestKey.isEmpty();
        searchResultActions.setVisibility(hasResults?View.VISIBLE:View.GONE);
        textIfChanged(searchSortButton,SORT_LABELS[Math.max(0,Arrays.asList(SORTS).indexOf(sort))]);
        clearResults.setVisibility(requestKey.isEmpty()?View.GONE:View.VISIBLE);
        searchSelection.setVisibility(total>0?View.VISIBLE:View.GONE);
        textIfChanged(selectedLabel,selected.isEmpty()?AppText.search_selection:selected.size()==1?AppText.search_selection_controls_count_text:AppText.format(AppText.selection_count,selected.size()));
        selectVisible.setEnabled(rows.length()>0||!selected.isEmpty());textIfChanged(selectVisible,selected.isEmpty()?AppText.search_select_visible:AppText.search_clear_selection);
        searchDownloadArea.setVisibility(selected.isEmpty()?View.GONE:View.VISIBLE);
        textIfChanged(searchDownload,AppText.search_download_selected_label);
        updateBulkActions();
    }
    private void updateBulkActions(){
        if(searchDownload==null||downloadAllResults==null)return;
        boolean available=connected&&!busy&&total>0&&!requestKey.isEmpty();
        searchDownload.setEnabled(available&&!selected.isEmpty());
        downloadAllResults.setEnabled(available);
        searchDownload.setCompoundDrawableTintList(ColorStateList.valueOf(available?primaryInk:muted));
        for(Button b:new Button[]{searchDownload,downloadAllResults}){
            b.setAlpha(b.isEnabled()?1f:0.55f);
            if(!b.isEnabled())b.setBackground(gradient(control,control,border,12));
            else if(b==downloadAllResults)styleButton(b,control,accent,true);
            else styleButton(b,accent,primaryInk,false);
        }
        searchDownload.setCompoundDrawableTintList(ColorStateList.valueOf(available?primaryInk:muted));
    }
    private void beginReplacementPage(){
        pageLoading=true;loadingReplacementPage=true;
        if(list!=null)list.setVisibility(View.INVISIBLE);
        if(pageLabel!=null){textIfChanged(pageLabel,AppText.loading);pageLabel.setVisibility(View.VISIBLE);}
        if(previous!=null)previous.setEnabled(false);if(next!=null)next.setEnabled(false);
        keepY(screenScroll,retainedY(screenScroll));keepY(resultsPaneScroll,retainedY(resultsPaneScroll));
    }
    private void page(int delta){int value=Math.max(0,offset+delta);if(pageLoading||value==offset||delta>0&&value>=total)return;offset=value;epoch++;scrollPageAfterLoad=true;beginReplacementPage();refresh();}
    private void applyRows(){
        if(saveResults!=null&&"search".equals(screen))saveResults.setEnabled(canSaveResults());
        int outer=retainedY(screenScroll),results=retainedY(resultsPaneScroll);
        boolean changed=adapter!=null&&adapter.refreshIfChanged()&&list!=null;
        if(changed)list.requestLayout();
        if(loadingReplacementPage&&pageLoading)return;
        if(loadingReplacementPage){loadingReplacementPage=false;if(list!=null)list.setVisibility(View.VISIBLE);changed=true;}
        if(restoreSearchPosition&&!pageLoading&&rows.length()>0&&"search".equals(screen)){
            restoreSearchPosition=false;
            keepY(screenScroll,searchOuterY);
            keepY(resultsPaneScroll,searchResultsY);
            keepY(controlsPaneScroll,searchControlsY);
        }else if(scrollPageAfterLoad&&!pageLoading&&list!=null){
            scrollPageAfterLoad=false;final ListView current=list;
            current.post(()->{if(list==current&&current.isAttachedToWindow()){current.setSelection(0);scrollTo(previous!=null&&offset>0?previous:current);}});
        }else if(changed){keepY(screenScroll,outer);keepY(resultsPaneScroll,results);}
        if(pageLabel!=null)textIfChanged(pageLabel,pageLoading?AppText.loading:"");
        if(previous!=null)previous.setVisibility(offset>0?View.VISIBLE:View.GONE);
        if(next!=null)next.setVisibility(offset+resultPageSize()<total?View.VISIBLE:View.GONE);
        if(previous!=null)previous.setEnabled(!pageLoading&&offset>0);
        if(next!=null)next.setEnabled(!pageLoading&&offset+resultPageSize()<total&&rows.length()>0);
        if(homeEmpty!=null){
            homeEmpty.setText(emptyLabel());
            homeEmpty.setVisibility(!awaitingPage&&rows.length()==0?View.VISIBLE:View.GONE);
        }
        updateResultCount();
        if(pageLabel!=null)pageLabel.setVisibility(pageLoading?View.VISIBLE:View.GONE);
        updateSelection();
    }

    /** Only animate values actually committed by the scan. SQLite writes
     * remain batched; no extra disk transaction or polling per result. */
    private boolean countAnimating(){return active&&scanCounting&&!awaitingPage&&!"search".equals(screen);}
    private void updateResultCount(){
        handler.removeCallbacks(countTick);if(screenCount==null)return;
        screenCount.setVisibility(awaitingPage?View.INVISIBLE:View.VISIBLE);if(awaitingPage)return;
        if(!countAnimating()||total<=displayedResultCount){displayedResultCount=total;textIfChanged(screenCount,AppText.format("journal".equals(screen)?AppText.journal_count:AppText.song_count_many,displayedResultCount));return;}
        advanceResultCount();
    }
    private void advanceResultCount(){
        if(screenCount==null||!active)return;
        if(!countAnimating()||displayedResultCount>total)displayedResultCount=total;
        else if(displayedResultCount<total){int remaining=total-displayedResultCount;displayedResultCount+=Math.max(1,remaining-48);}
        textIfChanged(screenCount,AppText.format("journal".equals(screen)?AppText.journal_count:AppText.song_count_many,displayedResultCount));
        if(countAnimating()&&displayedResultCount<total)handler.postDelayed(countTick,16);
    }
    private boolean libraryGrid(){return "library".equals(screen)&&layoutWidth()>=760;}
    private boolean journalGrid(){return "journal".equals(screen)&&layoutWidth()>=1000;}
    private boolean resultGrid(){return libraryGrid()||journalGrid();}
    /** Keep paired cards aligned despite wrapped titles and long detail text.
     * Measure their content naturally; a longer title never clips the other
     * card or causes all subsequent rows to drift out of alignment. */
    private final class AlignedPair extends LinearLayout {
        AlignedPair(String tag){super(host);setTag(tag);setOrientation(HORIZONTAL);setLayoutDirection(View.LAYOUT_DIRECTION_RTL);setGravity(Gravity.TOP);}
        @Override protected void onMeasure(int width,int height){
            for(int i=0;i<getChildCount();i++){
                View v=getChildAt(i);
                ((LinearLayout.LayoutParams)v.getLayoutParams()).height=v.getVisibility()==View.INVISIBLE?0:-2;
            }
            super.onMeasure(width,height);
            int tallest=0;
            for(int i=0;i<getChildCount();i++){
                View v=getChildAt(i);
                if(v.getVisibility()==View.VISIBLE)tallest=Math.max(tallest,v.getMeasuredHeight());
            }
            for(int i=0;i<getChildCount();i++){
                View v=getChildAt(i);
                if(v.getVisibility()==View.VISIBLE&&v.getMeasuredHeight()!=tallest)
                    v.measure(MeasureSpec.makeMeasureSpec(v.getMeasuredWidth(),MeasureSpec.EXACTLY),MeasureSpec.makeMeasureSpec(tallest,MeasureSpec.EXACTLY));
            }
        }
    }
    /** A plain text action, with an accessible target but no card or fill. */
    private Button resultLink(String label,Runnable action){
        Button link=button(label,action);
        link.setBackgroundTintList(null);link.setStateListAnimator(null);link.setElevation(0);
        link.setBackground(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
        link.setTextColor(new ColorStateList(new int[][]{{-android.R.attr.state_enabled},{}},new int[]{muted,accent}));
        link.setGravity(Gravity.CENTER);return link;
    }
    private static String copyLocation(String value){
        android.net.Uri uri=android.net.Uri.parse(value);
        if("file".equals(uri.getScheme()))return uri.getPath();
        if("content".equals(uri.getScheme())){
            try{return android.provider.DocumentsContract.getDocumentId(uri);}
            catch(IllegalArgumentException invalid){return value;}
        }
        return value;
    }
    private final class RowView extends LinearLayout{
        final LinearLayout heading,copy;
        final TextView name,meta,sourceMeta;
        final LinearLayout sourceActions;
        final boolean compactRow;
        CheckBox check;
        ImageView icon;
        TextView existing;
        LinearLayout actions;
        ImageButton play,download;
        ImageButton alternatives;Button retry,removeCopy;LinearLayout titleLine;
        JSONObject boundItem;
        String boundKey="",boundChoice="";
        boolean boundAlternate,boundConnected,boundBusy,boundChecked;
        RowView(){this(false);}
        RowView(boolean modal){
            super(host);setTag("result-row");setOrientation(VERTICAL);setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
            boolean search="search".equals(screen);
            compactRow=modal||compactPhone();
            if("library".equals(screen))setGravity(Gravity.CENTER_VERTICAL);
            int vertical=dp("compact".equals(settings.listDensity)?3:"spacious".equals(settings.listDensity)?10:search?5:7);
            setPadding(dp(search?8:11),vertical,dp(search?8:11),vertical);
            heading=row();copy=column();
            if(compactRow&&!"library".equals(screen))heading.setGravity(Gravity.TOP);
            name=text("",16,true);name.setId(R.id.native_result_title);name.setTag("result-original-title");
            name.setMaxLines(Integer.MAX_VALUE);name.setEllipsize(null);
            name.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
            meta=caption("");meta.setTag("result-details");meta.setMaxLines(Integer.MAX_VALUE);meta.setEllipsize(null);
            meta.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
            lineGap(copy,name,3);copy.addView(meta);
            sourceActions=new LinearLayout(host){
                @Override protected void onMeasure(int width,int height){
                    int available=MeasureSpec.getSize(width)-getPaddingLeft()-getPaddingRight();
                    int actionWidth=0;
                    if(actions!=null)for(int i=0;i<actions.getChildCount();i++){
                        View child=actions.getChildAt(i);if(child.getVisibility()==GONE)continue;
                        LinearLayout.LayoutParams lp=(LinearLayout.LayoutParams)child.getLayoutParams();
                        actionWidth+=Math.max(0,lp.width)+lp.leftMargin+lp.rightMargin;
                    }
                    boolean labelVisible=RowView.this.sourceMeta.getVisibility()!=GONE;
                    int textWidth=labelVisible?Math.min(dp(100),desiredTextWidth(RowView.this.sourceMeta)):0;
                    boolean stacked=actions!=null&&actionWidth>0&&labelVisible&&MeasureSpec.getMode(width)!=MeasureSpec.UNSPECIFIED&&actionWidth+textWidth>available;
                    setOrientation(stacked?VERTICAL:HORIZONTAL);
                    setGravity(stacked?Gravity.END:Gravity.CENTER_VERTICAL);
                    LinearLayout.LayoutParams label=(LinearLayout.LayoutParams)RowView.this.sourceMeta.getLayoutParams();
                    label.width=stacked?-1:0;label.weight=stacked?0:1;
                    super.onMeasure(width,height);
                }
            };
            sourceActions.setOrientation(LinearLayout.HORIZONTAL);sourceActions.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);sourceActions.setTag("result-source-actions");sourceActions.setGravity(Gravity.CENTER_VERTICAL);
            sourceMeta=caption("");sourceMeta.setTag("result-source-label");sourceMeta.setTextColor(mint);sourceMeta.setVisibility(View.GONE);sourceActions.addView(sourceMeta,new LinearLayout.LayoutParams(0,-2,1));
            sourceActions.setVisibility(View.GONE);
            heading.addView(copy,new LinearLayout.LayoutParams(0,-2,1));addView(heading);
            addView(sourceActions,new LinearLayout.LayoutParams(-1,-2));
        }
        @Override protected void onMeasure(int width,int height){
            super.onMeasure(width,height);
            if(!("home".equals(screen)||"search".equals(screen))||meta.getVisibility()!=VISIBLE
                    ||sourceMeta.getVisibility()!=VISIBLE||sourceActions.getVisibility()!=VISIBLE)return;
            int gap=sourceActions.getOrientation()==HORIZONTAL
                    ?Math.max(0,(sourceActions.getMeasuredHeight()-sourceMeta.getMeasuredHeight())/2):0;
            LinearLayout.LayoutParams slot=(LinearLayout.LayoutParams)name.getLayoutParams();
            if(slot.bottomMargin!=gap){
                slot.bottomMargin=gap;
                copy.forceLayout();heading.forceLayout();
                super.onMeasure(width,height);
            }
        }
        void leading(boolean selectable){
            if(selectable){
                if(check==null){
                    check=new CheckBox(host);check.setButtonTintList(ColorStateList.valueOf(accent));
                    check.setMinWidth(0);check.setMinimumWidth(0);
                    LinearLayout.LayoutParams checkSlot=new LinearLayout.LayoutParams(dp(36),dp(44));
                    if(compactRow)checkSlot.gravity=Gravity.TOP;
                    heading.addView(check,0,checkSlot);
                }
                check.setVisibility(View.VISIBLE);
                if(icon!=null)icon.setVisibility(View.GONE);
            }else{
                if(check!=null){check.setOnCheckedChangeListener(null);check.setVisibility(View.GONE);}
                // Journal retains its semantic icon; ordinary rows are text-first.
                boolean showIcon="journal".equals(screen);
                if(showIcon&&icon==null){
                    icon=new ImageView(host);icon.setImageDrawable(repeatedRowIcon(R.drawable.nav_journal,accent,17));
                    icon.setBackground(bg(accentSoft,false));icon.setScaleType(ImageView.ScaleType.CENTER);
                    icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                    LinearLayout.LayoutParams artwork=new LinearLayout.LayoutParams(dp(33),dp(33));artwork.setMarginEnd(dp(8));
                    heading.addView(icon,0,artwork);
                }
                if(icon!=null)icon.setVisibility(showIcon?View.VISIBLE:View.GONE);
            }
        }
        void existing(String value){
            if(!value.isEmpty()&&existing==null){
                existing=caption("");existing.setPadding(dp(10),dp(8),dp(10),dp(8));
                existing.setBackground(bg(mintSoft,false));line(this,existing);
            }
            if(existing!=null){existing.setText(value);existing.setVisibility(value.isEmpty()?View.GONE:View.VISIBLE);}
        }
        void ensureActions(){
            if(actions!=null)return;
            actions=row();actions.setGravity(Gravity.END);
            int pane=layoutWidth()>=760?layoutWidth()/2-36:layoutWidth();
            if(("library".equals(screen)||"journal".equals(screen))&&!resultGrid())pane=layoutWidth();
            if(resultGrid())pane=Math.min(pane,584);
            if("library".equals(screen)||"journal".equals(screen)){
                LinearLayout.LayoutParams slot=new LinearLayout.LayoutParams(-2,-2);slot.gravity=Gravity.CENTER_VERTICAL;heading.addView(actions,slot);
            }else{
                // The title retains the full text width. Metadata and actions
                // share one flexible row instead of reserving an empty footer.
                actions.setTag("compact-result-actions");sourceActions.addView(actions,new LinearLayout.LayoutParams(-2,-2));sourceActions.setVisibility(View.VISIBLE);
            }
        }
        ImageButton actionIcon(int resource,String label){
            ensureActions();
            // Icon-only controls do not need a text layout or the themed
            // Button initialization. Keep the existing 44dp hit target,
            // outline, tint and ripple.
            ImageButton action=new ImageButton(host,null,0);
            action.setContentDescription(label);
            action.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
            action.setScaleType(ImageView.ScaleType.FIT_CENTER);
            action.setImageDrawable(repeatedRowIcon(resource,accent,20));
            android.graphics.drawable.Drawable frame=new android.graphics.drawable.InsetDrawable(gradient(control,control,controlLine,9),dp(5));
            if(resource==R.drawable.action_play){
                // 32dp visible frame, 44dp hit target, 18dp glyph; center in the actual card.
                // Same visible frame as download, keeping both 44dp hit targets.
                if("library".equals(screen))action.setTag("library-play-action");
            }
            action.setBackground(new android.graphics.drawable.RippleDrawable(
                    ColorStateList.valueOf((accent&0xffffff)|0x33000000),frame,null));
            int padding=11;action.setPadding(dp(padding),dp(padding),dp(padding),dp(padding));
            action.setMinimumWidth(0);action.setMinimumHeight(0);
            action.setClickable(true);action.setFocusable(true);
            LinearLayout.LayoutParams slot=new LinearLayout.LayoutParams(dp(44),dp(44));slot.setMarginStart(dp(3));actions.addView(action,slot);
            return action;
        }
        void showPlay(boolean visible,boolean enabled,Runnable action){
            if(visible&&play==null)play=actionIcon(R.drawable.action_play,AppText.play_song);
            if(play!=null){play.setVisibility(visible?View.VISIBLE:View.GONE);play.setEnabled(enabled);play.setAlpha(enabled?1f:.45f);play.setOnClickListener(visible&&enabled?v->action.run():null);}
        }
        void showDownload(boolean visible,boolean enabled,Runnable action){
            if(visible&&download==null){download=actionIcon(R.drawable.entry_download,AppText.download_song);download.setTag("result-download-action");}
            if(download!=null){download.setVisibility(visible?View.VISIBLE:View.GONE);download.setEnabled(enabled);download.setAlpha(enabled?1f:.45f);download.setOnClickListener(visible&&enabled?v->action.run():null);}
        }
        void moreActions(int count,Runnable open,boolean showRetry,boolean canRetry,String retryLabel,Runnable tryAgain){
            if(count>0&&alternatives==null){
                alternatives=new ImageButton(host,null,0);alternatives.setTag("result-alternatives");alternatives.setContentDescription(AppText.alternative_sources);
                alternatives.setScaleType(ImageView.ScaleType.CENTER);alternatives.setImageDrawable(repeatedRowIcon(R.drawable.entry_alternatives,accent,19));
                alternatives.setBackground(new android.graphics.drawable.RippleDrawable(ColorStateList.valueOf((accent&0xffffff)|0x33000000),new android.graphics.drawable.InsetDrawable(gradient(accentSoft,accentSoft,0,9),dp(4)),null));
                alternatives.setPadding(0,0,0,0);alternatives.setFocusable(true);
                LinearLayout.LayoutParams alternativeSlot=new LinearLayout.LayoutParams(dp(36),dp(36));alternativeSlot.gravity=Gravity.TOP;heading.addView(alternatives,alternativeSlot);
            }
            if(alternatives!=null){alternatives.setVisibility(count>0?View.VISIBLE:View.GONE);alternatives.setOnClickListener(count>0?v->open.run():null);}
            if(showRetry&&retry==null){
                if(journalGrid())addView(new Space(host),new LinearLayout.LayoutParams(-1,0,1));
                retry=resultLink(retryLabel,()->{});retry.setTag("journal-retry");lineGap(this,retry,0);
            }
            if(retry!=null){retry.setText(retryLabel);retry.setVisibility(showRetry?View.VISIBLE:View.GONE);retry.setEnabled(canRetry);retry.setOnClickListener(canRetry?v->tryAgain.run():null);}
            if(actions!=null)actions.setVisibility((play!=null&&play.getVisibility()==View.VISIBLE)||(download!=null&&download.getVisibility()==View.VISIBLE)?View.VISIBLE:View.GONE);
        }
    }
    private final class RowAdapter extends BaseAdapter{
        private JSONArray shownRows;
        private String shownKey="";
        private boolean shownConnected,shownBusy;
        private long shownSelection;
        private int measureRevision;
        @Override public void notifyDataSetChanged(){
            measureRevision++;super.notifyDataSetChanged();
        }
        @Override public void notifyDataSetInvalidated(){
            measureRevision++;super.notifyDataSetInvalidated();
        }
        /** A state notification does not necessarily change the displayed page.
         * Preserve native row layouts when only a status/counter was updated. */
        boolean refreshIfChanged(){
            long mask=0;
            for(int i=0;i<rows.length()&&i<64;i++){
                JSONObject item=rows.optJSONObject(i);
                if(item!=null&&selected.containsKey(alternateChoices.getOrDefault(item.optString("id"),item.optString("id"))))mask|=1L<<i;
            }
            if(shownRows==rows&&shownConnected==connected&&shownBusy==busy
                    &&shownSelection==mask&&shownKey.equals(requestKey))return false;
            shownRows=rows;shownConnected=connected;shownBusy=busy;shownSelection=mask;shownKey=requestKey;
            notifyDataSetChanged();return true;
        }
        public int getCount(){return resultGrid()?(rows.length()+1)/2:rows.length();}
        public Object getItem(int index){return rows.optJSONObject(resultGrid()?index*2:index);}
        public long getItemId(int index){return index;}
        public View getView(int index,View reused,ViewGroup parent){
            if(!resultGrid())return bindResult(rows.optJSONObject(index),reused instanceof RowView?(RowView)reused:new RowView(),false,requestKey);
            LinearLayout pair;
            String tag=libraryGrid()?"wide-library-grid-row":"wide-journal-grid-row";
            if(reused instanceof AlignedPair&&tag.equals(reused.getTag()))pair=(LinearLayout)reused;
            else{
                pair=new AlignedPair(tag);
                LinearLayout.LayoutParams first=new LinearLayout.LayoutParams(0,-2,1);first.setMarginEnd(dp(8));
                pair.addView(new RowView(),first);pair.addView(new RowView(),new LinearLayout.LayoutParams(0,-2,1));
            }
            RowView first=(RowView)pair.getChildAt(0),second=(RowView)pair.getChildAt(1);
            bindResult(rows.optJSONObject(index*2),first,false,requestKey);
            boolean hasSecond=index*2+1<rows.length();second.setVisibility(hasSecond?View.VISIBLE:View.INVISIBLE);
            if(hasSecond)bindResult(rows.optJSONObject(index*2+1),second,false,requestKey);
            return pair;
        }
    }
    /** Matching/normalization fields are never display names. */
    static String originalResultTitle(JSONObject item){
        String title=displayAudioTitle(item.optString("title").trim());
        if(title.isEmpty())title=displayAudioTitle(item.optString("fileName",item.optString("name")).trim());
        String artist=item.optString("artist").trim();
        if(artist.isEmpty()||MusicIdentity.websiteCredit(artist))return title;
        if(title.isEmpty())return artist;
        String normalizedArtist=MusicIdentity.normalize(artist),normalizedTitle=MusicIdentity.normalize(title);
        // Retain the original credit once, including when a source includes
        // the same artist in more than one delimited title segment.
        if(!normalizedArtist.isEmpty()){
            java.util.regex.Matcher sep=java.util.regex.Pattern.compile("\\s+(?:-|–|—|\\||:)\\s+").matcher(title);
            int start=0;String delimiter="";boolean found=false;
            StringBuilder display=new StringBuilder();
            while(true){
                boolean more=sep.find();String part=title.substring(start,more?sep.start():title.length());
                boolean credit=normalizedArtist.equals(MusicIdentity.normalize(part));
                if(!credit||!found){if(display.length()>0)display.append(delimiter);display.append(part);}
                if(credit)found=true;
                if(!more)break;
                delimiter=sep.group();start=sep.end();
            }
            if(found)return display.toString();
            if((" "+normalizedTitle+" ").contains(" "+normalizedArtist+" "))return title;
        }
        return artist+" - "+title;
    }
    static String displayAudioTitle(String title){return title.replaceFirst("(?i)\\.(mp3|m4a|aac|flac|ogg|oga|opus|wav|wma|m4b|mp2|aiff|aif|amr|3ga|3gp|mp4|alac)$","").trim();}
    static String libraryResultTitle(JSONObject item){return originalResultTitle(item);}
    static String resultSourceLabel(JSONObject item){
        String source=item.optString("source").trim();
        if(!source.startsWith("site:")&&!Arrays.asList(SOURCES).contains(source))return "";
        String label=item.optString("sourceLabel").trim();return label.isEmpty()?sourceLabel(source):label;
    }
    static String archiveType(JSONObject item){
        for(String field:new String[]{"fileName","url","title","name"}){
            String ext=CompressedFile.extension(item.optString(field),item.optString("mime"));
            if(!ext.isEmpty())return ext.substring(1).toUpperCase(Locale.ROOT);
        }
        return "";
    }
    static String resultDetails(JSONObject item){
        ArrayList<String> parts=new ArrayList<>();
        long duration=item.optLong("durationMs"),size=item.optLong("size"),date=item.optLong("date");
        String archive=archiveType(item);
        if(!archive.isEmpty())parts.add(AppText.format(AppText.archive_type,archive));
        else if(duration>0){long seconds=duration/1000,rem=seconds%60;parts.add(ltrToken((seconds/60)+":"+(rem<10?"0":"")+rem));}
        if(size>0)parts.add(size<1048576?trafficBytes(size):bytes(size));
        else if(item.optLong("sizeEstimate")>0){long estimate=item.optLong("sizeEstimate");parts.add(estimate<1048576?trafficBytes(estimate):bytes(estimate));}
        String kind=item.optString("dateKind"),month=item.optString("archiveMonthLabel");
        if(!month.isEmpty()&&"archive-month".equals(kind))parts.add(month);
        else if(date>0&&!("local".equalsIgnoreCase(item.optString("source"))&&("unknown".equals(kind)||kind.isEmpty()))){
            ZoneId zone = (Song.ARCHIVE_ARRIVAL.equals(kind)||"publication".equals(kind)) ? ZoneId.of("Asia/Jerusalem") : ZoneId.systemDefault();
            String day=gregorianLabel(Instant.ofEpochMilli(date).atZone(zone).toLocalDate());
            parts.add(day);
        }
        return String.join(" • ",parts);
    }
    // Keep punctuation on the digit baseline even on fonts with tiny decimal points.
    private static final class MetricSeparator extends android.text.style.ReplacementSpan {
        final char mark;
        MetricSeparator(char mark){this.mark=mark;}
        @Override public int getSize(android.graphics.Paint p,CharSequence text,int start,int end,android.graphics.Paint.FontMetricsInt metrics){
            return Math.round(p.getTextSize()*.33f);
        }
        @Override public void draw(android.graphics.Canvas canvas,CharSequence text,int start,int end,float x,int top,int y,int bottom,android.graphics.Paint p){
            float radius=Math.max(1f,p.getTextSize()*.077f);
            float center=x+getSize(p,text,start,end,null)/2f;
            if(mark==':')canvas.drawCircle(center,y-.51f*p.getTextSize(),radius,p);
            canvas.drawCircle(center,y-(mark==':'?.17f*p.getTextSize():radius),radius,p);
        }
    }
    private void emphasizeSeparators(android.text.SpannableStringBuilder value){
        for(int at=1;at+1<value.length();at++){
            char mark=value.charAt(at);
            if((mark==':'||mark=='.')&&Character.isDigit(value.charAt(at-1))&&Character.isDigit(value.charAt(at+1))){
                value.setSpan(new MetricSeparator(mark),at,at+1,android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                value.setSpan(new android.text.style.ForegroundColorSpan(foreground),at,at+1,android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
        }
    }
    private CharSequence coloredResultDetails(JSONObject item){
        android.text.SpannableStringBuilder value=new android.text.SpannableStringBuilder(resultDetails(item));
        emphasizeSeparators(value);
        for(int at=0;at<value.length();at++)if(value.charAt(at)=='•')value.setSpan(new android.text.style.ForegroundColorSpan(accent),at,at+1,android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return value;
    }
    private CharSequence resultDetailsWithSource(JSONObject item,boolean journalRow){
        android.text.SpannableStringBuilder value=new android.text.SpannableStringBuilder(resultDetails(item));
        emphasizeSeparators(value);
        String source=resultSourceLabel(item);
        if(!source.isEmpty()){
            if(value.length()>0)value.append(" ");int start=value.length();
            if(compactPhone())value.append(AppText.source_compact).append(source.replace(' ','\u00a0'));
            else value.append(AppText.song_provider_prefix).append(source);
            value.setSpan(new android.text.style.ForegroundColorSpan(mint),start,value.length(),android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        for(int at=0;at<value.length();at++)if(value.charAt(at)=='•')value.setSpan(new android.text.style.ForegroundColorSpan(accent),at,at+1,android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if(journalRow&&item.has("eventId")){
            boolean failure="failures".equals(journal),filtered="filtered".equals(journal);
            String resolution=item.optString("resolution");
            JSONObject existing=item.optJSONObject("existing");
            String status="existing".equals(resolution)?AppText.journal_activity_row_status:
                    "downloaded".equals(resolution)?(failure?AppText.journal_activity_row_status_2:AppText.journal_activity_row_status_3):
                    failure?AppText.format(AppText.journal_failed_attempts,Math.max(1,item.optInt("attempts",3))):
                    filtered?AppText.journal_activity_row_2:existing!=null&&"history".equals(existing.optString("evidence"))?AppText.journal_activity_row_3:AppText.journal_duplicate_title;
            long at=item.optLong("createdAt");
            value.append("\n").append(status).append(" · ").append(at<=0?AppText.journal_log_timestamp:ltrToken(Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()).format(java.time.format.DateTimeFormatter.ofPattern("dd/MM/uuuu HH:mm",Locale.ROOT))));
            if(failure)value.append("\n").append(item.optString("reason",AppText.journal_activity_row_7));
            else if(filtered)value.append("\n").append("size".equals(item.optString("filterKind"))?AppText.journal_activity_row_4:AppText.journal_activity_row_5)
                    .append(item.optString("word",AppText.journal_activity_row_6));
            else{
                String album=item.optString("album"),file=item.optString("fileName");
                if(!album.isEmpty())value.append("\n").append(AppText.journal_album_label).append(album);
                if(!file.isEmpty()&&!file.equals(item.optString("title")))value.append("\n").append(AppText.journal_filename_label).append(displayAudioTitle(file));
            }
            if(!"downloaded".equals(resolution)&&!"existing".equals(resolution)){
                boolean retrying=failure&&ManualUpdateService.retryingFailure(item.optLong("eventId"));
                String blocked=retrying?AppText.journal_retry_active:busy?AppText.journal_activity_row_blocked:!connected?networkLabel():item.optString("retryBlockedReason");
                if(!blocked.isEmpty())value.append("\n").append(blocked);
            }
        }
        return value;
    }
    private RowView bindResult(JSONObject item,RowView row,boolean alternate,String key){
        if(item==null)return row;
        final String id=item.optString("id");
        final String chosenId=alternate? id:alternateChoices.getOrDefault(id,id);
        boolean search="search".equals(screen),library="library".equals(screen),journalRow="journal".equals(screen);
        boolean selectable=search&&item.optBoolean("selectionEligible");
        boolean checked=selectable&&selected.containsKey(chosenId);
        // ListView may measure a row several times before displaying it.
        // Do not recreate formatted strings, gradients and listeners on every pass.
        if(row.boundItem==item&&row.boundChoice.equals(chosenId)&&row.boundAlternate==alternate&&row.boundConnected==connected
                &&row.boundBusy==busy&&row.boundChecked==checked&&row.boundKey.equals(key))return row;
        row.boundItem=item;row.boundChoice=chosenId;row.boundAlternate=alternate;row.boundConnected=connected;
        row.boundBusy=busy;row.boundChecked=checked;row.boundKey=key;
        String title=library?libraryResultTitle(item):originalResultTitle(item);row.name.setText(title);
        CharSequence details=journalRow||library?resultDetailsWithSource(item,journalRow):coloredResultDetails(item);
        String source=journalRow||library?"":item.optString("source").startsWith("site:")?displaySource(item.optString("source")):resultSourceLabel(item);
        // Align the footer with the text column, excluding the checkbox gutter.
        row.sourceActions.setPadding(0,0,selectable?dp(36):0,0);
        row.sourceMeta.setText(source.isEmpty()?"":AppText.format(AppText.source_caption,source));row.sourceMeta.setVisibility(source.isEmpty()?View.GONE:View.VISIBLE);
        row.sourceActions.setVisibility(source.isEmpty()&&(row.actions==null||row.actions.getParent()!=row.sourceActions)?View.GONE:View.VISIBLE);
        if(!alternate&&checked&&alternateChoices.containsKey(id))details=new android.text.SpannableStringBuilder(details).append(AppText.source_alternate).append(alternateLabels.getOrDefault(id,""));
        row.meta.setText(details);row.meta.setVisibility(row.meta.length()==0?View.GONE:View.VISIBLE);
        row.setBackground(gradient(checked?accentSoft:surface,checked?accentSoft:surface,checked?accent:border,14));
        row.leading(selectable);
        if(selectable){
            final long sequence=alternate?item.optLong("handledSequence"):alternateSequences.getOrDefault(id,item.optLong("handledSequence"));
            row.check.setOnCheckedChangeListener(null);row.check.setContentDescription(AppText.format(AppText.select_title,title));row.check.setChecked(checked);
            row.check.setOnCheckedChangeListener((view,on)->{
                if(on){
                    if(selected.size()>=DownloadSelection.MAX_IDS){view.setChecked(false);return;}
                    selected.put(alternate?id:alternateChoices.getOrDefault(id,id),alternate?sequence:alternateSequences.getOrDefault(id,item.optLong("handledSequence")));
                }else {selected.remove(alternate?id:alternateChoices.getOrDefault(id,id));if(!alternate){alternateChoices.remove(id);alternateLabels.remove(id);alternateSequences.remove(id);row.boundChoice=id;row.meta.setText(journalRow||library?resultDetailsWithSource(item,journalRow):coloredResultDetails(item));row.meta.setVisibility(row.meta.length()==0?View.GONE:View.VISIBLE);}}
                row.boundChecked=on;row.setBackground(gradient(on?accentSoft:surface,on?accentSoft:surface,on?accent:border,14));
                preserveVisibleRow(row);updateSelection();
            });
        }
        JSONObject existing=item.optJSONObject("existing");
        String existingTitle=existing==null?"":originalResultTitle(existing);
        if(existing!=null&&!existingTitle.isEmpty()){
            String album=existing.optString("album"),file=existing.optString("name");
            if(!album.isEmpty())existingTitle+="\n"+AppText.journal_album_label+album;
            if(!file.isEmpty()&&!file.equals(existing.optString("title")))existingTitle+="\n"+AppText.journal_filename_label+displayAudioTitle(file);
        }
        row.existing(existingTitle.isEmpty()?"":AppText.journal_comparison_card_2+"\n"+existingTitle);
        String keep=library?item.optString("libraryTwin"):"";
        if(!keep.isEmpty()){
            if(row.removeCopy==null){
                row.removeCopy=resultLink(AppText.library_copy_action,()->{});
                row.removeCopy.setTag("library-copy-action");
                lineGap(row,row.removeCopy,6);
            }
            String target=item.optString("localUri");
            row.removeCopy.setVisibility(View.VISIBLE);
            row.removeCopy.setEnabled(!busy);
            row.removeCopy.setOnClickListener(v->NativeDialogs.builder(host)
                    .setTitle(AppText.library_copy_title)
                    .setMessage(AppText.format(AppText.library_copy_confirm,copyLocation(target),copyLocation(keep)))
                    .setNegativeButton(AppText.cancel_action,null)
                    .setPositiveButton(AppText.library_copy_delete,(dialog,which)->host.nativeCommand("removeLibraryCopy",
                            obj("id",id,"target",target,"keep",keep))).show());
        }else if(row.removeCopy!=null){
            row.removeCopy.setVisibility(View.GONE);
            row.removeCopy.setOnClickListener(null);
        }
        boolean local=library||((alternate||!alternateChoices.containsKey(id))&&!item.optString("localUri").isEmpty());
        // The preview affordance remains visible even when offline. The
        // click explains unavailable playback instead of silently hiding it.
        row.showPlay((local||search)&&archiveType(item).isEmpty(),local||connected,()->{
            boolean fromLocal=library||((alternate||!alternateChoices.containsKey(id))&&!item.optString("localUri").isEmpty());if(!fromLocal&&!connected){message(AppText.playback_requires_network,true);return;}
            if(search)host.nativeCommand("previewSong",obj("id",alternate?id:alternateChoices.getOrDefault(id,id),"requestKey",key));
            else host.nativeCommand("openFile",obj("id",id,"requestKey",""));
        });
        boolean available=selectable||"home".equals(screen)&&item.optBoolean("selectionEligible");
        row.showDownload(available,available&&connected,()->{
            if(!connected){message(AppText.download_requires_network,true);return;}
            if(busy){message(AppText.main_activity_enqueue,true);return;}
            if(!modalShowing())message(AppText.checking_download,false);
            if(search){String target=alternate?id:alternateChoices.getOrDefault(id,id);host.nativeCommand("downloadSearchSelected",obj("ids",new JSONArray(Collections.singletonList(target)),"requestKey",key));}
            else host.nativeCommand("download",obj("id",id));
        });
        final long eventId=item.optLong("eventId");
        String resolution=item.optString("resolution");
        boolean showRetry=journalRow&&!"downloaded".equals(resolution)&&!"existing".equals(resolution);
        row.moreActions(search&&!alternate?item.optInt("catalogAlternativeCount"):0,()->showAlternatives(key,id,0),
                showRetry,showRetry&&connected&&!busy&&item.optBoolean("retryAvailable"),
                "failures".equals(journal)?AppText.journal_retry:AppText.journal_download_anyway,()->{
                    String action="duplicates".equals(journal)?"retryDuplicate":"filtered".equals(journal)?"retryFiltered":"retryFailure";
                    host.nativeCommand(action,obj("eventId",eventId));
                });
        row.setOnClickListener(null);row.setClickable(false);row.setLongClickable(false);
        return row;
    }
    private String displaySource(String id){return id.startsWith("site:")?settings.siteLabel(id):sourceLabel(id);}
    private static String sourceLabel(String key){int n=Arrays.asList(SOURCES).indexOf(key);return n<0?PersonalSite.label(key):SOURCE_LABELS[n];}
    boolean setAlternativeSelection(String representative,JSONObject item,boolean on){
        String option=item.optString("id"),previous=alternateChoices.getOrDefault(representative,representative);
        if(option.isEmpty())return false;
        if(on){
            if(!selected.containsKey(previous)&&selected.size()>=DownloadSelection.MAX_IDS)return false;
            selected.remove(representative);selected.remove(previous);
            if(option.equals(representative)){alternateChoices.remove(representative);alternateLabels.remove(representative);alternateSequences.remove(representative);}
            else{alternateChoices.put(representative,option);alternateLabels.put(representative,resultSourceLabel(item));alternateSequences.put(representative,item.optLong("handledSequence"));}
            selected.put(option,item.optLong("handledSequence"));
        }else if(option.equals(previous)){
            selected.remove(option);alternateChoices.remove(representative);alternateLabels.remove(representative);alternateSequences.remove(representative);
        }
        return true;
    }
    private void showAlternatives(String key,String id,int at){
        if(!active||!key.equals(requestKey))return;
        if(alternativesDialog!=null)alternativesDialog.dismiss();
        final AppSettings snapshot=settings;
        LinearLayout panel=column();panel.setTag("alternatives-content");
        panel.setPadding(dp(16),dp(10),dp(16),dp(6));hint(panel,AppText.loading_alternatives);
        AlertDialog dialog=NativeDialogs.builder(host).setTitle(AppText.alternative_sources).setView(panel).setNegativeButton(AppText.disclosure_closed,null).create();
        alternativesDialog=dialog;dialog.show();
        reader.execute(()->{
            try{
                Store.SongPage data=Store.get(host).nativeSearchAlternatives(snapshot,key,id,at);
                host.runOnUiThread(()->{
                    if(!active||!dialog.isShowing()||!key.equals(requestKey))return;
                    panel.removeAllViews();
                    JSONArray options=new JSONArray();Set<String> seen=new HashSet<>();seen.add(id);
                    for(int i=0;i<data.rows.length();i++){JSONObject item=data.rows.optJSONObject(i);if(item!=null&&seen.add(item.optString("id")))options.put(item);}
                    android.graphics.Rect viewport=new android.graphics.Rect();
                    host.getWindow().getDecorView().getWindowVisibleDisplayFrame(viewport);
                    int maximumHeight=Math.max(dp(80),Math.min(dp(360),Math.round(viewport.height()*.52f)));
                    ListView alternatives=new ListView(host){
                        @Override protected void onMeasure(int width,int height){
                            int available=View.MeasureSpec.getMode(height)==View.MeasureSpec.UNSPECIFIED?maximumHeight:
                                    Math.min(maximumHeight,View.MeasureSpec.getSize(height));
                            super.onMeasure(width,View.MeasureSpec.makeMeasureSpec(available,View.MeasureSpec.AT_MOST));
                        }
                    };
                    alternatives.setTag("alternatives-list");DesktopScrollView.installListWheel(alternatives);
                    alternatives.setDivider(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));alternatives.setDividerHeight(dp(6));
                    alternatives.setCacheColorHint(Color.TRANSPARENT);alternatives.setItemsCanFocus(true);
                    alternatives.setAdapter(new BaseAdapter(){
                        public int getCount(){return options.length();}
                        public Object getItem(int i){return options.optJSONObject(i);}
                        public long getItemId(int i){return i;}
                        public View getView(int i,View reused,ViewGroup parent){
                            JSONObject item=options.optJSONObject(i);
                            RowView view=bindResult(item,reused instanceof RowView?(RowView)reused:new RowView(true),true,key);
                            if(view.check!=null){
                                String option=item.optString("id");view.check.setOnCheckedChangeListener(null);
                                view.check.setChecked(selected.containsKey(option)&&option.equals(alternateChoices.getOrDefault(id,id)));
                                view.check.setEnabled(item.optBoolean("selectionEligible")&&!busy);
                                view.check.setOnCheckedChangeListener((box,on)->{
                                    if(!key.equals(requestKey)||busy)return;
                                    if(!setAlternativeSelection(id,item,on)){
                                        box.setOnCheckedChangeListener(null);box.setChecked(false);
                                        message(AppText.selection_limit,true);
                                    }
                                    if(adapter!=null)adapter.notifyDataSetChanged();applyRows();alternatives.invalidateViews();
                                });
                            }
                            return view;
                        }
                    });
                    if(options.length()==0)hint(panel,AppText.no_alternatives);
                    else panel.addView(alternatives,new LinearLayout.LayoutParams(-1,-2));
                    panel.requestLayout();
                });
            }catch(Exception e){host.runOnUiThread(()->{if(dialog.isShowing()){panel.removeAllViews();hint(panel,SyncWorker.friendly(e));}});}
        });
    }
    private void openSettingsPage(String page){
        closeSchedulePicker();
        settingsPage=page;renderedSettings="";epoch++;
        if(screenScroll instanceof DesktopScrollView)((DesktopScrollView)screenScroll).clearRetainedScroll();
        if(screenScroll!=null)screenScroll.scrollTo(0,0);
        renderTitle();renderSettings();
        refresh();
    }
    private void buildSettingsShell(){
        LinearLayout content=scrollContent();detailsPanel=column();content.addView(detailsPanel,new LinearLayout.LayoutParams(-1,-2));content.requestFocus();renderSettings();
    }
    private void renderSettings(){
        if(detailsPanel==null)return;
        closeReferenceChoice();
        final ScrollView scroller=screenScroll;
        final int top=retainedY(scroller);
        if("settings".equals(screen)&&detailsPanel.getParent() instanceof LinearLayout){
            LinearLayout content=(LinearLayout)detailsPanel.getParent();
            int available=windowPixels(),width=layoutWidth();
            int gutter=Math.max(dp(width>=1100?36:width>=760?28:width<=330?10:width<=420?14:16),(available-dp(1600))/2);
            // On very wide desktop windows the form must not grow in proportion
            // to the monitor. Retain the reference at tablet/phone sizes.
            if(width>=1100)gutter=Math.max(gutter,(available-dp(1168))/2);
            screenGutter=gutter;
            content.setPadding(gutter,content.getPaddingTop(),gutter,content.getPaddingBottom());
            detailsPanel.setTag("settings-content-width");
        }
        renderSettingsContent();
        keepY(scroller,top);
    }
    private void renderSettingsContent(){
        datePolicyControls=null;detailsPanel.removeAllViews();LinearLayout p=detailsPanel;
        if("sources".equals(screen)){renderSourceSettings(p);return;}
        if(settingsPage.isEmpty()){
            settingsEntry(p,"schedule",AppText.settings_schedule_title,AppText.settings_schedule,R.drawable.action_refresh);
            settingsEntry(p,"filter",AppText.filters_settings_title,AppText.filters_settings_menu,R.drawable.entry_download_preferences);
            settingsEntry(p,"duplicates",AppText.duplicate_settings,AppText.duplicate_settings_menu,R.drawable.entry_folder_scan);
            settingsEntry(p,"storage",AppText.settings_storage_title,AppText.settings_storage,R.drawable.entry_folder);
            settingsEntry(p,"quotas",AppText.traffic_settings_title,AppText.traffic_settings_menu,R.drawable.entry_download);
            settingsEntry(p,"appearance",AppText.settings_appearance_title,AppText.settings_appearance,R.drawable.nav_settings);
            settingsEntry(p,"catalog",BuildConfig.PERSONAL_EDITION?AppText.apk_title:AppText.catalog_preferences,BuildConfig.PERSONAL_EDITION?AppText.personal_updates_summary:AppText.catalog_prefs_summary,R.drawable.entry_cloud_folder);
            settingsEntry(p,"guide",AppText.guide_title,AppText.guide_summary,R.drawable.entry_info);
            equalizeSettingsTiles(p);arrangeSettingsMenu(p);
            LinearLayout brandFooter=column();
            brandFooter.setGravity(Gravity.CENTER_HORIZONTAL);
            brandFooter.setBackground(gradient(0xff08042e,0xff08042e,0,16));brandFooter.setClipToOutline(true);
            brandFooter.addView(brandBanner(),new LinearLayout.LayoutParams(-1,-2));
            TextView version=caption(AppText.format(AppText.app_version,BuildConfig.VERSION_NAME.replaceFirst("^([0-9]+\\.[0-9]+\\.[0-9]+).*$","$1")));
            version.setTextColor(0xffc3c3de);version.setGravity(Gravity.CENTER);
            version.setPadding(dp(8),0,dp(8),dp(10));brandFooter.addView(version);
            LinearLayout.LayoutParams footerSlot=new LinearLayout.LayoutParams(layoutWidth()<=540?-1:dp(280),-2);
            brandFooter.setTag("reference-settings-brand");
            footerSlot.gravity=Gravity.CENTER_HORIZONTAL;
            footerSlot.topMargin=dp(layoutWidth()>=760?18:6);footerSlot.bottomMargin=dp(14);
            p.addView(brandFooter,footerSlot);
            return;
        }
        if("storage".equals(settingsPage)){
            p=settingsGroup(p,AppText.storage_access_title_label,R.drawable.entry_folder);p.setTag("storage-destination-card");
            boolean selectedFolder=!settings.treeUri.isEmpty();
            Button folder=button(selectedFolder?AppText.storage_replace:AppText.settings_storage_select,()->host.chooseDestination(false));
            styleButton(folder,accent,primaryInk,false);folder.setTag("settings-change-destination");lineGap(p,folder,6);
            TextView location=caption(selectedFolder?AppText.format(AppText.storage_current,settings.treeName):AppText.storage_settings_folder);
            location.setGravity(Gravity.CENTER);lineGap(p,location,8);
            p=settingsGroup(detailsPanel,AppText.storage_organization,R.drawable.entry_folder_tree);p.setTag("month-folder-card");
            choice(p,AppText.storage_folder_mode,"folderMode",settings.folderMode,new String[]{"hebrew","gregorian","none"},new String[]{AppText.storage_folder_mode_hebrew,AppText.storage_folder_mode_gregorian,AppText.storage_folder_mode_none});
            String sample=Storage.monthFolder(settings.folderMode,System.currentTimeMillis(),ZoneId.systemDefault());
            TextView example=caption("none".equals(settings.folderMode)?AppText.storage_folder_example_2:AppText.format(AppText.storage_example_month,sample));lineGap(p,example,8);
            help(p,AppText.storage_p_2);
            p=settingsGroup(detailsPanel,AppText.storage_h2_2,R.drawable.entry_album_folders);p.setTag("album-folder-card");
            toggleWithHelp(p,AppText.storage_strong,AppText.storage_album_help,settings.driveAlbums,v->save("driveAlbums",v));
            if(settings.driveAlbums){
                divider(p,8,10);
                toggleWithHelp(p,AppText.keep_album_complete,AppText.keep_album_help,settings.completeAlbums,v->save("completeAlbums",v));
            }
        }
        if("appearance".equals(settingsPage)){
            p=settingsGroup(p,AppText.settings_appearance,R.drawable.entry_theme);
            p.setBackground(cardSurface(accentSoft,surface,20));choice(p,AppText.theme_color,"theme",settings.theme,new String[]{"dark","dim","light"},new String[]{AppText.settings_theme_dark,AppText.settings_theme_dim,AppText.settings_theme_light});help(p,AppText.theme_help);
            p=settingsGroup(detailsPanel,AppText.settings_display_options,R.drawable.entry_display_scale);p.setBackground(cardSurface(surface,mintSoft,20));
            choice(p,AppText.settings_text_scale,"textScale",settings.textScale,new String[]{"90","100","110","120"},new String[]{AppText.size_small,AppText.size_normal,AppText.size_large,AppText.size_extra_large});
            help(p,AppText.settings_text_scale_help);divider(p,6,12);
            choice(p,AppText.settings_display_scale,"displayScale",settings.displayScale,new String[]{"90","100","110"},new String[]{AppText.size_small,AppText.size_normal,AppText.size_large});
            help(p,AppText.settings_display_scale_help);divider(p,6,12);
            choice(p,AppText.settings_list_density,"listDensity",settings.listDensity,new String[]{"compact","normal","spacious"},new String[]{AppText.settings_density_compact,AppText.settings_density_normal,AppText.settings_density_spacious});
            help(p,AppText.settings_list_density_help);
        }
        if("schedule".equals(settingsPage)){
            p=settingsGroup(p,AppText.schedule_strong,R.drawable.entry_time);
            p.setTag("schedule-automatic-card");
            toggleWithHelp(p,AppText.auto_toggle_label,
                    settings.autoEnabled?AppText.auto_enabled:
                            AppText.schedule_disabled_help,settings.autoEnabled,
                    enabled->host.nativeCommand("toggleAutomatic",obj("enabled",enabled)));
            if(settings.autoEnabled){
                weekdayPicker(p);
                LinearLayout hours=row();hours.setTag("schedule-window");hours.setGravity(Gravity.TOP);
                weighted(hours,scheduleTime(AppText.schedule_window_start,"windowStart",settings.windowStart));
                weighted(hours,scheduleTime(AppText.schedule_window_end,"windowEnd",settings.windowEnd));lineGap(p,hours,12);
                choose(p,AppText.auto_interval,new String[]{AppText.auto_interval_30,AppText.auto_interval_60,AppText.auto_interval_120,AppText.auto_interval_240,AppText.auto_interval_daily},Arrays.asList(30,60,120,240,1440).indexOf(settings.scanIntervalMinutes),i->save("scanIntervalMinutes",new int[]{30,60,120,240,1440}[i]));
                help(p,AppText.schedule_p);help(p,AppText.schedule_p_2);
            }
            p=settingsGroup(detailsPanel,AppText.schedule_h2_2,R.drawable.entry_date);
            p.setTag("schedule-date-card");
            hint(p,AppText.schedule_publication_help);updateDateControls(p);
            p=settingsGroup(detailsPanel,AppText.auto_conditions,R.drawable.entry_connection_power);p.setTag("schedule-conditions-card");
            toggleWithHelp(p,AppText.schedule_network_help,AppText.schedule_roaming_help,settings.wifiOnly,v->save("wifiOnly",v));divider(p,4,8);
            toggleWithHelp(p,AppText.schedule_charging,AppText.schedule_charging_help,settings.chargingOnly,v->save("chargingOnly",v));
            if(!RuntimePlatform.isGesher()){
                LinearLayout system=settingsGroup(detailsPanel,AppText.auto_system_settings,R.drawable.entry_background_power);LinearLayout systemTitle=(LinearLayout)system.getChildAt(0);TextView systemLabel=(TextView)systemTitle.getChildAt(1);systemLabel.setGravity(Gravity.RIGHT|Gravity.CENTER_VERTICAL);
                help(system,AppText.auto_system_help);line(system,button(AppText.schedule_open_battery_settings,()->command("openBatterySettings")));
            }

        }
        if("quotas".equals(settingsPage)){
            p=settingsGroup(p,AppText.quotas_h2,R.drawable.entry_download_quota);
            hint(p,AppText.quotas_download_intro+AppText.quotas_p);
            quotaMode(p,AppText.settings_quota_daily,"daily",Arrays.asList("daily","both").contains(settings.quotaMode));
            quotaMode(p,AppText.settings_quota_monthly,"monthly",Arrays.asList("monthly","both").contains(settings.quotaMode));
            if(Arrays.asList("daily","both").contains(settings.quotaMode)){
                LinearLayout daily=quotaPanel(p,AppText.settings_quota_daily,R.drawable.entry_quota_day);
                help(daily,AppText.quotas_daily_quota_fields);addQuotaPresets(daily,false);
                numericField(daily,AppText.quotas_custom_daily,Integer.toString(settings.dailyLimitMb),false,AppText.quotas_daily_unit,raw->{int n=Integer.parseInt(raw);if(n<1||n>1024000)throw new IllegalArgumentException();save("dailyLimitMb",n);});
            }
            if(Arrays.asList("monthly","both").contains(settings.quotaMode)){
                LinearLayout monthly=quotaPanel(p,AppText.settings_quota_monthly,R.drawable.entry_quota_month);

                monthly.setTag("monthly-presets");addQuotaPresets(monthly,true);
                gigabytes(monthly,AppText.quotas_custom_monthly,"monthlyLimitMb",settings.monthlyLimitMb);
                number(monthly,AppText.quotas_quota_reset_day,"quotaResetDay",settings.quotaResetDay,1,31);
                help(monthly,AppText.quotas_monthly_quota_fields+" "+AppText.quotas_quota_renewal_help+("both".equals(settings.quotaMode)?" "+AppText.quotas_quota_combined_help:""));
            }


            p=settingsGroup(detailsPanel,AppText.quotas_h2_2,R.drawable.entry_network_quota);
            help(p,AppText.quotas_p_3);
            binaryChoice(p,AppText.quotas_general_quota_mode,"monthly".equals(settings.generalQuotaMode),on->save("generalQuotaMode",on?"monthly":"none"));
            if("monthly".equals(settings.generalQuotaMode)){
                gigabytes(p,AppText.quotas_custom_monthly,"generalMonthlyLimitMb",settings.generalMonthlyLimitMb);
                number(p,AppText.quotas_general_quota_reset_day,"generalQuotaResetDay",settings.generalQuotaResetDay,1,31);
                help(p,AppText.quotas_general_monthly_fields_2);
            }
            LinearLayout dashboard=settingsGroup(detailsPanel,AppText.traffic_dashboard_title,R.drawable.entry_usage);dashboard.setTag("full-width");trafficReport(dashboard);
        }
        if("catalog".equals(settingsPage)){
            p=settingsGroup(detailsPanel,AppText.apk_title,R.drawable.entry_download);
            lineGap(p,caption(AppText.format(AppText.current_apk_version,android.text.BidiFormatter.getInstance(true).unicodeWrap(BuildConfig.VERSION_NAME.replace("-native-preview",""),android.text.TextDirectionHeuristics.LTR))),8);
            line(p,settingButton(AppText.apk_check,()->command("checkAppUpdate")));
            if(BuildConfig.PERSONAL_EDITION)return;
            p=settingsGroup(detailsPanel,AppText.catalog_local,R.drawable.entry_cloud_folder);
            long stamp=catalogState.optLong("stamp");
            String date=stamp>0?gregorianLabel(Instant.ofEpochMilli(stamp).atZone(ZoneId.systemDefault()).toLocalDate()):AppText.catalog_date_missing;
            lineGap(p,caption(AppText.format(AppText.catalog_published_at,date)),8);
            toggle(p,AppText.catalog_auto,settings.catalogAuto,v->save("catalogAuto",v));
            lineGap(p,caption(AppText.catalog_auto_note),10);
            boolean checking=CatalogUpdateWorker.running();
            Button check=settingButton(checking?AppText.catalog_checking:AppText.catalog_check_now,()->command("checkCatalog"));
            check.setEnabled(!checking);
            check.setTag("catalog-update-button");
            line(p,check);
            if(!checking){
                String state=catalogState.optString("result");
                String notice="current".equals(state)?AppText.catalog_current:"updated".equals(state)?AppText.catalog_updated:
                        "quota".equals(state)?AppText.catalog_quota:"space".equals(state)?AppText.catalog_no_space:
                        "network".equals(state)?AppText.catalog_network:"failed".equals(state)?AppText.catalog_update_failed:"";
                if(!notice.isEmpty())lineGap(p,caption(notice),6);
            }
            p=settingsGroup(detailsPanel,AppText.backup_title,R.drawable.entry_folder);
            lineGap(p,caption(AppText.backup_note),6);
            line(p,settingButton(AppText.backup_export,()->host.chooseBackup(false)));
            line(p,settingButton(AppText.backup_import,()->host.chooseBackup(true)));
        }
        if("filter".equals(settingsPage)){
            p=settingsGroup(detailsPanel,AppText.settings_download_preferences,R.drawable.entry_time);
            lineGap(p,text(AppText.schedule_fresh_updates_policy,15,true),8);
            LinearLayout priority=row();priority.setTag("fresh-updates-policy-buttons");priority.setBackground(gradient(control,control,controlLine,12));priority.setPadding(dp(4),dp(4),dp(4),dp(4));
            for(String key:new String[]{"newFirst","continue"}){Button choice=button("newFirst".equals(key)?AppText.schedule_fresh_updates_policy_new_first:AppText.schedule_fresh_updates_policy_continue,()->save("freshUpdatesPolicy",key));segment(choice,key.equals(settings.freshUpdatesPolicy));choice.setPadding(dp(2),dp(4),dp(2),dp(4));fitMetric(choice,14);segmentItem(priority,choice);}lineGap(p,priority,8);
            help(p,AppText.schedule_priority_help);
            lineGap(p,text(AppText.parallel_count,16,true),6);
            LinearLayout transfers=new AlignedPair("parallel-download-options");
            transfers.setBackground(gradient(control,control,controlLine,12));
            transfers.setPadding(dp(3),dp(3),dp(3),dp(3));
            for(int count:new int[]{1,2}){
                Button option=button(count==1?AppText.parallel_single:AppText.parallel_two,()->save("parallelDownloads",count));
                segment(option,settings.parallelDownloads==count);segmentItem(transfers,option);
            }
            lineGap(p,transfers,4);
            help(p,AppText.parallel_help);
            p=settingsGroup(detailsPanel,AppText.fallback_title,R.drawable.entry_download_preferences);
            toggle(p,AppText.fallback_download,settings.fallbackDownload,v->save("fallbackDownload",v));
            toggle(p,AppText.fallback_playback,settings.fallbackPlayback,v->save("fallbackPlayback",v));
            help(p,AppText.fallback_help);
            p=settingsGroup(detailsPanel,AppText.search_options,R.drawable.nav_search);
            lineGap(p,text(AppText.search_date_calendar,15,true),6);
            lineGap(p,calendarChoice(hebrew,AppText.search_calendar,this::setSearchCalendar),12);
            choice(p,AppText.search_retention,"searchRetention",settings.searchRetention,new String[]{"keep","screen","close"},new String[]{AppText.search_retention_keep,AppText.search_retention_screen,AppText.search_retention_close});
            help(p,AppText.search_retention_help);
            p=settingsGroup(detailsPanel,AppText.page_options,R.drawable.nav_home);
            choice(p,AppText.search_page_count,"searchPageSize",settings.searchPageSize,
                    new String[]{"20","30","40","50"},new String[]{"20","30","40","50"});
            p=settingsGroup(detailsPanel,AppText.file_metadata_title,R.drawable.entry_usage);
            toggle(p,AppText.lookup_search_sizes,settings.lookupSearchSizes,v->save("lookupSearchSizes",v));
            divider(p,14,8);
            toggle(p,AppText.lookup_update_details,settings.lookupUpdateDetails,v->save("lookupUpdateDetails",v));
            help(p,AppText.file_metadata_help);
            p=settingsGroup(detailsPanel,AppText.schedule_h3,R.drawable.entry_download_preferences);
            p.setTag("version-and-size-preferences");
            toggle(p,AppText.schedule_strong_4,settings.preferSmaller,v->save("preferSmaller",v));
            help(p,AppText.schedule_small_4);
            if(settings.preferSmaller)choice(p,AppText.schedule_duplicate_priority,"duplicatePriority",settings.duplicatePriority,new String[]{"hebrew","size"},new String[]{AppText.schedule_duplicate_priority_hebrew,AppText.schedule_strong_4});
            divider(p,8,10);
            number(p,AppText.file_defer_limit,"deferFileMb",settings.deferFileMb,0,1024);
            help(p,AppText.schedule_p_6);divider(p,4,8);
            number(p,AppText.quotas_file_limit_mb,"maxFileMb",settings.maxFileMb,0,1024);help(p,AppText.quotas_p_4);
            p=settingsGroup(detailsPanel,AppText.archive_title,R.drawable.entry_archive);
            toggleWithHelp(p,AppText.include_archives,AppText.archive_policy_help,settings.includeArchives,v->save("includeArchives",v));
            if(settings.includeArchives)
                toggleWithHelp(p,AppText.extract_archives,AppText.extract_archives_help,settings.extractArchives,v->save("extractArchives",v));
            if(settings.includeArchives && settings.extractArchives)
                toggleWithHelp(p,AppText.discard_archive,AppText.discard_archive_help,settings.removeExtractedArchive,v->save("removeExtractedArchive",v));
        }
        if("guide".equals(settingsPage)){
            p=settingsGroup(detailsPanel,AppText.guide_intro,R.drawable.entry_info);
            p.setTag("full-width");
            p.setBackground(gradient(accentSoft,surface,border,20));
            lineGap(p,text(AppText.guide_purpose,16,true),8);
            lineGap(p,caption(AppText.guide_steps),8);
            p=settingsGroup(detailsPanel,AppText.guide_start,R.drawable.entry_folder);
            lineGap(p,caption(AppText.guide_start_body),8);
            p=settingsGroup(detailsPanel,AppText.guide_sources,R.drawable.nav_sources);
            lineGap(p,caption(BuildConfig.PERSONAL_EDITION?AppText.personal_guide_sources:AppText.guide_sources_body),8);
            lineGap(p,caption(AppText.sources_p_7),8);
            p=settingsGroup(detailsPanel,AppText.guide_manual,R.drawable.nav_home);
            lineGap(p,caption(AppText.guide_manual_body),8);
            p=settingsGroup(detailsPanel,AppText.guide_auto,R.drawable.entry_time);
            lineGap(p,caption(AppText.guide_auto_body),8);
            p=settingsGroup(detailsPanel,AppText.guide_search,R.drawable.nav_search);
            lineGap(p,caption(AppText.guide_search_body),8);
            p=settingsGroup(detailsPanel,AppText.guide_duplicates,R.drawable.entry_folder_scan);
            lineGap(p,caption(AppText.guide_duplicates_body),8);
            p=settingsGroup(detailsPanel,AppText.guide_library,R.drawable.nav_library);
            lineGap(p,caption(AppText.guide_library_body),8);
            p=settingsGroup(detailsPanel,AppText.guide_retry,R.drawable.nav_journal);
            lineGap(p,caption(AppText.guide_retry_body),8);
        }
        if("duplicates".equals(settingsPage)){
            p=settingsGroup(detailsPanel,AppText.duplicate_checks,R.drawable.entry_shield);
            toggle(p,AppText.duplicate_filter_enabled,settings.filterDuplicates,v->save("filterDuplicates",v));
            help(p,AppText.duplicate_filter_disabled_help);
            if(settings.filterDuplicates){
            divider(p,14,8);
            choice(p,AppText.duplicate_level,"duplicateLevel",settings.duplicateLevel,
                    new String[]{"light","normal","strict"},new String[]{AppText.duplicate_light,AppText.duplicate_normal,AppText.duplicate_strict});
            lineGap(p,caption(AppText.duplicate_levels_help),6);
            divider(p,14,8);
            toggle(p,AppText.duplicate_audio,settings.duplicateAudio,v->save("duplicateAudio",v));
            lineGap(p,caption(AppText.audio_enabled_help),6);
            help(p,AppText.duplicate_audio_help);
            }
            p=settingsGroup(detailsPanel,AppText.reference_scan_title,R.drawable.entry_folder_scan);
            lineGap(p,caption(AppText.reference_help),8);
            LinearLayout countPanel=row(),countCopy=column();
            countPanel.setTag("reference-scan-status");countPanel.setBackground(gradient(mintSoft,surface,border,12));
            countPanel.setPadding(dp(12),dp(10),dp(12),dp(10));
            TextView countLabel=caption(AppText.reference_count_label);countLabel.setGravity(Gravity.CENTER);lineGap(countCopy,countLabel,4);
            TextView indexed=text(String.format(Locale.US,"%,d",reference.optLong("count")),23,true);
            indexed.setTextColor(mint);indexed.setGravity(Gravity.CENTER);lineGap(countCopy,indexed,0);
            countPanel.addView(countCopy,new LinearLayout.LayoutParams(0,-2,1));

            lineGap(p,countPanel,10);
            String folder=reference.optString("name");
            boolean hasFolder=reference.optBoolean("selected");
            JSONArray scanned=reference.optJSONArray("folders");
            boolean hasScanned=scanned!=null&&scanned.length()>0;
            lineGap(p,text(AppText.reference_scanned,15,true),4);
            if(!hasScanned)hint(p,AppText.reference_empty);
            else for(int i=0;i<scanned.length();i++){
                JSONObject entry=scanned.optJSONObject(i);
                if(entry==null)continue;
                String name=entry.optString("name");
                hint(p,name+" • "+songCount(entry.optLong("count"))+
                        (entry.optBoolean("legacy")?AppText.reference_date_missing:entry.optBoolean("complete")?"":AppText.reference_partial));
            }
            divider(p,14,16);
            TextView currentFolder=text(hasFolder?AppText.format(AppText.reference_active_folder,folder):AppText.reference_no_folder,15,true);currentFolder.setTag("reference-current-folder");lineGap(p,currentFolder,14);
            String result=reference.optString("lastResult");
            if(!result.isEmpty())hint(p,AppText.format(AppText.reference_last_result,result));
            JSONObject scan=reference.optJSONObject("scan");if(scan!=null&&(referenceScanning||Arrays.asList("error","stopped").contains(scan.optString("phase"))))hint(p,scan.optString("message"));
            LinearLayout actions=column();actions.setTag("reference-scan-actions");
            if(hasFolder){
                Button scanReference=button(referenceScanning?AppText.scan_stop:reference.optBoolean("currentScanned")?AppText.reference_rescan:AppText.reference_scan,()->command(referenceScanning?"stopReferenceScan":"scanReferenceFolder"));
                styleButton(scanReference,accent,primaryInk,false);scanReference.setTag("reference-scan-button");scanReference.setEnabled(referenceScanning||!busy);lineGap(actions,scanReference,8);
            }
            if(!referenceScanning){
                Button referenceFolder=button(hasFolder||hasScanned?AppText.reference_add_folder:AppText.reference_choose,()->command("pickReferenceFolder"));
                referenceFolder.setGravity(Gravity.CENTER);referenceFolder.setSingleLine(false);referenceFolder.setHorizontallyScrolling(false);referenceFolder.setTag("reference-folder-button");referenceFolder.setEnabled(!busy);lineGap(actions,referenceFolder,6);
            }
            lineGap(p,actions,8);
            if(hasScanned&&!referenceScanning){
                Button resetReference=resultLink(AppText.reference_reset,()->command("resetReferenceIndex"));
                resetReference.setTag("reference-scan-reset");resetReference.setEnabled(!busy);lineGap(p,resetReference,0);
            }
            p=settingsGroup(detailsPanel,AppText.settings_download_title_filter,R.drawable.entry_word_filter);
            help(p,AppText.quotas_p_5);
            wordFilters(p);
            help(p,AppText.quotas_p_6);
        }

        // The original 1.0.38 schedule page uses full-width automatic and date
        // groups even at desktop widths. Other settings retain their grid.
        if(!"schedule".equals(settingsPage)||layoutWidth()>=1100)arrangeCards(detailsPanel);
    }
    private static String displayIsoDate(String value){try{return gregorianLabel(LocalDate.parse(value));}catch(Exception ignored){return value;}}
    private void trafficReport(LinearLayout panel){
        LinearLayout periods=row();
        periods.setContentDescription(AppText.traffic_period_label);
        for(String key:new String[]{"today","cycle"}){
            String label="today".equals(key)?AppText.today:AppText.traffic_cycle;
            boolean selected=key.equals(trafficPeriod);
            Button period=button(label,()->{trafficPeriod=key;renderSettings();});
            styleButton(period,selected?accentSoft:control,selected?accent:foreground,true);
            period.setSelected(selected);
            weighted(periods,period);
        }
        line(panel,periods);
        JSONObject use=traffic.optJSONObject(trafficPeriod);
        // A single authoritative summary: settings above define the quota;
        // this card alone displays measured consumption for the chosen period.
        boolean cycle="cycle".equals(trafficPeriod);
        LinearLayout usage=quotaPanel(panel,AppText.usage_overview,R.drawable.entry_usage_overview);
        usage.setTag("general-usage-card");
        LinearLayout usageTitle=(LinearLayout)usage.getChildAt(0);
        TextView usageLabel=(TextView)usageTitle.getChildAt(1);
        usageLabel.setGravity(Gravity.CENTER);
        usageLabel.setTextAlignment(View.TEXT_ALIGNMENT_CENTER);
        // Balance the leading icon and its gap with a matching spacer.
        LinearLayout.LayoutParams emblem=(LinearLayout.LayoutParams)usageTitle.getChildAt(0).getLayoutParams();
        usageTitle.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);usageTitle.setPaddingRelative(0,0,0,0);
        Space balance=new Space(host);usageTitle.addView(balance,new LinearLayout.LayoutParams(emblem.width+emblem.getMarginEnd(),1));
        TextView periodDates=caption(cycle&&!traffic.optString("from").isEmpty()&&!traffic.optString("through").isEmpty()?AppText.format(AppText.traffic_cycle_dates,displayIsoDate(traffic.optString("from")),displayIsoDate(traffic.optString("through"))):AppText.today);periodDates.setGravity(Gravity.CENTER);lineGap(usage,periodDates,6);
        if(use!=null){
            long totalBytes=use.optLong("total");
            TextView volume=text(AppText.traffic_total+"   "+trafficBytes(totalBytes),17,true);
            volume.setTag("general-usage-total");volume.setTextColor(mint);volume.setGravity(Gravity.CENTER);volume.setTextAlignment(View.TEXT_ALIGNMENT_CENTER);lineGap(usage,volume,6);
            long limit=settings.generalMonthlyLimit();
            if(limit>0&&limit<Long.MAX_VALUE){
                long cycleUsed=cycle?totalBytes:traffic.optJSONObject("cycle")!=null?traffic.optJSONObject("cycle").optLong("total"):0;
                rail(usage,mint,AppText.graphic_volume_comparison).setProgress(comparison(cycleUsed,limit));
                TextView remaining=caption(AppText.format(AppText.traffic_remaining,trafficBytes(Math.max(0,limit-cycleUsed)),trafficBytes(limit)));
                remaining.setTag("general-usage-remaining");remaining.setGravity(Gravity.CENTER);remaining.setTextAlignment(View.TEXT_ALIGNMENT_CENTER);line(usage,remaining);
            }
            for(int i=0;i<usage.getChildCount();i++){View child=usage.getChildAt(i);if(child instanceof TextView){((TextView)child).setGravity(Gravity.CENTER);child.setTextAlignment(View.TEXT_ALIGNMENT_CENTER);}}
            LinearLayout usageBreakdown=column();usageBreakdown.setPadding(dp(12),dp(4),dp(12),dp(4));line(panel,usageBreakdown);
            JSONObject breakdown=use.optJSONObject("breakdown");
            String[][] purposes={{"saved",AppText.traffic_saved},{"scan",AppText.traffic_scan},{"search",AppText.traffic_search},{"metadata",AppText.traffic_metadata},{"preview",AppText.traffic_preview},{"failed",AppText.traffic_failed},{"filtered",AppText.traffic_filtered},{"duplicate",AppText.traffic_duplicate}};
            for(String[] purpose:purposes){
                long amount=breakdown==null?0:breakdown.optLong(purpose[0]);
                if(breakdown!=null&&"failed".equals(purpose[0]))amount+=breakdown.optLong("interrupted");
                TextView amountLabel=text(trafficBytes(amount),14,true);
                LinearLayout entry=row();
                entry.addView(caption(purpose[1]),new LinearLayout.LayoutParams(0,-2,1));
                entry.addView(amountLabel);
                usageBreakdown.addView(entry);
                rail(usageBreakdown,mint,AppText.graphic_traffic_ratio).setProgress(comparison(amount,totalBytes));
            }
        }else help(usage,AppText.usage_no_data);
        lineGap(panel,caption(AppText.traffic_measurement_help),8);
    }
    /** Keep tablet reference order, but balance incomplete desktop rows. */
    private void equalizeSettingsTiles(LinearLayout parent){
        int available=Math.max(dp(200),windowPixels()-2*screenGutter),width=available,height=0;
        if(layoutWidth()>=760){int columns=layoutWidth()>=1100?3:Math.max(2,Math.min(5,(available+dp(12))/dp(292)));width=Math.max(dp(120),(available-dp(12)*(columns-1))/columns);}
        for(int i=0;i<parent.getChildCount();i++){View tile=parent.getChildAt(i);tile.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(0,View.MeasureSpec.UNSPECIFIED));height=Math.max(height,tile.getMeasuredHeight());}
        for(int i=0;i<parent.getChildCount();i++)parent.getChildAt(i).setMinimumHeight(height);
    }
    private void arrangeSettingsMenu(LinearLayout parent){
        if(layoutWidth()<760)return;
        int available=Math.max(dp(280),windowPixels()-2*screenGutter);
        int columns=Math.max(2,Math.min(5,(available+dp(12))/dp(292)));
        boolean desktop=layoutWidth()>=1100;
        ArrayList<View> tiles=new ArrayList<>();
        while(parent.getChildCount()>0){tiles.add(parent.getChildAt(0));parent.removeViewAt(0);}
        // Keep desktop tile measurement consistent with equalizeSettingsTiles.
        if(desktop)columns=3;
        int tileWidth=Math.max(1,(available-dp(12)*(columns-1))/columns);
        for(int at=0;at<tiles.size();){
            int remaining=tiles.size()-at,actual=Math.min(columns,remaining);
            LinearLayout line=row();line.setTag(desktop?"desktop-settings-card-row":"wide-settings-card-row");
            line.setGravity(Gravity.TOP|(desktop?Gravity.CENTER_HORIZONTAL:Gravity.START));
            for(int col=0;col<(desktop?actual:columns);col++){
                View item=at<tiles.size()?tiles.get(at++):new View(host);
                if(!(item instanceof LinearLayout)){item.setVisibility(View.INVISIBLE);item.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);}
                LinearLayout.LayoutParams slot=desktop?new LinearLayout.LayoutParams(tileWidth,-1):new LinearLayout.LayoutParams(0,-1,1);
                if(col<(desktop?actual:columns)-1)slot.setMarginEnd(dp(12));line.addView(item,slot);
            }
            lineGap(parent,line,12);
        }
    }
    private void arrangeCards(LinearLayout parent){
        if(layoutWidth()<760||parent.getChildCount()<2)return;
        // On a desktop the tall preferences/access card previously left a
        // full row of unused space beside it. Keep logical column groups
        // without stretching short cards or hiding explanatory text.
        if(layoutWidth()>=1100&&"schedule".equals(settingsPage)){
            ArrayList<View> items=new ArrayList<>();while(parent.getChildCount()>0){items.add(parent.getChildAt(0));parent.removeViewAt(0);}
            LinearLayout columns=row(),right=column(),left=column();columns.setTag("desktop-schedule-columns");columns.setGravity(Gravity.TOP);
            for(int i=0;i<items.size();i++)lineGap(i%2==0?right:left,items.get(i),12);
            LinearLayout.LayoutParams slot=new LinearLayout.LayoutParams(0,-2,1);slot.setMarginEnd(wideGap());columns.addView(right,slot);columns.addView(left,new LinearLayout.LayoutParams(0,-2,1));lineGap(parent,columns,12);return;
        }
        if(layoutWidth()>=1100&&"storage".equals(settingsPage)&&parent.getChildCount()==3){
            View destination=parent.getChildAt(0),organization=parent.getChildAt(1),albums=parent.getChildAt(2);
            parent.removeAllViews();LinearLayout columns=row(),right=column(),left=column();columns.setTag("desktop-storage-columns");columns.setGravity(Gravity.TOP);
            lineGap(right,destination,0);lineGap(left,organization,12);lineGap(left,albums,0);
            LinearLayout.LayoutParams slot=new LinearLayout.LayoutParams(0,-2,1);slot.setMarginEnd(wideGap());columns.addView(right,slot);columns.addView(left,new LinearLayout.LayoutParams(0,-2,1));lineGap(parent,columns,12);return;
        }
        java.util.ArrayList<View> cards=new java.util.ArrayList<>();
        while(parent.getChildCount()>0){
            cards.add(parent.getChildAt(0));
            parent.removeViewAt(0);
        }
        for(int i=0;i<cards.size();){
            View first=cards.get(i++);if("full-width".equals(first.getTag())){lineGap(parent,first,12);continue;}
            if(i>=cards.size()||"full-width".equals(cards.get(i).getTag())){lineGap(parent,first,12);continue;}
            LinearLayout pair=row();pair.setTag("wide-settings-card-row");pair.setGravity(Gravity.TOP);
            LinearLayout.LayoutParams firstSlot=new LinearLayout.LayoutParams(0,-2,1);firstSlot.setMarginEnd(wideGap());
            pair.addView(first,firstSlot);pair.addView(cards.get(i++),new LinearLayout.LayoutParams(0,-2,1));
            lineGap(parent,pair,18);
        }
    }
    private void binaryChoice(LinearLayout parent,String label,boolean enabled,Consumer<Boolean> change){
        lineGap(parent,text(label,AppText.quotas_general_quota_mode.equals(label)?16:15,true),5);LinearLayout options=row();options.setTag("quota-mode-segments");options.setBackground(gradient(control,control,controlLine,12));options.setPadding(dp(3),dp(3),dp(3),dp(3));
        Button unlimited=button(AppText.settings_quota_none,()->change.accept(false)),limited=button(AppText.quota_limited,()->change.accept(true));segment(unlimited,!enabled);segment(limited,enabled);segmentItem(options,unlimited);segmentItem(options,limited);lineGap(parent,options,10);
    }
    private void quotaMode(LinearLayout parent,String label,String mode,boolean current){
        binaryChoice(parent,label,current,on->host.nativeCommand("setDownloadQuotaEnabled",obj("mode",mode,"enabled",on)));
    }
    private LinearLayout quotaPanel(LinearLayout parent,String label,int icon){
        LinearLayout panel=column();panel.setPadding(dp(14),dp(14),dp(14),dp(14));
        panel.setBackground(cardSurface(raised,raised,14));
        panelTitle(panel,label,icon,32,18,17,6);
        lineGap(parent,panel,12);return panel;
    }
    private void addQuotaPresets(LinearLayout parent,boolean monthly){
        int[] limits=monthly?new int[]{1024,5120,10240,20480}:new int[]{500,100,2048,1024};
        String[] labels=monthly?new String[]{AppText.quotas_daily_quota_fields_4,AppText.quota_preset_5gb,AppText.quota_preset_10gb,AppText.quota_preset_20gb}:new String[]{AppText.quotas_daily_quota_fields_3,AppText.quotas_daily_quota_fields_2,AppText.quotas_daily_quota_fields_5,AppText.quotas_daily_quota_fields_4};
        LinearLayout presets=null;
        for(int i=0;i<limits.length;i++){
            if(i%2==0){presets=row();presets.setContentDescription(monthly?AppText.settings_quota_monthly:AppText.quotas_daily_quota_fields_aria_label);lineGap(parent,presets,4);}
            int value=limits[i];
            Button preset=button(labels[i],()->save(monthly?"monthlyLimitMb":"dailyLimitMb",value));
            if((monthly?settings.monthlyLimitMb:settings.dailyLimitMb)==value)styleButton(preset,accentSoft,accent,true);
            weighted(presets,preset);
        }
    }
    private void help(LinearLayout parent,String description){
        if(description==null||description.isEmpty())return;
        TextView note=caption(description);note.setLineSpacing(dp(3),1.20f);
        // Keep short operational states visible. Collapse only longer explanatory text.
        if("settings".equals(screen)&&(description.length()>115||description.startsWith(AppText.quotas_monthly_quota_fields))){
            Button trigger=resultLink(AppText.settings_explain,()->{});trigger.setTypeface(android.graphics.Typeface.DEFAULT,android.graphics.Typeface.NORMAL);trigger.setTextSize(sp(14));
            if(parent.getChildCount()>0){
                View previous=parent.getChildAt(parent.getChildCount()-1);
                if(previous.getLayoutParams() instanceof LinearLayout.LayoutParams){
                    LinearLayout.LayoutParams lp=(LinearLayout.LayoutParams)previous.getLayoutParams();
                    lp.bottomMargin=Math.min(lp.bottomMargin,dp(1));
                }
            }
            trigger.setMinHeight(dp(40));trigger.setMinimumHeight(dp(40));
            trigger.setPadding(dp(4),0,dp(4),0);
            trigger.setGravity(Gravity.RIGHT|Gravity.CENTER_VERTICAL);
            note.setVisibility(View.GONE);plainDisclosureState(trigger,false);lineAtStart(parent,trigger,4);
            trigger.setOnClickListener(v->{boolean open=note.getVisibility()!=View.VISIBLE;note.setVisibility(open?View.VISIBLE:View.GONE);trigger.setText(open?AppText.settings_collapse:AppText.settings_explain);plainDisclosureState(trigger,open);});
        }
        line(parent,note);
    }
    private LinearLayout settingsGroup(LinearLayout parent,String label,int icon){
        LinearLayout group=column();
        card(group);
        panelTitle(group,label,icon);
        lineGap(parent,group,12);
        return group;
    }
    private void settingsEntry(LinearLayout parent,String page,String label,String description,int resource){
        LinearLayout tile=row();
        card(tile);boolean desktop=layoutWidth()>=1100;
        tile.setBackground(cardSurface(raised,surface,20));
        tile.setPadding(dp(desktop?20:14),dp(desktop?24:14),dp(desktop?20:14),dp(desktop?24:14));
        tile.setMinimumHeight(dp(desktop?138:layoutWidth()>=760?90:78));
        tile.setForeground(new android.graphics.drawable.RippleDrawable(
                ColorStateList.valueOf(0x22009e80),null,bg(Color.WHITE,false)));
        tile.setOnClickListener(v->openSettingsPage(page));
        tile.setFocusable(true);
        ImageView icon=new ImageView(host);
        icon.setImageDrawable(tintedIcon(resource,accent,desktop?28:22));
        icon.setScaleType(ImageView.ScaleType.CENTER);
        icon.setBackground(gradient(accentSoft,raised,border,14));
        LinearLayout.LayoutParams iconLayout=new LinearLayout.LayoutParams(dp(desktop?54:40),dp(desktop?54:40));
        iconLayout.setMarginEnd(dp(12));
        tile.addView(icon,iconLayout);
        LinearLayout copy=column();
        lineGap(copy,text(label,desktop?21:18,true),6);
        copy.addView(caption(description));
        tile.addView(copy,new LinearLayout.LayoutParams(0,-2,1));
        ImageView chevron=new ImageView(host);
        chevron.setImageDrawable(tintedIcon(R.drawable.entry_back,accent,18));
        chevron.setScaleType(ImageView.ScaleType.CENTER);
        tile.addView(chevron,new LinearLayout.LayoutParams(dp(25),dp(28)));
        lineGap(parent,tile,12);
    }
    private void renderSourceSettings(LinearLayout parent){
        LinearLayout orderPanel=column();
        orderPanel.setTag("source-order-controls");card(orderPanel);orderPanel.setPadding(dp(12),dp(10),dp(12),dp(10));
        Button orderButton=button(AppText.sources_order,()->{
            sourceOrderOpen=!sourceOrderOpen;
            renderSettings();
        });
        styleButton(orderButton,Color.TRANSPARENT,accent,false);orderButton.setTextSize(sp(18));orderButton.setTypeface(Typeface.DEFAULT,Typeface.BOLD);
        orderButton.setMinHeight(dp(44));orderButton.setMinimumHeight(dp(44));orderButton.setGravity(Gravity.CENTER);
        orderButton.setCompoundDrawablesRelative(null,null,tintedIcon(sourceOrderOpen?R.drawable.entry_up:R.drawable.entry_expand,accent,14),null);
        lineGap(orderPanel,orderButton,0);
        if(sourceOrderOpen){
            LinearLayout ordered=column();ordered.setTag("source-order-card");divider(orderPanel,4,8);
            renderSourceOrder(ordered);lineGap(orderPanel,ordered,0);
        }
        boolean wide=layoutWidth()>=760,desktop=desktopSourceGrid();
        LinearLayout sourceColumns=wide?row():column();sourceColumns.setTag(desktop?"desktop-source-columns":wide?"wide-source-columns":"source-columns");sourceColumns.setGravity(Gravity.TOP);
        LinearLayout siteColumn=column(),driveColumn=column();
        if(wide){LinearLayout.LayoutParams slot=new LinearLayout.LayoutParams(0,-2,desktop?2:1);slot.setMarginEnd(wideGap());sourceColumns.addView(siteColumn,slot);sourceColumns.addView(driveColumn,new LinearLayout.LayoutParams(0,-2,1));}
        else{line(sourceColumns,siteColumn);line(sourceColumns,driveColumn);}
        line(parent,sourceColumns);
        section(siteColumn,AppText.sources_p_3);
        LinearLayout sites=column();
        line(siteColumn,sites);
        if(!BuildConfig.PERSONAL_EDITION)for(String source:new String[]{"nigun","news","bot","shmil"}){
            switch(source){
                case "nigun":sourceCard(sites,source,settings.sourceNigun,v->save("sourceNigun",v));break;
                case "news":sourceCard(sites,source,settings.sourceNews,v->save("sourceNews",v));break;
                case "shmil":sourceCard(sites,source,settings.sourceShmil,v->save("sourceShmil",v));break;
                case "bot":sourceCard(sites,source,settings.sourceBot,v->save("sourceBot",v));break;
                default:break;
            }
        }
        for(PersonalSite site:settings.personalSites)
            sourceCard(sites,site.id,site.enabled,on->saveSite(site,new PersonalSite(site.url,on,site.name)));
        if(desktop){
            ArrayList<View> cards=new ArrayList<>();
            while(sites.getChildCount()>0){cards.add(sites.getChildAt(0));sites.removeViewAt(0);}
            for(int i=0;i<cards.size();i+=2){
                LinearLayout pair=new AlignedPair("desktop-source-card-row");
                LinearLayout.LayoutParams first=new LinearLayout.LayoutParams(0,-2,1);first.setMarginEnd(dp(12));
                pair.addView(cards.get(i),first);
                if(i+1<cards.size())pair.addView(cards.get(i+1),new LinearLayout.LayoutParams(0,-2,1));
                else{
                    android.widget.Space empty=new android.widget.Space(host);
                    empty.setVisibility(View.INVISIBLE);
                    pair.addView(empty,new LinearLayout.LayoutParams(0,0,1));
                }
                lineGap(sites,pair,12);
            }
        }
        lineGap(siteColumn,orderPanel,12);
        section(driveColumn,AppText.sources_summary);
        LinearLayout personal=settingsGroup(driveColumn,AppText.personal_sites,R.drawable.nav_sources);
        lineGap(personal,caption(AppText.personal_site_help),8);
        line(personal,settingButton(AppText.personal_site_add,this::addSiteDialog));
        LinearLayout drive=settingsGroup(driveColumn,AppText.sources_p_4,R.drawable.entry_cloud_folder);
        Switch driveToggle=settingSwitch(AppText.source_drive,settings.driveEnabled);driveToggle.setContentDescription(AppText.sources_drive_enabled_aria_label);driveToggle.setOnCheckedChangeListener((v,checked)->save("driveEnabled",checked));lineGap(drive,driveToggle,8);
        if(settings.effectiveDriveSources().isEmpty())help(drive,AppText.sources_drive_none);else statusForSource(drive,"drive");
        help(drive,BuildConfig.DRIVE_OAUTH?AppText.drive_shared_help:AppText.sources_p_5);
        List<DriveSource> drives=settings.effectiveDriveSources();
        if(drives.isEmpty())help(drive,AppText.sources_drive_sources_empty);
        for(int i=0;i<drives.size();i++)driveFolderCard(drive,drives.get(i),i);
        Button add=button(AppText.sources_add_drive_folder,()->editDrive(-1));
        styleButton(add,accentSoft,accent,true);add.setEnabled(drives.size()<20);line(drive,add);
        help(drive,drives.size()>=20?AppText.sources_drive_editor_4:drives.isEmpty()?AppText.sources_drive_source_limit:AppText.format(AppText.drive_folder_count,drives.size()));
        toggle(drive,AppText.storage_strong_2,settings.driveRecursive,v->save("driveRecursive",v));
        help(drive,AppText.storage_small_2);

        LinearLayout keyDetails=column();
        boolean enabled=settings.useDriveKey;
        toggle(drive,AppText.drive_key_toggle,enabled,on->{
            keyDetails.setVisibility(on?View.VISIBLE:View.GONE);
            save("useDriveKey",on);
        });
        drive.addView(keyDetails);
        keyDetails.setVisibility(enabled?View.VISIBLE:View.GONE);
        line(keyDetails,settingButton(settings.driveApiKey.isEmpty()?AppText.drive_key_enter:AppText.drive_key_edit,()->textEdit(AppText.drive_key_label,settings.driveApiKey,true,v->save("driveApiKey",v))));
        help(keyDetails,AppText.drive_key_help);
    }
    private final ExecutorService siteWorker=MainActivity.shortExecutor("personal-catalog");
    private void scanPersonalSite(PersonalSite site){
        java.util.concurrent.atomic.AtomicBoolean stop=new java.util.concurrent.atomic.AtomicBoolean();
        AlertDialog dialog=NativeDialogs.builder(host).setTitle(site.name)
                .setMessage(AppText.format(AppText.personal_catalog_progress,0))
                .setNegativeButton(AppText.scan_stop,null).show();
        dialog.setCanceledOnTouchOutside(false);
        dialog.setOnDismissListener(ignored->stop.set(true));
        AppSettings config=settings;
        siteWorker.execute(()->{
            String result;
            try{
                SourceRepository repository=new SourceRepository(host,config,()->stop.get()||Thread.currentThread().isInterrupted());
                result=repository.buildPersonalCatalog(site,pages->host.runOnUiThread(()->{
                    if(dialog.isShowing())dialog.setMessage(AppText.format(AppText.personal_catalog_progress,pages));
                }));
                result+="\n"+AppText.format(AppText.personal_catalog_count,SearchArchive.get(host).personalCount(site));
            }catch(Exception e){result=SyncWorker.friendly(e);}
            String message=result;
            host.runOnUiThread(()->{
                if(destroyed)return;
                if(dialog.isShowing()){
                    dialog.setMessage(message);
                    dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setText(AppText.confirm_ok);
                }
                if(active&&"sources".equals(screen))renderSettingsContent();
            });
        });
    }
    private void addSiteDialog(){
        LinearLayout panel=column();panel.setPadding(dp(20),dp(12),dp(20),dp(8));
        EditText address=edit("",false),name=edit("",false);
        address.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_URI);
        address.setTextDirection(View.TEXT_DIRECTION_LTR);
        address.setHint(AppText.personal_site_address);name.setHint(AppText.personal_site_name);
        address.setSingleLine(true);name.setSingleLine(true);
        name.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_NEXT);
        lineGap(panel,name,8);lineGap(panel,address,0);
        ScrollView fields=new DesktopScrollView(host);
        fields.addView(panel,new ScrollView.LayoutParams(-1,-2));
        AlertDialog dialog=NativeDialogs.builder(host).setTitle(AppText.personal_site_add).setView(fields)
            .setPositiveButton(AppText.save_action,null).setNegativeButton(AppText.cancel,null).show();
        if(dialog.getWindow()!=null)dialog.getWindow().setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
            try{
                saveSite(null,PersonalSite.entered(address.getText().toString(),name.getText().toString()));
                dialog.dismiss();
            }catch(UserMessage.Input invalid){address.setError(SyncWorker.friendly(invalid));}
        });
    }
    private void saveSite(PersonalSite old,PersonalSite replacement){
        java.util.List<PersonalSite> sites=new java.util.ArrayList<>(settings.personalSites);
        if(old==null)sites.add(replacement);
        else {
            int index=PersonalSite.findIndex(sites,old.id);
            if(index<0)return;
            if(replacement==null)sites.remove(index);else sites.set(index,replacement);
        }
        JSONArray rows=PersonalSite.encode(sites);
        PersonalSite.parse(rows);
        if(old!=null&&replacement==null)SiteAccount.disconnect(host,old.id);
        save("personalSites",rows);
    }
    private void sourceCard(LinearLayout parent,String source,boolean enabled,Consumer<Boolean> change){
        LinearLayout cardBody=column();
        card(cardBody);
        LinearLayout top=row();
        Switch toggle=settingSwitch("",enabled);toggle.setContentDescription("nigun".equals(source)?AppText.sources_source_nigun_aria_label:"news".equals(source)?AppText.sources_source_news_aria_label:"bot".equals(source)?AppText.sources_source_bot_aria_label:AppText.sources_source_shmil_aria_label);
        boolean news="news".equals(source), bot="bot".equals(source);
        int tone=news?mint:bot?("light".equals(settings.theme)?0xff94533e:0xffe8b4a0):accent;
        int icon="nigun".equals(source)?R.drawable.source_wave:bot?R.drawable.source_spark:R.drawable.track_note;
        ImageView logo=new ImageView(host);logo.setImageDrawable(tintedIcon(icon,tone,21));logo.setScaleType(ImageView.ScaleType.CENTER);
        logo.setBackground(gradient(news?mintSoft:accentSoft,news?mintSoft:accentSoft,0,12));
        LinearLayout.LayoutParams logoSize=new LinearLayout.LayoutParams(dp(38),dp(38));logoSize.setMarginEnd(dp(9));top.addView(logo,logoSize);
        PersonalSite site=settings.site(source);
        top.addView(text(site==null?sourceLabel(source):site.name,19,true),new LinearLayout.LayoutParams(0,-2,1));
        if(site!=null){
            toggle.setContentDescription(site.name);
            cardBody.setTag("personal-site-card:"+site.id);
            logo.setImageDrawable(tintedIcon(R.drawable.action_clear,accent,18));
            logo.setContentDescription(AppText.personal_site_remove+" "+site.name);
            logo.setFocusable(true);
            logo.setOnClickListener(v->confirm(AppText.format(AppText.personal_site_confirm,site.name),()->saveSite(site,null)));
            logo.setBackground(new android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf((accent&0xffffff)|0x32000000),logo.getBackground(),null));
            top.post(()->{
                android.graphics.Rect bounds=new android.graphics.Rect();
                logo.getHitRect(bounds);bounds.inset(-dp(5),-dp(5));
                top.setTouchDelegate(new android.view.TouchDelegate(bounds,logo));
            });
        }
        toggle.setShowText(false);toggle.setSwitchMinWidth(dp(48));toggle.setMinimumHeight(dp(44));top.addView(toggle,new LinearLayout.LayoutParams(-2,dp(44)));
        toggle.setOnCheckedChangeListener((v,checked)->change.accept(checked));
        cardBody.addView(top);divider(cardBody,14,10);
        statusForSource(cardBody,source);
        if(site!=null){
            TextView personalCount=caption("");
            personalCount.setTag("personal-catalog-count:"+site.id);
            personalCount.setVisibility(View.GONE);lineGap(cardBody,personalCount,6);
            reader.execute(()->{
                String info;
                try{
                    long count=SearchArchive.get(host).personalCount(site);
                    boolean pendingPages=host.getSharedPreferences("source_status",android.content.Context.MODE_PRIVATE)
                            .contains("web-progress-"+site.id);
                    info=AppText.format(AppText.personal_catalog_count,String.format(Locale.US,"%,d",count));
                    if(pendingPages)info+="\n"+AppText.personal_site_partial;
                }catch(RuntimeException unavailable){info=AppText.personal_catalog_unavailable;}
                String message=info;
                host.runOnUiThread(()->{
                    if(destroyed)return;
                    personalCount.setText(message);personalCount.setVisibility(View.VISIBLE);
                });
            });
            if(site.enabled)line(cardBody,settingButton(AppText.personal_catalog_scan,()->scanPersonalSite(site)));
            if(SiteAccount.profile(host,site.id).isEmpty())
                line(cardBody,settingButton(AppText.site_sign_in,()->SiteAccount.show(host,site,this::renderSettingsContent)));
            else line(cardBody,settingButton(AppText.site_sign_out,()->{
                SiteAccount.disconnect(host,site.id);renderSettingsContent();
            }));
        }
        lineGap(parent,cardBody,12);
    }
    private JSONObject recordedSource(String source){
        for(int i=0;i<sourceDetails.length();i++){
            JSONObject value=sourceDetails.optJSONObject(i);
            if(value!=null&&source.equals(value.optString("id")))return value;
        }
        return null;
    }
    private static String songCount(long count){return AppText.format(count==1?AppText.song_count_one:AppText.song_count_many,String.format(Locale.US,"%,d",count));}
    private String sourceCounts(JSONObject status){
        long matching=status.optLong("matchingCount"),eligible=status.optLong("eligibleCount");
        long undated=status.optLong("undatedCount"),filtered=status.optLong("wordFilteredCount");
        if(matching==eligible&&undated==0&&filtered==0)return AppText.format(AppText.songs_available,songCount(eligible));
        if(settings.continuousUpdates)return songCount(matching)+(settings.newOnly()?AppText.sources_source_counts_text:AppText.sources_source_counts_text_2)
                +" · "+songCount(eligible)+AppText.sources_source_counts_text_3
                +(filtered>0?" "+songCount(filtered)+AppText.sources_source_counts_text_4:"");
        boolean bot="bot".equals(status.optString("id"));
        String result=songCount(matching)+(bot?AppText.sources_source_counts_text_8:AppText.sources_source_counts_text_5+" · ")
                +eligible+(eligible==1?AppText.sources_source_counts_text_6:AppText.sources_source_counts_text_7);
        if(bot&&undated>0)result+=AppText.sources_source_counts_text_9;
        long included=bot?0:status.optLong("includedUndatedCount");
        if(included>0)result+=AppText.sources_source_counts_text_10+songCount(included)+AppText.sources_source_counts_text_11;
        if(!bot&&undated>included)result+=" "+songCount(undated-included)+AppText.home_catalog_range_19
                +(undated-included==1?AppText.sources_source_counts_text_12:AppText.sources_source_counts_text_13);
        if(filtered>0)result+=" "+songCount(filtered)+AppText.sources_source_counts_text_4;
        return result;
    }
    private String recordedStatus(JSONObject status,boolean folder){
        if(status==null)return folder?AppText.sources_drive_unchecked:AppText.home_never_updated;
        String phase=status.optString("status"),message=status.optString("message"),error=status.optString("error");
        if("error".equals(phase)||"failed".equals(phase)||!error.isEmpty())
            return !error.isEmpty()?(message.isEmpty()||message.equals(error)?error:message+" - "+error):!message.isEmpty()?message:!connected?AppText.source_check_offline:AppText.source_check_failed;
        if("partial".equals(phase))return !message.isEmpty()?message:!connected?AppText.source_incomplete:AppText.source_incomplete_details;
        if("disabled".equals(phase))return AppText.source_not_checked ;
        // A stored local count is not a live provider check. Never call a
        // previously untested source available just because its catalog exists.
        if("ok".equals(phase)||"success".equals(phase))return folder?AppText.sources_drive_available:AppText.sources_available;
        return message.isEmpty()?(folder?AppText.sources_drive_unchecked:AppText.home_never_updated):message;
    }
    private void statusForSource(LinearLayout parent,String source){
        if(!settings.sourceEnabled(source)){help(parent,AppText.sources_disabled);return;}
        if("drive".equals(source)&&settings.effectiveDriveSources().stream().noneMatch(d->d.enabled)){
            help(parent,AppText.sources_sources);return;
        }
        JSONObject status=recordedSource(source);
        String phase=status==null?"":status.optString("status");
        int tone="error".equals(phase)||"failed".equals(phase)?("light".equals(settings.theme)?0xffa32936:0xffff9a9a):
                "partial".equals(phase)?("light".equals(settings.theme)?0xff845923:0xffe9b674):
                "ok".equals(phase)||"success".equals(phase)?mint:muted;
        TextView line=caption(recordedStatus(status,false));line.setTextColor(tone);
        line.setCompoundDrawablesRelative(tintedIcon(R.drawable.status_dot,tone,6),null,null,null);line.setCompoundDrawablePadding(dp(5));
        lineGap(parent,line,6);
        if(status!=null&&status.has("matchingCount")){
            help(parent,sourceCounts(status));
            if(status.optLong("matchingCount")>0)
                rail(parent,tone,AppText.graphic_source_ratio).setProgress(comparison(status.optLong("eligibleCount"),status.optLong("matchingCount")));
        }
    }
    private void driveFolderCard(LinearLayout parent,DriveSource source,int index){
        LinearLayout entry=column();entry.setTag("drive-folder:"+source.id);
        entry.setBackground(cardSurface(raised,surface,12));entry.setPadding(dp(10),dp(10),dp(10),dp(10));
        String label=source.name.isEmpty()?AppText.format(AppText.drive_folder_number,index+1):source.name;
        LinearLayout title=row();title.addView(text(label,16,true),new LinearLayout.LayoutParams(0,-2,1));
        Button edit=iconButton(R.drawable.entry_folder,AppText.format(AppText.drive_edit_folder,label),()->editDrive(index));
        title.addView(edit,new LinearLayout.LayoutParams(dp(44),dp(44)));lineGap(entry,title,5);
        TextView link=caption(source.url);link.setTextDirection(View.TEXT_DIRECTION_LTR);link.setGravity(Gravity.RIGHT);link.setMaxLines(2);link.setEllipsize(TextUtils.TruncateAt.END);lineGap(entry,link,6);
        if(BuildConfig.DRIVE_OAUTH){
            if(DriveAccess.account(host,source.id).isEmpty()){
                line(entry,settingButton(AppText.drive_account_connect,()->confirm(AppText.drive_account_info,()->
                        host.startActivityForResult(new android.content.Intent(host,DriveConsentActivity.class)
                                .putExtra("folder",source.id),7321))));
            }else line(entry,settingButton(AppText.drive_account_disconnect,()->{
                DriveAccess.bind(host,source.id,null);
                renderSettingsContent();
            }));
        }
        Switch enabled=settingSwitch(AppText.drive_pause,!source.enabled);
        enabled.setContentDescription(AppText.format(AppText.drive_pause_named,label));enabled.setTag("drive-folder-toggle:"+source.id);
        enabled.setOnCheckedChangeListener((v,on)->host.nativeCommand("setDriveFolderEnabled",obj("id",source.id,"enabled",!on)));lineGap(entry,enabled,6);
        JSONObject drive=recordedSource("drive"),status=null;
        JSONArray folders=drive==null?null:drive.optJSONArray("folders");
        if(folders!=null)for(int i=0;i<folders.length();i++){
            JSONObject f=folders.optJSONObject(i);if(f!=null&&source.id.equals(f.optString("id"))){status=f;break;}
        }
        TextView health=caption(!source.enabled?AppText.sources_drive_folder_disabled:!settings.driveEnabled?AppText.sources_drive_disabled:recordedStatus(status,true));
        health.setTag("drive-folder-health:"+source.id);lineGap(entry,health,5);
        if(source.enabled&&settings.driveEnabled&&status!=null&&status.has("matchingCount"))help(entry,sourceCounts(status));
        Button remove=resultLink(AppText.sources_drive_editor_remove,()->confirm(AppText.format(AppText.drive_remove_confirm,label),()->host.nativeCommand("removeDriveFolder",obj("id",source.id))));
        remove.setGravity(Gravity.END|Gravity.CENTER_VERTICAL);remove.setContentDescription(AppText.format(AppText.drive_folder_remove_accessibility,label));lineGap(entry,remove,0);
        lineGap(parent,entry,8);
    }
    private void renderSourceOrder(LinearLayout parent){
        help(parent,AppText.sources_p_2);
        List<String> order=settings.scanOrder();
        for(int i=0;i<order.size();i++){
            final int index=i;
            LinearLayout line=row();
            TextView rank=text(Integer.toString(i+1),13,false);rank.setGravity(Gravity.CENTER);rank.setTextColor(accent);rank.setBackground(gradient(accentSoft,accentSoft,0,7));
            LinearLayout.LayoutParams rankSize=new LinearLayout.LayoutParams(dp(25),dp(25));rankSize.setMarginEnd(dp(9));line.addView(rank,rankSize);
            TextView label=text(displaySource(order.get(i)),15,true);
            line.addView(label,new LinearLayout.LayoutParams(0,-2,1));
            Button up=iconButton(R.drawable.entry_up,AppText.format(AppText.source_move_up,displaySource(order.get(i))),()->moveSource(index,-1));
            Button down=iconButton(R.drawable.entry_expand,AppText.format(AppText.source_move_down,displaySource(order.get(i))),()->moveSource(index,1));
            up.setEnabled(i>0);
            down.setEnabled(i+1<order.size());
            styleButton(up,control,accent,true);styleButton(down,control,accent,true);up.setCompoundDrawables(null,tintedIcon(R.drawable.entry_up,accent,23),null,null);down.setCompoundDrawables(null,tintedIcon(R.drawable.entry_expand,accent,23),null,null);up.setPadding(0,dp(8),0,dp(8));down.setPadding(0,dp(8),0,dp(8));
            up.setAlpha(up.isEnabled()?1f:.35f);down.setAlpha(down.isEnabled()?1f:.35f);
            LinearLayout.LayoutParams upSlot=new LinearLayout.LayoutParams(dp(40),dp(40));upSlot.setMarginEnd(dp(5));line.addView(up,upSlot);
            line.addView(down,new LinearLayout.LayoutParams(dp(40),dp(40)));
            lineGap(parent,line,0);if(i+1<order.size())divider(parent,4,4);
        }
    }
    private void moveSource(int index,int direction){
        ArrayList<String> order=new ArrayList<>(settings.scanOrder());
        Collections.swap(order,index,index+direction);
        for(String id:SOURCES)if(!order.contains(id))order.add(id);
        save("sourceOrder",new JSONArray(order));
    }
    private void editDrive(int index){
        List<DriveSource> current=settings.effectiveDriveSources();
        DriveSource old=index<0?null:current.get(index);
        if(old==null&&current.size()>=20){message(AppText.sources_drive_editor_4,true);return;}
        LinearLayout p=column();p.setPadding(dp(20),dp(12),dp(20),dp(10));
        EditText name=edit(old==null?"":old.name,false),url=edit(old==null?"":old.url,false);
        name.setSingleLine(true);name.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(80)});
        url.setSingleLine(true);url.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_URI);
        url.setTextDirection(View.TEXT_DIRECTION_LTR);url.setGravity(Gravity.LEFT|Gravity.CENTER_VERTICAL);
        url.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(4096)});
        name.setHint(AppText.sources_drive_editor_2);url.setHint(AppText.sources_drive_editor);
        line(p,text(AppText.sources_drive_editor_label,16,true));
        LinearLayout nameField=row();nameField.addView(name,new LinearLayout.LayoutParams(0,-2,1));clearTextButton(nameField,name,null);lineGap(p,nameField,10);
        line(p,text(AppText.sources_drive_editor_label_2,16,true));
        LinearLayout urlField=row();urlField.addView(url,new LinearLayout.LayoutParams(0,-2,1));clearTextButton(urlField,url,null);lineGap(p,urlField,10);
        Switch enabled=settingSwitch(AppText.drive_pause,old!=null&&!old.enabled);if(old!=null){lineGap(p,enabled,5);help(p,AppText.drive_pause_help);}
        ScrollView scroll=new DesktopScrollView(host);scroll.addView(p);
        AlertDialog dialog=NativeDialogs.builder(host).setTitle(AppText.drive_folder_title).setView(scroll)
                .setNegativeButton(AppText.cancel,null).setPositiveButton(AppText.save_action,null).create();
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
            try{
                DriveSource item=new DriveSource(url.getText().toString(),name.getText().toString(),!enabled.isChecked());
                for(DriveSource saved:current)if(item.id.equals(saved.id)&&(old==null||!old.id.equals(saved.id)))
                    throw new UserMessage.Input(AppText.app_settings_illegal_argument_exception_16);
                host.nativeCommand("editDriveFolder",obj("oldId",old==null?"":old.id,"folder",item.toJson()));dialog.dismiss();
            }catch(Exception e){url.setError(SyncWorker.friendly(e));}
        });
    }
    private void weekdayPicker(LinearLayout parent){
        line(parent,text(AppText.auto_when,15,true));
        String[] days={AppText.schedule_button,AppText.schedule_button_2,AppText.schedule_button_3,AppText.schedule_button_4,AppText.schedule_button_5,AppText.schedule_button_6,AppText.schedule_button_7};
        String[] accessible={AppText.weekday_sun,AppText.weekday_mon,AppText.weekday_tue,AppText.weekday_wed,AppText.weekday_thu,AppText.weekday_fri,AppText.weekday_sat};
        LinearLayout week=null;
        int width=layoutWidth();
        boolean twoRows=false;
        for(int i=0;i<days.length;i++){
            if(i==0||i==4&&twoRows){week=row();week.setContentDescription(AppText.settings_weekdays);lineGap(parent,week,6);}
            int bit=1<<i;
            boolean enabled=(settings.updateDays&bit)!=0;
            Button day=button(days[i],()->save("updateDays",settings.updateDays^bit));
            day.setContentDescription(accessible[i]);
            day.setSelected(enabled);
            styleButton(day,enabled?0xff5b44b8:Color.TRANSPARENT,enabled?Color.WHITE:foreground,!enabled);day.setTypeface(Typeface.DEFAULT,Typeface.BOLD);
            day.setPadding(0,dp(3),0,dp(3));day.setTextSize(sp(width<=430?14:16));day.setMinimumHeight(dp(38));day.setMinHeight(dp(38));
            LinearLayout.LayoutParams slot=new LinearLayout.LayoutParams(0,-2,1);slot.setMarginEnd(dp(i==6?0:2));week.addView(day,slot);
        }
        if(settings.updateDays==0)help(parent,AppText.auto_no_days);
    }
    /** Exactly the same two HH:mm fields and 24-hour chooser on every
     * window. Responsive layout may resize the fields, not change the
     * interaction from a dialog into four independent dropdowns. */
    private LinearLayout scheduleTime(String label,String key,String value){
        LinearLayout field=column();TextView name=text(label,15,true);name.setGravity(Gravity.CENTER);lineGap(field,name,5);
        Button choose=settingButton(value,()->time(label,key));
        choose.setTag("schedule-time:"+key);
        choose.setGravity(Gravity.CENTER);choose.setTextDirection(View.TEXT_DIRECTION_LTR);
        choose.setCompoundDrawablesRelative(null,null,null,null);
        choose.setPadding(dp(6),dp(4),dp(6),dp(4));
        choose.setMinHeight(dp(44));choose.setMinimumHeight(dp(44));
        fitMetric(choose,15);
        choose.setContentDescription(label+" — "+value);
        lineGap(field,choose,0);return field;
    }
    private LinearLayout disclosure(LinearLayout parent,String label){
        LinearLayout wrapper=column(),content=column();content.setVisibility(View.GONE);
        Button open=settingButton(label,()->{});open.setTextSize(sp(15));styleButton(open,control,foreground,true);
        open.setCompoundDrawablesRelative(null,null,tintedIcon(R.drawable.entry_expand,muted,16),null);
        open.setOnClickListener(v->{boolean visible=content.getVisibility()!=View.VISIBLE;content.setVisibility(visible?View.VISIBLE:View.GONE);open.setCompoundDrawablesRelative(null,null,tintedIcon(visible?R.drawable.entry_up:R.drawable.entry_expand,muted,16),null);});
        line(wrapper,open);wrapper.addView(content);lineGap(parent,wrapper,12);return content;
    }
    private void updateDateControls(LinearLayout parent){
        boolean historical=!settings.newOnly();LocalDate today=LocalDate.now();
        LocalDate start=historical?("range".equals(settings.dateMode)?LocalDate.parse(settings.dateFrom):"hebrewMonth".equals(settings.dateMode)?NativeCalendar.monthStart(today,ZoneId.systemDefault()):today.minusDays(settings.lookbackDays-1L)):NativeCalendar.monthStart(today,ZoneId.systemDefault());
        LinearLayout options=row();options.setTag("historical-date-policy");options.setContentDescription(AppText.schedule_date_mode_aria_label);
        Button onlyNew=button(AppText.schedule_new,()->{}),earlier=button(AppText.range_include_earlier,()->{});
        segment(onlyNew,!historical);segment(earlier,historical);options.setBackground(gradient(control,control,border,12));options.setPadding(dp(3),dp(3),dp(3),dp(3));
        onlyNew.setOnClickListener(v->{if(!historical)return;segment(onlyNew,true);segment(earlier,false);onlyNew.setEnabled(false);earlier.setEnabled(false);save("dateMode","new");});
        earlier.setOnClickListener(v->{if(historical)return;segment(earlier,true);segment(onlyNew,false);onlyNew.setEnabled(false);earlier.setEnabled(false);host.nativeCommand("saveSettings",obj("dateMode","range","dateFrom",start.toString(),"lookbackDays",Math.max(1,(int)java.time.temporal.ChronoUnit.DAYS.between(start,today)+1)));});
        segmentItem(options,onlyNew);segmentItem(options,earlier);lineGap(parent,options,12);
        // A cancelled archive confirmation or failed save must restore the actual persisted choice.
        datePolicyControls=options;
        help(parent,historical?AppText.schedule_date_range_fields:AppText.schedule_new_updates_help);
        if(!historical)return;
        boolean heb="hebrew".equals(settings.dateCalendar);
        dateEndpoint(parent,AppText.calendar_start,start.toString(),heb,chosen->{LocalDate from=LocalDate.parse(chosen);if(from.isAfter(today)){message(AppText.native_calendar_error,true);return;}host.nativeCommand("saveSettings",obj("dateMode","range","dateFrom",chosen,"lookbackDays",Math.max(1,(int)java.time.temporal.ChronoUnit.DAYS.between(from,today)+1)));},useHebrew->save("dateCalendar",useHebrew?"hebrew":"gregorian"));
        int priorDays=(int)java.time.temporal.ChronoUnit.DAYS.between(start,today);
        numericField(parent,AppText.range_days_label,Integer.toString(priorDays),false,"",raw->{
            int days=Integer.parseInt(raw);
            if(days<0||days>36499)throw new IllegalArgumentException();
            host.nativeCommand("saveSettings",obj("dateMode","range","dateFrom",today.minusDays(days).toString(),"lookbackDays",days+1));
        });
        lineGap(parent,caption(AppText.schedule_offset_help),6);
    }
    private void wordFilters(LinearLayout panel){
        line(panel,text(AppText.quotas_excluded_word_input,16,true));
        EditText input=edit("",false);
        input.setSingleLine(true);
        input.setHint(AppText.quotas_excluded_word_input_placeholder);
        input.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(TitleFilter.MAX_WORD_CHARS)});
        LinearLayout entry=row();
        LinearLayout editor=row();editor.setBackground(bg(background,true));editor.setBaselineAligned(false);
        input.setBackground(null);input.setGravity(Gravity.RIGHT|Gravity.CENTER_VERTICAL);
        editor.addView(input,new LinearLayout.LayoutParams(0,-2,1));clearTextButton(editor,input,null);
        entry.addView(editor,new LinearLayout.LayoutParams(0,-2,1));
        Runnable add=()->{
            JSONArray values=new JSONArray(settings.excludedTitleWords);
            values.put(input.getText().toString().trim());
            try{TitleFilter.parse(values);save("excludedTitleWords",values);}
            catch(IllegalArgumentException error){input.setError(error.getMessage());}
        };
        input.setMinHeight(dp(48));Button addWord=button(AppText.quotas_excluded_word_add,add);addWord.setMinHeight(dp(48));
        LinearLayout.LayoutParams addSlot=new LinearLayout.LayoutParams(-2,-2);addSlot.setMarginStart(dp(8));entry.addView(addWord,addSlot);
        line(panel,entry);
        WordList words=new WordList(host,dp(6));words.setTag("word-list");
        words.setContentDescription(AppText.quotas_excluded_word_list_aria_label);
        panel.addView(words,new LinearLayout.LayoutParams(-1,-2));
        for(String word:settings.excludedTitleWords){
            if(!wordFiltersExpanded&&words.getChildCount()>=3)break;
            Button chip=button(word,()->{
                List<String> remaining=new ArrayList<>(settings.excludedTitleWords);
                remaining.remove(word);save("excludedTitleWords",new JSONArray(remaining));
            });
            chip.setTextSize(sp(14));chip.setMinHeight(dp(36));chip.setMinimumHeight(dp(36));
            chip.setPadding(dp(9),dp(4),dp(9),dp(4));chip.setCompoundDrawablePadding(dp(6));
            chip.setCompoundDrawablesRelative(null,null,tintedIcon(R.drawable.action_clear,accent,14),null);
            chip.setContentDescription(AppText.format(AppText.filter_remove_word_accessibility,word));
            words.addView(chip,new ViewGroup.LayoutParams(-2,-2));
        }
        if(settings.excludedTitleWords.size()>3){
            Button more=resultLink(wordFiltersExpanded?AppText.filter_collapse:AppText.filter_show_more,()->{
                wordFiltersExpanded=!wordFiltersExpanded;renderSettings();
            });
            more.setTag("word-disclosure");plainDisclosureState(more,wordFiltersExpanded);more.setTextSize(sp(14));lineGap(panel,more,0);
        }
        if(settings.excludedTitleWords.isEmpty())help(panel,AppText.quotas_excluded_words_empty);
    }
    private static final class WordList extends ViewGroup {
        private final int gap;
        WordList(Context context,int gap){super(context);this.gap=gap;}
        @Override protected void onMeasure(int width,int height){
            int limit=MeasureSpec.getSize(width);
            for(int i=0;i<getChildCount();i++)getChildAt(i).measure(
                    MeasureSpec.makeMeasureSpec(limit,MeasureSpec.AT_MOST),
                    MeasureSpec.makeMeasureSpec(0,MeasureSpec.UNSPECIFIED));
            setMeasuredDimension(limit,resolveSize(arrange(limit,false),height));
        }
        @Override protected void onLayout(boolean changed,int l,int t,int r,int b){arrange(r-l,true);}
        private int arrange(int width,boolean layout){
            int right=width,y=0,lineHeight=0;
            for(int i=0;i<getChildCount();i++){
                View child=getChildAt(i);
                int w=child.getMeasuredWidth(),h=child.getMeasuredHeight();
                if(right<w){right=width;y+=lineHeight+gap;lineHeight=0;}
                if(layout)child.layout(right-w,y,right,y+h);
                right-=w+gap;lineHeight=Math.max(lineHeight,h);
            }
            return y+lineHeight;
        }
    }
    private void closeSchedulePicker(){
        TimePickerDialog picker=schedulePicker;schedulePicker=null;
        if(picker!=null&&picker.isShowing())picker.dismiss();
    }
    private static TimePicker findTimePicker(View view){
        if(view instanceof TimePicker)return (TimePicker)view;
        if(view instanceof ViewGroup){
            ViewGroup group=(ViewGroup)view;
            for(int i=0;i<group.getChildCount();i++){
                TimePicker found=findTimePicker(group.getChildAt(i));
                if(found!=null)return found;
            }
        }
        return null;
    }
    private void time(String label,String key){
        closeReferenceChoice();closeSchedulePicker();
        AppSettings saved=AppSettings.load(host);
        LocalTime t=LocalTime.parse("windowStart".equals(key)?saved.windowStart:saved.windowEnd);
        // The spinner theme avoids a large radial clock on desktop and
        // guarantees the same hour/minute component in portrait/landscape.
        TimePickerDialog picker=new TimePickerDialog(host,NativeDialogs.pickerTheme(settings.theme),
                (v,h,m)->save(key,String.format(Locale.ROOT,"%02d:%02d",h,m)),
                t.getHour(),t.getMinute(),true);
        schedulePicker=picker;
        picker.setTitle(label);
        picker.setOnDismissListener(dialog->{if(schedulePicker==picker)schedulePicker=null;});
        picker.show();
        View decor=picker.getWindow().getDecorView();
        TimePicker time=findTimePicker(decor);
        if(time!=null){time.setTag("reference-schedule-time-picker");time.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);}
        NativeDialogs.style(picker,settings.theme);
        decor.post(()->{if(schedulePicker==picker)NativeDialogs.style(picker,settings.theme);});
    }
    private Switch settingSwitch(String label,boolean value){
        boolean light="light".equals(settings.theme),dim="dim".equals(settings.theme);
        // Original 1.0.38: 48 x 28 track, 20 dp thumb, 4 dp inset,
        // checked thumb moves physically right even in an RTL settings row.
        Switch toggle=new ReferenceSwitch(host,dp(48),dp(28),dp(20),dp(4),
                control,controlLine,accent,light?Color.WHITE:dim?0xfff4f7fc:0xff99a4b4,
                light?Color.WHITE:dim?0xff242d3d:0xff251d3a,light);
        toggle.setTag("reference-switch");toggle.setLayoutDirection(label.isEmpty()?View.LAYOUT_DIRECTION_LTR:View.LAYOUT_DIRECTION_RTL);
        toggle.setGravity(label.isEmpty()?Gravity.CENTER:Gravity.RIGHT|Gravity.CENTER_VERTICAL);
        toggle.setText(label);toggle.setTextColor(foreground);toggle.setTextSize(sp(16));toggle.setTypeface(Typeface.DEFAULT_BOLD);
        toggle.setMinHeight(dp(44));toggle.setMinimumHeight(dp(44));toggle.setSwitchPadding(dp(12));
        toggle.setPadding(label.isEmpty()?0:dp(6),0,label.isEmpty()?0:dp(6),0);
        toggle.setChecked(value);return toggle;
    }
    private void toggle(LinearLayout parent,String label,boolean value,Consumer<Boolean> change){
        LinearLayout group=boundedRow(360,"compact-toggle-row");group.setContentDescription(label);
        TextView copy=text(label,16,true);group.addView(copy,new LinearLayout.LayoutParams(0,-2,1));
        Switch control=settingSwitch("",value);control.setContentDescription(label);
        control.setOnCheckedChangeListener((v,checked)->change.accept(checked));
        group.addView(control,new LinearLayout.LayoutParams(dp(52),dp(48)));
        copy.setOnClickListener(v->control.setChecked(!control.isChecked()));
        lineAtStart(parent,group,2);
    }
    private void toggleWithHelp(LinearLayout parent,String label,String note,boolean value,Consumer<Boolean> change){
        LinearLayout group=boundedRow(360,"compact-toggle-row"),copy=column();group.setContentDescription(label);lineGap(copy,text(label,17,true),5);TextView explanation=caption(note);explanation.setTextSize(sp(13));copy.addView(explanation);group.addView(copy,new LinearLayout.LayoutParams(0,-2,1));
        Switch button=settingSwitch("",value);button.setContentDescription(label);button.setOnCheckedChangeListener((v,checked)->{
            if(AppText.auto_toggle_label.equals(label)&&checked&&settings.treeUri.isEmpty())v.setChecked(false);
            change.accept(checked);
        });group.addView(button,new LinearLayout.LayoutParams(dp(52),dp(44)));lineAtStart(parent,group,12);
        copy.setOnClickListener(v->button.setChecked(!button.isChecked()));
    }
    private void choice(LinearLayout p,String label,String key,String value,String[] values,String[] labels){choose(p,label,labels,Arrays.asList(values).indexOf(value),i->save(key,values[i]));}
    private Button settingButton(String label,Runnable action){
        Button control=button(label,action);
        control.setGravity(Gravity.CENTER);
        control.setTextSize(sp(16));
        control.setPadding(dp(9),dp(4),dp(9),dp(4));control.setMinHeight(dp(44));control.setMinimumHeight(dp(44));
        control.setCompoundDrawablesRelative(null,null,tintedIcon(R.drawable.entry_back,muted,16),null);
        return control;
    }
    private void closeReferenceChoice(){
        ListPopupWindow popup=referenceChoice;referenceChoice=null;
        if(popup!=null&&popup.isShowing())popup.dismiss();
    }
    /** Android 13+ dispatches Back to the focused window, including popups.
     * Keep the API-specific classes out of the older-device code path. */
    @android.annotation.TargetApi(33)
    private static final class PopupBackApi33 {
        static Runnable install(View view,MainActivity host,Runnable dismiss){
            android.window.OnBackInvokedDispatcher popup=view.findOnBackInvokedDispatcher();
            android.window.OnBackInvokedDispatcher activity=host.getOnBackInvokedDispatcher();
            android.window.OnBackInvokedCallback callback=dismiss::run;
            if(popup!=null)popup.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_OVERLAY,callback);
            if(activity!=popup)activity.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_OVERLAY,callback);
            return ()->{
                if(popup!=null)popup.unregisterOnBackInvokedCallback(callback);
                if(activity!=popup)activity.unregisterOnBackInvokedCallback(callback);
            };
        }
    }
    /** Restore the reference dropdown as an anchored, scrollable native list,
     * not a centered Android radio-dialog. Keep one popup per screen. */
    static int referencePopupWidth(int anchorWidth,int available,int minimum,int cap){
        return Math.max(1,Math.min(available,anchorWidth));
    }
    private void openReferenceChoice(View anchor,String[] labels,int selected,java.util.function.IntConsumer chosen){
        if(labels.length==0||!anchor.isAttachedToWindow()||!anchor.isShown())return;
        closeReferenceChoice();
        android.graphics.Rect visible=new android.graphics.Rect();
        anchor.getWindowVisibleDisplayFrame(visible);
        if(visible.width()<=0||visible.height()<=0)return;
        int[] pos=new int[2];anchor.getLocationOnScreen(pos);
        int margin=dp(12),maxWidth=Math.max(1,visible.width()-2*margin);
        // Keep a wide form field from stretching a short option list across
        // the entire desktop. Preserve right-edge anchoring and text wrapping.
        int desiredWidth=anchor.getWidth();
        final float optionTextSize=anchor instanceof TextView?((TextView)anchor).getTextSize():sp(16)*host.getResources().getDisplayMetrics().scaledDensity;
        if("search-sort-field".equals(anchor.getTag())){
            android.graphics.Paint paint=new android.graphics.Paint();paint.setTextSize(optionTextSize);paint.setTypeface(Typeface.DEFAULT_BOLD);desiredWidth=dp(140);
            for(String label:labels)desiredWidth=Math.max(desiredWidth,(int)Math.ceil(paint.measureText(label))+dp(76));
        }else if("date-part-choice".equals(anchor.getTag())||"compact-choice".equals(anchor.getTag())){
            // A compact field need not force longer options into an unreadable
            // popup. Widen only to the text's measured natural width, capped
            // by the actual viewport and a compact maximum.
            android.graphics.Paint paint=new android.graphics.Paint();paint.setTextSize(optionTextSize);paint.setTypeface(Typeface.DEFAULT_BOLD);
            int content=0;for(String label:labels)content=Math.max(content,(int)Math.ceil(paint.measureText(label))+dp(76));
            desiredWidth=Math.max(anchor.getWidth(),Math.min(dp(240),content));
        }
        int popupWidth=referencePopupWidth(desiredWidth,maxWidth,0,maxWidth);
        int left=Math.max(visible.left+margin,Math.min(pos[0]+anchor.getWidth()-popupWidth,visible.right-margin-popupWidth));
        int available=Math.max(visible.bottom-pos[1]-anchor.getHeight(),pos[1]-visible.top)-dp(8);
        // Let the system place the popup above/below the anchor as necessary.
        // The cap prevents tall date/year lists from filling a tablet window.
        int popupHeight=Math.min(dp(360),Math.max(dp(52),available));
        if(available<dp(52))popupHeight=ListPopupWindow.WRAP_CONTENT;
        final ListPopupWindow popup=new ListPopupWindow(host);referenceChoice=popup;
        popup.setAnchorView(anchor);popup.setModal(true);popup.setDropDownGravity(Gravity.LEFT);
        popup.setHorizontalOffset(left-pos[0]);popup.setVerticalOffset(dp(5));
        popup.setBackgroundDrawable(gradient(surface,surface,controlLine,13));
        popup.setWidth(popupWidth);popup.setInputMethodMode(ListPopupWindow.INPUT_METHOD_NOT_NEEDED);
        BaseAdapter options=new BaseAdapter(){
            public int getCount(){return labels.length;}
            public Object getItem(int i){return labels[i];}
            public long getItemId(int i){return i;}
            public View getView(int i,View reused,ViewGroup parent){
                LinearLayout entry=row();entry.setPadding(dp(popupWidth<dp(118)?2:7),dp(8),dp(popupWidth<dp(118)?2:7),dp(8));entry.setMinimumHeight(dp(44));
                boolean checked=i==selected;
                TextView caption=text(labels[i],compactPhone()?14:16,true);caption.setId(R.id.reference_choice_option);caption.setGravity(Gravity.CENTER);caption.setTextAlignment(View.TEXT_ALIGNMENT_CENTER);if("date-part-choice".equals(anchor.getTag())||"compact-choice".equals(anchor.getTag())){caption.setHorizontallyScrolling(false);}
                caption.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,optionTextSize);
                if("search-sort-field".equals(anchor.getTag())){caption.setHorizontallyScrolling(false);caption.setEllipsize(null);}
                caption.setTextColor(checked?accent:foreground);caption.setSelected(checked);
                caption.setLineSpacing(dp(2),1.15f);
                int checkWidth=dp(popupWidth<dp(118)?10:16);entry.addView(new Space(host),new LinearLayout.LayoutParams(checkWidth,1));
                entry.addView(caption,new LinearLayout.LayoutParams(0,-2,1));
                TextView check=text(checked?"✓":"",popupWidth<dp(118)?11:16,true);check.setGravity(Gravity.CENTER);check.setTextColor(accent);
                check.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                entry.addView(check,new LinearLayout.LayoutParams(checkWidth,-2));
                entry.setBackground(new android.graphics.drawable.RippleDrawable(
                    ColorStateList.valueOf((accent&0xffffff)|0x22000000),gradient(checked?accentSoft:surface,checked?accentSoft:surface,0,8),null));
                return entry;
            }
        };
        popup.setAdapter(options);
        // Measure only enough rows to reach the visible height cap, never all
        // hundreds of calendar years. Preserve multiline option heights.
        if(popupHeight>0){
            int height=dp(12),rowWidth=Math.max(1,popupWidth-dp(12));
            for(int i=0;i<labels.length&&height<popupHeight;i++){
                View item=options.getView(i,null,null);
                item.measure(View.MeasureSpec.makeMeasureSpec(rowWidth,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(0,View.MeasureSpec.UNSPECIFIED));
                height+=item.getMeasuredHeight()+dp(3);
            }
            popup.setHeight(Math.min(height,popupHeight));
        }else popup.setHeight(ListPopupWindow.WRAP_CONTENT);
        final Runnable[] unregisterBack={null};
        popup.setOnDismissListener(()->{
            if(unregisterBack[0]!=null){unregisterBack[0].run();unregisterBack[0]=null;}
            if(referenceChoice==popup)referenceChoice=null;
        });
        popup.setOnItemClickListener((parent,view,index,id)->{closeReferenceChoice();chosen.accept(index);});
        popup.show();
        ListView list=popup.getListView();
        if(list!=null){
            list.setId(R.id.reference_choice_list);list.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
            list.setPadding(dp(6),dp(6),dp(6),dp(6));list.setClipToPadding(false);
            list.setDivider(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));list.setDividerHeight(dp(3));
            list.setCacheColorHint(Color.TRANSPARENT);list.setChoiceMode(ListView.CHOICE_MODE_SINGLE);
            list.setFocusableInTouchMode(true);
            DesktopScrollView.installListWheel(list);
            list.requestFocus();
            // Keep legacy key navigation and desktop Escape as well as
            // the newer window-level back dispatch.
            list.setOnKeyListener((v,key,event)->{
                if(key!=android.view.KeyEvent.KEYCODE_ESCAPE&&key!=android.view.KeyEvent.KEYCODE_BACK)return false;
                if(event.getAction()==android.view.KeyEvent.ACTION_UP&&referenceChoice==popup)closeReferenceChoice();
                return true;
            });
            if(Build.VERSION.SDK_INT>=33)list.post(()->{
                if(referenceChoice==popup&&popup.isShowing()&&list.isAttachedToWindow())
                    unregisterBack[0]=PopupBackApi33.install(list,host,()->{
                        if(referenceChoice==popup)closeReferenceChoice();
                    });
            });
            if(selected>=0&&selected<labels.length){list.setItemChecked(selected,true);popup.setSelection(selected);
                if(labels.length>100)list.setSelectionFromTop(selected,Math.max(0,(popupHeight-dp(48))/2));
                if("search-sort-field".equals(anchor.getTag())&&selected==0)list.setSelectionFromTop(0,0);}
        }
    }
    private void choose(LinearLayout parent,String label,String[] labels,int index,java.util.function.IntConsumer chosen){
        boolean compact="settings".equals(screen)&&"appearance".equals(settingsPage);
        if(!compact)lineGap(parent,text(label,16,true),8);
        Button field=settingButton(index>=0&&index<labels.length?labels[index]:AppText.choice_prompt,()->{});
        field.setOnClickListener(v->openReferenceChoice(v,labels,index,chosen));
        field.setContentDescription(label+" — "+field.getText());
        field.setCompoundDrawablesRelative(null,null,tintedIcon(R.drawable.entry_expand,muted,16),null);
        field.setMinHeight(dp(48));field.setMinimumHeight(dp(48));field.setPadding(dp(12),dp(7),dp(12),dp(7));field.setTag("full-width-choice");
        if(compact){
            TextView name=text(label,16,true);name.setEllipsize(null);
            field.setSingleLine(false);field.setHorizontallyScrolling(false);field.setEllipsize(null);
            // Reserve enough width for the longest actual option, not a hard-coded narrow slot.
            int wanted=dp(126);
            for(String option:labels)wanted=Math.max(wanted,(int)Math.ceil(android.text.Layout.getDesiredWidth(option,field.getPaint()))+field.getCompoundPaddingLeft()+field.getCompoundPaddingRight()+dp(6));
            final int preferred=Math.min(wanted,dp(224));
            LinearLayout pair=new LinearLayout(host){
                @Override protected void onMeasure(int w,int h){
                    int available=MeasureSpec.getSize(w);
                    int required=desiredTextWidth(name)+preferred+dp(12);
                    boolean stacked=MeasureSpec.getMode(w)!=MeasureSpec.UNSPECIFIED&&available<required;
                    setOrientation(stacked?VERTICAL:HORIZONTAL);setGravity(Gravity.RIGHT|(stacked?Gravity.TOP:Gravity.CENTER_VERTICAL));
                    LinearLayout.LayoutParams a=(LinearLayout.LayoutParams)name.getLayoutParams(),b=(LinearLayout.LayoutParams)field.getLayoutParams();
                    a.width=stacked?-1:0;a.weight=stacked?0:1;
                    b.width=stacked?-1:preferred;b.weight=0;b.setMargins(0,stacked?dp(6):0,stacked?0:dp(10),0);
                    super.onMeasure(w,h);
                }
            };
            pair.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);pair.setTag("appearance-inline-choice");
            pair.addView(name,new LinearLayout.LayoutParams(0,-2,1));
            field.setTag("compact-choice");field.setTextSize(sp(16));pair.addView(field,new LinearLayout.LayoutParams(preferred,-2));lineGap(parent,pair,10);
        }else lineGap(parent,field,14);
    }
    private void numericField(LinearLayout parent,String label,String shown,boolean decimal,String unit,Consumer<String> commit){
        boolean compact=AppText.range_days_label.equals(label)||AppText.quotas_file_limit_mb.equals(label)||AppText.file_defer_limit.equals(label)||AppText.quotas_quota_reset_day.equals(label)||AppText.quotas_general_quota_reset_day.equals(label);
        if(!compact)lineGap(parent,text(label,AppText.quotas_custom_monthly.equals(label)&&!"monthly-presets".equals(parent.getTag())?15:16,true),8);
        LinearLayout field=row();field.setTag(compact?"compact-numeric":"full-width-numeric");field.setBackground(bg(control,true));field.setPadding(dp(compact?3:10),0,dp(compact?3:10),0);
        EditText input=edit(shown,false);input.setBackgroundColor(Color.TRANSPARENT);input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_NUMBER|(decimal?InputType.TYPE_NUMBER_FLAG_DECIMAL:0));
        input.setTypeface(Typeface.DEFAULT_BOLD);
        input.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE);input.setTextDirection(View.TEXT_DIRECTION_LTR);input.setGravity(Gravity.CENTER);input.setMinHeight(dp(48));input.setContentDescription(label);
        if(compact){
            input.setMinHeight(dp(36));input.setMinimumHeight(dp(36));
            input.setPadding(dp(2),dp(3),dp(2),dp(3));input.setTextSize(sp(14));
            input.setShowSoftInputOnFocus(true);
            View.OnClickListener openKeyboard=v->{
                input.requestFocus();
                input.post(()->{
                    if(input.isAttachedToWindow()&&input.hasFocus())
                        ((android.view.inputmethod.InputMethodManager)host.getSystemService(Context.INPUT_METHOD_SERVICE))
                            .showSoftInput(input,android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
                });
            };
            input.setOnClickListener(openKeyboard);
            field.setOnClickListener(openKeyboard);
        }
        if(unit.isEmpty())field.addView(input,new LinearLayout.LayoutParams(0,-2,1));
        else{
            // Retain the full-width editable surface, but keep its value
            // and unit together rather than separating them by hundreds
            // of pixels on a desktop. Align the numeric text toward unit.
            LinearLayout unitGroup=row();unitGroup.setTag("numeric-value-unit");unitGroup.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
            input.setGravity(Gravity.RIGHT|Gravity.CENTER_VERTICAL);input.setTypeface(Typeface.DEFAULT_BOLD);
            // Let WRAP_CONTENT follow the actual digits. An em is wider than
            // a digit, so reserving one em per character separated the period.
            input.setPadding(0,dp(7),dp(2),dp(7));
            input.setMinWidth(dp(8));input.setMinimumWidth(dp(8));
            input.setMaxWidth(dp(110));
            String[] unitParts=unit.split(" ",2);
            LinearLayout amount=row();amount.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);input.setGravity(Gravity.RIGHT|Gravity.CENTER_VERTICAL);amount.addView(input,new LinearLayout.LayoutParams(-2,-2));
            TextView suffix=caption(unitParts[0]);suffix.setTextDirection(View.TEXT_DIRECTION_LTR);suffix.setGravity(Gravity.LEFT|Gravity.CENTER_VERTICAL);suffix.setTag("numeric-unit");amount.addView(suffix,new LinearLayout.LayoutParams(-2,-2));unitGroup.addView(amount,new LinearLayout.LayoutParams(-2,-2));
            if(unitParts.length==2){TextView period=caption(unitParts[1]);period.setGravity(Gravity.CENTER);LinearLayout.LayoutParams slot=new LinearLayout.LayoutParams(-2,-2);slot.setMarginStart(dp(6));unitGroup.addView(period,slot);}
            field.setGravity(Gravity.CENTER);
            field.addView(unitGroup,new LinearLayout.LayoutParams(-2,-2));
            field.setOnClickListener(v->{input.requestFocus();((android.view.inputmethod.InputMethodManager)host.getSystemService(Context.INPUT_METHOD_SERVICE)).showSoftInput(input,android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);});
        }
        Runnable apply=()->{String raw=input.getText().toString().trim();if(raw.equals(shown))return;try{commit.accept(raw);input.setError(null);}catch(Exception e){input.setError(AppText.invalid_range);}};
        input.setOnEditorActionListener((v,id,event)->{boolean enter=event!=null&&event.getKeyCode()==android.view.KeyEvent.KEYCODE_ENTER;if(id!=android.view.inputmethod.EditorInfo.IME_ACTION_DONE&&!enter)return false;if(!enter||event.getAction()==android.view.KeyEvent.ACTION_DOWN){apply.run();((android.view.inputmethod.InputMethodManager)host.getSystemService(Context.INPUT_METHOD_SERVICE)).hideSoftInputFromWindow(input.getWindowToken(),0);}return true;});
        input.setOnFocusChangeListener((v,focused)->{field.setBackground(gradient(control,control,focused?accent:controlLine,12));if(!focused){if(input.isAttachedToWindow())apply.run();}});
        if(compact){
            LinearLayout pair=boundedRow(360,"compact-numeric-row");pair.setContentDescription(label);
            boolean renewal=AppText.quotas_quota_reset_day.equals(label)||AppText.quotas_general_quota_reset_day.equals(label);
            String compactLabel=renewal?AppText.quotas_general_quota_reset_day:AppText.range_days_label.equals(label)?AppText.schedule_offset:label;
            int digits=renewal?2:AppText.range_days_label.equals(label)?5:4;
            int fieldDp=renewal?42:digits==5?54:52;
            int fieldWidth=Math.max(dp(fieldDp),(int)Math.ceil(input.getPaint().measureText("00000",0,digits))+dp(14));
            TextView numericLabel=text(compactLabel,15,true);
            fitMetric(numericLabel,15);
            pair.addView(numericLabel,new LinearLayout.LayoutParams(-2,-2));
            LinearLayout.LayoutParams slot=new LinearLayout.LayoutParams(fieldWidth,-2);slot.setMarginStart(dp(8));pair.addView(field,slot);
            lineAtStart(parent,pair,12);
        }else lineGap(parent,field,12);
    }
    private void number(LinearLayout p,String label,String key,int value,int min,int max){
        numericField(p,label,Integer.toString(value),false,"",raw->{int n=Integer.parseInt(raw);if(n<min||n>max)throw new IllegalArgumentException();save(key,n);});
    }
    private void gigabytes(LinearLayout p,String label,String key,int value){
        String shown=java.math.BigDecimal.valueOf(value).divide(java.math.BigDecimal.valueOf(1024)).stripTrailingZeros().toPlainString();
        numericField(p,label,shown,true,AppText.quotas_monthly_unit,raw->{int mb=new java.math.BigDecimal(raw.replace(',','.')).multiply(java.math.BigDecimal.valueOf(1024)).setScale(0,java.math.RoundingMode.HALF_UP).intValueExact();if(mb<1||mb>1024000)throw new IllegalArgumentException();save(key,mb);});
    }
    private EditText edit(String value,boolean secret){EditText e=new EditText(host){
        @Override protected void onFocusChanged(boolean focused,int direction,android.graphics.Rect old){
            super.onFocusChanged(focused,direction,old);
            if(focused)setSelection(length());
        }
        private boolean firstTap;
        @Override public boolean onTouchEvent(android.view.MotionEvent event){
            int action=event.getActionMasked();
            if(action==android.view.MotionEvent.ACTION_DOWN)firstTap=!hasFocus();
            boolean handled=super.onTouchEvent(event);
            // TextView may apply the tap offset after focus has already changed.
            if(firstTap&&action==android.view.MotionEvent.ACTION_UP&&hasFocus())setSelection(length());
            if(action==android.view.MotionEvent.ACTION_CANCEL||action==android.view.MotionEvent.ACTION_UP)firstTap=false;
            return handled;
        }
    };e.setBackground(bg(background,true));e.setPadding(dp(12),dp(7),dp(12),dp(7));e.setText(value);e.setTextColor(foreground);e.setHintTextColor(muted);e.setTextSize(sp(15));e.setGravity(Gravity.RIGHT|Gravity.CENTER_VERTICAL);e.setMinHeight(dp(52));e.setMinimumHeight(dp(52));if(secret){e.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_PASSWORD);}e.setTypeface(Typeface.DEFAULT_BOLD);return e;}
    private void textEdit(String label,String value,boolean secret,Consumer<String> save){
        EditText e=edit(value,secret);
        LinearLayout panel=column();panel.setTag("dialog-text-content");
        panel.setPadding(dp(20),dp(12),dp(20),dp(8));
        e.setMinHeight(dp(52));e.setSingleLine(true);
        e.setContentDescription(label);e.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE);
        if(secret){
            e.setHint(AppText.sources_drive_api_key_placeholder);
            e.setTextDirection(View.TEXT_DIRECTION_LTR);e.setGravity(Gravity.LEFT|Gravity.CENTER_VERTICAL);
        }
        panel.addView(e,new LinearLayout.LayoutParams(-1,-2));
        AlertDialog dialog=NativeDialogs.builder(host).setTitle(label).setView(panel)
                .setNegativeButton(AppText.cancel,null).setPositiveButton(AppText.save_action,(d,w)->save.accept(e.getText().toString())).create();
        dialog.show();
        e.setOnEditorActionListener((v,action,event)->{
            if(action!=android.view.inputmethod.EditorInfo.IME_ACTION_DONE)return false;
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick();return true;
        });
    }
    private void save(String key,Object value){host.nativeCommand("saveSettings",obj(key,value));}
    private void command(String action){host.nativeCommand(action,obj());}
    private void confirm(String message,Runnable action){NativeDialogs.builder(host).setMessage(message).setNegativeButton(AppText.cancel_action,null).setPositiveButton(AppText.confirm_ok,(d,w)->action.run()).show();}
    private static JSONObject obj(Object... values){JSONObject j=new JSONObject();try{for(int i=0;i<values.length;i+=2)j.put((String)values[i],values[i+1]);return j;}catch(Exception e){throw new IllegalArgumentException(e);}}
    // Isolate the full number/unit token in mixed Hebrew text. NBSP alone does not fix bidi order.
    static String ltrToken(String value){return "\u2066"+value+"\u2069";}
    private static String homeBytes(long b){java.text.NumberFormat format=java.text.NumberFormat.getNumberInstance(Locale.US);format.setMaximumFractionDigits(2);boolean gb=b>1000L*1048576;return ltrToken(format.format(Math.max(0,b)/(gb?1073741824.0:1048576.0))+(gb?"\u00a0"+AppText.unit_gb:"\u00a0"+AppText.unit_mb));}
    private static String trafficBytes(long b){if(b<1048576)return ltrToken(String.format(Locale.ROOT,"%.0f\u00a0"+AppText.traffic_unit_kb,Math.max(0,b)/1024.0));if(b>1000L*1048576)return ltrToken(String.format(Locale.ROOT,"%.1f\u00a0"+AppText.unit_gb,b/1073741824.0));return ltrToken(String.format(Locale.ROOT,"%.1f\u00a0"+AppText.unit_mb,b/1048576.0));}
    private static String bytes(long b){if(b>1000L*1048576)return ltrToken(String.format(Locale.ROOT,"%.2f\u00a0"+AppText.unit_gb,b/1073741824.0));return ltrToken(String.format(Locale.ROOT,"%.1f\u00a0"+AppText.unit_mb,b/1048576.0));}
    static String gregorianLabel(LocalDate date){return ltrToken(date.format(java.time.format.DateTimeFormatter.ofPattern("dd/MM/uuuu",Locale.ROOT)));}
    private static String dateLabel(String iso,boolean hebrew){return hebrew?NativeCalendar.calendarDate(iso).optString("label",iso):gregorianLabel(LocalDate.parse(iso));}
    private static final class Data{
        AppSettings settings;JSONArray rows=new JSONArray(),sources=new JSONArray();JSONObject info=new JSONObject(),sync=new JSONObject(),review=new JSONObject(),sizes=new JSONObject(),traffic=new JSONObject(),catalogState=new JSONObject(),reference=new JSONObject();
        Set<String> handled=new HashSet<>();Map<String,Long> selectionBaseline=Collections.emptyMap();
        long today,month,library,monthCount,revision=-1;boolean busy,searching,searchDownloading,metadata,downloadQueued,prepared,referenceScanning,libraryScanning,homeRunning;String schedulerError="";
    }
    private static String idlePageKey(String tab,String journal,String sort,String filter,int offset,int limit){return tab+"|"+("journal".equals(tab)?journal:"")+"|"+("search".equals(tab)?sort:"")+"|"+filter+"|"+offset+"|"+limit;}
    void refresh(){
        if(!active||destroyed)return;
        if(reading){pending=true;return;}reading=true;pending=false;
        final int generation=epoch,at=offset,requestedPageSize=resultPageSize();final String tab=screen,kind=journal,order=sort,q=filter,subpage=settingsPage;
        final Map<String,Long> selection=new LinkedHashMap<>(selected);
        reader.execute(()->{
            Data data=null;Exception failure=null;
            PageRead.begin(()->generation!=epoch);
            try{
                App.prepareData(host.getApplicationContext());
                Data out=new Data();out.settings=AppSettings.load(host);Store store=Store.get(host);long revision=Store.uiRevision();
                out.busy=App.running||ManualUpdateService.isRequested();out.searching=ManualUpdateService.isSearchRequested();out.referenceScanning=ManualUpdateService.isReferenceIndexRequested();out.libraryScanning=ManualUpdateService.isLibraryIndexRequested();out.homeRunning=ManualUpdateService.isHomeUpdateRequested()||UpdatePause.homeUpdateActive();out.searchDownloading=ManualUpdateService.isSearchDownloadRequested();out.metadata=ManualUpdateService.isPreparedMetadata();out.downloadQueued=ManualUpdateService.preparedDownloadQueued();
                out.schedulerError=Scheduler.error(host);out.review=DuplicateReview.snapshot();
                PageRead.checkpoint();
                store.releaseInactiveUiPages(tab,kind);
                if("home".equals(tab)){
                    out.today=store.downloadTodayBytes();out.month=store.downloadMonthBytes(out.settings);out.library=store.visibleLibrarySavedCount();
                    out.monthCount=store.downloadedThisMonth(System.currentTimeMillis(),ZoneId.systemDefault());
                    out.sync=new JSONObject(store.readState("sync","{}"));
                    out.prepared=SyncSession.hasPreparedCatalog(store,out.settings);
                    // Do not queue a full regrouping against an in-progress search.
                    if(!out.searching){Store.SongPage p=store.nativeSongPage(false,out.settings,"",at,requestedPageSize);out.rows=p.rows;out.info=p.info;}
                }else if("search".equals(tab)){
                    JSONObject state=store.nativeSearchState();out.info=state;
                    String key=state.optString("query");out.sizes=SearchSizeResolver.info(key);out.sources=store.searchSourceStates();out.sync=new JSONObject(store.readState("searchDownloadSync","{}"));
                    // Count and page use the same grouped membership even during discovery.
                    Store.SongPage p=store.nativeSearchPage(out.settings,at,order,requestedPageSize);out.rows=p.rows;out.info=p.info;
                    if(!selection.isEmpty()){out.selectionBaseline=selection;out.handled=store.nativeHandledSelections(key,selection); }
                }else if("library".equals(tab)){
                    out.sync=new JSONObject(store.readState("libraryIndexSync","{}"));
                    out.library=store.visibleLibrarySavedCount();out.monthCount=store.downloadedThisMonth(System.currentTimeMillis(),ZoneId.systemDefault());
                    Store.SongPage p=store.nativeSongPage(true,out.settings,q,at,requestedPageSize);out.rows=p.rows;out.info=p.info;
                }else if("journal".equals(tab)){
                    if("duplicates".equals(kind)){DuplicateLog.Page p=store.nativeDuplicateLogPage(out.settings,q,at);out.rows=p.rows;out.info=p.info;}
                    else if("filtered".equals(kind)){FilteredLog.Page p=store.nativeFilteredLogPage(out.settings,q,at);out.rows=p.rows;out.info=p.info;}
                    else{FailureLog.Page p=store.nativeFailureLogPage(out.settings,q,at);out.rows=p.rows;out.info=p.info;}
                }else if("sources".equals(tab))out.sources=store.sourceStates(out.settings);
                else if("settings".equals(tab)&&"catalog".equals(subpage)){
                    out.catalogState.put("stamp",SearchArchive.catalogVerificationDate(host))
                            .put("running",CatalogUpdateWorker.running()).put("result",store.readState("catalogUpdateResult",""));
                }
                else if("settings".equals(tab)&&"quotas".equals(subpage))out.traffic=store.networkUsage(out.settings);
                else if("settings".equals(tab)&&"duplicates".equals(subpage))out.reference=store.referenceStatus();
                if((!tab.equals(lastReadScreen)||"search".equals(tab))&&!out.busy&&!out.searching){
                    // The prior screen has been detached and its cursors closed.
                    // Home reads Store, not the search archive. Release the idle
                    // archive pool without blocking concurrent readers or losing data.
                    SearchArchive.releaseIdleConnection();
                    android.database.sqlite.SQLiteDatabase.releaseMemory();
                }
                lastReadScreen=tab;
                if(revision==Store.uiRevision())out.revision=revision;
                data=out;
            }catch(Exception e){failure=e;}
            finally{PageRead.end();}
            final Data value=data;final Exception error=failure;
            host.runOnUiThread(()->{
                reading=false;if(destroyed||!active)return;
                if(generation==epoch){pageLoading=false;if(value!=null){if(at==0&&q.isEmpty()&&selection.isEmpty()&&!clearingSearch&&!value.busy&&!value.sizes.optBoolean("active")&&value.revision>=0&&Arrays.asList("home","search","library","journal").contains(tab)){if(idlePages.size()>=4)idlePages.remove(idlePages.keySet().iterator().next());idlePages.put(idlePageKey(tab,kind,order,q,at,requestedPageSize),value);}receive(value);}else if(error!=null){busy=false;awaitingPage=false;if(loadingReplacementPage){rows=new JSONArray();total=0;}applyRows();message(SyncWorker.friendly(error),true);}}
                if(pending||generation!=epoch)refresh();
            });
        });
    }
    static boolean showUnknownSizeCount(long unknown,long total,long knownBytes){return unknown>0&&!(unknown==1&&total>=100&&knownBytes>0);}
    private static int comparison(long part,long total){
        return total<=0?0:(int)Math.round(Math.min(1.0,(double)part/total)*1000);
    }

    private void receive(Data d){
        if(("home".equals(screen)||"library".equals(screen))&&d.revision>=0){
            librarySummaryRevision=d.revision;
            librarySummaryCount=d.library;
        }
        // Clearing the UI and committing the clear to SQLite are asynchronous.
        // A read begun in that interval must not redisplay the old search.
        if(clearingSearch&&"search".equals(screen)){
            if(d.info.optString("requestKey").isEmpty()&&!d.searching)clearingSearch=false;
            else {
                d.rows=new JSONArray();d.info=new JSONObject();d.sources=new JSONArray();
                d.sizes=new JSONObject();d.handled=Collections.emptySet();
            }
        }
        String oldAppearance=settings.theme+"|"+settings.textScale+"|"+settings.displayScale+"|"+settings.listDensity;
        boolean firstPage=awaitingPage,startedTransfer=!searchDownloading&&d.searchDownloading;
        // The journal query may finish after a transfer has released its slot.
        // Do not restore a stale busy flag from the query or an idle page cache.
        settings=d.settings;busy="journal".equals(screen)?App.running||ManualUpdateService.isRequested():d.busy;referenceScanning=d.referenceScanning;libraryScanning=d.libraryScanning;homeRunning=d.homeRunning;searchDownloading=d.searchDownloading;awaitingPage=false;scanCounting=d.searching&&"search".equals(screen)||"home".equals(screen)&&d.homeRunning&&"catalog".equals(d.sync.optString("phase"));traffic=d.traffic;catalogState=d.catalogState;reference=d.reference;updateRepairNotice();
        boolean appearanceChanged=!oldAppearance.equals(settings.theme+"|"+settings.textScale+"|"+settings.displayScale+"|"+settings.listDensity);
        if(appearanceChanged){colors();rebuildNav();rebuildPreservingScroll();}
        if(("home".equals(screen)||"search".equals(screen)||"library".equals(screen))&&d.info.has("limit")&&d.info.optInt("limit")!=resultPageSize()){
            // A resize or scale change occurred while the previous page was
            // loading. Re-page from the beginning rather than skip results.
            offset=0;epoch++;beginReplacementPage();refresh();return;
        }
        if(rows!=d.rows&&(rows.length()!=d.rows.length()||!rows.toString().equals(d.rows.toString())))rows=d.rows;total=d.info.optInt("total",rows.length());
        if(firstPage)displayedResultCount=total;
        if(total>0&&offset>=total){offset=Math.max(0,((total-1)/resultPageSize())*resultPageSize());epoch++;refresh();return;}
        if("home".equals(screen)){
            long daily=settings.activeDailyLimit(),monthly=settings.activeMonthlyLimit();
            String dayNote=daily>0&&daily<Long.MAX_VALUE&&d.today>daily*.75?AppText.format(AppText.usage_out_of,bytes(daily)):"";
            String monthNote=monthly>0&&monthly<Long.MAX_VALUE&&d.month>monthly*.75?AppText.format(AppText.usage_out_of,bytes(monthly)):"";
            homeUsage.setText(homeBytes(d.today));usageDetail.setText(homeBytes(d.month));
            dailyLimitNote.setText(dayNote.trim());dailyLimitNote.setVisibility(dayNote.isEmpty()?View.GONE:View.VISIBLE);
            monthlyLimitNote.setText(monthNote.trim());monthlyLimitNote.setVisibility(monthNote.isEmpty()?View.GONE:View.VISIBLE);
            homeLibrary.setText(AppText.format(AppText.home_library_count,d.library));
            libraryDetail.setText(AppText.format(AppText.home_library_count,d.monthCount));
            if(catalogSize!=null){long size=d.info.optLong("eligibleBytes"),unknown=d.info.optLong("unknownSizeCount");String sizeText=unknown>0?(size>0?AppText.format(AppText.home_catalog_size_measured,homeBytes(size)):"")+(showUnknownSizeCount(unknown,total,size)?(size>0?"\n":"")+AppText.format(AppText.home_catalog_size_unknown,unknown):""):AppText.format(AppText.home_catalog_size,homeBytes(size));if(d.metadata||"sizes".equals(d.sync.optString("phase"))&&d.homeRunning)sizeText+=AppText.catalog_metadata_pending;textIfChanged(catalogSize,sizeText);catalogSize.setVisibility(size>0||unknown>0||d.metadata?View.VISIBLE:View.GONE);}
            if(catalogRange!=null){String range;if(settings.newOnly())range=AppText.home_catalog_range_2;else if("recent".equals(settings.dateMode))range=AppText.format(AppText.home_update_range_recent,settings.lookbackDays);else{boolean heb="hebrew".equals(settings.dateCalendar);LocalDate start="hebrewMonth".equals(settings.dateMode)?NativeCalendar.monthStart(LocalDate.now(),ZoneId.systemDefault()):LocalDate.parse(settings.dateFrom);range=settings.continuousUpdates?AppText.format(AppText.home_update_range_since,dateLabel(start.toString(),heb)):AppText.format(AppText.home_update_range_dates,dateLabel(start.toString(),heb),dateLabel(settings.dateTo,heb));}catalogRange.setText(total==0?AppText.format(AppText.catalog_date_range,range):range);}
            usageComparison.setProgress(comparison(d.today,dayNote.isEmpty()?d.month:daily));
            monthUsageBar.setProgress(comparison(d.month,monthNote.isEmpty()?d.month:monthly));
            allSongsBar.setProgress(comparison(d.library,d.library));
            libraryComparison.setProgress(comparison(d.monthCount,d.library));
            bindDriveFallback(d.sync);
            String status=d.sync.optString("homeMessage",d.sync.optString("message",""));
            String phase=d.sync.optString("phase");
            boolean running=d.homeRunning;
            boolean refreshing=running&&(ManualUpdateService.isRefreshRequested()||UpdatePause.refreshing());
            handler.removeCallbacks(refreshLater);
            if(settings.autoEnabled)handler.postDelayed(refreshLater,60050-System.currentTimeMillis()%60000);
            boolean autoWindow=settings.autoEnabled&&settings.automaticAllowed(java.time.LocalDateTime.now());
            boolean missing=settings.treeUri.isEmpty();
            boolean showManual=settings.showManualUpdate(connected,java.time.LocalDateTime.now());
            boolean blocked="waiting".equals(phase);
            boolean waiting=settings.autoEnabled&&!missing&&(blocked||"queued".equals(phase));
            if(!running){
                if("idle".equals(phase)||blocked||AppText.home_standby.equals(status)||AppText.sync_idle.equals(status)
                        ||AppText.home_summary_13.equals(status))status="";
                String note="";
                if(missing)note=AppText.home_hero_message;
                if(!connected){
                    note+=(missing?" ":"")+AppText.home_offline;
                    if(!missing)note+=settings.autoEnabled?AppText.home_auto_reconnect:AppText.home_manual_reconnect;
                }else if(!missing&&settings.autoEnabled){
                    note=autoWindow?AppText.home_auto_active:AppText.home_auto_next;
                }else if(!missing&&status.isEmpty())note=d.prepared&&total>0?AppText.home_ready:AppText.home_summary_13;
                if(blocked&&connected&&!missing&&!d.prepared)status=d.sync.optString("message","");
                if(blocked&&!connected&&!missing&&d.prepared&&total>0)status=total==1?AppText.home_local_one:AppText.format(AppText.home_local_many,total);
                if(!note.isEmpty())status+=(status.isEmpty()?"":"\n")+note;
            }
            if(!d.schedulerError.isEmpty()&&!status.contains(d.schedulerError))status+=(status.isEmpty()?"":"\n")+d.schedulerError;
            textIfChanged(summary,status);summary.setVisibility(status.isEmpty()?View.GONE:View.VISIBLE);
            heroTitle.setText(running?(refreshing?AppText.home_refresh_list:("starting".equals(phase)?AppText.home_summary_9:AppText.home_summary_11)):
                    "error".equals(phase)?AppText.home_error_title:missing?AppText.home_folder_required:
                    waiting?AppText.home_waiting_title:AppText.home_updates_check);
            String operation=running?(refreshing?AppText.home_refreshing:AppText.home_summary_8):
                    waiting?AppText.home_summary_5:"error".equals(phase)?AppText.home_status_stopped:AppText.home_standby;
            homeMode.setText(AppText.format(AppText.home_mode_operation,settings.autoEnabled?AppText.home_update_auto_on:AppText.home_update_manual,operation));
            updateConnectionDescription();
            homePickDestination.setVisibility(settings.treeUri.isEmpty()?View.VISIBLE:View.GONE);
            homeAutomatic.setText(settings.autoEnabled?AppText.auto_pause:settings.autoEverEnabled?AppText.auto_resume:AppText.auto_enable);
            long last=d.sync.optLong("lastSync");
            lastSync.setText(last==0?AppText.home_never_updated:AppText.format(AppText.home_last_sync,ltrToken(Instant.ofEpochMilli(last).atZone(ZoneId.systemDefault()).format(
                            java.time.format.DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm",Locale.ROOT)))));
            updateProgress.setProgress(Math.max(0,Math.min(100,d.sync.optInt("progress")))*10);
            updateProgress.setVisibility(running?View.VISIBLE:View.GONE);
            textIfChanged(updateStart,running?(refreshing?AppText.home_stop_refresh:AppText.home_update_stop):
                    !settings.autoEnabled&&d.prepared&&total>0?AppText.home_download_prepared:AppText.home_update_now);
            updateStart.setVisibility(running||showManual?View.VISIBLE:View.GONE);
            updateStart.setEnabled(running||showManual&&!d.busy);
            boolean stopAction=running;
            if(updateStart.isSelected()!=stopAction){updateStart.setSelected(stopAction);android.graphics.drawable.Drawable actionGlyph=tintedIcon(stopAction?R.drawable.action_stop:R.drawable.entry_download,primaryInk,20);android.graphics.drawable.Drawable spacer=new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT);spacer.setBounds(0,0,dp(20),dp(20));updateStart.setCompoundDrawablesRelative(actionGlyph,null,spacer,null);}refreshHome.setEnabled(!d.busy);
        }else if("search".equals(screen)){
            String newKey=d.info.optString("requestKey");
            if(!newKey.equals(requestKey)){selected.clear();alternateChoices.clear();alternateLabels.clear();alternateSequences.clear();requestKey=newKey;}
            if(!restoredSearch&&!requestKey.isEmpty()){
                restoredSearch=true;
                if(SongSearch.isDateRequest(requestKey)){dateMode=true;dateFrom=SongSearch.dateFrom(requestKey);dateTo=SongSearch.dateTo(requestKey);rebuildPreservingScroll();}
                else if(searchText.isEmpty()){searchText=requestKey;if(queryField!=null)queryField.setText(searchText);}
            }
            for(String id:d.handled)if(Objects.equals(selected.get(id),d.selectionBaseline.get(id))){selected.remove(id);String representative=null;for(Map.Entry<String,String> choice:alternateChoices.entrySet())if(id.equals(choice.getValue())){representative=choice.getKey();break;}if(representative!=null){alternateChoices.remove(representative);alternateLabels.remove(representative);alternateSequences.remove(representative);}}
            String status=d.info.optString("message","");
            if(!requestKey.isEmpty()){
                if(d.searching)status=AppText.format(AppText.search_progress,songCount(total));
                else if("partial".equals(d.info.optString("status")))status=AppText.format(AppText.search_partial_summary,songCount(total));
                else if("complete".equals(d.info.optString("status")))status=AppText.format(AppText.search_complete_summary,songCount(total));
                else if(status.isEmpty())status=AppText.search_saved_status;
            }
            if(connected&&d.sizes.optBoolean("active"))status+=AppText.format(AppText.search_metadata_progress,d.sizes.optInt("checked"),d.sizes.optInt("total"));
            if(searchCatalogSize!=null){long known=d.info.optLong("eligibleBytes"),unknown=d.info.optLong("unknownSizeCount");boolean checking=connected&&d.sizes.optBoolean("active");String sizeText=d.info.has("eligibleBytes")?AppText.format(unknown>0?AppText.search_size_known:AppText.search_size_total,homeBytes(known)):checking?AppText.search_size_checking:AppText.search_size_unknown_label;if(showUnknownSizeCount(unknown,total,known))sizeText+="\n"+AppText.format(AppText.home_catalog_size_unknown,unknown);if(checking)sizeText+=AppText.search_size_pending;textIfChanged(searchCatalogSize,sizeText);searchCatalogSize.setVisibility(!requestKey.isEmpty()&&(total>0||checking)?View.VISIBLE:View.GONE);}
            if(searchTransferPanel!=null){bindDriveFallback(d.sync);boolean matches=d.searchDownloading||!requestKey.isEmpty()&&requestKey.equals(d.sync.optString("requestKey"));searchTransferPanel.setVisibility(matches?View.VISIBLE:View.GONE);if(matches){boolean transferring=d.searchDownloading;String transfer=d.sync.optString("message");if(d.sync.optBoolean("running")&&!transferring)transfer=AppText.download_stopped;if(d.sync.optInt("total")>0)transfer+="\n"+d.sync.optInt("done")+" / "+d.sync.optInt("total");textIfChanged(searchTransferStatus,transfer);searchTransferProgress.setProgress(Math.max(0,Math.min(100,d.sync.optInt("progress")))*10);searchTransferProgress.setVisibility(transferring?View.VISIBLE:View.GONE);searchTransferStop.setVisibility(transferring?View.VISIBLE:View.GONE);if(startedTransfer){if(alternativesDialog!=null&&alternativesDialog.isShowing())alternativesDialog.dismiss();scrollTo(searchTransferPanel);}}}
            sourceDetails=d.sources;renderSearchSourceDetails();
            if(searchResultSummary!=null){
                String result="";
                if(!requestKey.isEmpty()){
                    if(SongSearch.isDateRequest(requestKey))result=AppText.format(AppText.search_result_dates,
                            dateLabel(SongSearch.dateFrom(requestKey),resultHebrew),dateLabel(SongSearch.dateTo(requestKey),resultHebrew));
                    else result=AppText.format(AppText.search_result_name,SongSearch.displayQuery(requestKey));
                }
                searchResultSummary.setText(result);searchResultSummary.setVisibility(result.isEmpty()?View.GONE:View.VISIBLE);
            }
            searchStatus.setText(status);searchStatus.setVisibility(status.isEmpty()?View.GONE:View.VISIBLE);
            updateSearchAction(d.searching,d.sizes.optBoolean("active"),d.busy);
        }else if("library".equals(screen)){
            if(libraryScanButton!=null){textIfChanged(libraryScanButton,libraryScanning?AppText.scan_stop:AppText.library_index);libraryScanButton.setEnabled(libraryScanning||!busy);libraryResetButton.setEnabled(!busy);if(libraryScanning)libraryScanSeenOnScreen=true;String scanMessage=libraryScanSeenOnScreen?d.sync.optString("message"):"";textIfChanged(libraryScanStatus,scanMessage);libraryScanStatus.setVisibility(scanMessage.isEmpty()?View.GONE:View.VISIBLE);}
            libraryCount.setText(String.format(Locale.US,"%,d",d.library));
            libraryMonthValue.setText(String.format(Locale.US,"%,d",d.monthCount));
            allSongsBar.setProgress(comparison(d.library,d.library));
            libraryComparison.setProgress(comparison(d.monthCount,d.library));
        }
        else if(detailsPanel!=null){
            JSONObject visibleSettings=settings.toJson();visibleSettings.remove("driveApiKey");
            String signature=visibleSettings.toString()+settings.driveApiKey.isEmpty()+settingsPage+d.catalogState.toString()+d.traffic.toString()+d.reference.toString()+d.busy+d.referenceScanning+("sources".equals(screen)?d.sources.toString():"");
            if(!signature.equals(renderedSettings)){
                renderedSettings=signature;
                if("sources".equals(screen))sourceDetails=d.sources;
                renderSettings();
            }else if(datePolicyControls!=null&&datePolicyControls.getChildCount()==2){
                Button first=(Button)datePolicyControls.getChildAt(0),second=(Button)datePolicyControls.getChildAt(1);
                if(!first.isEnabled()||!second.isEnabled()){segment(first,settings.newOnly());segment(second,!settings.newOnly());first.setEnabled(true);second.setEnabled(true);}
            }
        }
        applyRows();showReview(d.review);
    }
    private void showReview(JSONObject review){
        String token=review.optString("token");
        if(token.isEmpty()){if(reviewDialog!=null)reviewDialog.dismiss();reviewDialog=null;reviewToken="";return;}
        if(token.equals(reviewToken))return;reviewToken=token;
        LinearLayout panel=column();
        card(panel);
        panelTitle(panel,AppText.dialog_duplicate_review_title,R.drawable.nav_journal);
        help(panel,AppText.dialog_duplicate_review_description);
        String reason=review.optString("reason");
        if(!reason.isEmpty()){
            TextView note=text(reason,14,false);
            note.setBackground(bg(accentSoft,false));
            note.setPadding(dp(12),dp(9),dp(12),dp(9));
            line(panel,note);
        }
        comparisonCard(panel,AppText.journal_comparison_card_3,review.optJSONObject("song"),false);
        comparisonCard(panel,AppText.journal_comparison_card_2,review.optJSONObject("existing"),true);
        help(panel,AppText.journal_duplicate_review_5);
        line(panel,button(AppText.dialog_duplicate_review_skip,()->resolveReview(token,"skip")));
        Button proceed=button(AppText.journal_download_anyway,()->resolveReview(token,"download"));
        styleButton(proceed,accent,primaryInk,false);
        line(panel,proceed);
        line(panel,button(AppText.dialog_duplicate_review_stop,()->{
            reviewDialog.dismiss();command("stop");
        }));
        ScrollView scroll=new DesktopScrollView(host);
        scroll.addView(panel);
        reviewDialog=NativeDialogs.builder(host).setView(scroll).setCancelable(false).create();
        reviewDialog.show();
    }
    private void comparisonCard(LinearLayout parent,String label,JSONObject song,boolean matched){
        if(song==null)return;
        LinearLayout cardBody=column();
        card(cardBody);
        if(matched)cardBody.setBackground(bg(mintSoft,false));
        line(cardBody,caption(label));
        line(cardBody,text(song.optString("title",song.optString("name")),16,true));
        String metadata=resultDetailsWithSource(song,true).toString();
        if(!song.optString("artist").isEmpty())metadata=song.optString("artist")+"\n"+metadata;
        if(!song.optString("album").isEmpty())metadata+="\n"+song.optString("album");
        if(!metadata.isEmpty())help(cardBody,metadata);
        String file=song.optString("fileName",song.optString("displayPath",song.optString("name")));
        if(!file.isEmpty())help(cardBody,file);
        line(parent,cardBody);
    }
    private void resolveReview(String token,String decision){
        reviewDialog.dismiss();
        host.nativeCommand("resolveDuplicate",obj("token",token,"decision",decision));
    }
}
