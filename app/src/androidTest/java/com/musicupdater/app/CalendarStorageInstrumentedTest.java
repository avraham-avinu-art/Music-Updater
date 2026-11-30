package com.musicupdater.app;

import android.content.Context;
import android.content.ContextWrapper;
import android.database.DatabaseErrorHandler;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Constructor;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Collections;
import java.util.UUID;

import static org.junit.Assert.*;

/** Exercises the calendar change against an isolated real filesystem and SQLite database. */
@RunWith(AndroidJUnit4.class)
public final class CalendarStorageInstrumentedTest {
    @Test public void savingUsesTheLetterYearPreviewAndLeavesLegacyFoldersUntouched() throws Exception {
        Context target = InstrumentationRegistry.getInstrumentation().getTargetContext();
        File fixture = new File(target.getCacheDir(), "calendar-storage-qa-" + UUID.randomUUID());
        assertTrue(fixture.mkdirs());
        Store store = null;
        try {
            Context isolated = new ContextWrapper(target) {
                @Override public File getFilesDir() { return new File(fixture, "files"); }
                @Override public File getExternalFilesDir(String type) { return null; }
                @Override public File getDatabasePath(String name) { return new File(fixture, name); }
                @Override public SQLiteDatabase openOrCreateDatabase(String name, int mode, SQLiteDatabase.CursorFactory factory) {
                    return SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name), factory);
                }
                @Override public SQLiteDatabase openOrCreateDatabase(String name, int mode, SQLiteDatabase.CursorFactory factory, DatabaseErrorHandler handler) {
                    return SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).getPath(), factory, handler);
                }
            };
            Constructor<Store> constructor = Store.class.getDeclaredConstructor(Context.class);
            constructor.setAccessible(true);
            store = constructor.newInstance(isolated);
            File root = ManagedMusicDirectory.create(isolated);
            File legacyFolder = new File(root, "5787-03 כסלו");
            assertTrue(legacyFolder.mkdir());
            File legacyFile = wave(new File(legacyFolder, "existing.wav"), 100);
            byte[] original = Files.readAllBytes(legacyFile.toPath());

            AppSettings settings = new AppSettings();
            settings.folderMode = "hebrew";
            settings.treeUri = Uri.fromFile(root).toString();
            Storage storage = new Storage(isolated, store, settings);
            Song song = new Song();
            song.id = "calendar-qa:" + UUID.randomUUID();
            song.title = "new-song";
            song.source = "nigun";
            song.mime = "audio/wav";
            ZoneId zone = ZoneId.systemDefault();
            song.date = LocalDate.of(2026, 11, 30).atTime(12, 0).atZone(zone).toInstant().toEpochMilli();
            String preview = Storage.folderExamples(song.date, zone).getString("hebrew");
            assertEquals("תשפ״ז-03 כסלו", preview);
            File input = wave(new File(fixture, "new.wav"), 200);
            AudioHasher.Hashes hashes = AudioHasher.hash(input, () -> false);
            store.merge(Collections.singletonList(song));

            String savedUri = storage.save(input, song, hashes, () -> false);
            File saved = new File(Uri.parse(savedUri).getPath());
            assertEquals(new File(root, preview).getCanonicalFile(), saved.getParentFile().getCanonicalFile());
            assertTrue(saved.isFile());
            assertArrayEquals(Files.readAllBytes(input.toPath()), Files.readAllBytes(saved.toPath()));
            assertEquals("downloaded", store.statusForSong(song.id));
            assertTrue(legacyFolder.isDirectory());
            assertArrayEquals(original, Files.readAllBytes(legacyFile.toPath()));
            assertArrayEquals(new String[]{"existing.wav"}, legacyFolder.list());
        } finally {
            if (store != null) store.close();
            deleteFixture(fixture);
        }
    }

    private static File wave(File file, int sample) throws Exception {
        int bytes = 800;
        ByteBuffer data = ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN);
        data.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36 + bytes).put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII));
        data.putInt(16).putShort((short) 1).putShort((short) 1).putInt(8000).putInt(16000).putShort((short) 2).putShort((short) 16);
        data.put("data".getBytes(StandardCharsets.US_ASCII)).putInt(bytes);
        while (data.hasRemaining()) data.putShort((short) sample);
        try (FileOutputStream out = new FileOutputStream(file)) { out.write(data.array()); }
        return file;
    }

    private static void deleteFixture(File file) {
        File[] children = file.listFiles();
        if (children != null) for (File child : children) deleteFixture(child);
        file.delete();
    }
}
