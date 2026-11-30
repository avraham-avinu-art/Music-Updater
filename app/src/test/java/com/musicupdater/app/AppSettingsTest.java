package com.musicupdater.app;

import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public final class AppSettingsTest {
    @Test public void appearanceAndDisplayNamePreserveAnActiveUpdate() {
        AppSettings before = new AppSettings(), after = new AppSettings();
        after.apply(before.toJson());
        assertTrue(after.sameUpdateConfiguration(before));
        after.theme = "light"; after.treeName = "New display name";
        assertTrue(after.sameUpdateConfiguration(before));
    }

    @Test public void everyOperationalChangeRequiresANewConfiguration() throws Exception {
        AppSettings before = new AppSettings();
        JSONObject changes = new JSONObject().put("autoEnabled", true).put("wifiOnly", false)
                .put("chargingOnly", true).put("sourceNigun", false).put("sourceNews", false)
                .put("sourceBot", false).put("driveEnabled", true).put("driveRecursive", true)
                .put("includeUndated", true).put("windowStart", "02:00").put("windowEnd", "08:00")
                .put("dateMode", "range").put("dateFrom", "2020-01-01").put("dateTo", "2020-02-01")
                .put("folderMode", "hebrew").put("dailyLimitMb", 400).put("lookbackDays", 45)
                .put("treeUri", "content://fixture/new-folder").put("driveFolderUrl", "differentFolder001")
                .put("driveApiKey", "fixture-api-key");
        java.util.Iterator<String> keys = changes.keys();
        while (keys.hasNext()) {
            String key = keys.next(); AppSettings after = new AppSettings();
            after.apply(before.toJson()); after.apply(new JSONObject().put(key, changes.get(key)));
            assertFalse(key + " must take effect for the next update", after.sameUpdateConfiguration(before));
        }
    }
}
