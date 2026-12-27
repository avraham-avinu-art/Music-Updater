package com.musicupdater.app;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import android.database.Cursor;
import android.database.DatabaseErrorHandler;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.filters.SdkSuppress;
import androidx.test.platform.app.InstrumentationRegistry;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.UUID;
import static org.junit.Assert.*;

/** Real shared-volume I/O. Grant the app its platform storage permission before running. */
@RunWith(AndroidJUnit4.class)
public final class SharedStorageInstrumentedTest {
    private Context context;
    private Store store;
    private AppSettings settings;
    private File cache, shared, other;
    private String oldRoots, oldTokens;
    private boolean preferencesSaved;

    @Before public void setup() throws Exception {
        context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        assertTrue("Grant shared-storage access before this integration suite", SharedMusicDirectory.hasAccess(context));
        oldRoots = context.getSharedPreferences(SharedMusicDirectory.PREFERENCES, 0).getString(SharedMusicDirectory.ROOTS_KEY, null);
        oldTokens = context.getSharedPreferences(SharedMusicProvider.PREFERENCES, 0).getString(SharedMusicProvider.TOKENS_KEY, null);
        preferencesSaved = true;
        assertTrue(context.getSharedPreferences(SharedMusicDirectory.PREFERENCES, 0).edit().putString(SharedMusicDirectory.ROOTS_KEY, "[]").commit());
        assertTrue(context.getSharedPreferences(SharedMusicProvider.PREFERENCES, 0).edit().putString(SharedMusicProvider.TOKENS_KEY, "[]").commit());
        cache = new File(context.getCacheDir(), "shared-qa-" + UUID.randomUUID()); assertTrue(cache.mkdirs());
        shared = new File(Environment.getExternalStorageDirectory(), "Music/Music-Updater-QA-" + UUID.randomUUID()); assertTrue(shared.mkdirs());
        SharedMusicDirectory.select(context, shared);
        Context isolated = new ContextWrapper(context) {
            @Override public File getDatabasePath(String name) { return new File(cache, name); }
            @Override public SQLiteDatabase openOrCreateDatabase(String name, int mode, SQLiteDatabase.CursorFactory factory) {
                return SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name), factory);
            }
            @Override public SQLiteDatabase openOrCreateDatabase(String name, int mode, SQLiteDatabase.CursorFactory factory, DatabaseErrorHandler handler) {
                return SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).getPath(), factory, handler);
            }
        };
        Constructor<Store> constructor = Store.class.getDeclaredConstructor(Context.class); constructor.setAccessible(true); store = constructor.newInstance(isolated);
        settings = new AppSettings(); settings.folderMode = "none"; settings.treeUri = Uri.fromFile(shared.getCanonicalFile()).toString();
    }
    @After public void cleanup() {
        if (store != null) store.close();
        removeTree(shared); removeTree(other); removeTree(cache);
        if (preferencesSaved) {
            restore(context.getSharedPreferences(SharedMusicDirectory.PREFERENCES, 0), SharedMusicDirectory.ROOTS_KEY, oldRoots);
            restore(context.getSharedPreferences(SharedMusicProvider.PREFERENCES, 0), SharedMusicProvider.TOKENS_KEY, oldTokens);
        }
    }
    private static void restore(SharedPreferences preferences, String key, String previous) {
        SharedPreferences.Editor editor = preferences.edit();
        if (previous == null) editor.remove(key); else editor.putString(key, previous);
        editor.commit();
    }
    private static void removeTree(File directory) {
        if (directory == null || !directory.exists()) return;
        File[] children = directory.listFiles(); if (children != null) for (File child : children) removeTree(child);
        directory.delete();
    }
    private File wave(String name, int sample) throws IOException {
        int bytes = 800;
        ByteBuffer buffer = ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN);
        buffer.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36 + bytes).put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII));
        buffer.putInt(16).putShort((short)1).putShort((short)1).putInt(8000).putInt(16000).putShort((short)2).putShort((short)16);
        buffer.put("data".getBytes(StandardCharsets.US_ASCII)).putInt(bytes);
        while (buffer.hasRemaining()) buffer.putShort((short)sample);
        File file = new File(cache, name); try (FileOutputStream output = new FileOutputStream(file)) { output.write(buffer.array()); }
        return file;
    }
    private Song song(String name) {
        Song song = new Song(); song.id = "shared-qa:" + UUID.randomUUID(); song.title = name; song.source = "nigun"; song.mime = "audio/wav"; return song;
    }
    private SharedMusicProvider newProvider(Context providerContext) {
        ProviderInfo info = new ProviderInfo(); info.authority = context.getPackageName() + ".shared-music"; info.exported = false; info.grantUriPermissions = true;
        SharedMusicProvider provider = new SharedMusicProvider(); provider.attachInfo(providerContext, info); return provider;
    }

    @Test public void referenceScanReusesHashesAcrossRepeatedDirectoryScans() throws Exception {
        for(int i=0;i<32;i++){
            String name="reference-"+i+".wav";
            java.nio.file.Files.copy(wave(name,i+1).toPath(),new File(shared,name).toPath());
        }
        settings.duplicateAudio=true;
        Storage storage=new Storage(context,store,settings);
        long start=android.os.SystemClock.elapsedRealtime();
        Storage.IndexResult cold=storage.indexReference(settings.treeUri,()->false,ignored->{});
        long halfway=android.os.SystemClock.elapsedRealtime();
        Storage.IndexResult warm=storage.indexReference(settings.treeUri,()->false,ignored->{});
        long finish=android.os.SystemClock.elapsedRealtime();
        android.util.Log.i("ReferenceQA","files=32 initialMs="+(halfway-start)+" repeatMs="+(finish-halfway)
                +" hashes="+cold.hashed+" repeatHashes="+warm.hashed);
        assertEquals(32,cold.accepted);assertEquals(32,cold.hashed);
        assertEquals(32,warm.accepted);assertEquals(0,warm.failed);assertEquals(0,warm.hashed);
    }
    @Test public void sharedWritesAvoidOverwriteAndCanBeIndexedAndReadThroughAToken() throws Exception {
        Storage storage = new Storage(context, store, settings);
        Song first = song("collision"), second = song("collision"); File a = wave("a.wav", 111), b = wave("b.wav", 222);
        AudioHasher.Hashes ah = AudioHasher.hash(a, () -> false), bh = AudioHasher.hash(b, () -> false); store.merge(Arrays.asList(first, second));
        String firstUri = storage.save(a, first, ah, () -> false), secondUri = storage.save(b, second, bh, () -> false);
        assertNotEquals(firstUri, secondUri); assertTrue(storage.exists(firstUri)); assertEquals(0, store.pendingFiles().length());
        Uri playback = storage.playbackUri(firstUri);
        assertEquals("content", playback.getScheme()); assertEquals(context.getPackageName() + ".shared-music", playback.getAuthority());
        assertFalse(playback.toString().contains(shared.getName()));
        try (InputStream input = context.getContentResolver().openInputStream(playback)) {
            assertNotNull(input); assertEquals(ah.fullSha256, AudioHasher.hashStream(input, () -> false).fullSha256);
        }
        assertEquals(bh.fullSha256, AudioHasher.hash(new File(Uri.parse(secondUri).getPath()), () -> false).fullSha256);
        Storage.IndexResult indexed = storage.index(() -> false, ignored -> {});
        assertEquals(2, indexed.checked); assertEquals(0, indexed.failed);
    }

    @Test public void cancelledSharedCopyLeavesNoPartialOrCompletedFile() throws Exception {
        Storage storage = new Storage(context, store, settings); Song song = song("cancel"); File input = wave("cancel.wav", 333);
        store.merge(Collections.singletonList(song));
        assertThrows(InterruptedException.class, () -> storage.save(input, song, AudioHasher.hash(input, () -> false), () -> true));
        assertEquals(0, store.pendingFiles().length()); assertEquals(0, shared.list().length);
        assertNotEquals("downloaded", store.statusForSong(song.id));
    }

    @Test public void onlyNativeRegisteredRootsAreAcceptedAndRegistrationPersists() throws Exception {
        Context recreated = new ContextWrapper(context);
        assertEquals(shared.getCanonicalFile(), SharedMusicDirectory.requireFile(recreated, Uri.fromFile(shared), true));
        SharedPreferences registry = context.getSharedPreferences(SharedMusicDirectory.PREFERENCES, 0);
        String registered = registry.getString(SharedMusicDirectory.ROOTS_KEY, "[]");
        JSONArray grants = new JSONArray(registered); JSONObject grant = grants.getJSONObject(0);
        assertEquals(shared.getCanonicalPath(), grant.getString("path"));
        assertEquals(shared.getCanonicalPath(), grant.getString("target"));
        assertTrue(grant.has("volume")); assertTrue(grant.has("volumeTarget"));
        grant.put("target", new File(shared.getParentFile(), "changed-target").getPath());
        assertTrue(registry.edit().putString(SharedMusicDirectory.ROOTS_KEY, grants.toString()).commit());
        assertThrows(IOException.class, () -> SharedMusicDirectory.requireFile(recreated, Uri.fromFile(shared), true));
        assertTrue(registry.edit().putString(SharedMusicDirectory.ROOTS_KEY, registered).commit());
        other = new File(shared.getParentFile(), "Music-Updater-Unregistered-QA-" + UUID.randomUUID()); assertTrue(other.mkdir());
        assertThrows(IOException.class, () -> SharedMusicDirectory.requireFile(context, Uri.fromFile(other), true));
        assertThrows(IOException.class, () -> SharedMusicDirectory.requireFile(context, Uri.fromFile(new File(shared, "child")), true));
        File prospective = new File(shared, "new-month");
        assertEquals(prospective.getCanonicalFile(), SharedMusicDirectory.requireBrowsable(context, prospective));
        assertFalse(prospective.exists());
        File volume = Environment.getExternalStorageDirectory().getCanonicalFile();
        assertEquals(volume, SharedMusicDirectory.requireBrowsable(context, volume));
        assertThrows(IOException.class, () -> SharedMusicDirectory.select(context, volume));
    }

    @Test @SdkSuppress(maxSdkVersion = 29)
    public void legacyPermissionDenialBlocksSelectedPathsAndExistingPlaybackTokens() throws Exception {
        File file = new File(shared, "permission.wav"); try (FileOutputStream output = new FileOutputStream(file)) { output.write(1); }
        Uri token = SharedMusicProvider.uriForFile(context, file);
        Context denied = new ContextWrapper(context) {
            @Override public int checkSelfPermission(String permission) { return PackageManager.PERMISSION_DENIED; }
        };
        assertFalse(SharedMusicDirectory.hasAccess(denied));
        assertThrows(IOException.class, () -> SharedMusicDirectory.select(denied, shared));
        assertThrows(IOException.class, () -> SharedMusicDirectory.requireFile(denied, Uri.fromFile(file), false));
        assertThrows(FileNotFoundException.class, () -> newProvider(denied).openFile(token, "r"));
        assertFalse(new Storage(denied, store, settings).exists(Uri.fromFile(file).toString()));
    }

    @Test public void privateAndProtectedPathsCannotBeSelectedSharedOrCleaned() throws Exception {
        File privateFile = new File(cache, ".mu-private.part"); try (FileOutputStream output = new FileOutputStream(privateFile)) { output.write(37); }
        assertThrows(IOException.class, () -> SharedMusicDirectory.select(context, cache));
        assertThrows(IOException.class, () -> SharedMusicProvider.uriForFile(context, privateFile));
        assertThrows(IOException.class, () -> SharedMusicDirectory.requireBrowsable(context, new File(Environment.getExternalStorageDirectory(), "Android/data")));
        assertThrows(IOException.class, () -> SharedMusicDirectory.requireBrowsable(context, new File(Environment.getExternalStorageDirectory(), "Android/obb")));
        String outside = Uri.fromFile(privateFile).toString(); store.pending(outside, "private-fixture", settings.treeUri, 1);
        new Storage(context, store, settings).cleanPending(); assertEquals(1, privateFile.length()); assertTrue(privateFile.exists());
    }

    @Test public void playbackTokensSurviveProviderRecreationButNeverPermitWriting() throws Exception {
        File file = new File(shared, "read-only.wav"); try (FileOutputStream output = new FileOutputStream(file)) { output.write(new byte[]{1,2,3}); }
        Uri token = SharedMusicProvider.uriForFile(context, file); SharedMusicProvider recreated = newProvider(new ContextWrapper(context));
        try (ParcelFileDescriptor descriptor = recreated.openFile(token, "r")) { assertEquals(3, descriptor.getStatSize()); }
        try (Cursor metadata = recreated.query(token, null, null, null, null)) {
            assertTrue(metadata.moveToFirst()); assertEquals("read-only.wav", metadata.getString(metadata.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)));
            assertEquals(3, metadata.getLong(metadata.getColumnIndexOrThrow(OpenableColumns.SIZE))); assertEquals(-1, metadata.getColumnIndex("_data"));
        }
        assertThrows(FileNotFoundException.class, () -> recreated.openFile(token, "rw"));
        assertThrows(FileNotFoundException.class, () -> recreated.openFile(token, "w"));
        assertThrows(UnsupportedOperationException.class, () -> recreated.delete(token, null, null));
        assertEquals(3, file.length());
    }

    @Test public void unknownExpiredAndModifiedTokenUrisAreRejected() throws Exception {
        File file = new File(shared, "token.wav"); try (FileOutputStream output = new FileOutputStream(file)) { output.write(7); }
        Uri token = SharedMusicProvider.uriForFile(context, file); SharedMusicProvider provider = newProvider(context);
        assertThrows(FileNotFoundException.class, () -> provider.openFile(token.buildUpon().appendPath("other").build(), "r"));
        assertThrows(FileNotFoundException.class, () -> provider.openFile(token.buildUpon().appendQueryParameter("path", file.getPath()).build(), "r"));
        Uri unknown = new Uri.Builder().scheme("content").authority(context.getPackageName() + ".shared-music").appendPath("file").appendPath(UUID.randomUUID().toString()).build();
        assertThrows(FileNotFoundException.class, () -> provider.openFile(unknown, "r"));
        SharedPreferences tokens = context.getSharedPreferences(SharedMusicProvider.PREFERENCES, 0);
        JSONArray saved = new JSONArray(tokens.getString(SharedMusicProvider.TOKENS_KEY, "[]"));
        JSONObject expired = saved.getJSONObject(0); expired.put("created", System.currentTimeMillis() - 2L * 24 * 60 * 60 * 1000);
        assertTrue(tokens.edit().putString(SharedMusicProvider.TOKENS_KEY, saved.toString()).commit());
        assertThrows(FileNotFoundException.class, () -> provider.openFile(token, "r"));
    }

    @Test public void changingDestinationRetainsPreviouslySelectedFilesForPlayback() throws Exception {
        File old = new File(shared, "old.wav"); try (FileOutputStream output = new FileOutputStream(old)) { output.write(1); }
        other = new File(shared.getParentFile(), "Music-Updater-Second-QA-" + UUID.randomUUID()); assertTrue(other.mkdir());
        SharedMusicDirectory.select(context, other); settings.treeUri = Uri.fromFile(other.getCanonicalFile()).toString();
        Storage storage = new Storage(context, store, settings); assertTrue(storage.exists(Uri.fromFile(old).toString()));
        try (InputStream input = context.getContentResolver().openInputStream(storage.playbackUri(Uri.fromFile(old).toString()))) {
            assertNotNull(input); assertEquals(1, input.read());
        }
    }
}
