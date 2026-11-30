package com.musicupdater.app;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONObject;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.Arrays;

public final class AppSettings {
    public boolean autoEnabled = false, wifiOnly = true, chargingOnly = false;
    public boolean sourceNigun = true, sourceNews = true, sourceBot = true;
    public boolean driveEnabled = false, driveRecursive = false, includeUndated = false;
    public String windowStart = "01:00", windowEnd = "07:00", dateMode = "recent", folderMode = "gregorian";
    public String theme = "dark";
    public String dateFrom = LocalDate.now().minusDays(29).toString(), dateTo = LocalDate.now().toString();
    public String treeUri = "", treeName = "", driveFolderUrl = "", driveApiKey = "";
    public int dailyLimitMb = 500, lookbackDays = 30;

    public static AppSettings load(Context ctx) {
        SharedPreferences p = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE);
        AppSettings s = new AppSettings();
        try { s.apply(new JSONObject(p.getString("json", "{}"))); } catch (Exception ignored) { /* Defaults survive corruption. */ }
        try { s.driveApiKey = Secrets.decrypt(p.getString("driveKey", "")); } catch (Exception ignored) { s.driveApiKey = ""; }
        return s;
    }

    public void apply(JSONObject j) {
        autoEnabled = j.optBoolean("autoEnabled", autoEnabled);
        wifiOnly = j.optBoolean("wifiOnly", wifiOnly); chargingOnly = j.optBoolean("chargingOnly", chargingOnly);
        sourceNigun = j.optBoolean("sourceNigun", sourceNigun); sourceNews = j.optBoolean("sourceNews", sourceNews);
        sourceBot = j.optBoolean("sourceBot", sourceBot); driveEnabled = j.optBoolean("driveEnabled", driveEnabled);
        driveRecursive = j.optBoolean("driveRecursive", driveRecursive); includeUndated = j.optBoolean("includeUndated", includeUndated);
        windowStart = j.optString("windowStart", windowStart).trim(); windowEnd = j.optString("windowEnd", windowEnd).trim();
        dateMode = j.optString("dateMode", dateMode); folderMode = j.optString("folderMode", folderMode);
        theme = j.optString("theme", theme);
        dateFrom = j.optString("dateFrom", dateFrom); dateTo = j.optString("dateTo", dateTo);
        dailyLimitMb = j.optInt("dailyLimitMb", dailyLimitMb); lookbackDays = j.optInt("lookbackDays", lookbackDays);
        driveFolderUrl = j.optString("driveFolderUrl", driveFolderUrl).trim(); driveApiKey = j.optString("driveApiKey", driveApiKey).trim();
        treeUri = j.optString("treeUri", treeUri); treeName = j.optString("treeName", treeName);
    }

    public void validate() {
        try { LocalTime.parse(windowStart); LocalTime.parse(windowEnd); }
        catch (Exception e) { throw new IllegalArgumentException("צריך להזין שעה תקינה, למשל 08:30"); }
        if (dailyLimitMb < 1 || dailyLimitMb > 1024000) throw new IllegalArgumentException("המכסה היומית צריכה להיות בין 1 ל־1,024,000 MB");
        if (lookbackDays < 1 || lookbackDays > 36500) throw new IllegalArgumentException("אפשר לבחור בין יום אחד ל־36,500 ימים אחורה");
        if (!Arrays.asList("recent", "range").contains(dateMode)) throw new IllegalArgumentException("צריך לבחור איך לקבוע את טווח התאריכים");
        if (!Arrays.asList("none", "gregorian", "hebrew").contains(folderMode)) throw new IllegalArgumentException("צריך לבחור איך לסדר את התיקיות");
        if (!Arrays.asList("dark", "light").contains(theme)) throw new IllegalArgumentException("צריך לבחור תצוגה כהה או בהירה");
        if ("range".equals(dateMode)) {
            try {
                if (LocalDate.parse(dateFrom).isAfter(LocalDate.parse(dateTo))) throw new IllegalArgumentException();
            } catch (Exception e) { throw new IllegalArgumentException("צריך לבחור תאריכים תקינים. תאריך הסיום לא יכול להיות לפני תאריך ההתחלה"); }
        }
        if (!driveFolderUrl.isEmpty() && !driveFolderUrl.matches("[A-Za-z0-9_-]{10,}")) {
            try {
                java.net.URI u = new java.net.URI(driveFolderUrl);
                if (!"https".equalsIgnoreCase(u.getScheme()) || !"drive.google.com".equalsIgnoreCase(u.getHost())) throw new Exception();
            } catch (Exception e) { throw new IllegalArgumentException("צריך להדביק קישור שמתחיל ב־https:// לתיקייה ב־Google Drive"); }
        }
        if (autoEnabled && treeUri.isEmpty()) throw new IllegalArgumentException("צריך לבחור איפה לשמור את השירים לפני שמפעילים עדכון אוטומטי");
        if (driveEnabled && driveFolderUrl.isEmpty()) throw new IllegalArgumentException("צריך להוסיף קישור לתיקייה ב־Drive");
    }

    public JSONObject toJson() {
        JSONObject j = new JSONObject();
        try {
            j.put("autoEnabled", autoEnabled).put("wifiOnly", wifiOnly).put("chargingOnly", chargingOnly)
                    .put("sourceNigun", sourceNigun).put("sourceNews", sourceNews).put("sourceBot", sourceBot)
                    .put("driveEnabled", driveEnabled).put("driveRecursive", driveRecursive).put("includeUndated", includeUndated)
                    .put("windowStart", windowStart).put("windowEnd", windowEnd).put("dateMode", dateMode)
                    .put("dateFrom", dateFrom).put("dateTo", dateTo).put("folderMode", folderMode)
                    .put("theme", theme)
                    .put("dailyLimitMb", dailyLimitMb).put("lookbackDays", lookbackDays)
                    .put("treeUri", treeUri).put("treeName", treeName).put("driveFolderUrl", driveFolderUrl).put("driveApiKey", driveApiKey);
        } catch (Exception impossible) { throw new IllegalStateException(impossible); }
        return j;
    }

    public void save(Context ctx) throws Exception {
        validate(); JSONObject j = toJson(); j.remove("driveApiKey");
        if (!ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
                .putString("json", j.toString()).putString("driveKey", Secrets.encrypt(driveApiKey)).commit()) {
            throw new java.io.IOException("ההגדרות לא נשמרו. אפשר לנסות שוב");
        }
    }
    /** Appearance and a destination's display name do not change an active update. */
    public boolean sameUpdateConfiguration(AppSettings other) {
        if (other == null) return false;
        JSONObject current = toJson(), previous = other.toJson();
        for (String displayOnly : new String[]{"theme", "treeName"}) {
            current.remove(displayOnly); previous.remove(displayOnly);
        }
        return current.toString().equals(previous.toString());
    }
    public long earliestDate() {
        return CoreRules.startOfDay("range".equals(dateMode) ? dateFrom : LocalDate.now().minusDays(lookbackDays - 1L).toString(), ZoneId.systemDefault());
    }
    public long latestDate() { return CoreRules.endOfDay("range".equals(dateMode) ? dateTo : LocalDate.now().toString(), ZoneId.systemDefault()); }
    public long limitBytes() { return dailyLimitMb * 1024L * 1024L; }
    public boolean sourceEnabled(String source) {
        switch (source) { case "nigun": return sourceNigun; case "news": return sourceNews; case "bot": return sourceBot; case "drive": return driveEnabled; default: return false; }
    }
}
