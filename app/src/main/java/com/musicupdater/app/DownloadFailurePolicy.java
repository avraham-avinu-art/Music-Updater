package com.musicupdater.app;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.concurrent.CancellationException;
import javax.net.ssl.SSLException;

/** Explicit failure provenance; a generic local IOException never becomes a file/site retry. */
public final class DownloadFailurePolicy {
    private DownloadFailurePolicy() { }

    public static class TechnicalException extends IOException {
        public final String kind;
        public TechnicalException(String kind, String message) { this(kind, message, null); }
        public TechnicalException(String kind, String message, Throwable cause) {
            super(message, cause); this.kind = kind == null || kind.isEmpty() ? "technical" : kind;
        }
    }

    /** Only network connection/body boundaries create this marker for otherwise ambiguous I/O. */
    public static final class NetworkException extends IOException {
        public NetworkException(String message) { super(message); }
        public NetworkException(String message, Throwable cause) { super(message, cause); }
    }

    /** Quota, charging/connection policy and update-window control flow are never file failures. */
    public static class ControlException extends IOException {
        public ControlException(String message) { super(message); }
    }

    static boolean timedOut(Throwable failure) {
        if(!isNetwork(failure))return false;
        for(int i=0;failure!=null&&i<32;i++,failure=failure.getCause())
            if(failure instanceof SocketTimeoutException)return true;
        return false;
    }

    static boolean retryableResponse(Throwable failure) {
        if(!(failure instanceof NetClient.HttpFailure))return false;
        int code=((NetClient.HttpFailure)failure).status;
        return code==408||code==500||code==502||code==503||code==504;
    }

    public static boolean isTechnical(Throwable failure) { return classified(failure) instanceof TechnicalException; }
    public static boolean isNetwork(Throwable failure) {
        Throwable classified = classified(failure);
        return classified != null && !(classified instanceof TechnicalException);
    }
    public static String kind(Throwable failure) {
        Throwable classified = classified(failure);
        return classified instanceof TechnicalException ? ((TechnicalException) classified).kind
                : classified == null ? "" : "network";
    }

    private static Throwable classified(Throwable failure) {
        // Cancellation/control takes precedence even if an outer caller wrapped
        // a transport error. SocketTimeoutException is a network timeout despite
        // its InterruptedIOException superclass.
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        Throwable result = null;
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (seen.size() >= 32 || !seen.add(current)) return null;
            if (current instanceof ControlException || current instanceof InterruptedException
                    || current instanceof CancellationException
                    || (current instanceof InterruptedIOException && !(current instanceof SocketTimeoutException))) return null;
            if (result == null && (current instanceof TechnicalException || networkType(current))) result = current;
        }
        return result;
    }

    private static boolean networkType(Throwable failure) {
        return failure instanceof NetworkException || failure instanceof SocketTimeoutException
                || failure instanceof UnknownHostException || failure instanceof SocketException
                || failure instanceof SSLException;
    }
}
