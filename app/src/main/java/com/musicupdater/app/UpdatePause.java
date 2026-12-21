package com.musicupdater.app;

import android.app.*;
import android.content.*;
import android.net.Uri;
import java.io.InterruptedIOException;
import java.util.function.BooleanSupplier;

/** An explicit private, session-scoped notification control. */
public final class UpdatePause extends BroadcastReceiver {
    private static final String PAUSE = "com.musicupdater.app.PAUSE_CURRENT", RESUME = "com.musicupdater.app.RESUME_CURRENT";
    private static long counter, token, serial;
    private static int notificationId, progress;
    private static String lastMessage = "";
    private static PendingIntent cancel;
    private static boolean paused, enabled;
    private static String activeMode="";
    static synchronized boolean automaticActive(){return token!=0&&"auto".equals(activeMode);}
    static synchronized boolean homeUpdateActive(){return token!=0&&!SyncSession.localIndexMode(activeMode)&&!"search".equals(activeMode)&&!"searchSelected".equals(activeMode);}
    static synchronized void begin(String mode) {
        token = ++counter; serial = 0; paused = false;activeMode=mode;
        enabled = !"search".equals(mode) && !"index".equals(mode) && !"referenceIndex".equals(mode);
        notificationId = "auto".equals(mode) ? 2409 : 43;
        lastMessage = SyncSession.initialMessage(mode); progress = 0; cancel = null;
    }
    static synchronized void finish() { token = 0; paused = false; enabled = false;activeMode=""; cancel = null; UpdatePause.class.notifyAll(); }
    static synchronized boolean isPaused() { return token != 0 && enabled && paused; }
    static synchronized long serial() { return serial; }
    static synchronized void wakeWaiters() { UpdatePause.class.notifyAll(); }
    static void await(BooleanSupplier cancelled) throws InterruptedIOException {
        for (;;) {
            synchronized (UpdatePause.class) {
                NetClient.checkCancelled(cancelled);
                if (!paused) return;
                try { UpdatePause.class.wait(30_000); }
                catch (InterruptedException stopped) { Thread.currentThread().interrupt(); throw new InterruptedIOException("Cancelled"); }
            }
        }
    }
    static synchronized void decorate(Context context, Notification.Builder builder, String message, int value, PendingIntent stop, int id) {
        if (!enabled || token == 0 || id != notificationId) return;
        lastMessage = message; progress = value; cancel = stop;
        String action = paused ? RESUME : PAUSE;
        Intent intent = new Intent(context, UpdatePause.class).setAction(action)
                .setData(Uri.parse("music-updater://update-control/" + token + "/" + action)).putExtra("token", token);
        PendingIntent click = PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        if (paused) builder.setContentText(AppText.sync_paused);
        builder.addAction(new Notification.Action.Builder(R.drawable.ic_notification, paused ? AppText.update_pause_decorate : AppText.inline_player_show_2, click).build());
    }
    @Override public void onReceive(Context context, Intent intent) {
        synchronized (UpdatePause.class) {
            if (intent == null || !enabled || token == 0 || token != intent.getLongExtra("token", -1)) return;
            String action = intent.getAction();
            if (PAUSE.equals(action) && !paused) { paused = true; serial++; }
            else if (RESUME.equals(action) && paused) { paused = false; UpdatePause.class.notifyAll(); }
            else return;
            Store.uiChanged();
            NotificationManager manager = context.getSystemService(NotificationManager.class);
            if (manager != null) manager.notify(notificationId, ManualUpdateService.progressNotification(context, lastMessage, progress, cancel, notificationId));
        }
    }
}
