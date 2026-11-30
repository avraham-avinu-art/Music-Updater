package com.musicupdater.app;

import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.*;

public class DriveSourceTest {
    @Test public void preservesTrimmedShareUrlAndUsesFolderIdentity() {
        String url = "https://drive.google.com/drive/folders/exampleFolder001?usp=sharing&resourcekey=resourceKey001";
        DriveSource source = new DriveSource("  " + url + "  ", "  First folder  ", true);
        assertEquals(url, source.url);
        assertEquals("First folder", source.name);
        assertEquals("drive:exampleFolder001", source.id);
        assertEquals("exampleFolder001", source.folderId());
        assertEquals("resourceKey001", source.resourceKey());
    }

    @Test public void aliasesAndResourceKeysDoNotCreateAnotherSourceIdentity() {
        DriveSource raw = new DriveSource("exampleFolder001", "", true);
        DriveSource account = new DriveSource("https://drive.google.com/drive/u/2/folders/exampleFolder001/", "Other label", false);
        DriveSource share = new DriveSource("https://drive.google.com/folders/exampleFolder001?resourcekey=resourceKey001", "", true);
        assertEquals(raw.id, account.id);
        assertEquals(raw.id, share.id);
        assertFalse(account.enabled);
    }

    @Test public void jsonRoundTripPreservesOptionsAndIgnoresUntrustedId() throws Exception {
        JSONObject value = new JSONObject().put("id", "forged-id").put("url", "exampleFolder001")
                .put("name", "Collection").put("enabled", false).put("apiKey", "never-copied");
        DriveSource source = DriveSource.fromJson(value);
        DriveSource restored = DriveSource.fromJson(new JSONObject(source.toJson().toString()));
        assertEquals("drive:exampleFolder001", restored.id);
        assertEquals(source.url, restored.url);
        assertEquals("Collection", restored.name);
        assertFalse(restored.enabled);
        assertFalse(source.toJson().has("apiKey"));
        assertFalse(source.toJson().toString().contains("never-copied"));
    }

    @Test public void optionalLabelAndEnabledDefaultAreStable() throws Exception {
        DriveSource source = DriveSource.fromJson(new JSONObject().put("url", "exampleFolder001"));
        assertEquals("", source.name);
        assertTrue(source.enabled);
        assertEquals("", source.resourceKey());
    }

    @Test public void rejectsInsecureOrCredentialedOrLookalikeUrls() {
        for (String address : new String[]{
                "http://drive.google.com/drive/folders/exampleFolder001",
                "https://drive.google.com.evil.example/drive/folders/exampleFolder001",
                "https://user:password@drive.google.com/drive/folders/exampleFolder001",
                "https://drive.google.com:8443/drive/folders/exampleFolder001",
                "https://drive.google.com/drive/folders/exampleFolder001?key=secret",
                "https://drive.google.com/drive/folders/exampleFolder001?access_token=secret"})
            assertThrows(address, IllegalArgumentException.class, () -> new DriveSource(address, "", true));
    }

    @Test public void requiresFolderRatherThanFileOrTraversalPath() {
        for (String address : new String[]{
                "", "short", "a".repeat(201),
                "https://drive.google.com/file/d/exampleFolder001/view",
                "https://drive.google.com/drive/folders/exampleFolder001/../anotherFolder001",
                "https://drive.google.com/drive/folders/%65xampleFolder001",
                "https://drive.google.com/drive/folders/exampleFolder001/child"})
            assertThrows(address, IllegalArgumentException.class, () -> new DriveSource(address, "", true));
    }

    @Test public void validatesResourceKeyAndRejectsConflictingValues() {
        for (String query : new String[]{"resourcekey=short", "resourcekey=", "resourcekey=../invalid",
                "resourcekey=resourceKey001&resourcekey=resourceKey002"})
            assertThrows(IllegalArgumentException.class, () -> new DriveSource(
                    "https://drive.google.com/drive/folders/exampleFolder001?" + query, "", true));
        assertEquals("resourceKey001", new DriveSource(
                "https://drive.google.com/drive/folders/exampleFolder001?resourcekey=resourceKey001&resourcekey=resourceKey001",
                "", true).resourceKey());
    }

    @Test public void labelLengthCountsUnicodeCodePoints() {
        String label = "🎵".repeat(80);
        assertEquals(label, new DriveSource("exampleFolder001", label, true).name);
        assertThrows(IllegalArgumentException.class, () -> new DriveSource("exampleFolder001", label + "א", true));
    }

    @Test public void rejectsMultilineLabelsAndNullJson() {
        assertThrows(IllegalArgumentException.class, () -> new DriveSource("exampleFolder001", "one\ntwo", true));
        assertThrows(IllegalArgumentException.class, () -> DriveSource.fromJson(null));
    }
}
