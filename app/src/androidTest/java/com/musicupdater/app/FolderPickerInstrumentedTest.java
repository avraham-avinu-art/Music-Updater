package com.musicupdater.app;

import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import org.junit.Test;
import org.junit.runner.RunWith;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public final class FolderPickerInstrumentedTest {
    @Test public void launchesTheTreePickerWithDurableReadWriteFlags() {
        AtomicReference<Intent> launched = new AtomicReference<>();
        assertTrue(FolderPicker.launch(launched::set));
        Intent intent = launched.get(); assertNotNull(intent);
        assertEquals(Intent.ACTION_OPEN_DOCUMENT_TREE, intent.getAction());
        int required = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION;
        assertEquals(required, intent.getFlags() & required);
    }

    @Test public void missingRestrictedAndNonconformingLaunchersReturnFallbackSignal() {
        assertFalse(FolderPicker.launch(intent -> { throw new ActivityNotFoundException("Synthetic missing picker"); }));
        assertFalse(FolderPicker.launch(intent -> { throw new SecurityException("Synthetic disabled picker"); }));
        assertFalse(FolderPicker.launch(intent -> { throw new IllegalArgumentException("Synthetic invalid picker"); }));
    }

    @Test public void invalidOrReadOnlyResultCannotChangeExistingPersistedPermissions() {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        String before = context.getContentResolver().getPersistedUriPermissions().toString();
        assertThrows(IOException.class, () -> FolderPicker.persistAndValidate(context, Uri.parse("file:///private/file.mp3"), 3));
        assertThrows(IOException.class, () -> FolderPicker.persistAndValidate(context, Uri.parse("content://test/document/file"), 3));
        assertThrows(IOException.class, () -> FolderPicker.persistAndValidate(context, Uri.parse("content://test/tree/folder"), Intent.FLAG_GRANT_READ_URI_PERMISSION));
        assertEquals(before, context.getContentResolver().getPersistedUriPermissions().toString());
    }
}
