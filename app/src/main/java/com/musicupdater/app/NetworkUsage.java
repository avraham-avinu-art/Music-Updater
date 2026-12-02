package com.musicupdater.app;

/** Stable accounting categories shared by the network readers and the usage screen. */
final class NetworkUsage {
    static final String SCAN = "scan", SEARCH = "search", METADATA = "metadata", PREVIEW = "preview";
    static final String TRANSFER = "transfer", SAVED = "saved", DUPLICATE = "duplicate", FAILED = "failed",
            INTERRUPTED = "interrupted", FILTERED = "filtered", UNCLASSIFIED = "unclassified";

    private NetworkUsage() {}
}
