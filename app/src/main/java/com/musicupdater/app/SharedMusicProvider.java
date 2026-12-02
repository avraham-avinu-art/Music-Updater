package com.musicupdater.app;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.ProviderInfo;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.webkit.MimeTypeMap;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/** Read-only, expiring, per-file sharing. No shared-storage root is exposed as a provider path. */
public final class SharedMusicProvider extends ContentProvider {
    static final String PREFERENCES = "shared_music_playback";
    static final String TOKENS_KEY = "tokens";
    private static final long TOKEN_LIFETIME = 24L * 60 * 60 * 1000;
    private static final int MAX_TOKENS = 64;

    @Override public void attachInfo(Context context, ProviderInfo info) {
        if (info.exported || !info.grantUriPermissions) throw new SecurityException("Shared music provider must use temporary URI grants");
        super.attachInfo(context, info);
    }
    @Override public boolean onCreate() { return true; }

    static synchronized Uri uriForFile(Context context, File file) throws IOException {
        File checked = SharedMusicDirectory.requireFile(context, Uri.fromFile(file), false);
        if (!checked.isFile() || !checked.canRead()) throw new UserMessage.Io(AppText.shared_music_provider_uri_for_file);
        long now = System.currentTimeMillis(); String token = UUID.randomUUID().toString();
        JSONArray updated = new JSONArray();
        try {
            updated.put(new JSONObject().put("token", token).put("path", checked.getPath()).put("created", now));
            JSONArray saved = readTokens(context);
            for (int i = 0; i < saved.length() && updated.length() < MAX_TOKENS; i++) {
                JSONObject item = saved.optJSONObject(i);
                if (item != null && validAge(item, now)) updated.put(item);
            }
        } catch (org.json.JSONException impossible) { throw new UserMessage.Io(AppText.shared_music_provider_uri_for_file_2, impossible); }
        if (!context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit().putString(TOKENS_KEY, updated.toString()).commit())
            throw new UserMessage.Io(AppText.shared_music_provider_uri_for_file_2);
        return new Uri.Builder().scheme("content").authority(context.getPackageName() + ".shared-music").appendPath("file").appendPath(token).build();
    }

    private static JSONArray readTokens(Context context) {
        try { return new JSONArray(context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getString(TOKENS_KEY, "[]")); }
        catch (Exception invalid) { return new JSONArray(); }
    }
    private static boolean validAge(JSONObject item, long now) {
        long created = item.optLong("created");
        return created > 0 && created <= now + 60000L && now - created < TOKEN_LIFETIME;
    }
    private File resolve(Uri uri) throws IOException {
        Context context = getContext();
        if (context == null || uri == null || !"content".equals(uri.getScheme())
                || !(context.getPackageName() + ".shared-music").equals(uri.getAuthority()) || uri.getQuery() != null || uri.getFragment() != null)
            throw new FileNotFoundException(AppText.shared_music_provider_file_not_found_exception);
        List<String> parts = uri.getPathSegments();
        if (parts.size() != 2 || !"file".equals(parts.get(0)) || !parts.get(1).matches("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}"))
            throw new FileNotFoundException(AppText.shared_music_provider_file_not_found_exception);
        JSONArray tokens = readTokens(context); long now = System.currentTimeMillis();
        for (int i = 0; i < tokens.length(); i++) {
            JSONObject token = tokens.optJSONObject(i);
            if (token == null || !parts.get(1).equals(token.optString("token")) || !validAge(token, now)) continue;
            File file = SharedMusicDirectory.requireFile(context, Uri.fromFile(new File(token.optString("path"))), false);
            if (file.isFile() && file.canRead()) return file;
        }
        throw new FileNotFoundException(AppText.shared_music_provider_file_not_found_exception_2);
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) throw new FileNotFoundException(AppText.shared_music_provider_file_not_found_exception_3);
        try { return ParcelFileDescriptor.open(resolve(uri), ParcelFileDescriptor.MODE_READ_ONLY); }
        catch (IOException invalid) {
            FileNotFoundException failure = new FileNotFoundException(AppText.shared_music_provider_file_not_found_exception_4);
            failure.initCause(invalid); throw failure;
        }
    }
    @Override public String getType(Uri uri) {
        try {
            String name = resolve(uri).getName(); int dot = name.lastIndexOf('.');
            String mime = dot < 0 ? null : MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substring(dot + 1).toLowerCase(Locale.ROOT));
            return mime == null ? "application/octet-stream" : mime;
        } catch (IOException invalid) { return null; }
    }
    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        try {
            File file = resolve(uri);
            String[] requested = projection == null ? new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE} : projection;
            List<String> columns = new ArrayList<>(); List<Object> values = new ArrayList<>();
            for (String column : requested) {
                if (OpenableColumns.DISPLAY_NAME.equals(column)) { columns.add(column); values.add(file.getName()); }
                else if (OpenableColumns.SIZE.equals(column)) { columns.add(column); values.add(file.length()); }
            }
            MatrixCursor cursor = new MatrixCursor(columns.toArray(new String[0]), 1); cursor.addRow(values); return cursor;
        } catch (IOException invalid) { throw new UserMessage.Input(AppText.shared_music_provider_file_not_found_exception_5, invalid); }
    }
    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException("Read-only music provider"); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) { throw new UnsupportedOperationException("Read-only music provider"); }
    @Override public int delete(Uri uri, String selection, String[] selectionArgs) { throw new UnsupportedOperationException("Read-only music provider"); }
}
