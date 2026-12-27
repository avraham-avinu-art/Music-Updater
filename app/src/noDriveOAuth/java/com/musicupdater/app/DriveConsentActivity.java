package com.musicupdater.app;

/** Disabled in the manifest when OAuth is not configured. */
public final class DriveConsentActivity extends android.app.Activity {
    @Override protected void onCreate(android.os.Bundle state) {
        super.onCreate(state);
        finish();
    }
}
