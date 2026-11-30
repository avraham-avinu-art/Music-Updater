package com.musicupdater.app;

import android.os.Build;

/** Gesher publicly identifies its runtime through these Android Build fields. */
final class RuntimePlatform {
    private RuntimePlatform() {}

    static boolean isDesktopRuntime() {
        String hardware = (Build.HARDWARE + " " + Build.MODEL + " " + Build.PRODUCT + " " + Build.MANUFACTURER).toLowerCase(java.util.Locale.ROOT);
        return isGesher() || Build.FINGERPRINT.startsWith("generic") || hardware.contains("goldfish")
                || hardware.contains("ranchu") || hardware.contains("emulator") || hardware.contains("bluestacks")
                || hardware.contains("vbox") || hardware.contains("genymotion") || hardware.contains("android_x86");
    }

    static boolean isGesher() {
        return "gesher".equalsIgnoreCase(Build.BRAND)
                || "gesher".equalsIgnoreCase(Build.PRODUCT)
                || "gesher".equalsIgnoreCase(Build.HARDWARE);
    }
}
