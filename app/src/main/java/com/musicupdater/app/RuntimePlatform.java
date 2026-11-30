package com.musicupdater.app;

import android.os.Build;

/** Gesher publicly identifies its runtime through these Android Build fields. */
final class RuntimePlatform {
    private RuntimePlatform() {}

    static boolean isGesher() {
        return "gesher".equalsIgnoreCase(Build.BRAND)
                || "gesher".equalsIgnoreCase(Build.PRODUCT)
                || "gesher".equalsIgnoreCase(Build.HARDWARE);
    }
}
