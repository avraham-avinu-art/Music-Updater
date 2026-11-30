package com.musicupdater.app;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.database.DatabaseErrorHandler;
import android.database.sqlite.SQLiteDatabase;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/** Owns only a unique cache tree and uniquely named preferences; never uses Store.get(). */
final class StoreTestFixture implements AutoCloseable {
    final File directory;
    final Context context;
    private final Context target;
    private final Set<String> preferenceNames = new HashSet<>();
    private Store store;

    StoreTestFixture(String prefix) throws IOException {
        target = InstrumentationRegistry.getInstrumentation().getTargetContext();
        String identity = prefix + "-" + UUID.randomUUID();
        directory = new File(target.getCacheDir(), identity);
        if (!directory.mkdirs()) throw new IOException("Could not create isolated fixture directory");
        context = new ContextWrapper(target) {
            @Override public Context getApplicationContext() { return this; }
            @Override public File getDatabasePath(String name) { return new File(directory, name); }
            @Override public SQLiteDatabase openOrCreateDatabase(String name, int mode, SQLiteDatabase.CursorFactory factory) {
                return SQLiteDatabase.openDatabase(getDatabasePath(name).getPath(), factory, SQLiteDatabase.CREATE_IF_NECESSARY);
            }
            @Override public SQLiteDatabase openOrCreateDatabase(String name, int mode, SQLiteDatabase.CursorFactory factory, DatabaseErrorHandler handler) {
                return SQLiteDatabase.openDatabase(getDatabasePath(name).getPath(), factory, SQLiteDatabase.CREATE_IF_NECESSARY, handler);
            }
            @Override public boolean deleteDatabase(String name) { return SQLiteDatabase.deleteDatabase(getDatabasePath(name)); }
            @Override public SharedPreferences getSharedPreferences(String name, int mode) {
                String isolated = identity + "-" + name;
                preferenceNames.add(isolated);
                return target.getSharedPreferences(isolated, mode);
            }
        };
    }

    Store open() throws Exception {
        if (store != null) store.close();
        Constructor<Store> constructor = Store.class.getDeclaredConstructor(Context.class);
        constructor.setAccessible(true);
        store = constructor.newInstance(context);
        store.getWritableDatabase();
        return store;
    }

    @Override public void close() {
        if (store != null) store.close();
        context.deleteDatabase("music-updater.db");
        for (String name : preferenceNames) target.deleteSharedPreferences(name);
        deleteOwned(directory);
    }

    private static void deleteOwned(File file) {
        File[] children = file.listFiles();
        if (children != null) for (File child : children) deleteOwned(child);
        file.delete();
    }
}
