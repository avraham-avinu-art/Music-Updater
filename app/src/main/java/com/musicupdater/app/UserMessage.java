package com.musicupdater.app;

import java.io.IOException;

/** Marks failures whose message was written for display in the app. */
interface UserMessage {
    final class Input extends IllegalArgumentException implements UserMessage {
        Input(String message) { super(message); }
        Input(String message, Throwable cause) { super(message, cause); }
    }

    final class Io extends IOException implements UserMessage {
        Io(String message) { super(message); }
        Io(String message, Throwable cause) { super(message, cause); }
    }

    final class State extends IllegalStateException implements UserMessage {
        State(String message) { super(message); }
    }

    final class Technical extends DownloadFailurePolicy.TechnicalException implements UserMessage {
        Technical(String kind, String message) { super(kind, message); }
        Technical(String kind, String message, Throwable cause) { super(kind, message, cause); }
    }
}
