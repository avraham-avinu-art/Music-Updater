package com.musicupdater.app;

import org.json.JSONObject;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/** One explicit Search decision. No approval survives the file or its owning session. */
public final class DuplicateReview {
    private static final Object LOCK = new Object();
    private static Pending current;
    private DuplicateReview() { }

    private static final class Pending {
        final String token = UUID.randomUUID().toString();
        final JSONObject comparison;
        Boolean download;
        Pending(JSONObject comparison) { this.comparison = comparison; }
    }

    public static JSONObject snapshot() {
        synchronized (LOCK) {
            if (current == null) return new JSONObject();
            try { return new JSONObject(current.comparison.toString()).put("token", current.token); }
            catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
        }
    }

    public static boolean resolve(String token, String decision) {
        if (!"download".equals(decision) && !"skip".equals(decision)) return false;
        synchronized (LOCK) {
            if (current == null || current.download != null || !current.token.equals(token)) return false;
            current.download = "download".equals(decision);
            LOCK.notifyAll(); return true;
        }
    }

    /** Cancellation/timeout throws; it never becomes an implicit permission to save another copy. */
    public static boolean awaitDecision(JSONObject comparison, BooleanSupplier cancelled) throws InterruptedException {
        final Pending pending;
        try { pending = new Pending(new JSONObject(comparison.toString())); }
        catch (org.json.JSONException impossible) { throw new IllegalArgumentException(impossible); }
        synchronized (LOCK) {
            if (current != null) throw new UserMessage.State(AppText.duplicate_review_await_decision);
            current = pending;
            Store.uiChanged();
        }
        try {
            while (true) {
                if (Thread.currentThread().isInterrupted() || cancelled.getAsBoolean())
                    throw new InterruptedException(AppText.duplicate_review_interrupted_exception);
                synchronized (LOCK) {
                    if (pending.download != null) return pending.download;
                    LOCK.wait(250);
                }
            }
        } finally {
            synchronized (LOCK) {
                if (current == pending) { current = null; Store.uiChanged(); }
                LOCK.notifyAll();
            }
        }
    }
}
