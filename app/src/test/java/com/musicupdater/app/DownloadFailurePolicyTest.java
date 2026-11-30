package com.musicupdater.app;

import org.junit.Test;
import java.io.EOFException;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.concurrent.CancellationException;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLHandshakeException;
import static org.junit.Assert.*;

/** File/site retries require explicit provenance; connectivity and local disk errors are different outcomes. */
public final class DownloadFailurePolicyTest {
    @Test public void explicitContentFailuresKeepTheirKindAndCause() {
        IOException malformed = new IOException("invalid frame header");
        DownloadFailurePolicy.TechnicalException failure = new DownloadFailurePolicy.TechnicalException("audio_content", "bad audio", malformed);
        assertTrue(DownloadFailurePolicy.isTechnical(failure)); assertFalse(DownloadFailurePolicy.isNetwork(failure));
        assertEquals("audio_content", DownloadFailurePolicy.kind(failure)); assertSame(malformed, failure.getCause());
        assertEquals("bad audio", failure.getMessage());
    }

    @Test public void httpClientAndServerFailuresAreTechnicalWithoutReadingTheirBodies() {
        for (int status : new int[]{400, 401, 403, 404, 429, 500, 503}) {
            NetClient.HttpFailure failure = new NetClient.HttpFailure(status);
            assertEquals(status, failure.status);
            assertTrue(DownloadFailurePolicy.isTechnical(failure)); assertFalse(DownloadFailurePolicy.isNetwork(failure));
            assertEquals("http", DownloadFailurePolicy.kind(failure));
        }
    }

    @Test public void connectivityTimeoutDnsSocketAndTlsFailuresNeverIncreaseFileFailures() {
        for (IOException failure : new IOException[]{new SocketTimeoutException("timeout"), new UnknownHostException("dns"),
                new ConnectException("refused"), new NoRouteToHostException("route"), new SocketException("reset"),
                new SSLException("TLS"), new SSLHandshakeException("certificate")}) {
            assertFalse(failure.toString(), DownloadFailurePolicy.isTechnical(failure));
            assertTrue(failure.toString(), DownloadFailurePolicy.isNetwork(failure));
            assertEquals("network", DownloadFailurePolicy.kind(failure));
        }
    }

    @Test public void cancellationAndPolicyControlWinOverNestedFailureMarkers() {
        for (Throwable control : new Throwable[]{new InterruptedException("stop"), new InterruptedIOException("cancelled"),
                new CancellationException("cancelled"), new DownloadFailurePolicy.ControlException("conditions/window"),
                new TransferReader.QuotaExceededException("quota")}) {
            Throwable technical = new DownloadFailurePolicy.TechnicalException("file", "wrapper", control);
            Throwable network = new DownloadFailurePolicy.NetworkException("wrapper", control);
            for (Throwable failure : new Throwable[]{control, technical, network}) {
                assertFalse(failure.toString(), DownloadFailurePolicy.isTechnical(failure));
                assertFalse(failure.toString(), DownloadFailurePolicy.isNetwork(failure));
                assertEquals("", DownloadFailurePolicy.kind(failure));
            }
        }
    }

    @Test public void genericDiskPermissionsAndStorageIoAreNotAssumedToBeRemoteFailures() {
        for (Throwable failure : new Throwable[]{new IOException("No space left on device"), new FileNotFoundException("Permission denied"),
                new SecurityException("directory grant revoked"), new IOException("storage wrapper", new FileNotFoundException("missing file")), null}) {
            assertFalse(DownloadFailurePolicy.isTechnical(failure)); assertFalse(DownloadFailurePolicy.isNetwork(failure));
        }
    }

    @Test public void ambiguousIoIsNetworkOnlyWhenTheTransportBoundaryMarksIt() {
        IOException ambiguous = new IOException("stream closed unexpectedly");
        assertFalse(DownloadFailurePolicy.isNetwork(ambiguous));
        DownloadFailurePolicy.NetworkException marked = new DownloadFailurePolicy.NetworkException(ambiguous.getMessage(), ambiguous);
        assertTrue(DownloadFailurePolicy.isNetwork(marked)); assertFalse(DownloadFailurePolicy.isTechnical(marked));
        assertSame(ambiguous, marked.getCause());
    }

    @Test public void transportEofAndMalformedLocalAudioEofHaveDifferentProvenance() {
        EOFException eof = new EOFException("short body");
        Throwable transport = new DownloadFailurePolicy.NetworkException("declared body truncated", eof);
        Throwable content = new DownloadFailurePolicy.TechnicalException("audio_content", "malformed audio structure", eof);
        assertTrue(DownloadFailurePolicy.isNetwork(transport)); assertFalse(DownloadFailurePolicy.isTechnical(transport));
        assertTrue(DownloadFailurePolicy.isTechnical(content)); assertFalse(DownloadFailurePolicy.isNetwork(content));
        assertFalse("A bare EOF has no transport provenance", DownloadFailurePolicy.isNetwork(eof));
    }

    @Test public void ordinaryWrappersPreserveTheExplicitUnderlyingClassification() {
        Throwable technical = new IllegalStateException("worker", new DownloadFailurePolicy.TechnicalException("checksum", "mismatch"));
        Throwable network = new IOException("worker", new SocketTimeoutException("timeout"));
        assertTrue(DownloadFailurePolicy.isTechnical(technical)); assertEquals("checksum", DownloadFailurePolicy.kind(technical));
        assertTrue(DownloadFailurePolicy.isNetwork(network)); assertFalse(DownloadFailurePolicy.isTechnical(network));
    }

    @Test public void malformedCauseGraphsAreBoundedAndFailWithoutInventingAClassification() {
        IOException a = new IOException("a"), b = new IOException("b"); a.initCause(b); b.initCause(a);
        assertFalse(DownloadFailurePolicy.isTechnical(a)); assertFalse(DownloadFailurePolicy.isNetwork(a));
        Throwable deep = new DownloadFailurePolicy.TechnicalException("file", "too deeply wrapped");
        for (int i = 0; i < 40; i++) deep = new IOException("wrapper", deep);
        assertFalse(DownloadFailurePolicy.isTechnical(deep)); assertFalse(DownloadFailurePolicy.isNetwork(deep));
        Throwable hiddenControl = new DownloadFailurePolicy.ControlException("quota");
        for (int i = 0; i < 40; i++) hiddenControl = new IOException("wrapper", hiddenControl);
        assertFalse(DownloadFailurePolicy.isTechnical(new DownloadFailurePolicy.TechnicalException("file", "wrapper", hiddenControl)));
    }
}
