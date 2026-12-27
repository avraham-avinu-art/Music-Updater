package com.musicupdater.app;

import org.json.JSONObject;
import org.json.JSONArray;
import org.junit.Test;
import java.util.Arrays;
import java.util.ArrayList;
import static org.junit.Assert.*;

public final class AppSettingsTest {
    @Test public void displayPreferencesPersistIndependentlyAndRepairInvalidStoredValues() throws Exception {
        AppSettings s = new AppSettings();
        assertEquals("100",s.textScale); assertEquals("100",s.displayScale); assertEquals("normal",s.listDensity);
        s.apply(new JSONObject().put("textScale","120").put("displayScale","90").put("listDensity","spacious"));
        s.validate();
        AppSettings copy = AppSettings.fromPersistedJson(s.toJson());
        assertEquals("120",copy.textScale); assertEquals("90",copy.displayScale); assertEquals("spacious",copy.listDensity);
        AppSettings repaired = AppSettings.fromPersistedJson(s.toJson().put("textScale","invalid").put("listDensity","bad"));
        assertEquals("100",repaired.textScale); assertEquals("90",repaired.displayScale); assertEquals("normal",repaired.listDensity);
    }

    @Test public void defaultsAndUpgradeUseTheRequestedMonthFoldersPriorityAndQuotas() throws Exception {
        // Continuous policy tests are independent of the actual current date.
        java.time.ZoneId zone = java.time.ZoneId.systemDefault();
        java.time.LocalDate today = java.time.LocalDate.now(zone);
        AppSettings continuous = new AppSettings();
        continuous.continuousUpdates = true;
        continuous.newSince = CoreRules.startOfDay(today.minusDays(6).toString(), zone);
        Song missed = new Song(); missed.source = "news";
        missed.date = CoreRules.startOfDay(today.minusDays(4).toString(), zone);
        Song oldSong = new Song(); oldSong.source = "news";
        oldSong.date = CoreRules.startOfDay(today.minusDays(15).toString(), zone);
        continuous.fetchSince = CoreRules.startOfDay(today.minusDays(1).toString(), zone);
        assertTrue(continuous.matchesUpdate(missed));
        assertFalse(continuous.matchesUpdate(oldSong));
        assertTrue(continuous.scanEarliestDate() > continuous.earliestDate());
        continuous.dateMode = "range"; continuous.dateFrom = today.minusDays(16).toString();
        continuous.dateTo = today.minusDays(14).toString();
        assertTrue(continuous.matchesUpdate(oldSong)); assertTrue(continuous.matchesUpdate(missed));
        Song gap = new Song(); gap.source = "news"; gap.date = CoreRules.startOfDay(today.minusDays(10).toString(), zone);
        assertTrue("A continuous start date never leaves a gap before future updates", continuous.matchesUpdate(gap));
        continuous.dateMode = "recent"; continuous.lookbackDays = 3;
        assertEquals(today.minusDays(8), continuous.rangeStart(today, zone));
        assertTrue(continuous.matchesUpdate(missed));
        assertTrue(AppSettings.fromPersistedJson(continuous.toJson()).continuousUpdates);
        Song unknown = new Song(); unknown.source = "drive"; continuous.includeUndated = true;
        assertFalse("Unverified dates never silently join continuous updates", continuous.matchesUpdate(unknown));
        AppSettings fresh = AppSettings.fromPersistedJson(new JSONObject());
        assertEquals("new", fresh.dateMode); assertEquals("hebrew", fresh.dateCalendar);
        assertEquals("hebrew", fresh.folderMode); assertEquals("newFirst", fresh.freshUpdatesPolicy);
        assertEquals("daily", fresh.quotaMode); assertEquals(Long.MAX_VALUE, fresh.activeMonthlyLimit());
        JSONObject old = fresh.toJson().put("folderMode", "gregorian").put("dateMode", "recent").put("freshUpdatesPolicy", "continue");
        old.remove("quotaMode");
        AppSettings upgraded = AppSettings.fromPersistedJson(old);
        assertEquals("hebrewMonth", upgraded.dateMode); assertEquals("hebrew", upgraded.folderMode); assertEquals("newFirst", upgraded.freshUpdatesPolicy);
        old.put("lookbackDays", 9).put("folderMode", "none");
        AppSettings custom = AppSettings.fromPersistedJson(old);
        assertEquals("recent", custom.dateMode); assertEquals("none", custom.folderMode);
        JSONObject saved = fresh.toJson().put("quotaMode", "monthly").put("folderMode", "gregorian")
                .put("freshUpdatesPolicy", "continue").put("monthlyLimitMb", 100);
        AppSettings monthly = AppSettings.fromPersistedJson(saved);
        assertEquals("gregorian", monthly.folderMode); assertEquals("continue", monthly.freshUpdatesPolicy);
        assertEquals(Long.MAX_VALUE, monthly.activeDailyLimit()); assertEquals(100L * 1048576, monthly.activeMonthlyLimit());
        monthly.quotaMode = "both"; assertEquals(500L * 1048576, monthly.activeDailyLimit());
    }

    @Test public void retiringGeneralDailyQuotaPreservesBothIndependentLimitsAndRenewalDays() throws Exception {
        for (String legacy : Arrays.asList("daily", "both")) {
            JSONObject old = new AppSettings().toJson().put("generalQuotaMode", legacy)
                    .put("generalMonthlyLimitMb", 3072).put("generalQuotaResetDay", 19)
                    .put("quotaMode", "both").put("dailyLimitMb", 100).put("monthlyLimitMb", 2048).put("quotaResetDay", 12);
            AppSettings settings = AppSettings.fromPersistedJson(old);
            settings.validate();
            assertEquals("monthly", settings.generalQuotaMode);
            assertEquals(3072L * 1048576, settings.generalMonthlyLimit());
            assertEquals(Long.MAX_VALUE, settings.generalDailyLimit());
            assertEquals(19, settings.generalQuotaResetDay);
            assertEquals(12, settings.quotaResetDay);
            assertEquals(100L * 1048576, settings.activeDailyLimit());
            assertEquals(2048L * 1048576, settings.activeMonthlyLimit());
            settings.quotaMode = "none";
            assertEquals(Long.MAX_VALUE, settings.activeMonthlyLimit());
            assertEquals(3072L * 1048576, settings.generalMonthlyLimit());
            settings.generalQuotaMode = "none";
            assertEquals(Long.MAX_VALUE, copy(settings).generalMonthlyLimit());
        }
    }

    @Test public void appearanceAndDisplayNamePreserveAnActiveUpdate() {
        AppSettings before = new AppSettings(), after = new AppSettings();
        after.apply(before.toJson());
        assertTrue(after.sameUpdateConfiguration(before));
        after.theme = "light"; after.treeName = "New display name";
        assertTrue(after.sameUpdateConfiguration(before));
    }

    @Test public void allThreeThemesPersistWithoutChangingDownloadConfiguration() throws Exception {
        AppSettings before = new AppSettings();
        for (String theme : new String[]{"dark", "dim", "light"}) {
            AppSettings changed = copy(before);
            changed.apply(new JSONObject().put("theme", theme));
            changed.validate();
            AppSettings restored = copy(changed);
            restored.validate();
            assertEquals(theme, restored.theme);
            assertTrue(restored.sameUpdateConfiguration(before));
        }
        AppSettings invalid = copy(before);
        invalid.apply(new JSONObject().put("theme", "unsupported"));
        assertThrows(IllegalArgumentException.class, invalid::validate);
    }

    @Test public void calendarPresentationPersistsWithoutChangingTheSavedUpdateRange() throws Exception {
        AppSettings before = new AppSettings();
        before.dateMode = "range"; before.dateFrom = "2010-01-02"; before.dateTo = "2010-03-04";
        before.lookbackDays = 61; before.includeUndated = true;
        assertEquals("hebrew", before.dateCalendar);
        for (String calendar : new String[]{"hebrew", "gregorian"}) {
            AppSettings changed = copy(before);
            changed.apply(new JSONObject().put("dateCalendar", calendar)); changed.validate();
            AppSettings restored = AppSettings.fromPersistedJson(changed.toJson()); restored.validate();
            assertEquals(calendar, restored.dateCalendar);
            assertEquals(before.dateFrom, restored.dateFrom); assertEquals(before.dateTo, restored.dateTo);
            assertEquals(before.earliestDate(), restored.earliestDate()); assertEquals(before.latestDate(), restored.latestDate());
            assertEquals(61, restored.lookbackDays); assertTrue(restored.includeUndated);
            assertTrue("Changing the displayed calendar must not restart an update", restored.sameUpdateConfiguration(before));
        }
    }

    @Test public void oldSettingsGainHebrewPresentationWithoutReplacingTheirHistoricalDates() throws Exception {
        JSONObject stored = new JSONObject().put("dateMode", "range").put("dateFrom", "1990-05-01").put("dateTo", "1990-05-31")
                .put("lookbackDays", 17).put("includeUndated", true).put("dailyLimitMb", 777).put("theme", "dim");
        AppSettings upgraded = AppSettings.fromPersistedJson(stored); upgraded.validate();
        assertEquals("hebrew", upgraded.dateCalendar);
        assertEquals("range", upgraded.dateMode); assertEquals("1990-05-01", upgraded.dateFrom); assertEquals("1990-05-31", upgraded.dateTo);
        assertEquals(17, upgraded.lookbackDays); assertTrue(upgraded.includeUndated);
        assertEquals(777, upgraded.dailyLimitMb); assertEquals("dim", upgraded.theme);
        assertFalse(stored.has("dateCalendar"));
    }

    @Test public void invalidCalendarInputIsRejectedAndStoredRepairChangesOnlyThePresentation() throws Exception {
        AppSettings invalid = new AppSettings(); invalid.dateCalendar = "unsupported";
        assertThrows(IllegalArgumentException.class, invalid::validate);
        for (Object value : new Object[]{JSONObject.NULL, true, 5787})
            assertThrows(IllegalArgumentException.class, () -> new AppSettings().apply(new JSONObject().put("dateCalendar", value)));
        JSONObject stored = new JSONObject().put("dateCalendar", "unsupported").put("dateMode", "range")
                .put("dateFrom", "2015-06-01").put("dateTo", "2015-06-30").put("wifiOnly", true);
        AppSettings repaired = AppSettings.fromPersistedJson(stored); repaired.validate();
        assertEquals("hebrew", repaired.dateCalendar); assertEquals("2015-06-01", repaired.dateFrom);
        assertEquals("2015-06-30", repaired.dateTo); assertTrue(repaired.wifiOnly);
        assertEquals("unsupported", stored.getString("dateCalendar"));
    }

    @Test public void searchPageSizeIsBoundedAndPersists() throws Exception {
        AppSettings settings=new AppSettings();
        assertEquals("20",settings.searchPageSize);
        for(String size:new String[]{"20","30","40","50","auto","99999","0"}){
            settings.apply(new org.json.JSONObject().put("searchPageSize",size));
            settings.validate();
            assertEquals(size.equals("99999")||size.equals("0")||size.equals("auto")?"20":size,settings.toJson().getString("searchPageSize"));
        }
    }

    @Test public void searchPreferencesKeepPreparedUpdates(){
        AppSettings a=new AppSettings(),b=new AppSettings();
        b.catalogAuto=true; b.searchPageSize="40"; b.searchRetention="close"; b.lookupSearchSizes=true; b.fallbackPlayback=true;
        assertTrue(a.sameUpdateConfiguration(b));
        assertEquals(a.catalogPreparationKey(),b.catalogPreparationKey());
        b.driveAlbums=!a.driveAlbums;
        assertTrue(a.sameDriveConfiguration(b));
    }
    @Test public void scheduleAndDestinationDoNotDiscardSourceData(){
        AppSettings a=new AppSettings(), b=new AppSettings();
        b.driveAlbums=!a.driveAlbums;
        assertTrue(a.sameSchedule(b));
        assertEquals(a.catalogPreparationKey(),b.catalogPreparationKey());
        b.chargingOnly=!a.chargingOnly;
        assertFalse(a.sameSchedule(b));
        assertEquals(a.catalogPreparationKey(),b.catalogPreparationKey());
        b.sourceNews=!a.sourceNews;
        assertNotEquals(a.catalogPreparationKey(),b.catalogPreparationKey());
    }
    @Test public void everyOperationalChangeRequiresANewConfiguration() throws Exception {
        AppSettings before = new AppSettings();
        JSONObject changes = new JSONObject().put("autoEnabled", true).put("wifiOnly", true)
                .put("chargingOnly", true).put("sourceNigun", false).put("sourceNews", false)
                .put("sourceBot", false).put("sourceShmil", false).put("driveEnabled", true).put("driveRecursive", true)
                .put("driveAlbums", false)
                .put("includeUndated", true).put("windowStart", "02:00").put("windowEnd", "08:00")
                .put("dateMode", "range").put("dateFrom", "2020-01-01").put("dateTo", "2020-02-01")
                .put("folderMode", "gregorian").put("duplicatePriority", "size").put("dailyLimitMb", 400).put("lookbackDays", 45)
                .put("treeUri", "content://fixture/new-folder").put("driveFolderUrl", "differentFolder001")
                .put("driveApiKey", "fixture-api-key");
        changes.put("sourceOrder", new JSONArray(Arrays.asList("drive", "bot", "news", "nigun", "shmil")))
                .put("freshUpdatesPolicy", "continue");
        java.util.Iterator<String> keys = changes.keys();
        while (keys.hasNext()) {
            String key = keys.next(); AppSettings after = new AppSettings();
            after.apply(before.toJson()); after.apply(new JSONObject().put(key, changes.get(key)));
            if(BuildConfig.PERSONAL_EDITION&&Arrays.asList("sourceNigun","sourceShmil","sourceBot","sourceNews").contains(key)){
                assertTrue(key+" must stay disabled in the personal edition",after.sameUpdateConfiguration(before));
                assertFalse(after.toJson().getBoolean(key));
            }else assertFalse(key + " must take effect for the next update", after.sameUpdateConfiguration(before));
        }
    }

    @Test public void newInstallAllowsAnyNetworkButSavedRestrictionRemainsHonored() throws Exception {
        AppSettings defaults = new AppSettings();
        assertFalse(defaults.wifiOnly);
        defaults.apply(new JSONObject().put("wifiOnly", true));
        assertTrue(defaults.wifiOnly);
        AppSettings restored = copy(defaults);
        assertTrue(restored.wifiOnly);
        restored.apply(new JSONObject().put("theme", "light"));
        assertTrue("An unrelated settings update must not reset the saved network policy", restored.wifiOnly);
    }

    @Test public void previousDefaultSourceOrderPutsShmilAheadOfBotOnUpgrade() throws Exception {
        JSONObject old = new JSONObject().put("sourceOrder",
                new JSONArray(Arrays.asList("nigun", "news", "bot", "drive", "shmil")));
        assertEquals(Arrays.asList("nigun", "news", "shmil", "bot", "drive"),
                AppSettings.fromPersistedJson(old).sourceOrder);
    }

    @Test public void sourceOrderAndNewArrivalPreferenceRoundTripWithoutResettingOtherSettings() throws Exception {
        AppSettings settings = new AppSettings();
        assertEquals(Arrays.asList("nigun", "news", "shmil", "bot", "drive"), settings.sourceOrder);
        assertEquals("newFirst", settings.freshUpdatesPolicy);
        settings.wifiOnly = true; settings.dailyLimitMb = 123;
        settings.apply(new JSONObject().put("sourceOrder", new JSONArray(Arrays.asList("drive", "news", "bot", "nigun", "shmil")))
                .put("freshUpdatesPolicy", "newFirst"));
        settings.validate();
        AppSettings restored = copy(settings);
        assertEquals(settings.sourceOrder, restored.sourceOrder);
        assertEquals("newFirst", restored.freshUpdatesPolicy);
        assertEquals(123, restored.dailyLimitMb); assertTrue(restored.wifiOnly);
        assertTrue(restored.sameUpdateConfiguration(settings));
    }

    @Test public void submittedSourceOrderMustContainEachKnownSourceExactlyOnce() throws Exception {
        for (Object invalid : new Object[]{JSONObject.NULL, "nigun", new JSONArray(),
                new JSONArray(Arrays.asList("nigun", "news", "drive")),
                new JSONArray(Arrays.asList("nigun", "news", "bot", "bot", "shmil")),
                new JSONArray(Arrays.asList("unknown", "news", "bot", "drive", "shmil")),
                new JSONArray().put("nigun").put("news").put("bot").put("drive").put(4)}) {
            assertThrows(IllegalArgumentException.class,
                    () -> new AppSettings().apply(new JSONObject().put("sourceOrder", invalid)));
        }
        AppSettings invalid = new AppSettings(); invalid.freshUpdatesPolicy = "interruptFile";
        assertThrows(IllegalArgumentException.class, invalid::validate);
    }

    @Test public void upgradingTheFourSourceOrderAppendsShmilWithoutChangingSavedPriorities() throws Exception {
        JSONObject stored = new JSONObject().put("sourceOrder", new JSONArray(Arrays.asList("drive", "bot", "nigun", "news")))
                .put("sourceNigun", false).put("sourceNews", false).put("sourceBot", false)
                .put("theme", "dim").put("wifiOnly", true).put("dailyLimitMb", 777);
        AppSettings upgraded = AppSettings.fromPersistedJson(stored);
        upgraded.validate();
        assertEquals(Arrays.asList("drive", "bot", "nigun", "news", "shmil"), upgraded.sourceOrder);
        assertEquals(!BuildConfig.PERSONAL_EDITION,upgraded.sourceShmil);
        assertEquals(!BuildConfig.PERSONAL_EDITION,upgraded.sourceEnabled("shmil"));
        assertFalse(upgraded.sourceNigun); assertFalse(upgraded.sourceNews); assertFalse(upgraded.sourceBot);
        assertEquals("dim", upgraded.theme); assertTrue(upgraded.wifiOnly); assertEquals(777, upgraded.dailyLimitMb);
        assertEquals("", upgraded.repairWarning);
        assertEquals(4, stored.getJSONArray("sourceOrder").length());
        upgraded.sourceShmil = false;
        AppSettings savedAgain = AppSettings.fromPersistedJson(upgraded.toJson());
        assertEquals(upgraded.sourceOrder, savedAgain.sourceOrder);
        assertFalse(savedAgain.sourceShmil);
        assertFalse(savedAgain.sourceEnabled("shmil"));
    }

    @Test public void storedBadPriorityRepairsOnlyPriorityInsteadOfResettingTheWholeConfiguration() throws Exception {
        JSONObject stored = new JSONObject().put("sourceOrder", new JSONArray().put("unknown"))
                .put("freshUpdatesPolicy", "unknown").put("theme", "dim").put("wifiOnly", true)
                .put("dailyLimitMb", 777).put("treeUri", "content://fixture/existing");
        AppSettings repaired = AppSettings.fromPersistedJson(stored);
        repaired.validate();
        assertEquals(Arrays.asList("nigun", "news", "shmil", "bot", "drive"), repaired.sourceOrder);
        assertEquals("newFirst", repaired.freshUpdatesPolicy);
        assertEquals("dim", repaired.theme); assertTrue(repaired.wifiOnly);
        assertEquals(777, repaired.dailyLimitMb);
        assertEquals("content://fixture/existing", repaired.treeUri);
        assertFalse(repaired.repairWarning.isEmpty());
        assertEquals("unknown", stored.getString("freshUpdatesPolicy"));
    }

    @Test public void multipleDriveFoldersRoundTripWithOrderLabelsAndDisabledEntries() throws Exception {
        String firstUrl = "https://drive.google.com/drive/folders/folderNumber001?resourcekey=resourceKey001&usp=sharing";
        AppSettings original = settings(new DriveSource(firstUrl, "First collection", true),
                new DriveSource("folderNumber002", "Disabled collection", false));
        original.driveEnabled = true; original.driveRecursive = true; original.driveAlbums = false;
        original.validate();
        AppSettings restored = copy(original);
        restored.validate();
        assertEquals(2, restored.effectiveDriveSources().size());
        assertEquals(firstUrl, restored.effectiveDriveSources().get(0).url);
        assertEquals("First collection", restored.effectiveDriveSources().get(0).name);
        assertEquals("folderNumber002", restored.effectiveDriveSources().get(1).url);
        assertEquals("Disabled collection", restored.effectiveDriveSources().get(1).name);
        assertFalse(restored.effectiveDriveSources().get(1).enabled);
        assertEquals(firstUrl, restored.driveFolderUrl);
        assertFalse(restored.driveAlbums); assertTrue(restored.driveRecursive);
        assertTrue(restored.sameDriveConfiguration(original));
        assertTrue(restored.sameUpdateConfiguration(original));
        assertThrows(UnsupportedOperationException.class, () -> restored.effectiveDriveSources().clear());
    }

    @Test public void legacySingleFolderMigratesWithoutChangingTheConnection() throws Exception {
        String legacyUrl = "https://drive.google.com/drive/folders/legacyFolder001?usp=sharing";
        AppSettings legacy = new AppSettings();
        legacy.apply(new JSONObject().put("driveEnabled", true).put("driveFolderUrl", legacyUrl));
        legacy.validate();
        assertEquals(1, legacy.effectiveDriveSources().size());
        DriveSource source = legacy.effectiveDriveSources().get(0);
        assertEquals("drive:legacyFolder001", source.id);
        assertEquals(legacyUrl, source.url);
        assertEquals("", source.name); assertTrue(source.enabled);
        JSONObject serialized = legacy.toJson();
        assertEquals(1, serialized.getJSONArray("driveSources").length());
        AppSettings migrated = new AppSettings(); migrated.apply(serialized);
        assertEquals(1, migrated.driveSources.size());
        assertEquals(legacyUrl, migrated.driveFolderUrl);
        assertTrue(migrated.sameDriveConfiguration(legacy));
        assertTrue(migrated.sameUpdateConfiguration(legacy));
    }

    @Test public void explicitEmptyListClearsLegacyEvenWhenOldUrlIsAlsoSubmitted() throws Exception {
        AppSettings settings = new AppSettings();
        settings.apply(new JSONObject().put("driveFolderUrl", "legacyFolder001"));
        settings.apply(new JSONObject().put("driveSources", new JSONArray()).put("driveFolderUrl", "legacyFolder001"));
        assertTrue(settings.effectiveDriveSources().isEmpty());
        assertEquals("", settings.driveFolderUrl);
        assertEquals(0, settings.toJson().getJSONArray("driveSources").length());
        AppSettings restored = copy(settings);
        restored.apply(new JSONObject().put("theme", "light"));
        assertTrue(restored.effectiveDriveSources().isEmpty());
        assertEquals("", restored.driveFolderUrl);
        restored.validate();
        restored.driveEnabled = true;
        assertThrows("Enabled Drive requires a configured folder", IllegalArgumentException.class, restored::validate);
    }

    @Test public void explicitListOverridesLegacyAndRetainsAllDisabledFolders() throws Exception {
        AppSettings settings = new AppSettings();
        settings.apply(new JSONObject().put("driveFolderUrl", "legacyFolder001").put("driveSources", new JSONArray()
                .put(new DriveSource("folderNumber001", "Retained but off", false).toJson())));
        assertEquals(1, settings.effectiveDriveSources().size());
        assertEquals("folderNumber001", settings.driveFolderUrl);
        assertFalse(settings.effectiveDriveSources().get(0).enabled);
        settings.driveEnabled = true;
        settings.validate(); // All-disabled is a deliberate setting, reported as disabled by the source loader.
        assertFalse(copy(settings).effectiveDriveSources().get(0).enabled);
    }

    @Test public void canonicalDuplicateFolderIdsAreRejectedDespiteDifferentUrlsOrNames() throws Exception {
        AppSettings settings = settings(new DriveSource("folderNumber001", "First label", true),
                new DriveSource("https://drive.google.com/drive/u/1/folders/folderNumber001?resourcekey=resourceKey001", "Second label", false));
        assertThrows(IllegalArgumentException.class, settings::validate);
    }

    @Test public void twentyFoldersAreAllowedAndTwentyOneRejectedAtBothBoundaries() throws Exception {
        JSONArray sources = new JSONArray();
        for (int i = 0; i < 20; i++) sources.put(new DriveSource("folderNumber" + String.format(java.util.Locale.ROOT, "%03d", i), "", i % 2 == 0).toJson());
        AppSettings settings = new AppSettings(); settings.apply(new JSONObject().put("driveSources", sources));
        settings.validate(); assertEquals(20, settings.effectiveDriveSources().size());
        sources.put(new DriveSource("folderNumber020", "", true).toJson());
        assertThrows(IllegalArgumentException.class, () -> new AppSettings().apply(new JSONObject().put("driveSources", sources)));
        settings.driveSources = new ArrayList<>(settings.driveSources);
        settings.driveSources.add(new DriveSource("folderNumber020", "", true));
        assertThrows(IllegalArgumentException.class, settings::validate);
    }

    @Test public void albumsChangeStorageOnlyWhileDriveRoutingInvalidatesConfiguration() throws Exception {
        AppSettings before = settings(new DriveSource("folderNumber001", "One", true), new DriveSource("folderNumber002", "Two", true));
        assertTrue(before.driveAlbums); assertFalse(before.driveRecursive);
        assertTrue(copy(before).sameDriveConfiguration(before));
        AppSettings albums = copy(before); albums.driveAlbums = false;
        assertTrue(albums.sameDriveConfiguration(before));
        AppSettings recursion = copy(before); recursion.driveRecursive = true;
        assertFalse(recursion.sameDriveConfiguration(before));
        AppSettings renamed = settings(new DriveSource("folderNumber001", "Renamed", true), new DriveSource("folderNumber002", "Two", true));
        assertFalse(renamed.sameDriveConfiguration(before));
        AppSettings disabled = settings(new DriveSource("folderNumber001", "One", false), new DriveSource("folderNumber002", "Two", true));
        assertFalse(disabled.sameDriveConfiguration(before));
        AppSettings reordered = settings(new DriveSource("folderNumber002", "Two", true), new DriveSource("folderNumber001", "One", true));
        assertFalse(reordered.sameDriveConfiguration(before)); // Order defines retained context for overlapping roots.
        AppSettings replaced = settings(new DriveSource("folderNumber003", "One", true), new DriveSource("folderNumber002", "Two", true));
        assertFalse(replaced.sameDriveConfiguration(before));
        AppSettings removed = settings(new DriveSource("folderNumber001", "One", true));
        assertFalse(removed.sameDriveConfiguration(before));
        assertFalse(before.sameDriveConfiguration(null));
    }

    @Test public void resourceKeyChangeRequiresCatalogRefreshButAppearanceDoesNot() throws Exception {
        AppSettings before = settings(new DriveSource("folderNumber001", "One", true));
        AppSettings rekeyed = settings(new DriveSource("https://drive.google.com/drive/folders/folderNumber001?resourcekey=resourceKey001", "One", true));
        assertEquals(before.effectiveDriveSources().get(0).id, rekeyed.effectiveDriveSources().get(0).id);
        assertFalse(rekeyed.sameDriveConfiguration(before));
        AppSettings appearance = copy(before); appearance.theme = "light"; appearance.treeName = "New display label";
        appearance.textScale = "120"; appearance.displayScale = "90"; appearance.listDensity = "spacious";
        assertEquals(before.catalogPreparationKey(), appearance.catalogPreparationKey());
        assertTrue(appearance.sameDriveConfiguration(before));
        assertTrue(appearance.sameUpdateConfiguration(before));
    }

    @Test public void invalidFolderEntriesAndInvalidArrayTypesAreRejected() throws Exception {
        for (Object invalidSources : new Object[]{JSONObject.NULL, "not-an-array", new JSONObject(),
                new JSONArray().put("folderNumber001"), new JSONArray().put(JSONObject.NULL),
                new JSONArray().put(new JSONObject().put("url", "http://drive.google.com/drive/folders/folderNumber001")),
                new JSONArray().put(new JSONObject().put("url", "https://drive.google.com/file/d/folderNumber001/view")),
                new JSONArray().put(new JSONObject().put("url", "folderNumber001").put("name", "a".repeat(81)))}) {
            assertThrows(IllegalArgumentException.class,
                    () -> new AppSettings().apply(new JSONObject().put("driveSources", invalidSources)));
        }
    }

    @Test public void invalidLegacyConnectionCannotBreakSnapshotOrResetUnrelatedSettings() throws Exception {
        String oldNonFolderUrl = "https://drive.google.com/file/d/legacyFolder001/view";
        JSONObject persisted = new JSONObject().put("driveFolderUrl", oldNonFolderUrl).put("driveEnabled", true)
                .put("wifiOnly", true).put("theme", "light").put("windowStart", "03:17").put("dailyLimitMb", 211)
                .put("treeUri", "content://fixture/persisted-grant").put("treeName", "Existing music");
        AppSettings recovered = AppSettings.fromPersistedJson(persisted);
        assertFalse(recovered.driveEnabled);
        assertTrue(recovered.effectiveDriveSources().isEmpty());
        assertEquals("", recovered.driveFolderUrl);
        assertFalse(recovered.repairWarning.isEmpty());
        assertTrue(recovered.wifiOnly);
        assertEquals("light", recovered.theme);
        assertEquals("03:17", recovered.windowStart);
        assertEquals(211, recovered.dailyLimitMb);
        assertEquals("content://fixture/persisted-grant", recovered.treeUri);
        assertEquals("Existing music", recovered.treeName);
        recovered.validate();
        assertEquals(0, recovered.toJson().getJSONArray("driveSources").length());
        assertFalse(recovered.repairWarning.contains(oldNonFolderUrl));
        assertEquals("Recovery must not mutate the supplied JSON", oldNonFolderUrl, persisted.getString("driveFolderUrl"));
    }

    @Test public void storedBadRowsAreRemovedWithoutLosingValidOrDisabledFolders() throws Exception {
        JSONArray rows = new JSONArray()
                .put(new DriveSource("folderNumber001", "Keep enabled", true).toJson())
                .put(new JSONObject().put("url", "https://not-drive.example/folders/folderNumber002"))
                .put(JSONObject.NULL)
                .put(new DriveSource("https://drive.google.com/drive/folders/folderNumber001", "Duplicate alias", true).toJson())
                .put(new DriveSource("folderNumber003", "Keep disabled", false).toJson());
        AppSettings recovered = AppSettings.fromPersistedJson(new JSONObject().put("driveEnabled", true)
                .put("driveSources", rows).put("driveAlbums", false).put("driveRecursive", true).put("duplicateMode", "content"));
        assertEquals(2, recovered.effectiveDriveSources().size());
        assertEquals("Keep enabled", recovered.effectiveDriveSources().get(0).name);
        assertEquals("folderNumber003", recovered.effectiveDriveSources().get(1).url);
        assertFalse(recovered.effectiveDriveSources().get(1).enabled);
        assertTrue(recovered.driveEnabled);
        assertFalse(recovered.driveAlbums); assertTrue(recovered.driveRecursive);
        assertEquals("smart", recovered.duplicateMode);
        assertFalse(recovered.repairWarning.isEmpty());
        recovered.validate();
    }

    @Test public void malformedStoredListDoesNotResurrectItsLegacyShadow() throws Exception {
        for (Object malformed : new Object[]{JSONObject.NULL, "not-an-array", new JSONArray().put("invalid")}) {
            AppSettings recovered = AppSettings.fromPersistedJson(new JSONObject().put("driveSources", malformed)
                    .put("driveFolderUrl", "legacyFolder001").put("driveEnabled", true).put("lookbackDays", 7));
            assertTrue(recovered.effectiveDriveSources().isEmpty());
            assertEquals("", recovered.driveFolderUrl);
            assertFalse(recovered.driveEnabled);
            assertEquals(7, recovered.lookbackDays);
            assertFalse(recovered.repairWarning.isEmpty());
            recovered.validate();
        }
    }

    @Test public void storedOverLimitListRetainsFirstTwentyValidFolders() throws Exception {
        JSONArray rows = new JSONArray();
        for (int index = 0; index < 22; index++) rows.put(new DriveSource("folderNumber" + index, "Folder " + index, true).toJson());
        AppSettings recovered = AppSettings.fromPersistedJson(new JSONObject().put("driveSources", rows).put("driveEnabled", true));
        assertEquals(20, recovered.effectiveDriveSources().size());
        assertEquals("folderNumber0", recovered.effectiveDriveSources().get(0).url);
        assertEquals("folderNumber19", recovered.effectiveDriveSources().get(19).url);
        assertTrue(recovered.driveEnabled);
        assertFalse(recovered.repairWarning.isEmpty());
        recovered.validate();
    }

    @Test public void validStoredLegacyAndNewListsHaveNoRepairWarning() throws Exception {
        AppSettings legacy = AppSettings.fromPersistedJson(new JSONObject().put("driveFolderUrl", "legacyFolder001")
                .put("driveEnabled", true).put("wifiOnly", true));
        assertEquals("", legacy.repairWarning);
        assertTrue(legacy.driveEnabled); assertTrue(legacy.wifiOnly);
        assertEquals("legacyFolder001", legacy.effectiveDriveSources().get(0).url);
        AppSettings current = AppSettings.fromPersistedJson(settings(new DriveSource("folderNumber001", "One", false)).toJson());
        assertEquals("", current.repairWarning);
        assertFalse(current.effectiveDriveSources().get(0).enabled);
    }

    @Test public void repairNoticeIsTransientAndNormalSubmittedSettingsRemainStrict() throws Exception {
        AppSettings recovered = AppSettings.fromPersistedJson(new JSONObject().put("driveFolderUrl", "https://drive.google.com/not-a-folder"));
        assertFalse(recovered.repairWarning.isEmpty());
        assertEquals(recovered.repairWarning, recovered.toJson().getString("repairWarning"));
        AppSettings copied = copy(recovered);
        assertEquals("", copied.repairWarning);
        assertTrue(copied.sameUpdateConfiguration(recovered));
        copied.apply(new JSONObject().put("repairWarning", "forged warning"));
        assertEquals("", copied.repairWarning);
        AppSettings submitted = new AppSettings();
        submitted.apply(new JSONObject().put("driveFolderUrl", "https://drive.google.com/not-a-folder"));
        assertThrows(IllegalArgumentException.class, submitted::validate);
    }

    @Test public void weekdaysAreCheckedAfterMidnightAndLimitsAreIndependent() {
        AppSettings s = new AppSettings(); s.updateDays = 1 << 1;
        s.windowStart = "22:00"; s.windowEnd = "06:00";
        assertTrue(s.automaticAllowed(java.time.LocalDateTime.of(2026,11,30,23,0)));
        assertFalse(s.automaticAllowed(java.time.LocalDateTime.of(2026,12,1,1,0)));
        s.quotaMode = "none"; s.generalQuotaMode = "monthly"; s.generalMonthlyLimitMb = 17;
        assertEquals(Long.MAX_VALUE,s.activeDailyLimit()); assertEquals(Long.MAX_VALUE,s.generalDailyLimit());
        assertEquals(17L * 1048576,s.generalMonthlyLimit());
        s.generalQuotaMode = "none"; assertEquals(Long.MAX_VALUE,s.generalMonthlyLimit());
    }
    private static AppSettings copy(AppSettings settings) throws Exception {
        AppSettings restored = new AppSettings(); restored.apply(new JSONObject(settings.toJson().toString())); return restored;
    }

    private static AppSettings settings(DriveSource... sources) throws Exception {
        AppSettings settings = new AppSettings();
        settings.apply(new JSONObject().put("driveSources", new JSONArray(Arrays.asList(sources).stream().map(DriveSource::toJson).toArray())));
        return settings;
    }
    @org.junit.Test public void independentDownloadQuotaSwitchesPreserveEachOther(){
        org.junit.Assert.assertEquals("both",AppSettings.withDownloadQuota(AppSettings.withDownloadQuota("none","daily",true),"monthly",true));
        org.junit.Assert.assertEquals("both",AppSettings.withDownloadQuota(AppSettings.withDownloadQuota("none","monthly",true),"daily",true));
        org.junit.Assert.assertEquals("monthly",AppSettings.withDownloadQuota("both","daily",false));
        org.junit.Assert.assertEquals("daily",AppSettings.withDownloadQuota("both","monthly",false));
        org.junit.Assert.assertEquals("none",AppSettings.withDownloadQuota("monthly","monthly",false));
    }
}
