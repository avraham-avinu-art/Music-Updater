package com.musicupdater.app;

import android.content.Context;
import android.content.Intent;
import android.content.UriPermission;
import android.net.Uri;
import android.provider.DocumentsContract;
import androidx.documentfile.provider.DocumentFile;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.UUID;

/** System picker launch/result boundary; cancellation is handled by the Activity without changing storage. */
final class FolderPicker {
    private static final int READ_WRITE = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
    private FolderPicker() {}
    interface Launcher { void launch(Intent intent); }

    static boolean launch(Launcher launcher) {
        return launch(launcher, null);
    }

    static boolean launch(Launcher launcher, Uri previousTree) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                .addFlags(READ_WRITE | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
        if (previousTree != null && "content".equals(previousTree.getScheme()) && DocumentsContract.isTreeUri(previousTree))
            intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, previousTree);
        try { launcher.launch(intent); return true; }
        catch (RuntimeException unavailable) {
            // Includes absent/disabled handlers, SecurityException and broken OEM/emulator launchers.
            android.util.Log.w("MusicUpdater", "Folder picker could not start", unavailable);
            return false;
        }
    }

    static DocumentFile persistAndValidate(Context context, Uri uri, int returnedFlags) throws IOException {
        if (uri == null || !"content".equals(uri.getScheme()) || !DocumentsContract.isTreeUri(uri))
            throw new IOException("הבורר לא החזיר תיקייה שאפשר להשתמש בה");
        boolean alreadyGranted = hasPersistedReadWrite(context, uri);
        boolean newGrant = false;
        try {
            if (!alreadyGranted) {
                if ((returnedFlags & READ_WRITE) != READ_WRITE) throw new IOException("לא התקבלה הרשאה לקרוא ולשמור בתיקייה");
                context.getContentResolver().takePersistableUriPermission(uri, READ_WRITE);
                newGrant = true;
            }
            if (!hasPersistedReadWrite(context, uri)) throw new IOException("הבורר לא שמר הרשאה לתיקייה להמשך השימוש");
            DocumentFile tree = DocumentFile.fromTreeUri(context, uri);
            if (tree == null || !tree.exists() || !tree.isDirectory() || !tree.canRead() || !tree.canWrite())
                throw new IOException("לא הצלחנו לקרוא ולשמור בתיקייה שבחרתם");
            checkWrite(context, tree);
            return tree;
        } catch (Exception error) {
            if (newGrant) {
                try { context.getContentResolver().releasePersistableUriPermission(uri, READ_WRITE); }
                catch (Exception ignored) { /* Never disturb an older working grant. */ }
            }
            if (error instanceof IOException) throw (IOException) error;
            throw new IOException("לא הצלחנו לשמור הרשאה לתיקייה. אפשר לבחור תיקייה אחרת או להשתמש בתיקיית האפליקציה", error);
        }
    }

    private static boolean hasPersistedReadWrite(Context context, Uri uri) {
        for (UriPermission permission : context.getContentResolver().getPersistedUriPermissions()) {
            if (permission.getUri().equals(uri) && permission.isReadPermission() && permission.isWritePermission()) return true;
        }
        return false;
    }

    private static void checkWrite(Context context, DocumentFile tree) throws IOException {
        DocumentFile probe = null;
        try {
            probe = tree.createFile("application/octet-stream", ".mu-access-" + UUID.randomUUID() + ".tmp");
            if (probe == null) throw new IOException("לא הצלחנו לשמור קובץ בתיקייה שבחרתם");
            try (OutputStream out = context.getContentResolver().openOutputStream(probe.getUri(), "wt")) {
                if (out == null) throw new IOException("לא הצלחנו לכתוב לתיקייה שבחרתם");
                out.write(1); out.flush();
            }
            try (InputStream in = context.getContentResolver().openInputStream(probe.getUri())) {
                if (in == null || in.read() != 1) throw new IOException("לא הצלחנו לקרוא קובץ מהתיקייה שבחרתם");
            }
        } finally {
            if (probe != null) {
                try { probe.delete(); } catch (Exception ignored) { /* Only our one-byte temporary probe is touched. */ }
            }
        }
    }
}
