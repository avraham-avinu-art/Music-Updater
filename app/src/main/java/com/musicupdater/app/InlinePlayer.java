package com.musicupdater.app;

import android.app.*;
import android.media.*;
import android.net.Uri;
import android.os.*;
import android.view.View;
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
    private Button toggle;
    private MediaPlayer media;
    private volatile QuotaPreviewSource remote;
    private volatile boolean closed, ready;
    private boolean dragging;
    InlinePlayer(Activity activity) { this.activity = activity; }
    void show(String title, Uri local, String url) {
        thread.start(); player = new Handler(thread.getLooper());
        LinearLayout layout = new LinearLayout(activity); layout.setOrientation(LinearLayout.VERTICAL);
        int inset = Math.round(activity.getResources().getDisplayMetrics().density * 20);
        layout.setPadding(inset, inset / 2, inset, inset / 2); layout.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        status = new TextView(activity); status.setText(AppText.inline_player_show); layout.addView(status);
        seek = new SeekBar(activity); seek.setEnabled(false); seek.setLayoutDirection(View.LAYOUT_DIRECTION_LTR); layout.addView(seek);
        toggle = new Button(activity); toggle.setText(AppText.inline_player_show_2); toggle.setEnabled(false); layout.addView(toggle);
        dialog = new AlertDialog.Builder(activity).setTitle(title).setView(layout).setNegativeButton(AppText.close, null).create();
        dialog.setOnDismissListener(d -> close()); dialog.show();
        toggle.setOnClickListener(v -> player.post(() -> {
            if (closed || !ready) return;
            try { if (media.isPlaying()) media.pause(); else media.start(); publish(); }
            catch (RuntimeException failure) { error(AppText.inline_player_show_3); }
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
                else { remote = new QuotaPreviewSource(activity, url); if (closed) { remote.close(); return; } media.setDataSource(remote); }
                media.setOnPreparedListener(mp -> { if (!closed) { ready = true; mp.start(); publish(); } });
                media.setOnCompletionListener(mp -> publish());
                media.setOnErrorListener((mp, what, extra) -> { error(AppText.inline_player_on_stop_tracking_touch); return true; });
                media.prepareAsync();
            } catch (Exception e) { error(AppText.inline_player_on_stop_tracking_touch_2); }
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
            main.post(() -> {
                if (closed) return;
                seek.setEnabled(duration > 0); seek.setMax(Math.max(1, duration));
                if (!dragging) seek.setProgress(position);
                toggle.setEnabled(true); toggle.setText(playing ? AppText.inline_player_show_2 : AppText.inline_player_publish);
                status.setText(time(position) + " / " + time(duration));
            });
        } catch (RuntimeException ignored) {}
    }
    private static String time(int millis) { int seconds = millis / 1000; return String.format(java.util.Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60); }
    private void error(String message) { ready = false; main.post(() -> { if (!closed) { status.setText(message); seek.setEnabled(false); toggle.setEnabled(false); } }); }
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
