package com.musicupdater.app;

import java.util.Arrays;
import org.junit.Test;
import static org.junit.Assert.*;

public class SourceFallbackTest {
    private Song song(String id){
        Song s=new Song();s.id=id;s.source="nigun";s.url="https://example.org/"+id+".mp3";return s;
    }
    @Test public void independentOptInSurvivesSettingsRoundTrip() throws Exception {
        AppSettings a=new AppSettings();
        assertFalse(a.fallbackDownload);assertFalse(a.fallbackPlayback);
        a.fallbackPlayback=true;
        AppSettings b=new AppSettings();b.apply(a.toJson());
        assertTrue(b.fallbackPlayback);assertFalse(b.fallbackDownload);
        b.apply(new org.json.JSONObject().put("fallbackDownload",true));
        assertTrue(b.fallbackPlayback);assertTrue(b.fallbackDownload);
    }
    @Test public void rejectsRepeatedUrlsDriveAliasesAndArchives(){
        SourceFallback chain=new SourceFallback();
        Song a=song("a"),b=song("b"),c=song("c");a.driveId="file";chain.tried(a);
        b.driveId=a.driveId;assertFalse(chain.accepts(b));
        b.driveId="";b.url=a.url;assertFalse(chain.accepts(b));
        c.mime="application/zip";c.fileName="test.zip";assertFalse(chain.accepts(c));
        Song d=song("d");assertTrue(chain.accepts(d));chain.tried(d);
        assertFalse(chain.accepts(a));assertFalse(chain.accepts(d));
    }
    @Test public void takesOnlyMatchingPendingSongOnce(){
        AppSettings a=new AppSettings();a.fallbackDownload=true;
        Song first=song("a"),other=song("b"),match=song("c");
        first.md5=match.md5="1234567890abcdef1234567890abcdef";
        UpdateQueue q=new UpdateQueue(Arrays.asList(first,other,match),a);
        Song original=q.take();assertNotSame(other,original);
        SourceFallback chain=new SourceFallback();chain.tried(original);
        Song next=q.takeAlternative(original,chain);
        assertSame(original==first?match:first,next);chain.tried(next);
        assertNull(q.takeAlternative(original,chain));assertSame(other,q.take());assertNull(q.take());
    }
}
