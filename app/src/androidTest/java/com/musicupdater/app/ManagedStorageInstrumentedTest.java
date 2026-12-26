package com.musicupdater.app;

import android.content.Context;
import android.content.ContextWrapper;
import android.database.DatabaseErrorHandler;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import androidx.core.content.FileProvider;
import androidx.documentfile.provider.DocumentFile;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import static org.junit.Assert.*;

/** No picker, global storage permission or production preferences are required by these tests. */
@RunWith(AndroidJUnit4.class)
public final class ManagedStorageInstrumentedTest {
    private Context context; private Store store; private AppSettings settings;
    private File databaseDirectory;
    private final List<File> created = new ArrayList<>();

    @Before public void setup() throws Exception {
        context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        databaseDirectory = new File(context.getCacheDir(), "managed-storage-qa-" + UUID.randomUUID());
        assertTrue(databaseDirectory.mkdirs());
        Context isolated = new ContextWrapper(context) {
            @Override public File getDatabasePath(String name) { return new File(databaseDirectory, name); }
            @Override public SQLiteDatabase openOrCreateDatabase(String name, int mode, SQLiteDatabase.CursorFactory factory) {
                return SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name), factory);
            }
            @Override public SQLiteDatabase openOrCreateDatabase(String name, int mode, SQLiteDatabase.CursorFactory factory, DatabaseErrorHandler handler) {
                return SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).getPath(), factory, handler);
            }
        };
        Constructor<Store> constructor = Store.class.getDeclaredConstructor(Context.class);
        constructor.setAccessible(true); store = constructor.newInstance(isolated);
        settings = new AppSettings(); settings.folderMode = "none";
        settings.treeUri = Uri.fromFile(ManagedMusicDirectory.create(context)).toString();
    }

    @After public void cleanup() {
        for (File file : created) file.delete();
        if (store != null) store.close();
        if (databaseDirectory != null) {
            File[] files = databaseDirectory.listFiles();
            if (files != null) for (File file : files) file.delete();
            databaseDirectory.delete();
        }
    }

    private File wave(String filename, int sample) throws Exception {
        int bytes = 800;
        ByteBuffer data = ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN);
        data.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36 + bytes).put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII));
        data.putInt(16).putShort((short) 1).putShort((short) 1).putInt(8000).putInt(16000).putShort((short) 2).putShort((short) 16);
        data.put("data".getBytes(StandardCharsets.US_ASCII)).putInt(bytes);
        while (data.hasRemaining()) data.putShort((short) sample);
        File file = new File(databaseDirectory, filename);
        try (FileOutputStream out = new FileOutputStream(file)) { out.write(data.array()); }
        return file;
    }

    private Song song(String name) {
        Song song = new Song(); song.id = "managed-qa:" + UUID.randomUUID(); song.title = name;
        song.source = "nigun"; song.mime = "audio/wav"; return song;
    }

    private void track(String uri) { created.add(new File(Uri.parse(uri).getPath())); }

    @Test public void scannedCopiesHaveDistinctRowsAndOnlyTheConfirmedCopyIsRemoved() throws Exception {
        Storage storage=new Storage(context,store,settings);
        File root=ManagedMusicDirectory.create(context);
        File sample=wave("same.wav",300);
        AudioHasher.Hashes hashes=AudioHasher.hash(sample,()->false);
        String[] uri=new String[2];
        for(int i=0;i<2;i++){
            File copy=new File(root,"copy-"+UUID.randomUUID()+".wav");
            java.nio.file.Files.copy(sample.toPath(),copy.toPath());
            created.add(copy);
            uri[i]=Uri.fromFile(copy).toString();
            store.recordFile(uri[i],settings.treeUri,copy.getName(),copy.length(),copy.lastModified(),hashes);
            store.recordExisting(uri[i],copy.getName(),hashes);
        }
        String first="local:"+hashes.fullSha256;
        assertEquals(uri[0],store.uriForSong(first));
        assertEquals(uri[1],store.otherLibraryCopy(uri[0]));
        assertEquals(uri[0],store.otherLibraryCopy(uri[1]));
        assertFalse(storage.removeVerifiedCopy(first,uri[1],uri[0],()->false));
        assertTrue(storage.removeVerifiedCopy(first,uri[0],uri[1],()->false));
        assertFalse(storage.exists(uri[0]));
        assertTrue(storage.exists(uri[1]));
        assertEquals("",store.otherLibraryCopy(uri[1]));
    }

    @Test public void writesIndexesAndSharesMusicWithoutAFolderPicker() throws Exception {
        Storage storage = new Storage(context, store, settings);
        String name = "managed-qa-" + UUID.randomUUID(); Song first = song(name), second = song(name);
        File a = wave("first.wav", 100), b = wave("second.wav", 200);
        AudioHasher.Hashes ah = AudioHasher.hash(a, () -> false), bh = AudioHasher.hash(b, () -> false);
        store.merge(Arrays.asList(first, second));
        String firstUri = storage.save(a, first, ah, () -> false); track(firstUri);
        String secondUri = storage.save(b, second, bh, () -> false); track(secondUri);
        assertNotEquals(firstUri, secondUri); assertTrue(storage.exists(firstUri)); assertTrue(storage.exists(secondUri));
        assertEquals("downloaded", store.statusForSong(first.id)); assertEquals(0, store.pendingFiles().length());
        Uri shared = storage.playbackUri(firstUri);
        assertEquals("content", shared.getScheme()); assertEquals(context.getPackageName() + ".files", shared.getAuthority());
        try (InputStream in = context.getContentResolver().openInputStream(shared)) {
            assertNotNull(in); assertEquals(ah.fullSha256, AudioHasher.hashStream(in, () -> false).fullSha256);
        }
        try (InputStream in = context.getContentResolver().openInputStream(storage.playbackUri(secondUri))) {
            assertNotNull(in); assertEquals(bh.fullSha256, AudioHasher.hashStream(in, () -> false).fullSha256);
        }
        Storage.IndexResult indexed = storage.index(() -> false, message -> {});
        assertTrue(indexed.checked >= 2); assertEquals(0, indexed.failed);
        int filesBeforeClear = storage.root().listFiles().length;
        store.clearLibraryListing();
        assertEquals(0, store.songList(true, settings).length());
        assertEquals(0L, store.visibleLibrarySavedCount());
        Storage.IndexResult automatic = storage.index(() -> false, message -> {});
        assertTrue(automatic.checked >= 2); assertEquals(0, automatic.failed);
        assertEquals("Ordinary duplicate indexing must preserve the cleared view", 0, store.songList(true, settings).length());
        assertEquals(filesBeforeClear, storage.root().listFiles().length);
        assertEquals(ah.fullSha256, AudioHasher.hash(new File(Uri.parse(firstUri).getPath()), () -> false).fullSha256);
        assertEquals(bh.fullSha256, AudioHasher.hash(new File(Uri.parse(secondUri).getPath()), () -> false).fullSha256);
        assertEquals(firstUri, store.duplicateUri(ah)); assertEquals(secondUri, store.duplicateUri(bh));

        // Remove only our second fixture to prove an explicit restore lists
        // present files, rather than revealing every remembered database row.
        assertTrue(new File(Uri.parse(secondUri).getPath()).delete());
        Storage.IndexResult explicit = storage.index(() -> false, message -> {}, true);
        assertTrue(explicit.checked >= 1); assertEquals(0, explicit.failed);
        org.json.JSONArray restored = store.songList(true, settings);
        boolean firstVisible = false, missingVisible = false;
        for (int i = 0; i < restored.length(); i++) {
            String id = restored.getJSONObject(i).getString("id");
            firstVisible |= first.id.equals(id); missingVisible |= second.id.equals(id);
        }
        assertTrue("Explicit scan restores the verified present file", firstVisible);
        assertFalse("A missing old output stays hidden", missingVisible);
        assertEquals(filesBeforeClear - 1, storage.root().listFiles().length);
        assertEquals("downloaded", store.statusForSong(first.id));
        assertEquals("downloaded", store.statusForSong(second.id));
        assertEquals(ah.fullSha256, AudioHasher.hash(new File(Uri.parse(firstUri).getPath()), () -> false).fullSha256);
    }

    @Test public void cancelledManagedWriteLeavesNoPendingOrFinalFile() throws Exception {
        Storage storage = new Storage(context, store, settings);
        Song song = song("managed-cancel-" + UUID.randomUUID()); File input = wave("cancel.wav", 300);
        store.merge(Collections.singletonList(song));
        assertThrows(InterruptedException.class, () -> storage.save(input, song, AudioHasher.hash(input, () -> false), () -> true));
        assertEquals(0, store.pendingFiles().length());
        assertNotEquals("downloaded", store.statusForSong(song.id));
        assertNull(storage.root().findFile(song.title + ".wav"));
    }

    @Test public void privateFilesCannotBecomeDestinationsPlaybackOrCleanupTargets() throws Exception {
        File outside = new File(databaseDirectory, ".mu-private.part");
        try (FileOutputStream out = new FileOutputStream(outside)) { out.write(42); }
        String address = Uri.fromFile(outside).toString();
        Storage storage = new Storage(context, store, settings);
        assertFalse(storage.exists(address));
        assertThrows(java.io.IOException.class, () -> storage.playbackUri(address));
        assertThrows(IllegalArgumentException.class, () -> FileProvider.getUriForFile(context, context.getPackageName() + ".files", outside));
        store.pending(address, "outside-fixture", settings.treeUri, 1);
        storage.cleanPending(); assertTrue(outside.exists()); assertEquals(1, outside.length());
        AppSettings invalid = new AppSettings(); invalid.treeUri = Uri.fromFile(databaseDirectory).toString();
        assertThrows(java.io.IOException.class, () -> new Storage(context, store, invalid).root());
    }

    @Test public void internalMusicWorksWhenExternalVolumeIsUnavailable() throws Exception {
        Context withoutExternal = new ContextWrapper(context) {
            @Override public File getExternalFilesDir(String type) { return null; }
        };
        File root = ManagedMusicDirectory.create(withoutExternal);
        assertEquals(new File(context.getFilesDir().getCanonicalFile(), "Music"), root);
        AppSettings local = new AppSettings(); local.folderMode = "none"; local.treeUri = Uri.fromFile(root).toString();
        Storage storage = new Storage(withoutExternal, store, local);
        Song song = song("managed-internal-" + UUID.randomUUID()); File input = wave("internal.wav", 400);
        AudioHasher.Hashes hashes = AudioHasher.hash(input, () -> false); store.merge(Collections.singletonList(song));
        String saved = storage.save(input, song, hashes, () -> false); track(saved);
        assertTrue(storage.exists(saved));
        try (InputStream in = context.getContentResolver().openInputStream(storage.playbackUri(saved))) {
            assertNotNull(in); assertEquals(hashes.fullSha256, AudioHasher.hashStream(in, () -> false).fullSha256);
        }
    }
}
