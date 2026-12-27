package com.musicupdater.app;

import java.net.URL;
import java.util.Collections;
import java.util.Map;
import org.junit.Test;
import static org.junit.Assert.*;

public class SiteAccountTest {
    private final String id = "site:music.example:123";
    @Test public void exactHttpsOriginOnly() {
        assertTrue(SiteAccount.accepts(id,"https://MUSIC.example:443/songs/track"));
        for(String address:new String[]{"http://music.example", "https://music.example:8443/",
                "https://other.music.example", "https://music.example.external.example",
                "https://music.example@external.example", "https://user@music.example/",
                "file:///music.example", "//music.example", "invalid address"})
            assertFalse(address,SiteAccount.accepts(id,address));
        assertFalse(SiteAccount.accepts("drive","https://music.example/"));
    }

    @Test public void redirectsDiscardAccountOutsideOrigin() throws Exception {
        URL start=new URL("https://music.example/login");
        Map<String,String> headers=Collections.singletonMap("Cookie","test=sample");
        assertEquals(headers,NetClient.headersAfterRedirect(start,new URL(start,"/files"),headers));
        assertTrue(NetClient.headersAfterRedirect(start,new URL("https://cdn.example/"),headers).isEmpty());
        assertTrue(NetClient.headersAfterRedirect(start,new URL("https://music.example:8443/"),headers).isEmpty());
    }
}
