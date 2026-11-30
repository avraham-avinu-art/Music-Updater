package com.musicupdater.app;

import android.content.Context;
import android.content.ContextWrapper;
import android.database.DatabaseErrorHandler;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import androidx.documentfile.provider.DocumentFile;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Constructor;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import static org.junit.Assert.*;

/** Real provider smoke test. Select a dedicated test folder in the app before running. */
@RunWith(AndroidJUnit4.class)
public final class StorageIntegrationTest {
    private Context context; private Store store; private AppSettings settings; private File directory;
    private final List<String> created = new ArrayList<>();
    @Before public void setup() throws Exception {
        context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        settings = AppSettings.load(context);
        Assume.assumeTrue("Choose a test destination with Android's folder picker first", !settings.treeUri.isEmpty());
        directory = new File(context.getCacheDir(), "storage-qa-" + UUID.randomUUID()); assertTrue(directory.mkdirs());
        Context isolated = new ContextWrapper(context) {
            @Override public File getDatabasePath(String name) { return new File(directory, name); }
            @Override public SQLiteDatabase openOrCreateDatabase(String name, int mode, SQLiteDatabase.CursorFactory factory) {
                return SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name), factory);
            }
            @Override public SQLiteDatabase openOrCreateDatabase(String name, int mode, SQLiteDatabase.CursorFactory factory, DatabaseErrorHandler handler) {
                return SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).getPath(), factory, handler);
            }
        };
        Constructor<Store> constructor = Store.class.getDeclaredConstructor(Context.class); constructor.setAccessible(true); store = constructor.newInstance(isolated);
    }
    @After public void cleanup() {
        for (String uri : created) {
            DocumentFile file = DocumentFile.fromSingleUri(context, Uri.parse(uri)); if (file != null) file.delete();
        }
        if (store != null) store.close();
        if (directory != null) { File[] files = directory.listFiles(); if (files != null) for (File file : files) file.delete(); directory.delete(); }
    }
    private File wave(String filename, int value) throws Exception {
        int samples = 8000, bytes = samples * 2;
        ByteBuffer data = ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN);
        data.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36 + bytes).put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII));
        data.putInt(16).putShort((short)1).putShort((short)1).putInt(8000).putInt(16000).putShort((short)2).putShort((short)16);
        data.put("data".getBytes(StandardCharsets.US_ASCII)).putInt(bytes);
        for (int i = 0; i < samples; i++) data.putShort((short)(Math.sin(i * 0.2) * value));
        File file = new File(directory, filename);
        try (FileOutputStream out = new FileOutputStream(file)) { out.write(data.array()); }
        return file;
    }
    private Song song(String title) {
        Song song = new Song(); song.id = "qa:" + UUID.randomUUID(); song.source = "nigun"; song.title = title;
        song.date = LocalDate.of(2042,1,15).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli();
        song.mime = "audio/wav"; return song;
    }
    @Test public void providerSavesMonthlyFilesWithoutOverwritingNames() throws Exception {
        settings.folderMode = "gregorian"; Storage storage = new Storage(context, store, settings);
        String title = "storage-qa-" + UUID.randomUUID(); Song first = song(title), second = song(title);
        File a = wave("a.wav", 100), b = wave("b.wav", 200);
        AudioHasher.Hashes ah = AudioHasher.hash(a, () -> false), bh = AudioHasher.hash(b, () -> false);
        store.merge(java.util.Arrays.asList(first, second));
        String firstUri = storage.save(a, first, ah, () -> false); created.add(firstUri);
        String secondUri = storage.save(b, second, bh, () -> false); created.add(secondUri);
        assertNotEquals(firstUri, secondUri); assertEquals("downloaded", store.statusForSong(first.id));
        assertEquals("downloaded", store.statusForSong(second.id)); assertEquals(0, store.pendingFiles().length());
        DocumentFile month = storage.root().findFile("2042-01"); assertNotNull(month);
        DocumentFile saved = month.findFile(title + ".wav"); assertNotNull(saved); assertEquals(a.length(), saved.length());
        try (java.io.InputStream in = context.getContentResolver().openInputStream(Uri.parse(firstUri))) {
            assertEquals(ah.fullSha256, AudioHasher.hashStream(in, () -> false).fullSha256);
        }
        try (java.io.InputStream in = context.getContentResolver().openInputStream(Uri.parse(secondUri))) {
            assertEquals(bh.fullSha256, AudioHasher.hashStream(in, () -> false).fullSha256);
        }
    }
    @Test public void cancelledCopyRemovesItsPartialDocument() throws Exception {
        settings.folderMode = "none"; Storage storage = new Storage(context, store, settings);
        Song song = song("cancel-qa-" + UUID.randomUUID()); File file = wave("cancel.wav", 300);
        store.merge(Collections.singletonList(song));
        try { storage.save(file, song, AudioHasher.hash(file, () -> false), () -> true); fail("Cancellation must abort the write"); }
        catch (InterruptedException expected) { }
        assertEquals(0, store.pendingFiles().length()); assertNotEquals("downloaded", store.statusForSong(song.id));
        assertNull(storage.root().findFile(song.title + ".wav"));
    }
    @Test public void hebrewMonthsDistinguishBothAdarsAndUnknownDates() {
        settings.folderMode = "hebrew"; Storage storage = new Storage(context, store, settings);
        long a = LocalDate.of(2024,2,15).atTime(12,0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
        long b = LocalDate.of(2024,3,15).atTime(12,0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
        assertEquals("תשפ״ד-06 אדר א", storage.monthFolder(a)); assertEquals("תשפ״ד-07 אדר ב", storage.monthFolder(b));
        assertEquals("ללא תאריך", storage.monthFolder(0));
    }
}
