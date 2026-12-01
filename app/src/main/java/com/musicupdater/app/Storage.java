package com.musicupdater.app;

import android.content.Context;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import androidx.core.content.FileProvider;
import androidx.documentfile.provider.DocumentFile;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.time.ZoneId;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** SAF, app Music directories and explicitly registered shared-storage destinations. */
public final class Storage {
    private final Context ctx; private final Store store; private final AppSettings settings;
    private final boolean searchDownload;
    public static final String SEARCH_FOLDER = "שירים מחיפוש";
    public Storage(Context ctx, Store store, AppSettings settings) { this(ctx, store, settings, false); }
    public Storage(Context ctx, Store store, AppSettings settings, boolean searchDownload) {
        this.ctx = ctx; this.store = store; this.settings = settings; this.searchDownload = searchDownload;
    }
    public DocumentFile root() throws IOException {
        if (settings.treeUri.isEmpty()) throw new IOException("בחרו תיקיית שמירה בהגדרות");
        DocumentFile root;
        try { root = document(Uri.parse(settings.treeUri), true); }
        catch (Exception e) { throw new IOException("אין גישה לתיקיית השמירה. בחרו אותה מחדש", e); }
        if (root == null || !root.exists() || !root.isDirectory() || !root.canRead() || !root.canWrite())
            throw new IOException("אין הרשאה לקרוא ולשמור בתיקייה. בחרו אותה מחדש");
        return root;
    }
    public boolean exists(String uri) {
        try { DocumentFile f = document(Uri.parse(uri), false); return f != null && f.isFile() && f.exists() && f.canRead(); }
        catch (Exception e) { return false; }
    }
    private DocumentFile document(Uri uri, boolean rootOnly) throws IOException {
        if ("file".equals(uri.getScheme())) return DocumentFile.fromFile(localFile(uri, rootOnly));
        if (!"content".equals(uri.getScheme())) throw new IOException("כתובת הקובץ אינה תקינה");
        if (rootOnly && !android.provider.DocumentsContract.isTreeUri(uri)) throw new IOException("כתובת תיקיית השמירה אינה תקינה");
        return rootOnly ? DocumentFile.fromTreeUri(ctx, uri) : DocumentFile.fromSingleUri(ctx, uri);
    }
    private File localFile(Uri uri, boolean rootOnly) throws IOException {
        try { return ManagedMusicDirectory.requireFile(ctx, uri, rootOnly); }
        catch (IOException notManaged) { return SharedMusicDirectory.requireFile(ctx, uri, rootOnly); }
    }
    /** No file:// URI is ever sent to an external player. */
    public Uri playbackUri(String value) throws IOException {
        Uri uri = Uri.parse(value);
        if (!exists(value)) throw new IOException("הקובץ אינו זמין כרגע בתיקייה");
        if ("file".equals(uri.getScheme())) {
            File managed = null;
            try { managed = ManagedMusicDirectory.requireFile(ctx, uri, false); }
            catch (IOException notManaged) { /* Shared files use a token, never a broad FileProvider root. */ }
            if (managed != null) {
                try { return FileProvider.getUriForFile(ctx, ctx.getPackageName() + ".files", managed); }
                catch (IllegalArgumentException error) { throw new IOException("לא הצלחנו לפתוח את הקובץ בנגן", error); }
            }
            return SharedMusicProvider.uriForFile(ctx, SharedMusicDirectory.requireFile(ctx, uri, false));
        }
        if (!"content".equals(uri.getScheme())) throw new IOException("כתובת הקובץ אינה תקינה");
        return uri;
    }
    public static final class IndexResult { public int checked, hashed, failed; public boolean incomplete; }
    public IndexResult index(BooleanSupplier cancelled, Consumer<String> progress) throws Exception {
        return index(cancelled, progress, false);
    }
    public IndexResult index(BooleanSupplier cancelled, Consumer<String> progress, boolean revealLibrary) throws Exception {
        DocumentFile root = root(); IndexResult result = new IndexResult();
        Set<String> unseen = store.indexedUris(settings.treeUri);
        ArrayDeque<DocumentFile> todo = new ArrayDeque<>(); Set<String> visited = new HashSet<>(); todo.add(root);
        while (!todo.isEmpty()) {
            if (cancelled.getAsBoolean()) throw new InterruptedException("סריקת הספרייה נעצרה");
            DocumentFile dir = todo.removeFirst();
            if ("file".equals(dir.getUri().getScheme())) dir = document(dir.getUri(), false);
            if (!visited.add(dir.getUri().toString())) continue;
            if (visited.size() > 20000 || result.checked > 50000) { result.incomplete = true; break; }
            DocumentFile[] files = dir.listFiles();
            for (DocumentFile file : files) {
                if (cancelled.getAsBoolean()) throw new InterruptedException("סריקת הספרייה נעצרה");
                if ("file".equals(file.getUri().getScheme())) {
                    try { file = document(file.getUri(), false); }
                    catch (IOException outsideRoot) { result.failed++; continue; }
                }
                if (file.isDirectory()) {
                    if (!"MusicUpdater-Player".equals(file.getName()) ||
                            (file.findFile("player-session.txt") == null && file.findFile("Played") == null)) todo.add(file);
                    continue;
                }
                String name = file.getName();
                if (name == null || name.startsWith(".mu-") || !isAudio(name, file.getType())) continue;
                result.checked++;
                if (!file.canRead()) { result.failed++; continue; }
                String uri = file.getUri().toString();
                unseen.remove(uri);
                boolean unchanged = store.indexedUnchanged(uri, file.length(), file.lastModified()) && store.hasSavedFile(uri);
                if (unchanged && store.metadataCurrent(uri)) {
                    if (revealLibrary) store.revealLibraryFile(uri);
                    continue;
                }
                try {
                    if (!unchanged) {
                        AudioHasher.Hashes hashes = hashDocument(file.getUri(), cancelled);
                        store.recordFile(uri, settings.treeUri, name, hashes.size, file.lastModified(), hashes);
                        store.recordExisting(uri, name, hashes); result.hashed++;
                    }
                    // A replaced tagless file must not inherit a previous recording's artist/title.
                    AudioMetadata.Value metadata = metadata(uri, cancelled).fallback(unchanged ? store.savedMetadata(uri) : null);
                    store.recordMetadata(uri, metadata); store.updateExistingMetadata(uri, metadata);
                    if (revealLibrary) store.revealLibraryFile(uri);
                    // Acoustic decoding is lazy: only duration-compatible candidates are analyzed.
                    if (result.checked % 5 == 0) progress.accept("נסרקו " + result.checked + " קובצי שמע בתיקייה");
                } catch (InterruptedException e) { throw e; }
                catch (Exception e) { result.failed++; }
            }
        }
        if (!result.incomplete && result.failed == 0) {
            for (String uri : unseen) {
                if (cancelled.getAsBoolean()) throw new InterruptedException("סריקת הספרייה נעצרה");
                if (confirmedMissing(Uri.parse(uri))) store.forgetUnavailableFile(uri);
            }
        }
        return result;
    }

    private boolean confirmedMissing(Uri uri) {
        try {
            if ("file".equals(uri.getScheme())) return java.nio.file.Files.notExists(localFile(uri, false).toPath());
            // A null cursor or denied permission can mean an offline provider. Only
            // a successful lookup with no matching document establishes absence.
            try (android.database.Cursor result = ctx.getContentResolver().query(uri,
                    new String[]{android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID}, null, null, null)) {
                return result != null && !result.moveToFirst();
            }
        } catch (IOException | RuntimeException unavailable) {
            return false;
        }
    }

    public boolean unchanged(Store.AudioFile indexed) {
        if (indexed == null) return false;
        try {
            DocumentFile current = document(Uri.parse(indexed.uri), false);
            return current != null && current.isFile() && current.canRead() && current.length() == indexed.size
                    && (indexed.modified <= 0 || current.lastModified() == indexed.modified);
        } catch (Exception unavailable) { return false; }
    }
    public AudioMetadata.Value metadata(String value, BooleanSupplier cancelled) throws Exception {
        Uri uri = Uri.parse(value); DocumentFile checked = document(uri, false);
        if (checked == null || !checked.isFile()) throw new IOException("הקובץ אינו זמין לבדיקה");
        return "file".equals(uri.getScheme()) ? AudioMetadata.read(localFile(uri, false), cancelled) : AudioMetadata.read(ctx, uri, cancelled);
    }
    public AcousticFingerprint.Result fingerprint(String value, BooleanSupplier cancelled) throws Exception {
        Uri uri = Uri.parse(value); DocumentFile checked = document(uri, false);
        if (checked == null || !checked.isFile()) throw new IOException("הקובץ אינו זמין לבדיקה");
        return "file".equals(uri.getScheme()) ? AcousticFingerprint.read(localFile(uri, false), cancelled) : AcousticFingerprint.read(ctx, uri, cancelled);
    }
    private AudioHasher.Hashes hashDocument(Uri uri, BooleanSupplier cancelled) throws Exception {
        if ("file".equals(uri.getScheme())) return AudioHasher.hash(localFile(uri, false), cancelled);
        if (!"content".equals(uri.getScheme())) throw new IOException("כתובת הקובץ אינה תקינה");
        try {
            ParcelFileDescriptor fd = ctx.getContentResolver().openFileDescriptor(uri, "r");
            if (fd == null) throw new IOException("לא הצלחנו לפתוח את הקובץ");
            try (ParcelFileDescriptor.AutoCloseInputStream input = new ParcelFileDescriptor.AutoCloseInputStream(fd)) { return AudioHasher.hash(input.getChannel(), cancelled); }
        } catch (InterruptedException e) { throw e; }
        catch (Exception noSeek) {
            try (InputStream in = ctx.getContentResolver().openInputStream(uri)) {
                if (in == null) throw new IOException("לא הצלחנו לקרוא את הקובץ", noSeek);
                return AudioHasher.hashStream(in, cancelled);
            }
        }
    }
    private static boolean isAudio(String name, String mime) {
        return (mime != null && mime.startsWith("audio/")) || name.toLowerCase(Locale.ROOT).matches(".*\\.(mp3|m4a|aac|flac|ogg|opus|wav)$");
    }
    public String monthFolder(long date) {
        return monthFolder(settings.folderMode, date, ZoneId.systemDefault());
    }
    /** UI examples and new files share this formatter; existing folders are never renamed or moved. */
    static String monthFolder(String mode, long date, ZoneId zone) {
        if ("none".equals(mode)) return "";
        if (date <= 0) return "ללא תאריך";
        if ("hebrew".equals(mode)) {
            // java.util normalizes fixed offsets to an ICU-supported ID, e.g. GMT+03:00.
            android.icu.util.TimeZone calendarZone = android.icu.util.TimeZone.getTimeZone(java.util.TimeZone.getTimeZone(zone).getID());
            android.icu.util.HebrewCalendar cal = new android.icu.util.HebrewCalendar(calendarZone, Locale.ROOT);
            cal.setTimeInMillis(date);
            int year = cal.get(android.icu.util.Calendar.YEAR), month = cal.get(android.icu.util.Calendar.MONTH);
            String[] names = {"תשרי","חשוון","כסלו","טבת","שבט","אדר א","אדר","ניסן","אייר","סיוון","תמוז","אב","אלול"};
            if (month == 6 && isHebrewLeapYear(year)) names[6] = "אדר ב";
            return names[month] + " " + HebrewYearFormatter.format(year);
        }
        return CoreRules.gregorianMonth(date, zone);
    }
    static JSONObject folderExamples(long date, ZoneId zone) {
        JSONObject examples = new JSONObject();
        try {
            for (String mode : new String[]{"none", "gregorian", "hebrew"}) examples.put(mode, monthFolder(mode, date, zone));
        } catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
        return examples;
    }
    static boolean isHebrewLeapYear(int year) { return ((7 * year + 1) % 19) < 7; }
    public String save(File source, Song song, AudioHasher.Hashes hashes, BooleanSupplier cancelled) throws Exception {
        return save(source, song, hashes, cancelled, null, null);
    }
    public String save(File source, Song song, AudioHasher.Hashes hashes, BooleanSupplier cancelled,
                       AudioMetadata.Value metadata, AcousticFingerprint.Result acoustic) throws Exception {
        DocumentFile folder = root(); String month = searchDownload ? "" : monthFolder(song.date);
        if (searchDownload) folder = directory(folder, SEARCH_FOLDER, "לא הצלחנו ליצור את תיקיית השירים מחיפוש");
        AlbumGrouping.Group album = settings.driveAlbums ? AlbumGrouping.identify(song, metadata) : new AlbumGrouping.Group("", "");
        String albumScope = settings.treeUri + (searchDownload ? "\u0000search" : "");
        String albumKey = album.present() ? AlbumGrouping.stateKey(albumScope, album) : "", albumName = album.name;
        if (album.present()) {
            try {
                JSONObject previous = new JSONObject(store.readState(albumKey, "{}"));
                String oldMonth = previous.optString("month"), oldName = previous.optString("name");
                if (previous.has("month") && (!searchDownload || oldMonth.isEmpty())
                        && AlbumGrouping.safePart(oldMonth, true) && AlbumGrouping.safePart(oldName, false)) {
                    month = oldMonth; albumName = oldName;
                }
            } catch (org.json.JSONException invalidMapping) { /* Recreate a safe mapping from the current source metadata. */ }
        }
        if (!month.isEmpty()) folder = directory(folder, month, "לא הצלחנו ליצור את תיקיית החודש");
        if (album.present()) folder = directory(folder, albumName, "לא הצלחנו ליצור את תיקיית האלבום");
        String stem = CoreRules.safeName(song.title.replaceAll("(?i)\\.(mp3|m4a|aac|flac|ogg|opus|wav)$", ""));
        String name = stem + hashes.extension;
        if (folder.findFile(name) != null) name = stem + " [" + hashes.fullSha256.substring(0, 10) + "]" + hashes.extension;
        // A content collision with a different existing file never overwrites it.
        for (int n = 2; folder.findFile(name) != null; n++) name = stem + " [" + hashes.fullSha256.substring(0, 10) + "-" + n + "]" + hashes.extension;
        DocumentFile dest = folder.createFile(hashes.mime, ".mu-" + UUID.randomUUID() + ".part");
        if (dest == null) throw new IOException("לא הצלחנו ליצור קובץ בתיקיית השמירה");
        if ("file".equals(dest.getUri().getScheme())) dest = document(dest.getUri(), false);
        String pendingUri = dest.getUri().toString(); store.pending(pendingUri, song.id, settings.treeUri, source.length());
        boolean saved = false;
        try {
            try (InputStream in = new FileInputStream(source); OutputStream out = output(dest.getUri())) {
                if (out == null) throw new IOException("לא הצלחנו לכתוב לתיקיית השמירה");
                byte[] buffer = new byte[65536]; int n;
                while ((n = in.read(buffer)) != -1) { if (cancelled.getAsBoolean()) throw new InterruptedException("ההורדה נעצרה"); out.write(buffer, 0, n); }
                out.flush();
            }
            if (dest.length() != source.length()) throw new IOException("הקובץ לא נשמר במלואו. ייתכן שאין די מקום פנוי");
            if (cancelled.getAsBoolean()) throw new InterruptedException("ההורדה נעצרה");
            if ("file".equals(dest.getUri().getScheme())) {
                File temporary = localFile(dest.getUri(), false);
                File target = localFile(Uri.fromFile(new File(temporary.getParentFile(), name)), false);
                // No REPLACE_EXISTING: a file created after our name check must never be overwritten.
                java.nio.file.Files.move(temporary.toPath(), target.toPath());
                dest = DocumentFile.fromFile(target);
            } else if (!dest.renameTo(name)) {
                // Some Android providers move the file, then fail while looking up metadata
                // using its old document ID. Recover only the exact expected bytes.
                DocumentFile recovered = !dest.exists() ? folder.findFile(name) : null;
                if (recovered == null || !recovered.isFile() || recovered.length() != source.length()
                        || !hashes.fullSha256.equals(hashDocument(recovered.getUri(), cancelled).fullSha256))
                    throw new IOException("לא הצלחנו להשלים את שמירת הקובץ. בחרו תיקייה מקומית או את תיקיית האפליקציה");
                dest = recovered;
            }
            String uri = dest.getUri().toString();
            store.recordFile(uri, settings.treeUri, name, hashes.size, dest.lastModified(), hashes);
            if (metadata != null) store.recordMetadata(uri, metadata);
            if (acoustic != null) store.recordFingerprint(uri, acoustic);
            if (album.present()) store.state(albumKey, new JSONObject().put("month", month).put("name", albumName).toString());
            store.complete(song, uri, false); saved = true;
            // Completion is the commit point. A later cleanup failure must never delete
            // a successfully committed file or its durable download-history evidence.
            // The completion transaction already removed all pending rows for this song.
            return uri;
        } finally {
            if (!saved) {
                try {
                    DocumentFile checked = document(dest.getUri(), false);
                    if (checked.delete() || !checked.exists()) store.removePending(pendingUri);
                } catch (IOException unavailable) { /* Retain pending state until access is restored. */ }
            }
        }
    }
    private DocumentFile directory(DocumentFile parent, String name, String error) throws IOException {
        if (!AlbumGrouping.safePart(name, false)) throw new IOException(error);
        DocumentFile child = parent.findFile(name);
        if (child == null) child = parent.createDirectory(name);
        if (child != null && "file".equals(child.getUri().getScheme())) child = document(child.getUri(), false);
        if (child == null || !child.isDirectory() || !child.canWrite()) throw new IOException(error);
        return child;
    }
    private OutputStream output(Uri uri) throws IOException {
        if ("file".equals(uri.getScheme())) return new FileOutputStream(localFile(uri, false));
        if (!"content".equals(uri.getScheme())) throw new IOException("כתובת הקובץ אינה תקינה");
        return ctx.getContentResolver().openOutputStream(uri, "wt");
    }
    /** Only incomplete documents created by this app are eligible for cleanup. */
    public void cleanPending() {
        JSONArray rows = store.pendingFiles();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i); if (row == null) continue;
            String uri = row.optString("uri");
            try {
                DocumentFile f = document(Uri.parse(uri), false);
                if (f == null || !f.exists()) { store.removePending(uri); continue; }
                String name = f.getName();
                if (name != null && name.startsWith(".mu-") && f.delete()) store.removePending(uri);
            } catch (Exception ignored) { /* Permission can be restored by selecting the folder again. */ }
        }
    }
}
