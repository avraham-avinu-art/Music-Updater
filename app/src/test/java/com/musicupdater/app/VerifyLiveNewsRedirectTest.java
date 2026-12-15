package com.musicupdater.app;
import java.net.URL;
import java.io.IOException;
import org.junit.Test;
import static org.junit.Assert.*;
public class VerifyLiveNewsRedirectTest {
    @Test public void acceptsOnlyBoundedSameOriginHttpsLocation() throws Exception {
        URL base=new URL("https://newsmusic.blogspot.com/");
        assertEquals("https://newsmusic.blogspot.com/search?m=1",VerifyLiveNews.redirect(base,"/search?m=1").toExternalForm());
        assertEquals("https://newsmusic.blogspot.com/?m=1",VerifyLiveNews.redirect(base,"?m=1").toExternalForm());
        assertThrows(IOException.class,()->VerifyLiveNews.redirect(base,"https://www.google.com/sorry/"));
        assertThrows(IOException.class,()->VerifyLiveNews.redirect(base,"http://newsmusic.blogspot.com/"));
        assertThrows(IOException.class,()->VerifyLiveNews.redirect(base,"https://newsmusic.blogspot.com:8080/"));
        assertThrows(IOException.class,()->VerifyLiveNews.redirect(base,"https://user@newsmusic.blogspot.com/"));
        assertThrows(IOException.class,()->VerifyLiveNews.redirect(base,null));
    }
}
