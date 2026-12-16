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

    private Song provenCopy(String id,long day) throws Exception {
        Song item=song(id);item.title="Early Morning";item.artist="Studio Quartet";
        item.durationMs=209000;item.size=5000000;item.date=day;
        item.observedMd5="0123456789abcdef0123456789abcdef";
        item.fileEvidence=new org.json.JSONObject().put("sha256",new org.json.JSONArray()
            .put(item.observedMd5+item.observedMd5).put(item.size).put(item.observedMd5).put(1));
        return item;
    }
    @Test public void onlyProvenIdenticalFilesCanBecomeHiddenLinks() throws Exception {
        Song a=provenCopy("a",1000),b=provenCopy("b",1700000000000L);
        assertTrue(SourceFallback.sameFile(a,b));
        b.source="news";assertFalse(SourceFallback.sameFile(a,b));b.source=a.source;
        b.title+=" Live";assertFalse(SourceFallback.sameFile(a,b));b.title=a.title;
        b.durationMs++;assertFalse(SourceFallback.sameFile(a,b));b.durationMs=a.durationMs;
        b.size++;assertFalse(SourceFallback.sameFile(a,b));b.size=a.size;
        b.fileEvidence.getJSONArray("sha256").put(0,"b"+b.observedMd5.substring(1)+b.observedMd5);
        assertFalse(SourceFallback.sameFile(a,b));
        b.fileEvidence=null;assertFalse(SourceFallback.sameFile(a,b));
    }
    @Test public void confirmedMirrorsAreReservedForFailureEvenWithGeneralFallbackOff() throws Exception {
        AppSettings settings=new AppSettings();
        Song a=provenCopy("a",1000),b=provenCopy("b",2000),c=provenCopy("c",3000);
        UpdateQueue queue=new UpdateQueue(Arrays.asList(a,b,c),settings);
        assertEquals(1,queue.size());
        SourceFallback chain=new SourceFallback();
        Song first=queue.take();chain.tried(first);
        for(int i=0;i<2;i++){
            Song next=queue.takeAlternative(first,chain);assertNotNull(next);
            assertTrue(chain.backup(next));chain.tried(next);
        }
        assertNull(queue.takeAlternative(first,chain));assertNull(queue.take());
        queue.refresh(Arrays.asList(a,b,c));assertNull(queue.take());
    }
}
