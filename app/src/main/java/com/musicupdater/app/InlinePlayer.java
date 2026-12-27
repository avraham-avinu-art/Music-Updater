package com.musicupdater.app;

import android.app.*;
import android.media.*;
import android.net.Uri;
import android.os.*;
import android.view.View;
import android.view.Gravity;
import android.graphics.Color;
import android.content.res.ColorStateList;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.graphics.drawable.RippleDrawable;
import android.widget.*;

/** A small player for checking one recording, with no external player or playback service. */
final class InlinePlayer implements AutoCloseable {
    private final Activity activity;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final HandlerThread thread = new HandlerThread("music-preview");
    private Handler player;
    private AlertDialog dialog;
    private TextView status;
    private SeekBar seek;
    private Button toggle,driveButton;
    static void openSource(Activity activity,String url,String botId) {
        openAddress(activity,SourceRepository.driveViewer(url));
    }
    private static void openAddress(Activity activity,String viewer) {
        if(viewer.isEmpty())return;
        try {
            activity.startActivity(new android.content.Intent(android.content.Intent.ACTION_VIEW,Uri.parse(viewer)));
        } catch (android.content.ActivityNotFoundException | SecurityException unavailable) {
            Toast.makeText(activity,AppText.player_no_browser,Toast.LENGTH_LONG).show();
        }
    }
    private MediaPlayer media;
    private volatile QuotaPreviewSource remote;
    private volatile boolean closed, ready;
    Runnable onSourceFailure;
    boolean isClosed(){return closed;}
    private boolean dragging;
    private java.util.function.BiConsumer<Long,Long> metadataObserver;
    private long reportedDuration,reportedSize;
    InlinePlayer(Activity activity) { this.activity = activity; }
    void show(String title, Uri local, String url) {show(title,local,url,null,"","","");}
    void show(String title, Uri local, String url, java.util.function.BiConsumer<Long,Long> metadata,String botId,String sourceId,String resourceKey) {
        metadataObserver=metadata;
        thread.start(); player = new Handler(thread.getLooper());
        AlertDialog.Builder builder=NativeDialogs.builder(activity,false);
        android.content.Context themed=builder.getContext();
        String theme=AppSettings.load(activity).theme;
        boolean light="light".equals(theme),dim="dim".equals(theme);
        int foreground=light?0xff1b2434:0xfff4f5fa;
        int muted=light?0xff46546a:dim?0xffc2cddd:0xffb3bdcc;
        int accent=light?0xff6844b3:dim?0xffc4b2ff:0xffb6a1ff;
        int primaryInk=light?Color.WHITE:0xff201534;
        int control=light?0xffedf0f6:dim?0xff374459:0xff1b2330;
        float density=activity.getResources().getDisplayMetrics().density;
        int inset=Math.round(density*20);
        LinearLayout layout=new LinearLayout(themed);layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(inset,inset/2,inset,inset/2);layout.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        layout.setTag("inline-preview-content");layout.setDefaultFocusHighlightEnabled(false);
        status=new TextView(themed);status.setText(AppText.inline_player_show);status.setTextColor(muted);
        status.setTextSize(15);status.setGravity(Gravity.CENTER);status.setTextAlignment(View.TEXT_ALIGNMENT_CENTER);status.setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG_RTL);
        status.setTag("inline-preview-time");status.setMinLines(2);layout.addView(status,new LinearLayout.LayoutParams(-1,-2));
        seek=new SeekBar(themed);seek.setEnabled(false);seek.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        seek.setProgressTintList(ColorStateList.valueOf(accent));seek.setThumbTintList(ColorStateList.valueOf(accent));
        seek.setTag("inline-preview-seek");layout.addView(seek,new LinearLayout.LayoutParams(-1,Math.round(44*density)));
        toggle=new Button(themed);toggle.setText(AppText.inline_player_show_2);toggle.setEnabled(false);
        toggle.setTag("inline-preview-toggle");toggle.setAllCaps(false);toggle.setTextSize(15);
        toggle.setMinHeight(Math.round(44*density));toggle.setMinimumHeight(Math.round(44*density));
        toggle.setBackgroundTintList(null);toggle.setStateListAnimator(null);toggle.setElevation(0);
        toggle.setDefaultFocusHighlightEnabled(false);
        StateListDrawable fills=new StateListDrawable();
        fills.addState(new int[]{-android.R.attr.state_enabled},playerFill(control,0,density));
        fills.addState(new int[]{android.R.attr.state_focused},playerFill(accent,foreground,density));
        fills.addState(new int[]{},playerFill(accent,0,density));
        toggle.setBackground(new RippleDrawable(ColorStateList.valueOf((accent&0xffffff)|0x33000000),fills,null));
        toggle.setTextColor(new ColorStateList(new int[][]{{-android.R.attr.state_enabled},{}},new int[]{muted,primaryInk}));
        LinearLayout.LayoutParams playSlot=new LinearLayout.LayoutParams(-1,-2);playSlot.topMargin=Math.round(6*density);layout.addView(toggle,playSlot);
        if(url!=null&&!SourceRepository.driveViewer(url).isEmpty()){
            driveButton=new Button(activity);
            driveButton.setText(AppText.open_browser);
            driveButton.setAllCaps(false);driveButton.setMinWidth(0);driveButton.setMinimumWidth(0);
            driveButton.setMinHeight(Math.round(44*density));driveButton.setMinimumHeight(Math.round(44*density));
            driveButton.setStateListAnimator(null);driveButton.setElevation(0);driveButton.setBackgroundTintList(null);
            driveButton.setBackground(new RippleDrawable(ColorStateList.valueOf((accent&0xffffff)|0x22000000),playerFill(control,accent,density),null));
            driveButton.setTextColor(accent);driveButton.setPadding(Math.round(14*density),Math.round(8*density),Math.round(14*density),Math.round(8*density));
            driveButton.setVisibility(View.GONE);
            driveButton.setOnClickListener(v->openSource(activity,url,botId));
            LinearLayout.LayoutParams browserSlot=new LinearLayout.LayoutParams(-2,-2);browserSlot.gravity=android.view.Gravity.CENTER_HORIZONTAL;browserSlot.topMargin=Math.round(6*density);layout.addView(driveButton,browserSlot);
        }
        dialog=builder.setTitle(NativeUi.displayAudioTitle(title)).setView(layout).setNegativeButton(AppText.close,null).create();
        dialog.setOnDismissListener(d -> close()); dialog.show();
        // Apply final styling synchronously before the first frame, instead
        // of posting a second layout after the platform dialog is displayed.
        NativeDialogs.style(dialog,theme);
        if(dialog.getWindow()!=null){
            int available=activity.getWindow().getDecorView().getWidth();
            if(available<=0)available=activity.getResources().getDisplayMetrics().widthPixels;
            int width=Math.max(1,Math.min(Math.round(560*density),available-Math.round(24*density)));
            dialog.getWindow().setLayout(width,android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        toggle.setOnClickListener(v -> player.post(() -> {
            if (closed || !ready) return;
            try { if (media.isPlaying()) media.pause(); else media.start(); publish(); }
            catch (RuntimeException failure) { error(QuotaPreviewSource.describeFailure(failure)); }
        }));
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onStartTrackingTouch(SeekBar bar) { dragging = true; }
            public void onProgressChanged(SeekBar bar, int value, boolean user) {}
            public void onStopTrackingTouch(SeekBar bar) {
                int position = bar.getProgress(); dragging = false;
                player.post(() -> { if (!closed && ready) try { media.seekTo(position); } catch (RuntimeException ignored) {} });
            }
        });
        player.post(() -> {
            try {
                if (closed) return;
                media = new MediaPlayer();
                media.setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build());
                if (local != null) media.setDataSource(activity, local);
                else { remote = new QuotaPreviewSource(activity,url,sourceId,resourceKey); if (closed) { remote.close(); return; } media.setDataSource(remote); }
                media.setOnPreparedListener(mp -> {
                    if(closed)return;
                    ready=true;mp.start();publish();
                });
                media.setOnCompletionListener(mp -> publish());
                media.setOnErrorListener((mp, what, extra) -> { error(playbackFailure(what,extra)); return true; });
                media.prepareAsync();
            } catch (Exception e) { error(QuotaPreviewSource.describeFailure(e)); }
        });
        main.post(tick);
    }
    private final Runnable tick = new Runnable() {
        public void run() { if (!closed) { if (ready) player.post(InlinePlayer.this::publish); main.postDelayed(this, 500); } }
    };
    private void publish() {
        if (closed || !ready || media == null) return;
        try {
            int duration = Math.max(0, media.getDuration()), position = Math.max(0, media.getCurrentPosition());
            boolean playing = media.isPlaying();
            // getDuration may become valid after prepare or after playback begins.
            // Do not require Content-Length and do not initiate another request.
            retainMeasuredMetadata(duration);
            main.post(() -> {
                if (closed) return;
                seek.setEnabled(duration > 0); seek.setMax(Math.max(1, duration));
                if (!dragging) seek.setProgress(position);
                toggle.setEnabled(true); toggle.setText(playing ? AppText.inline_player_show_2 : AppText.inline_player_publish);
                status.setTextDirection(View.TEXT_DIRECTION_LTR);
                status.setText(AppText.format(AppText.player_time_progress, time(position), time(duration)));
            });
        } catch (RuntimeException ignored) {}
    }
    private void retainMeasuredMetadata(long duration){
        QuotaPreviewSource source=remote;
        if(metadataObserver==null||source==null||duration<=0||duration>=86400000L)return;
        long size=source.knownSize();
        if(reportedDuration==duration&&reportedSize==size)return;
        try{
            metadataObserver.accept(size,duration);
            reportedDuration=duration;reportedSize=size;
        }catch(RuntimeException unavailable){android.util.Log.w("MusicUpdater","Preview metadata unavailable",unavailable);}
    }
    private static GradientDrawable playerFill(int color,int stroke,float density){
        GradientDrawable shape=new GradientDrawable();shape.setColor(color);shape.setCornerRadius(12*density);
        if(stroke!=0)shape.setStroke(Math.max(1,Math.round(density)),stroke);
        return shape;
    }
    private static String time(int millis) { int seconds = millis / 1000; return String.format(java.util.Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60); }
    private String playbackFailure(int what,int extra){
        QuotaPreviewSource source=remote;if(source!=null&&!source.failureReason().isEmpty())return source.failureReason();
        if(extra==MediaPlayer.MEDIA_ERROR_IO)return AppText.player_read_failed;
        if(extra==MediaPlayer.MEDIA_ERROR_MALFORMED)return AppText.player_invalid_audio;
        if(extra==MediaPlayer.MEDIA_ERROR_UNSUPPORTED)return AppText.player_unsupported_audio;
        if(extra==MediaPlayer.MEDIA_ERROR_TIMED_OUT)return AppText.player_timeout;
        if(what==MediaPlayer.MEDIA_ERROR_SERVER_DIED)return AppText.player_service_stopped;
        return AppText.format(AppText.player_unknown_error,what,extra);
    }
    private void error(String message) { ready = false; main.post(() -> { if (!closed) { status.setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG_RTL);status.setText(message); if(driveButton!=null)driveButton.setVisibility(View.VISIBLE); seek.setEnabled(false); toggle.setEnabled(false);
        Runnable retry=onSourceFailure;
        onSourceFailure=null;
        if(retry!=null)retry.run();
    } }); }
    @Override public void close() {
        if (closed) return; closed = true; ready = false;
        main.removeCallbacks(tick);
        if (remote != null) remote.abort();
        if (dialog != null && dialog.isShowing()) dialog.dismiss();
        if (player != null) player.post(() -> {
            if (media != null) { try { media.release(); } catch (RuntimeException ignored) {} media = null; }
            if (remote != null) remote.close();
            thread.quitSafely();
        });
    }
}
