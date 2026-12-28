package com.musicupdater.app;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONObject;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.Arrays;

public final class AppSettings {
    public boolean catalogAuto;
    public boolean autoEnabled = false, wifiOnly = false, chargingOnly = false;
    public boolean autoEverEnabled;
    public boolean sourceNigun = !BuildConfig.PERSONAL_EDITION, sourceNews = !BuildConfig.PERSONAL_EDITION,
            sourceBot = !BuildConfig.PERSONAL_EDITION, sourceShmil = !BuildConfig.PERSONAL_EDITION;
    public boolean driveEnabled = false, driveRecursive = false, includeUndated = false;
    public boolean driveAlbums = true;
    public boolean completeAlbums;
    public boolean includeArchives=true;
    public boolean extractArchives;
    public boolean removeExtractedArchive;
    boolean discardArchive(String extension){
        return includeArchives && extractArchives && removeExtractedArchive && ArchiveTracks.supports(extension);
    }
    boolean acceptsFile(Song song){return includeArchives||!CompressedFile.is(song);}
    boolean acceptsFile(JSONObject row){
        if(includeArchives)return true;
        String mime=row.optString("mime");
        return !CompressedFile.is(row.optString("fileName"),mime)
                &&!CompressedFile.is(row.optString("url"),mime)&&!CompressedFile.is(row.optString("title"),mime);
    }
    public java.util.List<DriveSource> driveSources = new java.util.ArrayList<>();
    public String windowStart = "01:00", windowEnd = "07:00", dateMode = "new", folderMode = "hebrew";
    public String theme = "dark", duplicateMode = "smart", dateCalendar = "hebrew";
    public String textScale = "100", displayScale = "100", listDensity = "normal";
    public java.util.List<String> sourceOrder = new java.util.ArrayList<>(Arrays.asList("nigun", "news", "shmil", "bot", "drive"));
    public String freshUpdatesPolicy = "newFirst", quotaMode = "daily";
    public java.util.List<String> excludedTitleWords = new java.util.ArrayList<>();
    public String dateFrom = LocalDate.now().minusDays(29).toString(), dateTo = LocalDate.now().toString();
    public boolean useDriveKey;
    public String treeUri = "", treeName = "", driveFolderUrl = "", driveApiKey = "";
    /** Transient read-repair notice; never accepted from UI input or persisted as a setting. */
    public String repairWarning = "";
    public int dailyLimitMb = 500, monthlyLimitMb = 5120, lookbackDays = 30, quotaResetDay = 1;
    public String generalQuotaMode = "monthly", duplicatePriority = "hebrew";
    public int generalMonthlyLimitMb = 5120, generalQuotaResetDay = 1;
    public int maxFileMb = 0, deferFileMb = 0, updateDays = 63, scanIntervalMinutes = 60;
    public boolean preferSmaller = false;
    public int parallelDownloads = 1;
    public boolean filterDuplicates = true;
    public String duplicateLevel = "normal";
    public boolean duplicateAudio = true;
    public boolean fallbackDownload, fallbackPlayback;
    public boolean lookupSearchSizes = false;
    // Optional remote header probes for newly discovered updates. Local and
    // source-supplied metadata is always used without extra network activity.
    public boolean lookupUpdateDetails = false;
    public String searchPageSize = "20";
    public String searchRetention = "keep";
    // Stored automatic-update policies are continuous. A bounded policy is
    // still used by the independent manual date search and legacy fixtures.
    public boolean continuousUpdates = false;
    public long newSince = 0;
    transient boolean manualNetwork;
    transient long fetchSince = 0;
    transient String botChoice = BotRangePolicy.ASK;
    transient final java.util.Map<String,Integer> botMonthPolicy = new java.util.HashMap<>();
    public boolean automaticAllowed(java.time.LocalDateTime now) {
        return (updateDays & (1 << (now.getDayOfWeek().getValue() % 7))) != 0
                && CoreRules.inWindow(now.toLocalTime(), windowStart, windowEnd);
    }
    boolean showManualUpdate(boolean online,java.time.LocalDateTime now) {
        return online && !treeUri.isEmpty() && (!autoEnabled || !automaticAllowed(now));
    }
    long scanIntervalMillis() { return java.util.concurrent.TimeUnit.MINUTES.toMillis(scanIntervalMinutes); }
    public long maxFileBytes() { return maxFileMb == 0 ? Long.MAX_VALUE : maxFileMb * 1048576L; }
    public long deferFileBytes() { return deferFileMb == 0 ? Long.MAX_VALUE : deferFileMb * 1048576L; }
    public boolean sizeBlocked(Song song) { return Math.max(song.size, song.sizeLowerBound) > maxFileBytes(); }
    public boolean newOnly() { return "new".equals(dateMode); }
    // Settings describe calendar dates on the device. Apply those labels to
    // publication days in Israel, including at DST and month boundaries.
    static long publicationBoundary(long timestamp, boolean end){
        if(timestamp<=0||timestamp==Long.MAX_VALUE)return timestamp;
        LocalDate day=java.time.Instant.ofEpochMilli(timestamp).atZone(ZoneId.systemDefault()).toLocalDate();
        ZoneId zone=ZoneId.of("Asia/Jerusalem");
        return end?day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()-1
                :day.atStartOfDay(zone).toInstant().toEpochMilli();
    }
    boolean referenceNameOnly(){return filterDuplicates&&!duplicateAudio&&"light".equals(duplicateLevel);}
    public boolean matchesUpdate(Song song) {
        if(song!=null&&"publication".equals(song.dateKind)&&("news".equals(song.source)||"nigun".equals(song.source)))
            return CoreRules.inDateRange(song,publicationBoundary(earliestDate(),false),
                    publicationBoundary(latestDate(),true),includeUndated&&!continuousUpdates&&!newOnly());
        if (continuousUpdates) {
            if (song == null || song.date <= 0) return false;
            if ("bot".equals(song.source) && "archive-month".equals(song.dateKind))
                return matchesFutureBot(song) || matchesHistory(song);
            // A selected start date is an open interval, with no gap between
            // historical completion and the future update anchor.
            return CoreRules.inDateRange(song, earliestDate(), latestDate(), false);
        }
        if (!newOnly()) return CoreRules.inDateRange(song, earliestDate(), latestDate(), includeUndated);
        if ("bot".equals(song.source) && ("archive-month".equals(song.dateKind) || Song.ARCHIVE_ARRIVAL.equals(song.dateKind)))
            return song.observedNew && song.firstSeenAt >= newSince && song.firstSeenAt > 0;
        return CoreRules.inDateRange(song, earliestDate(), latestDate(), false);
    }
    boolean hasHistoryRange() { return !newOnly(); }
    long futureStart() {
        ZoneId zone = ZoneId.systemDefault();
        return CoreRules.startOfDay(anchorDate(LocalDate.now(zone), zone).toString(), zone);
    }
    LocalDate anchorDate(LocalDate today, ZoneId zone) {
        return newSince > 0 ? java.time.Instant.ofEpochMilli(newSince).atZone(zone).toLocalDate() : today;
    }
    long historyStart() {
        ZoneId zone = ZoneId.systemDefault();
        LocalDate today = LocalDate.now(zone);
        LocalDate anchor = anchorDate(today, zone);
        LocalDate first = "range".equals(dateMode) ? LocalDate.parse(dateFrom)
                : "hebrewMonth".equals(dateMode) ? NativeCalendar.monthStart(anchor, zone)
                : anchor.minusDays(lookbackDays - 1L);
        return CoreRules.startOfDay(first.toString(), zone);
    }
    long historyEnd() {
        ZoneId zone = ZoneId.systemDefault();
        LocalDate today = LocalDate.now(zone);
        LocalDate last = "range".equals(dateMode) && !continuousUpdates ? LocalDate.parse(dateTo) : anchorDate(today, zone);
        if (last.isAfter(today)) last = today;
        return CoreRules.endOfDay(last.toString(), zone);
    }
    boolean matchesHistory(Song song) {
        return hasHistoryRange() && CoreRules.inDateRange(song, historyStart(), historyEnd(), false);
    }
    boolean matchesFutureBot(Song song) {
        // Entire archive months starting on/after the activation date are
        // eligible even if the device was offline for their first scan.
        // For an initial partial month, don't invent a publication day.
        return song.date > 0 && song.date <= latestDate() && (song.date >= futureStart()
                || (Math.max(song.date, song.dateEnd) >= futureStart()
                && song.observedNew && song.firstSeenAt >= futureStart() && song.firstSeenAt <= latestDate()));
    }
    long scanEarliestDate() {
        if (fetchSince <= 0) return earliestDate();
        ZoneId zone = ZoneId.systemDefault();
        return Math.max(earliestDate(), CoreRules.startOfDay(
                java.time.Instant.ofEpochMilli(fetchSince).atZone(zone).toLocalDate().toString(), zone));
    }

    public static AppSettings load(Context ctx) {
        SharedPreferences p = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE);
        AppSettings s = new AppSettings();
        boolean migratePolicy = false;
        try {
            JSONObject persisted = new JSONObject(p.getString("json", "{}"));
            s = fromPersistedJson(persisted);
            migratePolicy = !persisted.has("continuousUpdates");
        }
        catch (Exception ignored) { s.repairWarning = AppText.app_settings_repair_warning; }
        if ("hebrewMonth".equals(s.dateMode)) {
            ZoneId zone = ZoneId.systemDefault();
            LocalDate today = LocalDate.now(zone);
            s.dateFrom = s.rangeStart(today, zone).toString(); s.dateTo = today.toString();
            // Legacy rolling-month setting becomes the editable range.
            s.dateMode = "range";
        }
        if (migratePolicy) {
            // Existing installations have no activation timestamp for a
            // bounded range. Continue from its saved end rather than leave
            // a gap between that range and the upgrade date.
            s.continuousUpdates = true;
            s.includeUndated = false;
            if (!s.newOnly()) {
                long anchor = p.getLong("continuousPolicyAnchor", 0);
                if (anchor <= 0) {
                    LocalDate today = LocalDate.now();
                    LocalDate from = today;
                    if ("range".equals(s.dateMode)) {
                        try {
                            LocalDate end = LocalDate.parse(s.dateTo).plusDays(1);
                            if (end.isBefore(today)) from = end;
                        } catch (RuntimeException ignored) { }
                    }
                    anchor = CoreRules.startOfDay(from.toString(), ZoneId.systemDefault());
                    p.edit().putLong("continuousPolicyAnchor", anchor).commit();
                }
                s.newSince = anchor;
            }
        }
        if ((s.newOnly() || s.continuousUpdates) && s.newSince <= 0) {
            s.newSince = p.getLong("newModeInitialAnchor", 0);
            if (s.newSince <= 0) {
                s.newSince = System.currentTimeMillis();
                p.edit().putLong("newModeInitialAnchor", s.newSince).commit();
            }
        }
        if (s.continuousUpdates) {
            s.includeUndated = false;
            // Preserve the legacy end field for serialized compatibility only.
            if ("range".equals(s.dateMode)) s.dateTo = s.anchorDate(LocalDate.now(), ZoneId.systemDefault()).toString();
        }
        try { s.driveApiKey = Secrets.decrypt(p.getString("driveKey", "")); } catch (Exception ignored) { s.driveApiKey = ""; }
        if(!p.contains("driveKeyToggleSaved")&&!s.driveApiKey.isEmpty())s.useDriveKey=true;
        return s;
    }

    /** Recovery applies only to already-stored input. Submitted changes still use strict apply/validate. */
    static AppSettings fromPersistedJson(JSONObject persisted) throws Exception {
        JSONObject recovered = new JSONObject(persisted.toString());
        // Previous versions saved every control, including untouched defaults, whenever the folder was chosen.
        if (!recovered.has("quotaMode") && recovered.has("dateMode") && recovered.has("folderMode")
                && recovered.has("freshUpdatesPolicy")) {
            if ("recent".equals(recovered.optString("dateMode")) && recovered.optInt("lookbackDays", 30) == 30
                    && "hebrew".equals(recovered.optString("dateCalendar", "hebrew")))
                recovered.put("dateMode", "hebrewMonth");
            if ("gregorian".equals(recovered.optString("folderMode"))) recovered.put("folderMode", "hebrew");
            if ("continue".equals(recovered.optString("freshUpdatesPolicy"))) recovered.put("freshUpdatesPolicy", "newFirst");
        }
        // Old versions accounted for all network responses in a single ledger.
        if (recovered.has("quotaMode") && !recovered.has("generalQuotaMode")) {
            recovered.put("generalQuotaMode", recovered.optString("quotaMode", "daily"));
            recovered.put("generalMonthlyLimitMb", recovered.optInt("monthlyLimitMb", 5120));
            recovered.put("generalQuotaResetDay", recovered.optInt("quotaResetDay", 1));
        }
        // Keep a previous monthly amount and renewal day when retiring daily general quotas.
        if ("daily".equals(recovered.optString("generalQuotaMode")) || "both".equals(recovered.optString("generalQuotaMode")))
            recovered.put("generalQuotaMode", "monthly");
        if (recovered.has("quotaResetDay")) recovered.put("quotaResetDay", Math.max(1, Math.min(31, recovered.optInt("quotaResetDay", 1))));
        boolean repaired = false;
        if(recovered.has("parallelDownloads") && !ParallelDownloadPolicy.validCount(recovered.opt("parallelDownloads"))){recovered.put("parallelDownloads",1);repaired=true;}
        boolean orderRepaired = false;
        boolean wordsRepaired = false;
        // An invalid stored presentation preference must not discard operational date ranges.
        if (recovered.has("dateCalendar") && !Arrays.asList("hebrew", "gregorian").contains(recovered.opt("dateCalendar")))
            recovered.put("dateCalendar", "hebrew");
        if (!Arrays.asList("90","100","110","120").contains(recovered.optString("textScale","100"))) recovered.put("textScale","100");
        if (!Arrays.asList("90","100","110").contains(recovered.optString("displayScale","100"))) recovered.put("displayScale","100");
        if (!Arrays.asList("compact","normal","spacious").contains(recovered.optString("listDensity","normal"))) recovered.put("listDensity","normal");
        if (recovered.has("excludedTitleWords")) {
            try { TitleFilter.parse(recovered.optJSONArray("excludedTitleWords")); }
            catch (IllegalArgumentException invalid) {
                org.json.JSONArray storedWords = recovered.optJSONArray("excludedTitleWords"), validWords = new org.json.JSONArray();
                java.util.Set<String> normalized = new java.util.HashSet<>();
                if (storedWords != null) for (int i = 0; i < storedWords.length() && validWords.length() < TitleFilter.MAX_WORDS; i++) {
                    try {
                        String word = TitleFilter.parse(new org.json.JSONArray().put(storedWords.opt(i))).get(0);
                        if (normalized.add(TitleFilter.normalize(word))) validWords.put(word);
                    } catch (IllegalArgumentException ignored) { }
                }
                recovered.put("excludedTitleWords", validWords); wordsRepaired = true;
                // A damaged exclusion list must not silently admit songs into an unattended update.
                recovered.put("autoEnabled", false);
            }
        }
        if (recovered.has("sourceOrder")) {
            // Upgrade the exact former four-source permutation without resetting a user's priority.
            org.json.JSONArray previous = recovered.optJSONArray("sourceOrder");
            java.util.Set<String> legacy = new java.util.HashSet<>(Arrays.asList("nigun", "news", "bot", "drive"));
            if (previous != null && previous.length() == legacy.size()) {
                for (int i = 0; i < previous.length(); i++) legacy.remove(previous.opt(i));
                if (legacy.isEmpty()) previous.put("shmil");
            }
            // Upgrade only the unchanged previous default; preserve customized orders.
            if (previous != null && previous.toString().equals(new org.json.JSONArray(Arrays.asList("nigun", "news", "bot", "drive", "shmil")).toString()))
                recovered.put("sourceOrder", new org.json.JSONArray(Arrays.asList("nigun", "news", "shmil", "bot", "drive")));
            try { parseSourceOrder(recovered.optJSONArray("sourceOrder")); }
            catch (IllegalArgumentException invalid) { recovered.remove("sourceOrder"); orderRepaired = true; }
        }
        if (!Arrays.asList("continue", "newFirst").contains(recovered.optString("freshUpdatesPolicy", "newFirst"))) {
            recovered.put("freshUpdatesPolicy", "newFirst"); orderRepaired = true;
        }
        if (recovered.has("driveSources")) {
            org.json.JSONArray stored = recovered.optJSONArray("driveSources"), valid = new org.json.JSONArray();
            java.util.Set<String> identities = new java.util.HashSet<>();
            if (stored == null) repaired = true;
            else for (int index = 0; index < stored.length(); index++) {
                try {
                    DriveSource source = DriveSource.fromJson(stored.optJSONObject(index));
                    if (identities.contains(source.id) || valid.length() >= 20) { repaired = true; continue; }
                    identities.add(source.id); valid.put(source.toJson());
                } catch (IllegalArgumentException invalid) { repaired = true; }
            }
            recovered.put("driveSources", valid);
        } else {
            String legacy = recovered.optString("driveFolderUrl", "").trim();
            if (!legacy.isEmpty()) {
                try { new DriveSource(legacy, "", true); }
                catch (IllegalArgumentException invalid) {
                    recovered.put("driveFolderUrl", "").put("driveSources", new org.json.JSONArray());
                    repaired = true;
                }
            }
        }
        AppSettings settings = new AppSettings(); settings.apply(recovered);
        if (settings.driveEnabled && settings.effectiveDriveSources().isEmpty()) {
            settings.driveEnabled = false; repaired = true;
        }
        if (repaired) settings.repairWarning = AppText.app_settings_repair_warning_2;
        if (orderRepaired) settings.repairWarning += (settings.repairWarning.isEmpty() ? "" : ". ")
                + AppText.app_settings_from_persisted_json;
        if (wordsRepaired) settings.repairWarning += (settings.repairWarning.isEmpty() ? "" : ". ")
                + AppText.app_settings_from_persisted_json_2;
        return settings;
    }

    public void apply(JSONObject j) {
        autoEnabled = j.optBoolean("autoEnabled", autoEnabled);
        autoEverEnabled = autoEnabled || j.optBoolean("autoEverEnabled", autoEverEnabled);
        wifiOnly = j.optBoolean("wifiOnly", wifiOnly); chargingOnly = j.optBoolean("chargingOnly", chargingOnly);
        sourceNigun = j.optBoolean("sourceNigun", sourceNigun); sourceNews = j.optBoolean("sourceNews", sourceNews);
        sourceBot = j.optBoolean("sourceBot", sourceBot); sourceShmil = j.optBoolean("sourceShmil", sourceShmil);
        driveEnabled = j.optBoolean("driveEnabled", driveEnabled);
        driveRecursive = j.optBoolean("driveRecursive", driveRecursive); includeUndated = j.optBoolean("includeUndated", includeUndated);
        completeAlbums=j.optBoolean("completeAlbums",completeAlbums);
        removeExtractedArchive=j.optBoolean("removeExtractedArchive",removeExtractedArchive);
        extractArchives=j.optBoolean("extractArchives",extractArchives);
        includeArchives=j.optBoolean("includeArchives",includeArchives);
        driveAlbums = j.optBoolean("driveAlbums", driveAlbums);
        windowStart = j.optString("windowStart", windowStart).trim(); windowEnd = j.optString("windowEnd", windowEnd).trim();
        dateMode = j.optString("dateMode", dateMode); folderMode = j.optString("folderMode", folderMode);
        theme = j.optString("theme", theme); duplicateMode = "smart";
        textScale = j.optString("textScale",textScale); displayScale = j.optString("displayScale",displayScale); listDensity = j.optString("listDensity",listDensity);
        if (j.has("dateCalendar")) {
            if (!(j.opt("dateCalendar") instanceof String)) throw new UserMessage.Input(AppText.app_settings_apply);
            dateCalendar = (String) j.opt("dateCalendar");
        }
        if(BuildConfig.PERSONAL_EDITION){
            sourceNigun=sourceNews=sourceBot=sourceShmil=false;
        }
        if(j.has("personalSites"))personalSites=PersonalSite.parse(j.optJSONArray("personalSites"));
        if (j.has("sourceOrder")) sourceOrder = parseSourceOrder(j.optJSONArray("sourceOrder"));
        if(j.has("personalSites")||j.has("sourceOrder"))
            sourceOrder.removeIf(id->id.startsWith("site:")&&site(id)==null);
        freshUpdatesPolicy = j.optString("freshUpdatesPolicy", freshUpdatesPolicy);
        if (j.has("excludedTitleWords")) excludedTitleWords = TitleFilter.parse(j.optJSONArray("excludedTitleWords"));
        dateFrom = j.optString("dateFrom", dateFrom); dateTo = j.optString("dateTo", dateTo);
        quotaMode = j.optString("quotaMode", quotaMode);
        generalQuotaMode = j.optString("generalQuotaMode", generalQuotaMode);
        generalMonthlyLimitMb = j.optInt("generalMonthlyLimitMb", generalMonthlyLimitMb);
        generalQuotaResetDay = j.optInt("generalQuotaResetDay", generalQuotaResetDay);
        maxFileMb = j.optInt("maxFileMb", maxFileMb); deferFileMb = j.optInt("deferFileMb", deferFileMb);
        updateDays = j.optInt("updateDays", updateDays);
        scanIntervalMinutes = j.optInt("scanIntervalMinutes", scanIntervalMinutes);
        fallbackDownload = j.optBoolean("fallbackDownload",fallbackDownload);
        filterDuplicates = j.optBoolean("filterDuplicates",filterDuplicates);
        duplicateLevel = j.optString("duplicateLevel",duplicateLevel);
        duplicateAudio = j.optBoolean("duplicateAudio",duplicateAudio);
        fallbackPlayback = j.optBoolean("fallbackPlayback",fallbackPlayback);
        lookupSearchSizes = j.optBoolean("lookupSearchSizes", lookupSearchSizes);
        lookupUpdateDetails = j.optBoolean("lookupUpdateDetails", lookupUpdateDetails);
        catalogAuto = j.optBoolean("catalogAuto",catalogAuto);
        searchPageSize = j.optString("searchPageSize", searchPageSize);
        searchRetention = j.optString("searchRetention", searchRetention);
        preferSmaller = j.optBoolean("preferSmaller", preferSmaller);
        if(j.has("parallelDownloads")){
            if(!ParallelDownloadPolicy.validCount(j.opt("parallelDownloads")))throw new UserMessage.Input(AppText.parallel_invalid);
            parallelDownloads=j.optInt("parallelDownloads",1);
        }
        duplicatePriority = j.optString("duplicatePriority", duplicatePriority);
        continuousUpdates = j.optBoolean("continuousUpdates", continuousUpdates);
        newSince = Math.max(0L, j.optLong("newSince", newSince));
        monthlyLimitMb = j.optInt("monthlyLimitMb", monthlyLimitMb);
        quotaResetDay = j.optInt("quotaResetDay", quotaResetDay);
        dailyLimitMb = j.optInt("dailyLimitMb", dailyLimitMb); lookbackDays = j.optInt("lookbackDays", lookbackDays);
        useDriveKey=j.optBoolean("useDriveKey",useDriveKey);
        driveFolderUrl = j.optString("driveFolderUrl", driveFolderUrl).trim(); driveApiKey = j.optString("driveApiKey", driveApiKey).trim();
        if (j.has("driveSources")) {
            org.json.JSONArray sources = j.optJSONArray("driveSources");
            if (sources == null || sources.length() > 20) throw new UserMessage.Input(AppText.app_settings_apply_2);
            java.util.List<DriveSource> updated = new java.util.ArrayList<>();
            for (int i = 0; i < sources.length(); i++) {
                JSONObject source = sources.optJSONObject(i);
                if (source == null) throw new UserMessage.Input(AppText.app_settings_apply_3);
                updated.add(DriveSource.fromJson(source));
            }
            driveSources = updated;
            driveFolderUrl = updated.isEmpty() ? "" : updated.get(0).url;
        } else if (j.has("driveFolderUrl")) {
            // Legacy payloads explicitly replace the former single connection.
            driveSources = new java.util.ArrayList<>();
        }
        treeUri = j.optString("treeUri", treeUri); treeName = j.optString("treeName", treeName);
    }

    public void validate() {
        if(!ParallelDownloadPolicy.validCount(parallelDownloads))throw new UserMessage.Input(AppText.parallel_invalid);
        try { LocalTime.parse(windowStart); LocalTime.parse(windowEnd); }
        catch (Exception e) { throw new UserMessage.Input(AppText.app_settings_validate); }
        if (dailyLimitMb < 1 || dailyLimitMb > 1024000) throw new UserMessage.Input(AppText.app_settings_validate_2);
        if (!Arrays.asList("none", "daily", "monthly", "both").contains(quotaMode)) throw new UserMessage.Input(AppText.app_settings_validate_3);
        if (!Arrays.asList("none", "monthly").contains(generalQuotaMode)
                || generalMonthlyLimitMb < 1 || generalMonthlyLimitMb > 1024000
                || generalQuotaResetDay < 1 || generalQuotaResetDay > 31)
            throw new UserMessage.Input(AppText.app_settings_illegal_argument_exception);
        if (maxFileMb < 0 || maxFileMb > 1024 || deferFileMb < 0 || deferFileMb > 1024)
            throw new UserMessage.Input(AppText.app_settings_illegal_argument_exception_2);
        if (updateDays < 0 || updateDays > 127) throw new UserMessage.Input(AppText.app_settings_illegal_argument_exception_3);
        if (scanIntervalMinutes != 30 && scanIntervalMinutes != 60 && scanIntervalMinutes != 120 && scanIntervalMinutes != 240 && scanIntervalMinutes != 1440)
            throw new UserMessage.Input(AppText.schedule_interval_invalid);
        if (!Arrays.asList("20","30","40","50").contains(searchPageSize)) searchPageSize="20";
        if (!Arrays.asList("keep","screen","close").contains(searchRetention)) searchRetention="keep";
        if (!Arrays.asList("hebrew", "size").contains(duplicatePriority)) throw new UserMessage.Input(AppText.app_settings_illegal_argument_exception_4);
        if (quotaResetDay < 1 || quotaResetDay > 31) throw new UserMessage.Input(AppText.app_settings_illegal_argument_exception_5);
        if (monthlyLimitMb < 1 || monthlyLimitMb > 1024000) throw new UserMessage.Input(AppText.app_settings_illegal_argument_exception_6);
        if (lookbackDays < 1 || lookbackDays > 36500) throw new UserMessage.Input(AppText.app_settings_illegal_argument_exception_7);
        if (!Arrays.asList("new", "hebrewMonth", "recent", "range").contains(dateMode)) throw new UserMessage.Input(AppText.app_settings_illegal_argument_exception_8);
        if (!Arrays.asList("hebrew", "gregorian").contains(dateCalendar)) throw new UserMessage.Input(AppText.app_settings_apply);
        if (!Arrays.asList("none", "gregorian", "hebrew").contains(folderMode)) throw new UserMessage.Input(AppText.app_settings_illegal_argument_exception_9);
        if (!Arrays.asList("90","100","110","120").contains(textScale)
                || !Arrays.asList("90","100","110").contains(displayScale)
                || !Arrays.asList("compact","normal","spacious").contains(listDensity))
            throw new UserMessage.Input(AppText.settings_display_invalid);
        if (!Arrays.asList("dark", "dim", "light").contains(theme)) throw new UserMessage.Input(AppText.app_settings_illegal_argument_exception_10);
        if (!Arrays.asList("light","normal","strict").contains(duplicateLevel)) duplicateLevel="normal";
        duplicateMode = !filterDuplicates ? "off" : "light".equals(duplicateLevel) ? "content" : "smart";
        if (!Arrays.asList("off", "smart", "content").contains(duplicateMode)) throw new UserMessage.Input(AppText.app_settings_illegal_argument_exception_11);
        parseSourceOrder(new org.json.JSONArray(sourceOrder));
        if (!Arrays.asList("continue", "newFirst").contains(freshUpdatesPolicy))
            throw new UserMessage.Input(AppText.app_settings_illegal_argument_exception_12);
        TitleFilter.parse(new org.json.JSONArray(excludedTitleWords));
        if ("range".equals(dateMode)) {
            try {
                if (LocalDate.parse(dateFrom).isAfter(continuousUpdates ? LocalDate.now() : LocalDate.parse(dateTo))) throw new IllegalArgumentException();
            } catch (Exception e) { throw new UserMessage.Input(AppText.app_settings_illegal_argument_exception_13); }
        }
        if (!driveFolderUrl.isEmpty() && !driveFolderUrl.matches("[A-Za-z0-9_-]{10,}")) {
            try {
                java.net.URI u = new java.net.URI(driveFolderUrl);
                if (!"https".equalsIgnoreCase(u.getScheme()) || !"drive.google.com".equalsIgnoreCase(u.getHost())) throw new Exception();
            } catch (Exception e) { throw new UserMessage.Input(AppText.app_settings_illegal_argument_exception_14); }
        }
        if (autoEnabled && treeUri.isEmpty()) throw new UserMessage.Input(AppText.app_settings_illegal_argument_exception_15);
        java.util.List<DriveSource> sources = effectiveDriveSources();
        if (sources.size() > 20) throw new UserMessage.Input(AppText.app_settings_apply_2);
        java.util.Set<String> ids = new java.util.HashSet<>();
        for (DriveSource source : sources)
            if (!ids.add(source.id)) throw new UserMessage.Input(AppText.app_settings_illegal_argument_exception_16);
        if (driveEnabled && sources.isEmpty()) throw new UserMessage.Input(AppText.app_settings_illegal_argument_exception_17);
    }

    public JSONObject toJson() {
        JSONObject j = new JSONObject();
        try {
            j.put("autoEnabled", autoEnabled).put("wifiOnly", wifiOnly).put("chargingOnly", chargingOnly)
                    .put("autoEverEnabled", autoEverEnabled)
                    .put("sourceNigun", sourceNigun).put("sourceNews", sourceNews).put("sourceBot", sourceBot).put("sourceShmil", sourceShmil)
                    .put("driveEnabled", driveEnabled).put("driveRecursive", driveRecursive).put("includeUndated", includeUndated)
                    .put("driveAlbums", driveAlbums).put("completeAlbums",completeAlbums).put("includeArchives",includeArchives).put("extractArchives",extractArchives)
                    .put("removeExtractedArchive",removeExtractedArchive)
                    .put("windowStart", windowStart).put("windowEnd", windowEnd).put("dateMode", dateMode)
                    .put("dateFrom", dateFrom).put("dateTo", dateTo).put("dateCalendar", dateCalendar).put("folderMode", folderMode)
                    .put("theme", theme).put("textScale",textScale).put("displayScale",displayScale).put("listDensity",listDensity).put("duplicateMode", duplicateMode)
                    .put("sourceOrder", new org.json.JSONArray(sourceOrder)).put("freshUpdatesPolicy", freshUpdatesPolicy)
                    .put("excludedTitleWords", new org.json.JSONArray(excludedTitleWords))
                    .put("quotaMode", quotaMode).put("monthlyLimitMb", monthlyLimitMb).put("quotaResetDay", quotaResetDay)
                    .put("generalQuotaMode", generalQuotaMode)
                    .put("generalMonthlyLimitMb", generalMonthlyLimitMb).put("generalQuotaResetDay", generalQuotaResetDay)
                    .put("maxFileMb", maxFileMb).put("deferFileMb", deferFileMb).put("updateDays", updateDays)
                    .put("scanIntervalMinutes", scanIntervalMinutes)
                    .put("fallbackDownload",fallbackDownload).put("fallbackPlayback",fallbackPlayback).put("duplicateAudio",duplicateAudio)
                    .put("filterDuplicates",filterDuplicates).put("duplicateLevel",duplicateLevel)
                    .put("lookupSearchSizes", lookupSearchSizes).put("lookupUpdateDetails",lookupUpdateDetails).put("catalogAuto",catalogAuto).put("searchPageSize",searchPageSize).put("searchRetention",searchRetention).put("preferSmaller", preferSmaller).put("parallelDownloads",parallelDownloads).put("duplicatePriority", duplicatePriority).put("newSince", newSince)
                    .put("continuousUpdates", continuousUpdates)
                    .put("dailyLimitMb", dailyLimitMb).put("lookbackDays", lookbackDays)
                    .put("treeUri", treeUri).put("treeName", treeName).put("driveFolderUrl", driveFolderUrl).put("driveApiKey", driveApiKey).put("useDriveKey",useDriveKey)
                    .put("repairWarning", repairWarning);
            org.json.JSONArray sources = new org.json.JSONArray();
            for (DriveSource source : effectiveDriveSources()) sources.put(source.toJson());
            j.put("driveSources", sources);
            j.put("personalSites",PersonalSite.encode(personalSites));
        } catch (Exception impossible) { throw new IllegalStateException(impossible); }
        return j;
    }

    public void save(Context ctx) throws Exception {
        validate(); JSONObject j = toJson(); j.remove("driveApiKey"); j.remove("repairWarning");
        if (!ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
                .putString("json", j.toString()).putBoolean("driveKeyToggleSaved",true).putString("driveKey", Secrets.encrypt(driveApiKey)).commit()) {
            throw new UserMessage.Io(AppText.app_settings_validate_4);
        }
    }
    /** A prepared catalog is reusable only for the identical update policy and day.
     * The digest avoids putting a Drive API key in the database.
     */
    String catalogPreparationKey() {
        JSONObject value = toJson();
        for(String key:new String[]{"parallelDownloads","autoEnabled","autoEverEnabled","wifiOnly","chargingOnly",
                "updateDays","windowStart","windowEnd","scanIntervalMinutes","driveAlbums","folderMode",
                "quotaMode","monthlyLimitMb","quotaResetDay","dailyLimitMb","generalQuotaMode",
                "generalMonthlyLimitMb","generalQuotaResetDay","fallbackDownload"})value.remove(key);
        for (String displayOnly : new String[]{"catalogAuto", "theme", "textScale", "displayScale", "listDensity", "treeName", "dateCalendar", "repairWarning", "lookupSearchSizes", "searchRetention", "searchPageSize", "fallbackPlayback"}) value.remove(displayOnly);
        String input = value.toString() + "|" + earliestDate() + "|" + latestDate();
        try {
            byte[] hash = java.security.MessageDigest.getInstance("SHA-256").digest(input.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder key = new StringBuilder();
            for (byte b : hash) key.append(String.format(java.util.Locale.ROOT, "%02x", b & 255));
            return key.toString();
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    boolean sameSchedule(AppSettings other){
        return other!=null && autoEnabled==other.autoEnabled && wifiOnly==other.wifiOnly
                && chargingOnly==other.chargingOnly && updateDays==other.updateDays
                && windowStart.equals(other.windowStart) && windowEnd.equals(other.windowEnd)
                && scanIntervalMinutes==other.scanIntervalMinutes && treeUri.equals(other.treeUri)
                && quotaMode.equals(other.quotaMode) && dailyLimitMb==other.dailyLimitMb
                && monthlyLimitMb==other.monthlyLimitMb && quotaResetDay==other.quotaResetDay
                && generalQuotaMode.equals(other.generalQuotaMode)
                && generalMonthlyLimitMb==other.generalMonthlyLimitMb && generalQuotaResetDay==other.generalQuotaResetDay;
    }
    /** Appearance and a destination's display name do not change an active update. */
    public boolean sameUpdateConfiguration(AppSettings other) {
        if (other == null) return false;
        JSONObject current = toJson(), previous = other.toJson();
        for (String displayOnly : new String[]{"catalogAuto", "theme", "textScale", "displayScale", "listDensity", "treeName", "dateCalendar", "repairWarning", "lookupSearchSizes", "searchRetention", "searchPageSize", "fallbackPlayback"}) {
            current.remove(displayOnly); previous.remove(displayOnly);
        }
        return current.toString().equals(previous.toString());
    }
    public long earliestDate() {
        return CoreRules.startOfDay(rangeStart(LocalDate.now(), ZoneId.systemDefault()).toString(), ZoneId.systemDefault());
    }
    LocalDate rangeStart(LocalDate today, ZoneId zone) {
        if (continuousUpdates) {
            LocalDate anchor = anchorDate(today, zone);
            if (newOnly()) return anchor;
            LocalDate historical = "range".equals(dateMode) ? LocalDate.parse(dateFrom)
                    : "hebrewMonth".equals(dateMode) ? NativeCalendar.monthStart(anchor, zone)
                    : anchor.minusDays(lookbackDays - 1L);
            return historical.isBefore(anchor) ? historical : anchor;
        }
        if (newOnly()) return anchorDate(today, zone);
        if ("range".equals(dateMode)) return LocalDate.parse(dateFrom);
        if ("hebrewMonth".equals(dateMode)) return NativeCalendar.monthStart(today, zone);
        return today.minusDays(lookbackDays - 1L);
    }
    static LocalDate quotaCycleStart(LocalDate day, int resetDay) {
        int selected = Math.max(1, Math.min(31, resetDay));
        LocalDate start = day.withDayOfMonth(Math.min(selected, day.lengthOfMonth()));
        if (day.isBefore(start)) {
            LocalDate previous = day.withDayOfMonth(1).minusMonths(1);
            start = previous.withDayOfMonth(Math.min(selected, previous.lengthOfMonth()));
        }
        return start;
    }
    static String withDownloadQuota(String current,String mode,boolean enabled){
        boolean daily="daily".equals(current)||"both".equals(current);
        boolean monthly="monthly".equals(current)||"both".equals(current);
        if("daily".equals(mode))daily=enabled;else if("monthly".equals(mode))monthly=enabled;
        else throw new IllegalArgumentException("Invalid quota mode");
        return daily?(monthly?"both":"daily"):(monthly?"monthly":"none");
    }
    long activeDailyLimit() { return ("daily".equals(quotaMode) || "both".equals(quotaMode)) ? limitBytes() : Long.MAX_VALUE; }
    long activeMonthlyLimit() { return ("monthly".equals(quotaMode) || "both".equals(quotaMode)) ? monthlyLimitBytes() : Long.MAX_VALUE; }
    long generalDailyLimit() { return Long.MAX_VALUE; }
    long generalMonthlyLimit() { return "monthly".equals(generalQuotaMode) ? generalMonthlyLimitMb * 1048576L : Long.MAX_VALUE; }
    public long monthlyLimitBytes() { return monthlyLimitMb * 1024L * 1024L; }
    public long latestDate() { return CoreRules.endOfDay(!continuousUpdates && "range".equals(dateMode) ? dateTo : LocalDate.now().toString(), ZoneId.systemDefault()); }
    public long limitBytes() { return dailyLimitMb * 1024L * 1024L; }
    private static java.util.List<String> parseSourceOrder(org.json.JSONArray value) {
        java.util.List<String> known = Arrays.asList("nigun", "news", "bot", "drive", "shmil");
        if (value == null || value.length() < known.size())
            throw new UserMessage.Input(AppText.app_settings_illegal_argument_exception_18);
        java.util.List<String> order = new java.util.ArrayList<>();
        for (int i = 0; i < value.length(); i++) {
            Object item = value.opt(i);
            if (!(item instanceof String) || (!known.contains(item) && !((String)item).matches("site:[a-z0-9.-]+:[a-f0-9]{24}")) || order.contains(item))
                throw new UserMessage.Input(AppText.app_settings_illegal_argument_exception_19);
            order.add((String) item);
        }
        if(!order.containsAll(known))throw new UserMessage.Input(AppText.app_settings_illegal_argument_exception_19);
        return order;
    }
    /** Read old installations without losing their configured single folder. New saves use the source array. */
    public java.util.List<DriveSource> effectiveDriveSources() {
        if (!driveSources.isEmpty()) return java.util.Collections.unmodifiableList(driveSources);
        return driveFolderUrl.isEmpty() ? java.util.Collections.emptyList()
                : java.util.Collections.singletonList(new DriveSource(driveFolderUrl, "", true));
    }
    public boolean sameDriveConfiguration(AppSettings other) {
        if (other == null || useDriveKey!=other.useDriveKey || driveRecursive != other.driveRecursive) return false;
        java.util.List<DriveSource> current = effectiveDriveSources(), previous = other.effectiveDriveSources();
        if (current.size() != previous.size()) return false;
        for (int i = 0; i < current.size(); i++)
            if (!current.get(i).toJson().toString().equals(previous.get(i).toJson().toString())) return false;
        return true;
    }
    java.util.List<PersonalSite> personalSites=new java.util.ArrayList<>();
    PersonalSite site(String id){
        for(PersonalSite site:personalSites)if(site.id.equals(id))return site;
        return null;
    }
    boolean anyPersonalSite(){
        for(PersonalSite site:personalSites)if(site.enabled)return true;
        return false;
    }
    String siteLabel(String id){
        PersonalSite entry=site(id);
        return entry==null?PersonalSite.label(id):entry.name;
    }
    java.util.List<String> scanOrder(){
        java.util.List<String> ids=new java.util.ArrayList<>();
        for(String id:sourceOrder){
            if(id.startsWith("site:")?site(id)!=null:!BuildConfig.PERSONAL_EDITION||"drive".equals(id))ids.add(id);
        }
        for(PersonalSite site:personalSites)if(!ids.contains(site.id))ids.add(site.id);
        return ids;
    }
    public boolean sourceEnabled(String source) {
        if(source.startsWith("site:")){
            PersonalSite entry=site(source);
            return entry!=null && entry.enabled;
        }
        if(BuildConfig.PERSONAL_EDITION && !"drive".equals(source))return false;
        switch (source) { case "nigun": return sourceNigun; case "news": return sourceNews; case "bot": return sourceBot; case "shmil": return sourceShmil; case "drive": return driveEnabled; default: return false; }
    }
}
