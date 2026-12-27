package com.musicupdater.app;
import org.junit.Test;
import static org.junit.Assert.*;

public class CatalogRecordPolicyTest {
    private static Song song(String source,String id,String title,String artist){
        Song s=new Song();s.source=source;s.id=id;s.title=title;s.artist=artist;s.url="https://example.org/audio.mp3";s.date=100;s.size=200;s.durationMs=300;return s;
    }
    @Test public void unresolvedReviewedRowCannotReturnAfterPageRevisionChanges(){
        Song s=song("bot","s:882","אברהם דוד בלה","");
        s.driveId="shirbot_row_882";s.botRevision="new-page";
        assertTrue(CatalogRecordPolicy.excluded(s));
        s.title="Different recording";
        assertFalse(CatalogRecordPolicy.excluded(s));
        s.sourceTitle="אברהם דוד בלה";
        assertTrue(CatalogRecordPolicy.excluded(s));
        s.driveId="replacement-file";
        assertFalse(CatalogRecordPolicy.excluded(s));
    }
    @Test public void botFoldersAreNotArtistCredits(){
        for(String category:new String[]{"סינגלים","סינגלים מצוינים","סינגלים מצויינים","ווקאלי"}){
            Song item=song("bot","s:test",category+" - Track",category);
            CatalogRecordPolicy.normalize(item);
            assertEquals("",item.artist);
            assertEquals("Track",item.title);
        }
        Song pair=song("bot","s:pair","Track","סינגלים, שמחה פרידמן");
        CatalogRecordPolicy.normalize(pair);
        assertEquals("שמחה פרידמן",pair.artist);
    }
    @Test public void approvedRemovalsAreSourceScopedAndKeepReplacement(){
        Song bot=song("bot","s:changed","Renamed","Artist");bot.driveId="1oW1pu_hMd9HRI1gwP60Xcit0YzGes-6k";
        assertTrue(CatalogRecordPolicy.excluded(bot));
        bot.source="drive";assertFalse(CatalogRecordPolicy.excluded(bot));
        assertTrue(CatalogRecordPolicy.excluded(song("nigun","n:8pb5k4","Anything","")));
        assertTrue(CatalogRecordPolicy.excluded(song("nigun","n:1esxgjs","Anything","")));
        assertTrue(CatalogRecordPolicy.excluded(song("nigun","n:1tetwl5","Anything","")));
        assertFalse(CatalogRecordPolicy.excluded(song("nigun","n:9i5en5","Nagila","Artist")));
        assertFalse(CatalogRecordPolicy.excluded(song("news","n:1esxgjs","Anything","")));
    }
    @Test public void knownCreditSeparatedWithoutChangingIdentity()throws Exception{
        Song s=song("bot","s:1","Artist One & Artist Two - Track - Live","Artist One");
        String filename=s.identityFilename();
        CatalogRecordPolicy.normalize(s);
        assertEquals("Artist One & Artist Two",s.artist);assertEquals("Track - Live",s.title);
        assertEquals(filename,s.identityFilename());assertEquals(100,s.date);assertEquals(200,s.size);assertEquals(300,s.durationMs);
        CatalogRecordPolicy.normalize(s);assertEquals("Track - Live",s.title);
        Song copy=Song.fromJson(s.toJson());assertEquals(filename,copy.sourceTitle);
    }
    @Test public void exactReviewedTitleOnlyAndNoGuess(){
        Song r=song("nigun","n:i7kzvp","קובץ שמע שיר הרמבם דב פרידמן","");
        CatalogRecordPolicy.normalize(r);
        assertEquals("דב פרידמן",r.artist);assertEquals("שיר הרמבם",r.title);
        Song changed=song("nigun","n:i7kzvp","Unrelated recording","");
        CatalogRecordPolicy.normalize(changed);assertEquals("",changed.artist);
        Song unknown=song("nigun","n:unknown","Nights of Chanukah","");
        CatalogRecordPolicy.normalize(unknown);assertEquals("",unknown.artist);
    }
    @Test public void artworkFilteringDoesNotRejectAnAudioFileJustForAnUnusualName(){
        assertTrue(CatalogRecordPolicy.explicitNonAudioBot("folder","",""));
        assertTrue(CatalogRecordPolicy.explicitNonAudioBot("Cover","cover.jpg","image/jpeg"));
        assertFalse(CatalogRecordPolicy.explicitNonAudioBot("folder","folder.mp3","audio/mpeg"));
        assertFalse(CatalogRecordPolicy.explicitNonAudioBot("folder","folder.mp3",""));
        assertFalse(CatalogRecordPolicy.explicitNonAudioBot("Real title","",""));
    }
}
