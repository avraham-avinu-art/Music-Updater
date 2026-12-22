package com.musicupdater.app;

import android.app.Activity;
import android.app.Instrumentation;
import android.app.UiAutomation;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.view.KeyEvent;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.filters.SdkSuppress;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry;
import androidx.test.runner.lifecycle.Stage;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashSet;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;
import static org.junit.Assert.*;

/**
 * Two bounded UI stages on a fresh API30 CI device. They use real Android
 * Settings and DocumentsUI, leaves its explicitly selected SAF destination for
 * the existing storage integration suite, and adds no production entrypoints.
 */
@RunWith(AndroidJUnit4.class)
@SdkSuppress(minSdkVersion = 30)
public final class StorageUiInstrumentedTest {
    private final Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
    private final Context context = instrumentation.getTargetContext();
    private final UiAutomation ui = instrumentation.getUiAutomation();
    private MainActivity activity;
    private int activityInstances;
    private File evidence;

    private void waitFor(String description, BooleanSupplier condition) throws Exception {
        long end = SystemClock.elapsedRealtime() + 20000;
        while (SystemClock.elapsedRealtime() < end) {
            if (condition.getAsBoolean()) return;
            SystemClock.sleep(150);
        }
        capture("failure");
        throw new AssertionError("Timed out: " + description + "\n" + describe(ui.getRootInActiveWindow()));
    }
    private String describe(AccessibilityNodeInfo node) {
        if (node == null) return "(no active accessibility root)";
        StringBuilder out = new StringBuilder();
        describe(node, out, 0); return out.toString();
    }
    private void describe(AccessibilityNodeInfo node, StringBuilder out, int depth) {
        if (node == null || depth > 18 || out.length() > 16000) return;
        out.append(node.getClassName()).append(" text=").append(node.getText())
                .append(" description=").append(node.getContentDescription())
                .append(" id=").append(node.getViewIdResourceName()).append(" checkable=").append(node.isCheckable())
                .append(" checked=").append(node.isChecked()).append(" clickable=").append(node.isClickable()).append('\n');
        for (int i = 0; i < node.getChildCount(); i++) describe(node.getChild(i), out, depth + 1);
    }
    private AccessibilityNodeInfo find(AccessibilityNodeInfo root, Predicate<AccessibilityNodeInfo> condition) {
        if (root == null) return null;
        if (root.isVisibleToUser() && condition.test(root)) return root;
        for (int i = 0; i < root.getChildCount(); i++) {
            AccessibilityNodeInfo result = find(root.getChild(i), condition);
            if (result != null) return result;
        }
        return null;
    }
    private AccessibilityNodeInfo awaitNode(String description, Predicate<AccessibilityNodeInfo> condition) throws Exception {
        final AccessibilityNodeInfo[] found = {null};
        waitFor(description, () -> (found[0] = find(ui.getRootInActiveWindow(), condition)) != null);
        return found[0];
    }
    private boolean text(AccessibilityNodeInfo node, String value) {
        return (node.getText() != null && value.equalsIgnoreCase(node.getText().toString().trim()))
                || (node.getContentDescription() != null && value.equalsIgnoreCase(node.getContentDescription().toString().trim()));
    }
    private void click(AccessibilityNodeInfo node) {
        while (node != null && !node.isClickable()) node = node.getParent();
        assertNotNull("Clickable ancestor", node);
        assertTrue("Enabled control", node.isEnabled());
        assertTrue("Accessibility click accepted", node.performAction(AccessibilityNodeInfo.ACTION_CLICK));
    }
    private void clickText(String value) throws Exception {
        click(awaitNode(value, node -> text(node, value) && node.isEnabled()));
    }
    private void tapDocumentsFolder(String exactName) throws Exception {
        AccessibilityNodeInfo node = awaitNode("exact generated folder in DocumentsUI", item -> item.isEnabled()
                && item.getPackageName() != null && "com.android.documentsui".contentEquals(item.getPackageName())
                && item.getText() != null && exactName.equals(item.getText().toString().trim()));
        Rect bounds = new Rect(); node.getBoundsInScreen(bounds);
        AccessibilityNodeInfo root = ui.getRootInActiveWindow();
        assertNotNull("DocumentsUI accessibility root", root);
        Rect window = new Rect(); root.getBoundsInScreen(window);
        assertTrue("Generated folder has visible nonempty bounds", bounds.intersect(window) && !bounds.isEmpty());
        // DocumentsUI's RecyclerView handles row touch events without exposing
        // a clickable accessibility ancestor for its title TextView.
        // Android11 routes these gestures by pointer tool type, not just source.
        MotionEvent.PointerProperties pointer = new MotionEvent.PointerProperties();
        pointer.id = 0; pointer.toolType = MotionEvent.TOOL_TYPE_FINGER;
        MotionEvent.PointerCoords point = new MotionEvent.PointerCoords();
        point.x = bounds.centerX(); point.y = bounds.centerY(); point.pressure = 1; point.size = 1;
        MotionEvent.PointerProperties[] pointers = {pointer};
        MotionEvent.PointerCoords[] points = {point};
        long start = SystemClock.uptimeMillis();
        MotionEvent down = MotionEvent.obtain(start, start, MotionEvent.ACTION_DOWN, 1, pointers, points,
                0, 0, 1, 1, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
        assertEquals(MotionEvent.TOOL_TYPE_FINGER, down.getToolType(0));
        try { assertTrue("Folder touch down accepted", ui.injectInputEvent(down, true)); }
        finally { down.recycle(); }
        SystemClock.sleep(70);
        MotionEvent up = MotionEvent.obtain(start, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, 1, pointers, points,
                0, 0, 1, 1, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
        try { assertTrue("Folder touch up accepted", ui.injectInputEvent(up, true)); }
        finally { up.recycle(); }
    }
    private void back() throws Exception {
        long now = SystemClock.uptimeMillis();
        assertTrue(ui.injectInputEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK, 0), true));
        assertTrue(ui.injectInputEvent(new KeyEvent(now, now + 1, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK, 0), true));
        waitFor("return to the resumed app", () -> {
            AccessibilityNodeInfo root = ui.getRootInActiveWindow();
            if (root == null || root.getPackageName() == null
                    || !context.getPackageName().contentEquals(root.getPackageName())) return false;
            boolean[] resumed = {false};
            // A successful permission result may already have opened the
            // native folder dialog, which legitimately owns window focus.
            instrumentation.runOnMainSync(() -> resumed[0] = resumedActivityOnMain(false) != null);
            return resumed[0];
        });
    }
    private MainActivity resumedActivityOnMain(boolean requireFocus) {
        for (Activity candidate : ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)) {
            if (!(candidate instanceof MainActivity) || candidate.isDestroyed() || candidate.isFinishing()
                    || (requireFocus && !candidate.hasWindowFocus())) continue;
            if (activity != candidate) {
                activity = (MainActivity) candidate; activityInstances++;
                android.util.Log.i("MU_UI_ACTIVITY", "Using resumed MainActivity "
                        + Integer.toHexString(System.identityHashCode(candidate)) + "; focused=" + candidate.hasWindowFocus());
            }
            return (MainActivity) candidate;
        }
        return null;
    }
    private void onCurrentActivity(String description, Consumer<MainActivity> action) throws Exception {
        waitFor(description, () -> {
            boolean[] invoked = {false};
            instrumentation.runOnMainSync(() -> {
                MainActivity current = resumedActivityOnMain(true);
                if (current == null) return;
                // Resolve and act in one main-thread turn: a Settings-triggered
                // recreation cannot leave the action targeting a stale object.
                action.accept(current); invoked[0] = true;
            });
            return invoked[0];
        });
    }
    private void finishMainActivities() {
        instrumentation.runOnMainSync(() -> {
            HashSet<Activity> current = new HashSet<>();
            for (Stage stage : new Stage[]{Stage.CREATED, Stage.STARTED, Stage.RESUMED, Stage.PAUSED, Stage.STOPPED})
                current.addAll(ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(stage));
            for (Activity candidate : current)
                if (candidate instanceof MainActivity && !candidate.isDestroyed() && !candidate.isFinishing()) candidate.finish();
            activity = null;
        });
    }
    private void invoke(String name, Class<?> type, Object argument) throws Exception {
        Method method = MainActivity.class.getDeclaredMethod(name, type); method.setAccessible(true);
        onCurrentActivity("focused current MainActivity before " + name, current -> {
            try { method.invoke(current, argument); }
            catch (Exception error) { throw new IllegalStateException(error); }
        });
    }
    private void launch() throws Exception {
        instrumentation.startActivitySync(new Intent(context, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK));
        onCurrentActivity("focused current MainActivity after launch", current -> { });
    }
    private boolean settingsNode(AccessibilityNodeInfo node) {
        return node.isEnabled()&&node.getPackageName()!=null&&"com.android.settings".contentEquals(node.getPackageName());
    }
    private AccessibilityNodeInfo accessSwitch() throws Exception {
        // API35 exposes the permission preference as a labelled clickable
        // row; it need not expose an android.widget.Switch accessibility node.
        final AccessibilityNodeInfo[] control={null};
        waitFor("Android all-files Settings control",()->{
            AccessibilityNodeInfo root=ui.getRootInActiveWindow();
            AccessibilityNodeInfo label=find(root,n->settingsNode(n)&&text(n,"Allow access to manage all files"));
            if(label==null)return false;
            AccessibilityNodeInfo toggle=find(root,n->settingsNode(n)&&n.isCheckable()&&
                (n.getClassName()!=null&&n.getClassName().toString().endsWith("Switch")
                 ||n.getViewIdResourceName()!=null&&n.getViewIdResourceName().endsWith("/switch_widget")));
            control[0]=toggle==null?label:toggle;
            return true;
        });
        return control[0];
    }
    private void toggleAccess() throws Exception {
        AccessibilityNodeInfo node=accessSwitch(),clickable=node;
        while(clickable!=null&&!clickable.isClickable())clickable=clickable.getParent();
        if(clickable!=null&&clickable.isEnabled()&&clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK))return;
        // Some platform releases expose only the text node. Tap its actual
        // screen bounds and verify the permission through the production API.
        Rect bounds=new Rect();node.getBoundsInScreen(bounds);
        assertFalse("Permission control has nonempty bounds",bounds.isEmpty());
        long now=SystemClock.uptimeMillis();
        MotionEvent down=MotionEvent.obtain(now,now,MotionEvent.ACTION_DOWN,bounds.centerX(),bounds.centerY(),0);
        MotionEvent up=MotionEvent.obtain(now,now+50,MotionEvent.ACTION_UP,bounds.centerX(),bounds.centerY(),0);
        down.setSource(InputDevice.SOURCE_TOUCHSCREEN);up.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        try{assertTrue(ui.injectInputEvent(down,true));assertTrue(ui.injectInputEvent(up,true));}
        finally{down.recycle();up.recycle();}
    }
    private void capture(String name) throws Exception {
        if (evidence == null) return;
        Bitmap bitmap = ui.takeScreenshot();
        if (bitmap != null) {
            try (FileOutputStream output = new FileOutputStream(new File(evidence, name + ".png"))) {
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output));
            } finally { bitmap.recycle(); }
        }
    }
    private File wave() throws Exception {
        ByteBuffer bytes = ByteBuffer.allocate(844).order(ByteOrder.LITTLE_ENDIAN);
        bytes.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(836).put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII));
        bytes.putInt(16).putShort((short)1).putShort((short)1).putInt(8000).putInt(16000).putShort((short)2).putShort((short)16);
        bytes.put("data".getBytes(StandardCharsets.US_ASCII)).putInt(800);
        while (bytes.hasRemaining()) bytes.putShort((short)17);
        File file = new File(context.getCacheDir(), "ui-probe.wav");
        try (FileOutputStream output = new FileOutputStream(file)) { output.write(bytes.array()); }
        return file;
    }

    @Test public void realPermissionFolderAndSafFlow() throws Exception {
        evidence = new File(context.getFilesDir(), "native-qa");
        assertTrue(evidence.mkdirs() || evidence.isDirectory());
        try {
            launch();
            assertFalse("Fresh CI app must begin without all-files access", SharedMusicDirectory.hasAccess(context));
            invoke("requestStorageAccess", int.class, 0);
            accessSwitch();
            assertFalse(SharedMusicDirectory.hasAccess(context));
            capture("all-files-denied");
            back();
            assertFalse("Returning without approval must keep access denied", SharedMusicDirectory.hasAccess(context));

            // The app's own rationale button resumes its native browser after approval.
            invoke("browseFolders", boolean.class, false);
            awaitNode("folder permission explanation",node->text(node,"פתיחת ההרשאה"));
            capture("native-folder-permission");
            clickText("פתיחת ההרשאה");
            toggleAccess();
            waitFor("real user all-files approval", () -> SharedMusicDirectory.hasAccess(context));
            back();
            String rootPath = Environment.getExternalStorageDirectory().getAbsolutePath();
            awaitNode("primary storage opened directly",node->text(node,rootPath));
            awaitNode("folder actions visible",node->text(node,"תיקייה חדשה")&&node.isEnabled());
            capture("native-folder-primary");
            clickText("תיקייה חדשה");
            String name = "MusicUpdaterCI-" + UUID.randomUUID().toString().substring(0, 8);
            AccessibilityNodeInfo input = awaitNode("new folder text field", node -> node.getClassName() != null
                    && "android.widget.EditText".contentEquals(node.getClassName()));
            Bundle value = new Bundle(); value.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, name);
            assertTrue(input.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, value));
            clickText("יצירה");
            File directory = new File(Environment.getExternalStorageDirectory(), name);
            waitFor("native browser creates the new shared directory", directory::isDirectory);
            waitFor("native browser opens the new directory", () -> find(ui.getRootInActiveWindow(), node -> node.getText() != null
                    && node.getText().toString().equals(directory.getAbsolutePath())) != null);
            capture("native-folder-created");
            clickText("שמירה כאן");
            String fileTree = Uri.fromFile(directory.getCanonicalFile()).toString();
            waitFor("selected shared destination is committed", () -> fileTree.equals(AppSettings.load(context).treeUri));
            String savedSettings = AppSettings.load(context).toJson().toString();
            finishMainActivities();
            launch();
            assertEquals("Activity restart preserves the complete saved settings", savedSettings, AppSettings.load(context).toJson().toString());

            Store store = Store.get(context); AppSettings settings = AppSettings.load(context); settings.folderMode = "none";
            Storage storage = new Storage(context, store, settings);
            File generated = wave(); AudioHasher.Hashes hash = AudioHasher.hash(generated, () -> false);
            Song song = new Song(); song.id = "ui-qa:" + UUID.randomUUID(); song.title = "synthetic-ui-probe";
            song.source = "nigun"; song.mime = "audio/wav"; store.merge(Collections.singletonList(song));
            String saved = storage.save(generated, song, hash, () -> false);
            try (InputStream stream = context.getContentResolver().openInputStream(storage.playbackUri(saved))) {
                assertNotNull(stream); assertEquals(hash.fullSha256, AudioHasher.hashStream(stream, () -> false).fullSha256);
            }
            assertTrue(SharedMusicDirectory.requireFile(context, Uri.parse(saved), false).delete());
            assertTrue(generated.delete());
            // A real writable file-backed destination can stage directly on its
            // own volume; publishing must retain the bytes and remove pending state.
            File directRoot=storage.downloadStagingDirectory();
            assertEquals(directory.getCanonicalFile(),directRoot.getCanonicalFile());
            File partial=AcousticFingerprintInstrumentedTest.wave(directRoot,".mu-"+UUID.randomUUID()+".part",1,t->Math.sin(t*420));
            AudioHasher.Hashes directHash=AudioHasher.hash(partial,()->false);
            Song directSong=new Song();directSong.id="ui-qa:"+UUID.randomUUID();directSong.title="direct-staging-probe";
            directSong.source="nigun";directSong.mime="audio/wav";store.merge(Collections.singletonList(directSong));
            String pending=Uri.fromFile(partial).toString();
            store.pending(pending,directSong.id,settings.treeUri,partial.length());
            String directSaved=storage.save(partial,directSong,directHash,()->false);
            assertFalse("Direct staging was not moved",partial.exists());
            File published=SharedMusicDirectory.requireFile(context,Uri.parse(directSaved),false);
            assertEquals(directHash.fullSha256,AudioHasher.hash(published,()->false).fullSha256);
            assertFalse(store.pendingFiles().toString().contains(pending));
            assertTrue(published.delete());
            assertTrue(context.getSharedPreferences("native_ui_qa", 0).edit().putString("fileTree", fileTree).commit());

            // Production launch/result code, with a navigation hint to our one new directory.
            // The real DocumentsUI button and confirmation supply the grant; no shell grants.
            Uri initial = DocumentsContract.buildTreeDocumentUri("com.android.externalstorage.documents", "primary:" + name);
            Field field = MainActivity.class.getDeclaredField("PICK_FOLDER"); field.setAccessible(true);
            int request = field.getInt(null);
            onCurrentActivity("focused current MainActivity before SAF launch", current ->
                    assertTrue(FolderPicker.launch(intent -> current.startActivityForResult(intent, request), initial)));
            AccessibilityNodeInfo selectFolder = awaitNode("SAF folder selector", node -> text(node, "Use this folder") || text(node, "SELECT"));
            if (!selectFolder.isEnabled()) {
                // API30 may ignore an initial tree hint before its first grant and
                // show the storage root, where Android disables root selection.
                // Navigate only into this test's exact, newly created directory.
                tapDocumentsFolder(name);
            }
            click(awaitNode("SAF use this folder", node -> node.isEnabled()
                    && (text(node, "Use this folder") || text(node, "SELECT"))));
            clickText("Allow");
            waitFor("real persisted SAF selection", () -> initial.toString().equals(AppSettings.load(context).treeUri));
            assertNotNull(FolderPicker.persistAndValidate(context, initial, 0));
            assertEquals(name, AppSettings.load(context).treeName);
            try (StoreTestFixture fixture = new StoreTestFixture("saf-reference")) {
                Store referenceStore = fixture.open();
                Storage referenceStorage = new Storage(context,referenceStore,AppSettings.load(context));
                File sample = AcousticFingerprintInstrumentedTest.wave(directory,"reference-probe.wav",1,t->Math.sin(t*395));
                try {
                    Storage.IndexResult result=referenceStorage.indexReference(initial.toString(),()->false,unused->{});
                    assertEquals(0,result.failed); assertFalse(result.incomplete);assertTrue(result.accepted>=1);assertTrue(result.accepted<=result.checked);
                    String md5=AudioHasher.hash(sample,()->false).md5;
                    assertTrue(Store.referenceRef(referenceStore.referenceMd5Uri(md5)));
                    referenceStore.clearReferenceIndex();
                    assertEquals(0,referenceStore.referenceCount());assertEquals("",referenceStore.referenceMd5Uri(md5));assertEquals("",referenceStore.referenceStatus().optString("lastResult"));
                    assertEquals(md5,AudioHasher.hash(sample,()->false).md5);
                } finally { assertTrue(sample.delete()); }
            }

            // Capture a real Android accessibility font setting, separate from CSS geometry tests.
            try (ParcelFileDescriptor descriptor = ui.executeShellCommand("settings put system font_scale 1.3");
                 InputStream result = new ParcelFileDescriptor.AutoCloseInputStream(descriptor)) {
                while (result.read() != -1) { }
            }
            float[] fontScale = {0};
            waitFor("Android font_scale=1.3 reaches current Activity resources", () -> {
                instrumentation.runOnMainSync(() -> {
                    MainActivity current = resumedActivityOnMain(true);
                    fontScale[0] = current == null ? 0 : current.getResources().getConfiguration().fontScale;
                });
                return Math.abs(fontScale[0] - 1.3f) < 0.02f;
            });
            SystemClock.sleep(800);
            capture("native-fontscale-1_3");
            JSONObject report = new JSONObject().put("status", "PASS").put("sdk", android.os.Build.VERSION.SDK_INT)
                    .put("allFilesGranted", SharedMusicDirectory.hasAccess(context)).put("sharedFolderCreated", directory.getPath())
                    .put("savedTree", AppSettings.load(context).treeUri).put("fontScale", fontScale[0]).put("activityInstances", activityInstances)
                    .put("syntheticWriteReadback", true).put("settingsPersisted", true);
            try (FileOutputStream output = new FileOutputStream(new File(evidence, "ui-flow.json"))) {
                output.write(report.toString(2).getBytes(StandardCharsets.UTF_8));
            }
        } finally {
            capture("final-state");
            finishMainActivities();
        }
    }

    /** Run separately after the host toggles the real Settings switch off.
     * Android kills the app UID when this permission is revoked, so this check
     * intentionally starts in a new instrumentation process. */
    @Test public void revokedAccessIsEnforcedAfterRestart() throws Exception {
        assertFalse("Host must revoke access through Android Settings before this stage", SharedMusicDirectory.hasAccess(context));
        AppSettings settings = AppSettings.load(context);
        assertTrue("The earlier real SAF grant must remain selected", settings.treeUri.startsWith("content://"));
        String safTree = settings.treeUri;
        String fileTree = context.getSharedPreferences("native_ui_qa", 0).getString("fileTree", "");
        assertFalse("The production native picker must have registered a shared destination", fileTree.isEmpty());
        settings.treeUri = fileTree;
        try { new Storage(context, Store.get(context), settings).root(); fail("Revocation must block shared file access"); }
        catch (java.io.IOException expected) { }
        settings.treeUri = safTree;
        assertTrue("Explicit SAF permission remains usable independently of all-files access", new Storage(context, Store.get(context), settings).root().canWrite());
        assertNotNull(FolderPicker.persistAndValidate(context, Uri.parse(safTree), 0));
        File directory = new File(context.getFilesDir(), "native-qa");
        assertTrue(directory.mkdirs() || directory.isDirectory());
        JSONObject report = new JSONObject().put("status", "PASS").put("allFilesGranted", false)
                .put("rawSharedAccessBlocked", true).put("savedSafGrantStillWorks", true).put("freshInstrumentationProcess", true);
        try (FileOutputStream output = new FileOutputStream(new File(directory, "revocation.json"))) {
            output.write(report.toString(2).getBytes(StandardCharsets.UTF_8));
        }
    }
}
