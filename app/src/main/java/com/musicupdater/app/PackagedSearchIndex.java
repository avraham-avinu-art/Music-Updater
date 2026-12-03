package com.musicupdater.app;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.zip.GZIPInputStream;
import org.json.JSONObject;

/** The snapshot stores compact source metadata; the live adapters own file identity and audio validation. */
final class PackagedSearchIndex implements AutoCloseable {
    private final SQLiteDatabase db;
    PackagedSearchIndex(Context context) throws IOException {
        File file = copyAsset(context, "history-index-20261203.db", true);
        db = SQLiteDatabase.openDatabase(file.getPath(), null, SQLiteDatabase.OPEN_READONLY);
    }
    List<YearMonth> completeMonths(String source) {
        List<YearMonth> months = new ArrayList<>();
        try (Cursor cursor = db.rawQuery("SELECT month FROM complete WHERE source=? ORDER BY month", new String[]{source})) {
            while (cursor.moveToNext()) months.add(YearMonth.parse(cursor.getString(0)));
        }
        return months;
    }
    static void readBot(Context context, BooleanSupplier cancelled, Consumer<Song> accept) throws Exception {
        File file = copyAsset(context, "bot-search-20261203.db", false);
        try (SQLiteDatabase database = SQLiteDatabase.openDatabase(file.getPath(), null, SQLiteDatabase.OPEN_READONLY);
             Cursor rows = database.rawQuery("SELECT item FROM bot ORDER BY rowid", null)) {
            while (rows.moveToNext()) {
                NetClient.checkCancelled(cancelled);
                Song song = SourceRepository.botSong(new JSONObject(rows.getString(0)));
                if (song != null) accept.accept(song);
            }
        }
    }
    private static synchronized File copyAsset(Context context, String name, boolean gzip) throws IOException {
        File file = new File(context.getCacheDir(), name);
        if (!file.isFile()) {
            File temp = File.createTempFile("history-index-", ".tmp", context.getCacheDir());
            try (InputStream raw = context.getAssets().open(name + (gzip ? ".gz" : ""));
                 InputStream in = gzip ? new GZIPInputStream(raw) : raw;
                 java.io.FileOutputStream out = new java.io.FileOutputStream(temp)) {
                byte[] buffer = new byte[32768];
                int n;
                while ((n = in.read(buffer)) != -1) out.write(buffer, 0, n);
            } catch (IOException e) { temp.delete(); throw e; }
            if (!temp.renameTo(file)) { temp.delete(); throw new IOException("Cannot install packaged catalog"); }
        }
        return file;
    }
    boolean covers(String source, YearMonth first, YearMonth last) {
        if (last.isAfter(YearMonth.of(2026,11))) return false;
        if ("shmil".equals(source)) return true;
        long expected = java.time.temporal.ChronoUnit.MONTHS.between(first,last) + 1;
        try (Cursor cursor = db.rawQuery("SELECT count(*) FROM complete WHERE source=? AND month BETWEEN ? AND ?",
                new String[]{source,first.toString(),last.toString()})) {
            return cursor.moveToFirst() && cursor.getLong(0) == expected;
        }
    }
    void read(String source, String query, YearMonth first, YearMonth last, BooleanSupplier cancelled,
              Consumer<Song> accept, BooleanSupplier full) throws Exception {
        List<String> args = new ArrayList<>();
        args.add(source);
        StringBuilder sql = new StringBuilder("SELECT payload FROM records WHERE source=?");
        if (first != null) {
            sql.append(" AND month BETWEEN ? AND ?");
            // Include adjacent publication months for timezone-boundary posts.
            args.add(first.minusMonths(1).toString()); args.add(last.plusMonths(1).toString());
        }
        if (!query.isEmpty()) {
            for (String word : SongSearch.normalize(query).split(" +")) {
                sql.append(" AND instr(words,?)>0"); args.add(word);
            }
        }
        sql.append(" ORDER BY month DESC,rowid DESC");
        try (Cursor rows = db.rawQuery(sql.toString(),args.toArray(new String[0]))) {
            while (!full.getAsBoolean() && rows.moveToNext()) {
                NetClient.checkCancelled(cancelled);
                String payload = rows.getString(0);
                if ("shmil".equals(source)) {
                    Song song = MusicShmil.song(new JSONObject(payload));
                    if (song != null) accept.accept(song);
                } else {
                    List<Song> songs = "news".equals(source)
                            ? SourceRepository.parseNews(payload,"https://newsmusic.blogspot.com/")
                            : SourceRepository.parseNigun(payload,"https://nigun.pages.dev/");
                    for (Song song : songs) accept.accept(song);
                }
            }
        }
    }
    public void close() { db.close(); }
}
