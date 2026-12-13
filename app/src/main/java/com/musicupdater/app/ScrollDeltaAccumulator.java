package com.musicupdater.app;

/** Preserve sub-pixel wheel motion across a single device/target stream. */
final class ScrollDeltaAccumulator {
    private double pending;
    int add(float distance) {
        if(!Float.isFinite(distance)||distance==0)return 0;
        double total=pending+Math.max(-10000f,Math.min(10000f,distance));
        int pixels=(int)Math.round(total);
        pending=total-pixels;
        return pixels;
    }
    void reset(){pending=0;}
}
