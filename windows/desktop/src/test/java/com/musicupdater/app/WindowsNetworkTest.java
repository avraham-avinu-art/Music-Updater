package com.musicupdater.app;
import org.junit.Test;
import static org.junit.Assert.assertEquals;

public class WindowsNetworkTest {
    @Test public void distinguishConnectionFailuresFromCatalogFailures(){
        assertEquals("tls_error",WindowsNetwork.problem(new java.io.IOException(new javax.net.ssl.SSLHandshakeException("certificate")),"error"));
        assertEquals("dns_error",WindowsNetwork.problem(new java.net.UnknownHostException(),"error"));
        assertEquals("blocked_error",WindowsNetwork.problem(new java.io.IOException("HTTP 403"),"error"));
        assertEquals("signature_error",WindowsNetwork.problem(new java.security.GeneralSecurityException(),"error"));
        assertEquals("catalog_error",WindowsNetwork.problem(new java.io.IOException("storage"),"catalog_error"));
    }
}
