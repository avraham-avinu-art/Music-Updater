package com.musicupdater.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.SystemClock;
import androidx.documentfile.provider.DocumentFile;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.UUID;

/** Publishes a checked library file into the folder explicitly paired with the desktop player. */
final class WindowsPlayback {
    static final String FOLDER = "MusicUpdater-Player";
    private static final String SESSION = "player-session.txt", PREF = "windows_playback";
    private static final String OFFLINE = "פתחו במחשב את Music Updater Player ובחרו את אותה תיקייה משותפת.";
    private final Context context;
    private final SharedPreferences prefs;

    WindowsPlayback(Context context) {
        this.context = context;
        prefs = context.getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    boolean enabled() { return !prefs.getString("tree", "").isEmpty(); }
    void disconnect() { prefs.edit().remove("tree").apply(); }

    void checkFolder(DocumentFile parent) throws IOException { session(exchange(parent)); }

    void connect(DocumentFile parent, String treeUri) throws IOException {
        checkFolder(parent);
        prefs.edit().putString("tree", treeUri).apply();
    }

    private DocumentFile exchange(DocumentFile parent) throws IOException {
        DocumentFile dir = parent == null ? null : FOLDER.equals(parent.getName()) ? parent : parent.findFile(FOLDER);
        if (dir == null || !dir.isDirectory() || !dir.canWrite()) throw new IOException(OFFLINE);
        if ("file".equals(dir.getUri().getScheme())) {
            File base = new File(parent.getUri().getPath()).getCanonicalFile();
            File child = new File(dir.getUri().getPath()).getCanonicalFile();
            if (!child.equals(base) && !base.equals(child.getParentFile())) throw new IOException(OFFLINE);
        }
        return dir;
    }

    private String read(DocumentFile file) throws IOException {
        if (file == null || !file.isFile()) return "";
        try (InputStream in = context.getContentResolver().openInputStream(file.getUri())) {
            if (in == null) return "";
            byte[] data = new byte[128]; int size = 0, n;
            while (size < data.length && (n = in.read(data, size, data.length - size)) > 0) size += n;
            return size == data.length ? "" : new String(data, 0, size, StandardCharsets.US_ASCII).trim();
        }
    }

    private String session(DocumentFile dir) throws IOException {
        String id = read(dir.findFile(SESSION));
        if (!id.matches("[0-9a-f]{32}")) throw new IOException(OFFLINE);
        return id;
    }

    private DocumentFile create(DocumentFile dir, String mime, String name) throws IOException {
        if ("file".equals(dir.getUri().getScheme())) {
            File parent = new File(dir.getUri().getPath()).getCanonicalFile();
            File target = new File(parent, name);
            if (target.createNewFile()) return DocumentFile.fromFile(target);
        } else {
            DocumentFile file = dir.createFile(mime, name);
            if (file != null && name.equals(file.getName())) return file;
            if (file != null) file.delete();
        }
        throw new IOException("התיקייה המשותפת לא הצליחה ליצור את קובץ הניגון");
    }

    void open(Storage storage, Uri source, String mime) throws IOException, InterruptedException {
        String tree = prefs.getString("tree", "");
        DocumentFile parent = "library".equals(tree) ? storage.root() : DocumentFile.fromTreeUri(context, Uri.parse(tree));
        DocumentFile dir = exchange(parent);
        String prefix = "mu-" + session(dir) + "-" + UUID.randomUUID().toString().replace("-", "");
        String extension = extension(source, mime);
        DocumentFile audio = create(dir, "application/octet-stream", prefix + ".bin"), request = null;
        try {
            try (InputStream in = context.getContentResolver().openInputStream(source);
                 OutputStream out = context.getContentResolver().openOutputStream(audio.getUri(), "wt")) {
                if (in == null || out == null) throw new IOException("לא ניתן לקרוא את השיר או לכתוב לתיקייה המשותפת");
                byte[] buffer = new byte[65536]; int count;
                while ((count = in.read(buffer)) != -1) {
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                    out.write(buffer, 0, count);
                }
            }
            request = create(dir, "text/plain", prefix + "." + extension + ".play.txt");
            long end = SystemClock.elapsedRealtime() + 15000;
            do {
                String ack = read(dir.findFile(prefix + ".ack.txt"));
                if ("opened".equals(ack)) return;
                if ("error".equals(ack)) throw new IOException("Windows לא הצליח לפתוח את השיר. בדקו שמוגדר נגן ברירת מחדל לסוג הקובץ");
                Thread.sleep(350);
            } while (SystemClock.elapsedRealtime() < end);
            throw new IOException("לא התקבל אישור פתיחה מנגן Windows. " + OFFLINE);
        } finally {
            if (request != null) request.delete();
            audio.delete();
            DocumentFile ack = dir.findFile(prefix + ".ack.txt");
            if (ack != null) ack.delete();
        }
    }

    private String extension(Uri uri, String mime) throws IOException {
        String name = "";
        try (android.database.Cursor c = context.getContentResolver().query(uri,
                new String[]{android.provider.OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst() && !c.isNull(0)) name = c.getString(0);
        }
        String suffix = name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        if (suffix.matches("mp3|m4a|aac|flac|ogg|opus|wav")) return suffix;
        switch (mime) {
            case "audio/mpeg": return "mp3";
            case "audio/mp4": case "audio/x-m4a": return "m4a";
            case "audio/aac": return "aac";
            case "audio/flac": return "flac";
            case "audio/ogg": return "ogg";
            case "audio/opus": return "opus";
            case "audio/wav": case "audio/x-wav": return "wav";
            default: throw new IOException("סוג קובץ השמע אינו נתמך בפתיחה ב־Windows");
        }
    }
}
