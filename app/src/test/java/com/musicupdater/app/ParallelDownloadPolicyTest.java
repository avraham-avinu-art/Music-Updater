package com.musicupdater.app;
import org.junit.Test;
import org.json.JSONObject;
import static org.junit.Assert.*;
public class ParallelDownloadPolicyTest {
    @Test public void settingsDefaultToOneAndRoundTripTwo() throws Exception{
        AppSettings initial=new AppSettings();
        assertEquals(1,initial.parallelDownloads);
        initial.apply(new JSONObject().put("parallelDownloads",2));initial.validate();
        assertEquals(2,AppSettings.fromPersistedJson(initial.toJson()).parallelDownloads);
        assertEquals(1,AppSettings.fromPersistedJson(new JSONObject()).parallelDownloads);
        assertEquals(1,AppSettings.fromPersistedJson(new JSONObject().put("parallelDownloads",5)).parallelDownloads);
        assertThrows(IllegalArgumentException.class,()->initial.apply(new JSONObject().put("parallelDownloads",3)));
    }
    @Test public void combinedAdmissionNeverExceedsKnownBudget(){
        assertTrue(ParallelDownloadPolicy.fits(100,200,300));
        assertFalse(ParallelDownloadPolicy.fits(100,200,299));
        assertFalse(ParallelDownloadPolicy.fits(100,0,1000));
        assertFalse(ParallelDownloadPolicy.fits(Long.MAX_VALUE,1,Long.MAX_VALUE));
    }
    @Test public void exactAndSuspectedDuplicatesRemainSerial(){
        Song a=song("a","Morning prayer","Singer A"),b=song("b","Evening melody","Singer B");
        assertTrue(ParallelDownloadPolicy.canPair(a,b,100,200));
        b.driveId=a.driveId="shared-drive";
        assertFalse(ParallelDownloadPolicy.canPair(a,b,100,200));
        b.driveId="different";b.title=a.title;b.artist=a.artist;
        assertFalse(ParallelDownloadPolicy.canPair(a,b,100,200));
    }
    private static Song song(String id,String title,String artist){
        Song s=new Song();s.id=id;s.source="nigun";s.url="https://fixture.example/"+id;s.title=title;s.artist=artist;s.size=100;return s;
    }
}
