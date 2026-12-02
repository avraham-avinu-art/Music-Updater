package com.musicupdater.app;

import android.Manifest;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

/** Native-only registration of user-selected directories on Android-visible shared storage. */
final class SharedMusicDirectory {
    static final String PREFERENCES = "shared_music_destinations";
    static final String ROOTS_KEY = "selected_roots";
    private static final int MAX_SELECTED_ROOTS = 32;
    private SharedMusicDirectory() {}

    /** path is the name used for every I/O operation; target is only a containment/identity value. */
    private static final class Root {
        final File path, target;
        Root(File path, File target) { this.path = path; this.target = target; }
        File validate(File requested, boolean exact) throws IOException {
            return SharedPathPolicy.requireMappedWithin(requested, path, target, exact);
        }
    }
    private static final class Grant {
        final Root selected, volume;
        Grant(Root selected, Root volume) { this.selected = selected; this.volume = volume; }
        JSONObject json() throws org.json.JSONException {
            JSONObject item = new JSONObject().put("path", selected.path.getPath()).put("target", selected.target.getPath());
            if (volume != null) item.put("volume", volume.path.getPath()).put("volumeTarget", volume.target.getPath());
            return item;
        }
    }

    static boolean hasAccess(Context context) {
        try {
            if (Build.VERSION.SDK_INT >= 30) return Environment.isExternalStorageManager();
            return context.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
                    && context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
        } catch (RuntimeException denied) { return false; }
    }

    static List<File> roots(Context context) { return paths(discovered(context)); }

    /** Only actual PC volumes reported by Gesher's StorageManager, never guessed /mnt drive aliases. */
    static List<File> pcRoots(Context context) {
        List<File> result = new ArrayList<>();
        if (!RuntimePlatform.isGesher()) return result;
        for (Root root : volumeRoots(context)) if (SharedPathPolicy.isPcVolumeRoot(root.path)) result.add(root.path);
        return result;
    }

    static List<File> sharedRoots(Context context) {
        return RuntimePlatform.isGesher() ? pcRoots(context) : paths(emulatorRoots());
    }

    private static List<File> paths(List<Root> roots) {
        List<File> result = new ArrayList<>(); for (Root root : roots) result.add(root.path); return result;
    }
    private static List<Root> discovered(Context context) {
        LinkedHashMap<String, Root> result = new LinkedHashMap<>();
        for (Root root : volumeRoots(context)) result.put(root.path.getPath(), root);
        if (!RuntimePlatform.isGesher()) for (Root root : emulatorRoots()) result.put(root.path.getPath(), root);
        return new ArrayList<>(result.values());
    }
    private static List<Root> emulatorRoots() {
        LinkedHashMap<String, Root> result = new LinkedHashMap<>();
        for (String path : new String[]{"/mnt/shared", "/mnt/windows", "/mnt/hgfs", "/sdcard/windows/BstSharedFolder",
                "/sdcard/windows", "/storage/emulated/0/windows/BstSharedFolder", "/storage/emulated/0/windows",
                "/sdcard/SharedFolder", "/mnt/sdcard/SharedFolder"}) addRoot(result, new File(path), false, false);
        return new ArrayList<>(result.values());
    }

    private static List<Root> volumeRoots(Context context) {
        LinkedHashMap<String, Root> roots = new LinkedHashMap<>();
        boolean gesher = RuntimePlatform.isGesher();
        try { addRoot(roots, Environment.getExternalStorageDirectory(), gesher, false); } catch (RuntimeException ignored) { }
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                StorageManager manager = (StorageManager) context.getSystemService(Context.STORAGE_SERVICE);
                if (manager != null) for (StorageVolume volume : manager.getStorageVolumes()) {
                    File directory = volume.getDirectory();
                    if (gesher && SharedPathPolicy.isPcVolumeRoot(directory)) {
                        // Keep the policy-qualified spelling even when realpath names a host target.
                        if (directory.getName().equals(volume.getUuid())) addRoot(roots, directory, true, true);
                    } else addRoot(roots, directory, gesher, false);
                }
            } catch (RuntimeException ignored) { /* The reported primary directory remains available. */ }
        }
        // Gesher forbids getExternalFilesDirs' Android/data creation on PC volumes.
        // Its SDK 36 volume list already supplies supported roots without that I/O.
        if (!gesher) try {
            File[] appDirectories = context.getExternalFilesDirs(null);
            if (appDirectories != null) for (File directory : appDirectories) {
                if (directory == null) continue;
                File packageDirectory = directory.getParentFile();
                File data = packageDirectory == null ? null : packageDirectory.getParentFile();
                File android = data == null ? null : data.getParentFile();
                if ("files".equals(directory.getName()) && packageDirectory != null
                        && context.getPackageName().equals(packageDirectory.getName()) && data != null && "data".equals(data.getName())
                        && android != null && "Android".equals(android.getName())) addRoot(roots, android.getParentFile(), false, false);
            }
        } catch (RuntimeException ignored) { }
        return new ArrayList<>(roots.values());
    }

    private static void addRoot(LinkedHashMap<String, Root> roots, File candidate, boolean reportedGesherRoot, boolean keepVirtualName) {
        if (candidate == null) return;
        try {
            File target = candidate.getCanonicalFile();
            File path = keepVirtualName ? candidate.getAbsoluteFile().toPath().normalize().toFile() : target;
            String canonical = target.getPath();
            boolean storagePath = canonical.startsWith("/storage/") || canonical.startsWith("/mnt/")
                    || canonical.equals("/sdcard") || canonical.startsWith("/sdcard/");
            boolean mappedHostRoot = keepVirtualName && SharedPathPolicy.isPcVolumeRoot(path) && "/".equals(canonical);
            if ((storagePath || reportedGesherRoot) && !SharedPathPolicy.isProtected(path) && (!SharedPathPolicy.isProtected(target) || mappedHostRoot)
                    && path.isDirectory() && path.canRead()) roots.put(path.getPath(), new Root(path, target));
        } catch (IOException | SecurityException ignored) { }
    }

    private static Root containing(File requested, List<Root> roots) throws IOException {
        for (Root root : roots) {
            try { root.validate(requested, false); return root; }
            catch (IOException outside) { /* A different currently exposed root may contain it. */ }
        }
        throw new UserMessage.Io(AppText.shared_music_directory_ioexception);
    }
    static File requireBrowsable(Context context, File directory) throws IOException {
        requireAccess(context);
        Root volume = containing(directory, discovered(context));
        File checked = volume.validate(directory, false);
        // A prospective child is allowed so the native browser can validate before mkdir.
        if (checked.exists() && (!checked.isDirectory() || !checked.canRead()))
            throw new UserMessage.Io(AppText.shared_music_directory_ioexception_2);
        return checked;
    }

    static File select(Context context, File directory) throws IOException {
        File checked = requireBrowsable(context, directory);
        if (!checked.isDirectory()) throw new UserMessage.Io(AppText.shared_music_directory_select);
        for (Root volume : volumeRoots(context)) if (checked.equals(volume.path))
            throw new UserMessage.Io(AppText.shared_music_directory_ioexception_3);
        if (!checked.canWrite()) throw new UserMessage.Io(AppText.shared_music_directory_ioexception_4);
        Root volume = containing(checked, discovered(context));
        Root selected = new Root(checked, checked.getCanonicalFile());
        File probe = null;
        try {
            probe = File.createTempFile(".mu-access-", ".tmp", checked);
            selected.validate(probe, false);
            try (FileOutputStream output = new FileOutputStream(probe)) { output.write(1); output.flush(); }
            try (FileInputStream input = new FileInputStream(probe)) {
                if (input.read() != 1) throw new UserMessage.Io(AppText.shared_music_directory_ioexception_5);
            }
        } catch (IOException | SecurityException denied) {
            throw new UserMessage.Io(AppText.shared_music_directory_ioexception_6, denied);
        } finally {
            if (probe != null) try { File own = selected.validate(probe, false); if (own.exists()) own.delete(); }
            catch (IOException changed) { /* Never follow a changed mount or link to clean a probe. */ }
        }
        requireAccess(context);
        Grant grant = new Grant(selected, volume);
        File confirmed = validateGrant(grant, checked, true, discovered(context));
        if (!confirmed.isDirectory() || !confirmed.canWrite()) throw new UserMessage.Io(AppText.shared_music_directory_require_access);
        register(context, grant);
        return confirmed;
    }

    static File requireFile(Context context, Uri uri, boolean rootOnly) throws IOException {
        requireAccess(context);
        if (uri == null || !"file".equals(uri.getScheme()) || (uri.getAuthority() != null && !uri.getAuthority().isEmpty())
                || uri.getQuery() != null || uri.getFragment() != null || uri.getPath() == null)
            throw new UserMessage.Io(AppText.shared_music_directory_ioexception_7);
        File requested = new File(uri.getPath()); List<Root> current = discovered(context);
        for (Grant grant : selectedRoots(context)) {
            try { return validateGrant(grant, requested, rootOnly, current); }
            catch (IOException outside) { /* Another explicit selection may contain this file. */ }
        }
        throw new UserMessage.Io(AppText.shared_music_directory_ioexception_8);
    }
    private static File validateGrant(Grant grant, File requested, boolean rootOnly, List<Root> current) throws IOException {
        File checked = grant.selected.validate(requested, rootOnly);
        if (grant.volume == null) { containing(checked, current).validate(checked, false); return checked; }
        for (Root volume : current) {
            if (volume.path.equals(grant.volume.path) && volume.target.equals(grant.volume.target)) {
                grant.volume.validate(checked, false); return checked;
            }
        }
        throw new UserMessage.Io(AppText.shared_music_directory_ioexception_9);
    }

    private static void requireAccess(Context context) throws IOException {
        if (!hasAccess(context)) throw new UserMessage.Io(AppText.shared_music_directory_require_access_2);
    }
    private static List<Grant> selectedRoots(Context context) {
        List<Grant> result = new ArrayList<>();
        try {
            JSONArray saved = new JSONArray(context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getString(ROOTS_KEY, "[]"));
            for (int i = 0; i < saved.length() && i < MAX_SELECTED_ROOTS; i++) {
                Object value = saved.opt(i);
                if (value instanceof String && !((String) value).isEmpty()) {
                    File previous = new File((String) value);
                    result.add(new Grant(new Root(previous, previous), null)); // Original canonical Android registry.
                } else if (value instanceof JSONObject) {
                    JSONObject item = (JSONObject) value;
                    if (!item.has("path") || !item.has("target")) continue;
                    Root selected = new Root(new File(item.getString("path")), new File(item.getString("target")));
                    Root volume = item.has("volume") && item.has("volumeTarget")
                            ? new Root(new File(item.getString("volume")), new File(item.getString("volumeTarget"))) : null;
                    result.add(new Grant(selected, volume));
                }
            }
        } catch (Exception ignored) { /* An invalid registry never grants an additional path. */ }
        return result;
    }
    private static synchronized void register(Context context, Grant grant) throws IOException {
        JSONArray updated = new JSONArray();
        try {
            updated.put(grant.json());
            for (Grant previous : selectedRoots(context)) {
                if (updated.length() >= MAX_SELECTED_ROOTS) break;
                if (!previous.selected.path.equals(grant.selected.path)) updated.put(previous.json());
            }
        } catch (org.json.JSONException invalid) { throw new UserMessage.Io(AppText.shared_music_directory_register, invalid); }
        SharedPreferences preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE);
        if (!preferences.edit().putString(ROOTS_KEY, updated.toString()).commit()) throw new UserMessage.Io(AppText.shared_music_directory_register);
    }
}
