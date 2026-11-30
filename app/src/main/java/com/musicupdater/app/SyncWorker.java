package com.musicupdater.app;

import android.content.Context;
import androidx.annotation.NonNull;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

/** Deferrable automatic work; manual actions run in ManualUpdateService. */
public final class SyncWorker extends Worker {
    private volatile SyncSession session;
    public SyncWorker(@NonNull Context context, @NonNull WorkerParameters parameters) { super(context, parameters); }
    @NonNull @Override public Result doWork() {
        SyncSession active = new SyncSession(getApplicationContext(), getInputData().getString("mode"),
                getInputData().getString("songId"), this::isStopped, null);
        session = active;
        try {
            SyncSession.Outcome result = active.run();
            if (result == SyncSession.Outcome.RETRY) return Result.retry();
            return result == SyncSession.Outcome.FAILURE ? Result.failure() : Result.success();
        } finally { session = null; }
    }
    @Override public void onStopped() {
        SyncSession active = session;
        if (active != null) active.abort();
        super.onStopped();
    }
    static String friendly(Exception error) { return SyncSession.friendly(error); }
}
