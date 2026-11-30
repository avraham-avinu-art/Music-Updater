package com.musicupdater.app;

/** Shares only validated app-managed Music files through temporary content-URI permissions. */
public final class MusicFileProvider extends androidx.core.content.FileProvider {
    public MusicFileProvider() { super(); }
}
