package com.musicupdater.app;

import android.content.Context;
import android.net.Uri;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** The only local-file destinations accepted by the app: its own fixed Music directories. */
final class ManagedMusicDirectory {
    private ManagedMusicDirectory() {}
    static final String DIRECTORY = "Music";

    static File create(Context context) throws IOException {
        IOException failure = null;
        for (File directory : roots(context)) {
            try {
                if (!directory.isDirectory() && !directory.mkdirs()) throw new UserMessage.Io(AppText.managed_music_directory_create);
                if (!directory.isDirectory() || !directory.canRead() || !directory.canWrite())
                    throw new UserMessage.Io(AppText.managed_music_directory_ioexception);
                File probe = File.createTempFile(".mu-access-", ".tmp", directory);
                try {
                    try (FileOutputStream out = new FileOutputStream(probe)) { out.write(1); out.getFD().sync(); }
                    try (FileInputStream in = new FileInputStream(probe)) {
                        if (in.read() != 1) throw new UserMessage.Io(AppText.managed_music_directory_ioexception_2);
                    }
                } finally {
                    if (!probe.delete() && probe.exists()) probe.deleteOnExit();
                }
                return directory;
            } catch (IOException error) { failure = error; }
        }
        throw new UserMessage.Io(AppText.managed_music_directory_ioexception_3, failure);
    }

    static File requireFile(Context context, Uri uri, boolean rootOnly) throws IOException {
        if (uri == null || !"file".equals(uri.getScheme()) || (uri.getAuthority() != null && !uri.getAuthority().isEmpty())
                || uri.getQuery() != null || uri.getFragment() != null || uri.getPath() == null)
            throw new UserMessage.Io(AppText.managed_music_directory_ioexception_4);
        return withinRoots(new File(uri.getPath()), roots(context), rootOnly);
    }

    /** Pure path policy, also exercised with traversal and symlink fixtures in JVM tests. */
    static File withinRoots(File requested, List<File> roots, boolean rootOnly) throws IOException {
        if (!requested.isAbsolute()) throw new UserMessage.Io(AppText.managed_music_directory_within_roots);
        File canonical = requested.getCanonicalFile();
        for (File root : roots) {
            File checkedRoot = root.getCanonicalFile();
            // Roots supplied here have already been canonicalized against the app's base directories.
            if (!checkedRoot.equals(root.getAbsoluteFile())) continue;
            if (canonical.equals(checkedRoot) || (!rootOnly && canonical.toPath().startsWith(checkedRoot.toPath()))) return canonical;
        }
        throw new UserMessage.Io(AppText.managed_music_directory_ioexception_5);
    }

    static File rootUnder(File base) throws IOException {
        File directory = new File(base.getCanonicalFile(), DIRECTORY).getAbsoluteFile();
        if (!directory.getCanonicalFile().equals(directory)) throw new UserMessage.Io(AppText.managed_music_directory_root_under);
        return directory;
    }

    private static List<File> roots(Context context) throws IOException {
        List<File> result = new ArrayList<>();
        try {
            File external = context.getExternalFilesDir(null);
            if (external != null) result.add(rootUnder(external));
        } catch (Exception ignored) { /* Removable/emulated external storage may be unavailable. */ }
        try { result.add(rootUnder(context.getFilesDir())); }
        catch (Exception ignored) { /* The caller reports a useful error if neither fixed root is usable. */ }
        if (result.isEmpty()) throw new UserMessage.Io(AppText.managed_music_directory_roots);
        return result;
    }
}
