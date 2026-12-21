package com.musicupdater.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.os.Environment;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/** A real directory browser that does not depend on DocumentsUI or an external file manager. */
final class LocalFolderPicker {
    private final Activity activity;
    private final boolean sharedOnly;
    private final Consumer<File> selected;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final List<File> entries = new ArrayList<>();
    private AlertDialog dialog, createDialog;
    private TextView path, status;
    private Button locations, up;
    private ListView list;
    private File current;
    private boolean closed, busy;
    private int generation, maxListHeight;

    static LocalFolderPicker show(Activity activity, boolean sharedOnly, Consumer<File> selected) {
        LocalFolderPicker picker = new LocalFolderPicker(activity, sharedOnly, selected);
        picker.show(); return picker;
    }

    private LocalFolderPicker(Activity activity, boolean sharedOnly, Consumer<File> selected) {
        this.activity = activity; this.sharedOnly = sharedOnly; this.selected = selected;
    }

    private int dp(int value) { return Math.round(value * activity.getResources().getDisplayMetrics().density); }

    private TextView label(int size) {
        TextView view = new TextView(activity);
        view.setTextSize(size); view.setGravity(Gravity.START);
        view.setPadding(0, dp(5), 0, dp(5));
        return view;
    }

    private void show() {
        LinearLayout content = new LinearLayout(activity);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(14), dp(2), dp(14), dp(4));
        content.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);

        TextView hint = label(15);
        hint.setText(sharedOnly ? (RuntimePlatform.isGesher() ? AppText.local_folder_picker_show : AppText.local_folder_picker_show_2) : AppText.local_folder_picker_show_3);
        content.addView(hint);
        path = label(13); path.setTextDirection(View.TEXT_DIRECTION_LTR);
        path.setGravity(Gravity.START); path.setMaxLines(2); path.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        path.setTextIsSelectable(true);
        content.addView(path);

        LinearLayout navigation = new LinearLayout(activity);
        navigation.setOrientation(LinearLayout.HORIZONTAL);
        navigation.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        locations = new Button(activity); locations.setText(AppText.local_folder_picker_show_4); locations.setTextSize(14);
        up = new Button(activity); up.setText(AppText.local_folder_picker_show_5); up.setTextSize(14);
        LinearLayout.LayoutParams locationsSlot=new LinearLayout.LayoutParams(0,ViewGroup.LayoutParams.WRAP_CONTENT,1);
        locationsSlot.setMarginEnd(dp(6));
        navigation.addView(locations,locationsSlot);
        navigation.addView(up, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        content.addView(navigation);
        locations.setOnClickListener(view -> load(null));
        up.setOnClickListener(view -> goUp());

        list = new ListView(activity);DesktopScrollView.installListWheel(list);
        list.setDividerHeight(dp(1));
        int screenHeight = activity.getResources().getConfiguration().screenHeightDp;
        maxListHeight = dp(Math.max(90, Math.min(290, screenHeight - 330)));
        content.addView(list, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        status = label(14); status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        content.addView(status);
        list.setOnItemClickListener((parent, view, position, id) -> {
            if (!busy && position >= 0 && position < entries.size()) load(entries.get(position));
        });

        dialog = NativeDialogs.builder(activity).setTitle(AppText.settings_storage_select)
                .setView(content).setPositiveButton(AppText.local_folder_picker_show_6, null)
                .setNegativeButton(AppText.cancel, null).setNeutralButton(AppText.local_folder_picker_show_7, null).create();
        dialog.setOnDismissListener(ignored -> {
            closed = true; generation++; io.shutdownNow();
            if (createDialog != null) createDialog.dismiss();
        });
        dialog.setOnShowListener(ignored -> {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> select());
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(view -> newDirectory());
            int available = activity.getResources().getDisplayMetrics().widthPixels - dp(24);
            if (dialog.getWindow() != null) dialog.getWindow().setLayout(Math.min(available, dp(520)), ViewGroup.LayoutParams.WRAP_CONTENT);
            load(null);
        });
        dialog.show();
    }

    void close() {
        if (dialog != null && dialog.isShowing()) dialog.dismiss();
        else { closed = true; generation++; io.shutdownNow(); }
    }

    private void setBusy(boolean value) {
        if(value)status.setVisibility(View.VISIBLE);
        busy = value; list.setEnabled(!value); locations.setEnabled(!value); up.setEnabled(!value && current != null);
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(!value && current != null);
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setEnabled(!value && current != null);
    }

    private void load(File directory) {
        if (closed || busy) return;
        setBusy(true); status.setText(AppText.local_folder_picker_set_busy);
        final int request = ++generation;
        io.execute(() -> {
            List<File> found = new ArrayList<>();
            List<String> names = new ArrayList<>();
            File checked = null; String error = null;
            try {
                if (!SharedMusicDirectory.hasAccess(activity)) throw new UserMessage.Io(AppText.local_folder_picker_set_busy_2);
                if (directory == null) {
                    found.addAll(sharedOnly ? SharedMusicDirectory.sharedRoots(activity) : SharedMusicDirectory.roots(activity));
                    for (File root : found) names.add(locationName(root));
                } else {
                    checked = SharedMusicDirectory.requireBrowsable(activity, directory);
                    File[] children = checked.listFiles();
                    if (children == null) throw new UserMessage.Io(AppText.local_folder_picker_set_busy_3);
                    Arrays.sort(children, Comparator.comparing(File::getName, String.CASE_INSENSITIVE_ORDER));
                    for (File child : children) {
                        if (!child.isDirectory()) continue;
                        try {
                            File allowed = SharedMusicDirectory.requireBrowsable(activity, child);
                            if (!allowed.equals(checked) && !found.contains(allowed)) { found.add(allowed); names.add(child.getName()); }
                        } catch (IOException inaccessible) { /* Protected and escaping directories are not navigation targets. */ }
                    }
                }
            } catch (Exception failure) { error = failure.getMessage(); }
            final File result = checked; final String failure = error;
            activity.runOnUiThread(() -> {
                if (closed || request != generation || activity.isFinishing()) return;
                setBusy(false);
                if (failure != null) { status.setText(failure); return; }
                current = result; entries.clear(); entries.addAll(found);
                ArrayAdapter<String> adapter = new ArrayAdapter<String>(activity, android.R.layout.simple_list_item_1, names) {
                    @Override public View getView(int position, View convertView, ViewGroup parent) {
                        TextView row = (TextView) super.getView(position, convertView, parent);
                        row.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
                        row.setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG_RTL);
                        row.setTextAlignment(View.TEXT_ALIGNMENT_VIEW_START);
                        row.setTextSize(16); row.setSingleLine(false); row.setMaxLines(3);
                        row.setMinHeight(dp(46)); row.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
                        row.setPadding(dp(8), dp(5), dp(8), dp(5));
                        return row;
                    }
                };
                list.setAdapter(adapter);
                // Measure only the visible rows. Long folder names can wrap,
                // and a single storage location should not reserve a full page.
                int width=Math.max(dp(120),list.getWidth()-list.getPaddingLeft()-list.getPaddingRight());
                int height=list.getPaddingTop()+list.getPaddingBottom();
                for(int i=0;i<adapter.getCount()&&height<maxListHeight;i++){
                    View row=adapter.getView(i,null,list);
                    row.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(0,View.MeasureSpec.UNSPECIFIED));
                    height+=row.getMeasuredHeight()+list.getDividerHeight();
                }
                ViewGroup.LayoutParams slot=list.getLayoutParams();
                slot.height=Math.min(height,maxListHeight);
                list.setLayoutParams(slot);
                path.setText(current == null ? (sharedOnly ? (RuntimePlatform.isGesher() ? AppText.local_folder_picker_set_busy_4 : AppText.local_folder_picker_set_busy_5) : AppText.local_folder_picker_set_busy_6) : displayPath(current));
                status.setVisibility(found.isEmpty()?View.VISIBLE:View.GONE);
                status.setText(found.isEmpty() ? (current == null ? AppText.local_folder_picker_set_busy_7 : AppText.local_folder_picker_set_busy_8) : "");
                setBusy(false);
            });
        });
    }

    private String locationName(File file) {
        if (RuntimePlatform.isGesher() && SharedMusicDirectory.pcRoots(activity).contains(file)) {
            String volume = file.getName();
            if ("PC-USER".equals(volume)) return AppText.local_folder_picker_location_name;
            if (volume.matches("PC-[A-Z]")) return AppText.format(AppText.folder_picker_windows_drive, volume.substring(3));
            return AppText.format(AppText.folder_picker_windows_path, displayPath(file));
        }
        try {
            if (file.equals(Environment.getExternalStorageDirectory().getCanonicalFile())) return AppText.format(AppText.folder_picker_shared_storage_path, file.getPath());
        } catch (IOException ignored) { }
        if (SharedMusicDirectory.sharedRoots(activity).contains(file)) return AppText.format(AppText.folder_picker_shared_windows_path, file.getPath());
        return AppText.format(AppText.folder_picker_storage_volume_path, file.getPath());
    }

    private String displayPath(File file) {
        String value = file.getPath();
        if (RuntimePlatform.isGesher() && value.matches("/storage/PC-[A-Z](?:/.*)?")) {
            char drive = value.charAt("/storage/PC-".length());
            return drive + ":\\" + (value.length() > 13 ? value.substring(14).replace('/', '\\') : "");
        }
        if (RuntimePlatform.isGesher() && (value.equals("/storage/PC-USER") || value.startsWith("/storage/PC-USER/")))
            return AppText.local_folder_picker_display_path + (value.length() > 16 ? value.substring(17).replace('/', '\\') : AppText.local_folder_picker_display_path_2);
        return value;
    }

    private void goUp() {
        if (busy || current == null) return;
        File parent = current.getParentFile();
        try {
            if (parent == null || (sharedOnly && SharedMusicDirectory.sharedRoots(activity).contains(current))) load(null);
            else load(SharedMusicDirectory.requireBrowsable(activity, parent));
        } catch (IOException outsideRoot) { load(null); }
    }

    private void select() {
        if (closed || busy || current == null) return;
        File destination = current; setBusy(true); status.setText(AppText.local_folder_picker_select);
        io.execute(() -> {
            try {
                File allowed = SharedMusicDirectory.select(activity, destination);
                activity.runOnUiThread(() -> {
                    if (closed || activity.isFinishing()) return;
                    selected.accept(allowed); dialog.dismiss();
                });
            } catch (Exception error) {
                activity.runOnUiThread(() -> { if (!closed) { setBusy(false); status.setText(error.getMessage()); } });
            }
        });
    }

    private void newDirectory() {
        if (closed || busy || current == null) return;
        EditText name = new EditText(activity); name.setSingleLine(true); name.setGravity(Gravity.RIGHT|Gravity.CENTER_VERTICAL); name.setTextSize(16); name.setHint(AppText.local_folder_picker_new_directory);
        name.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        name.setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG_RTL);
        name.setTextAlignment(View.TEXT_ALIGNMENT_VIEW_START);
        name.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        LinearLayout box = new LinearLayout(activity); box.setPadding(dp(14), dp(2), dp(14), 0);
        box.addView(name, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        AlertDialog create = NativeDialogs.builder(activity).setTitle(AppText.local_folder_picker_show_7).setView(box)
                .setPositiveButton(AppText.local_folder_picker_new_directory_2, null).setNegativeButton(AppText.cancel, null).create();
        createDialog = create;
        create.setOnDismissListener(ignored -> { if (createDialog == create) createDialog = null; });
        create.setOnShowListener(ignored -> create.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            String value = name.getText().toString().trim();
            if (value.isEmpty() || value.length() > 100 || value.equals(".") || value.equals("..") || value.matches(".*[\\\\/:*?\"<>|\\p{Cntrl}].*")
                    || value.endsWith(".") || CoreRules.windowsDeviceName(value)) {
                name.setError(AppText.local_folder_picker_new_directory_3); return;
            }
            File parent = current; create.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(false);
            io.execute(() -> {
                try {
                    if (!SharedMusicDirectory.hasAccess(activity)) throw new UserMessage.Io(AppText.local_folder_picker_new_directory_4);
                    File directory = SharedMusicDirectory.requireBrowsable(activity, new File(parent, value));
                    if (directory.exists()) throw new UserMessage.Io(AppText.local_folder_picker_new_directory_5);
                    if (!directory.mkdir()) throw new UserMessage.Io(AppText.local_folder_picker_new_directory_6);
                    activity.runOnUiThread(() -> { if (!closed) { create.dismiss(); load(directory); } });
                } catch (Exception error) {
                    activity.runOnUiThread(() -> {
                        if (!closed && create.isShowing()) { name.setError(error.getMessage()); create.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(true); }
                    });
                }
            });
        }));
        create.show();
    }
}
