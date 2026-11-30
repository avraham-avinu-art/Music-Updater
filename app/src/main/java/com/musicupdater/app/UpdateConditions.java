package com.musicupdater.app;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.os.BatteryManager;

/** Live user-selected conditions shared by manual sessions and scheduled work. */
public final class UpdateConditions {
    private UpdateConditions() {}

    /** An empty result allows work; every other result explains the unmet condition. */
    public static String blockedReason(Context context, AppSettings settings, boolean indexOnly) {
        // Indexing is local and has never required network access or charging.
        if (indexOnly) return "";

        NetworkCapabilities capabilities;
        try {
            ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
            capabilities = manager == null ? null : manager.getNetworkCapabilities(manager.getActiveNetwork());
        } catch (RuntimeException unavailable) {
            return "לא הצלחנו לבדוק את מצב הרשת. כדאי לפתוח מחדש את האפליקציה ולנסות שוב";
        }

        // INTERNET expresses the available route. VALIDATED is deliberately not
        // required: an OS reachability probe can fail while the selected source
        // remains reachable. The actual HTTPS request still reports its result.
        String network = evaluate(capabilities != null,
                capabilities != null && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                capabilities != null && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
                capabilities != null && capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
                capabilities != null && capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET),
                true, settings.wifiOnly, false, false);
        if (!network.isEmpty()) return network;

        if (settings.chargingOnly) {
            Intent battery;
            try {
                battery = context.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            } catch (RuntimeException unavailable) {
                return chargingUnavailable();
            }
            if (battery == null) return chargingUnavailable();
            boolean charging = isCharging(
                    battery.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN),
                    battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0));
            if (!charging) return chargingRequired();
        }
        return "";
    }

    /** Pure policy entry point; absent cost information stays restricted. */
    public static String evaluate(boolean networkPresent, boolean internet, boolean notMetered,
                                  boolean wifi, boolean ethernet, boolean charging,
                                  boolean wifiOnly, boolean chargingOnly, boolean indexOnly) {
        if (indexOnly) return "";
        if (!networkPresent || !internet) return "אין חיבור לאינטרנט. צריך להתחבר לרשת ולנסות שוב";
        if (!CoreRules.networkAllowed(wifiOnly, internet, notMetered, wifi, ethernet)) {
            if (!wifi && !ethernet)
                return "העדכון מוגדר לפעול דרך Wi-Fi או כבל רשת. צריך להתחבר לאחד מהם או לשנות את ההגדרה";
            return "הרשת מוגדרת כחיבור מוגבל בנפח. צריך להתחבר לרשת לא מוגבלת או לשנות את ההגדרה";
        }
        if (chargingOnly && !charging) return chargingRequired();
        return "";
    }

    static boolean isCharging(int status, int plugged) {
        return plugged > 0 || status == BatteryManager.BATTERY_STATUS_CHARGING
                || status == BatteryManager.BATTERY_STATUS_FULL;
    }

    private static String chargingRequired() {
        return "העדכון מוגדר לפעול רק בזמן טעינה. צריך לחבר את המכשיר למטען";
    }

    private static String chargingUnavailable() {
        return "לא הצלחנו לבדוק אם המכשיר מחובר לחשמל. אפשר לנסות שוב או לבטל את הגבלת הטעינה בהגדרות";
    }
}
