package com.musicupdater.app;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.Test;
import static org.junit.Assert.*;

public final class BuildDuplicateIndexTest {
    private static Song song(String id,String source,String artist,String title,long duration){
        Song s=new Song();s.id=id;s.source=source;s.artist=artist;s.title=title;s.durationMs=duration;
        s.url="https://example.com/"+id+".mp3";s.size=2097152;return s;
    }
    @Test public void completeMembershipSeparatesDifferentTakesAndRetainsExactAliases(){
        Song first=song("a","nigun","אברהם כהן","שירת המלך",120000);
        Song same=song("b","news","אברהם כהן","שירת המלך",120100);
        Song longer=song("c","bot","אברהם כהן","שירת המלך",850000);
        Song unknown=song("d","shmil","אברהם כהן","שירת המלך",0);
        Song exactA=song("e","bot","Other artist","Original title",180000);
        Song exactB=song("f","news","","Different label",180000);
        exactA.driveId=exactB.driveId="exampleDriveFileId";
        List<Song> songs=Arrays.asList(first,same,longer,unknown,exactA,exactB);
        List<BuildDuplicateIndex.Membership> entries=BuildDuplicateIndex.compile(songs);
        Map<String,BuildDuplicateIndex.Membership> byId=new HashMap<>();
        for(BuildDuplicateIndex.Membership m:entries)assertNull(byId.put(m.song.id,m));
        assertEquals(songs.size(),byId.size());
        assertEquals(byId.get("a").smart,byId.get("b").smart);
        assertNotEquals(byId.get("a").exact,byId.get("b").exact);
        assertNotEquals(byId.get("a").smart,byId.get("c").smart);
        assertEquals(byId.get("e").exact,byId.get("f").exact);
        assertEquals(byId.get("e").smart,byId.get("f").smart);
        assertTrue(byId.get("d").smart>0);
    }
    @Test public void preparedStampSurvivesSerializationButNotChangedEvidence() {
        String version=CatalogAnalysis.SNAPSHOT_FORMAT+"-"+String.join("",java.util.Collections.nCopies(64,"a"));
        String previous=PreparedDuplicates.generation();
        try{
            PreparedDuplicates.setGeneration(version);
            Song first=song("a","nigun","אברהם כהן","שירת המלך",120000);
            Song duplicate=song("b","news","אברהם כהן","שירת המלך",120000);
            first.duplicateStamp=PreparedDuplicates.stamp(first,version,1,1);
            duplicate.duplicateStamp=PreparedDuplicates.stamp(duplicate,version,1,2);
            Song copy=Song.fromJson(first.toJson());
            assertEquals("1",PreparedDuplicates.group(copy,false));
            assertEquals("1",PreparedDuplicates.group(copy,true));
            assertEquals(1,UpdateQueue.alternativeIds(Arrays.asList(copy,duplicate),new AppSettings()).size());
            AppSettings exact=new AppSettings();exact.duplicateMode="content";
            assertTrue(UpdateQueue.alternativeIds(Arrays.asList(copy,duplicate),exact).isEmpty());
            copy.date=System.currentTimeMillis();
            assertEquals("1",PreparedDuplicates.group(copy,false));
            copy.durationMs=900000;
            assertEquals("",PreparedDuplicates.group(copy,false));
            copy=Song.fromJson(first.toJson());copy.revision="changed";
            assertEquals("",PreparedDuplicates.group(copy,false));
            PreparedDuplicates.setGeneration(CatalogAnalysis.SNAPSHOT_FORMAT+"-"+String.join("",java.util.Collections.nCopies(64,"b")));
            assertEquals("",PreparedDuplicates.group(first,false));
        }finally{PreparedDuplicates.setGeneration(previous);}
    }

    @Test public void recordingEvidenceHandlesDescriptionsYearsAndCreditLists(){
        Song first=song("a","bot","אהרלה סמט, אברהם כהן","עדלאידע 4",4956000);
        Song alternate=song("b","news","אהרלה סאמעט, אברהם כהן, יעקב לוי","עדלאידע 4 (רצועה אחת ברצף)",4956049);
        alternate.size=3000000;
        Song differentNumber=song("c","nigun",first.artist,"עדלאידע 3",4956000);
        Song longTake=song("d","shmil",first.artist,"עדלאידע 4",4966000);
        Song yearless=song("e","bot","אברהם כהן","סט פסח מגלות לגאולה",6259000);
        Song year=song("f","news",yearless.artist,"סט פסח מגלות לגאולה תשפ\"ו",6258000);
        Song otherYear=song("g","shmil",yearless.artist,"סט פסח מגלות לגאולה תשפ\"ה",6258000);
        Song remix=song("h","news",yearless.artist,"סט פסח מגלות לגאולה רמיקס",6259000);
        Song otherArtist=song("i","nigun","משה לוי","עדלאידע 4",4956000);
        Song missing=song("j","shmil",alternate.artist,alternate.title,0);
        List<Song> input=Arrays.asList(first,alternate,differentNumber,longTake,yearless,year,otherYear,remix,otherArtist,missing);
        Map<String,BuildDuplicateIndex.Membership> byId=new HashMap<>();
        for(BuildDuplicateIndex.Membership m:BuildDuplicateIndex.compile(input))byId.put(m.song.id,m);
        assertEquals(byId.get("a").smart,byId.get("b").smart);
        assertNotEquals(byId.get("a").exact,byId.get("b").exact);
        assertEquals(byId.get("e").smart,byId.get("f").smart);
        for(String id:Arrays.asList("c","d","i","j"))assertNotEquals(id,byId.get("a").smart,byId.get(id).smart);
        for(String id:Arrays.asList("g","h"))assertNotEquals(id,byId.get("e").smart,byId.get(id).smart);
        assertEquals(2,UpdateQueue.alternativeIds(input,new AppSettings()).size());
        // The device's default source order visits the unknown and longer
        // files before the Bot recording. No source priority may change the
        // decision for the measured continuous recording or the long take.
        Map<String,List<Song>> groups=UpdateQueue.representativeGroups(input,new AppSettings());
        assertTrue(groups.entrySet().stream().anyMatch(entry->
                (entry.getKey().equals("a")&&entry.getValue().stream().anyMatch(s->s.id.equals("b")))
                ||(entry.getKey().equals("b")&&entry.getValue().stream().anyMatch(s->s.id.equals("a")))));
        AppSettings reversed=new AppSettings();java.util.Collections.reverse(reversed.sourceOrder);
        assertEquals(2,UpdateQueue.alternativeIds(input,reversed).size());
        assertFalse(CatalogDuplicateMatch.compatible(first,CatalogAnalysis.profile(first),longTake,CatalogAnalysis.profile(longTake)));
        assertFalse(CatalogDuplicateMatch.compatible(alternate,CatalogAnalysis.profile(alternate),missing,CatalogAnalysis.profile(missing)));
        AppSettings exact=new AppSettings();exact.duplicateMode="content";
        assertTrue(UpdateQueue.alternativeIds(input,exact).isEmpty());
        // Unknown or rounded size alone is insufficient for a year mismatch.
        year.size=0;year.sizeEstimate=yearless.size;year.durationMs=6257600;
        assertFalse(CatalogDuplicateMatch.compatible(yearless,CatalogAnalysis.profile(yearless),year,CatalogAnalysis.profile(year)));
    }

    @Test public void reportedLongRecordingMetadataWithRoundedDurationAndMissingSize(){
        Song nigun=song("n","nigun","נחמן פילמר","סט פסח מגלות לגאולה",6259000);
        nigun.size=0;
        Song bot=song("b","bot",nigun.artist,nigun.title,6259000);
        bot.size=250948789;
        Song shmil=song("s","shmil",nigun.artist,nigun.title+" | תשפ״ו",6258000);
        shmil.size=250948789;
        List<Song> records=Arrays.asList(nigun,bot,shmil);
        List<BuildDuplicateIndex.Membership> compiled=BuildDuplicateIndex.compile(records);
        assertEquals(compiled.get(0).smart,compiled.get(1).smart);
        assertEquals(compiled.get(0).smart,compiled.get(2).smart);
        assertEquals(2,UpdateQueue.alternativeIds(records,new AppSettings()).size());
        assertEquals(0,UpdateQueue.alternativeIds(records,exactMode()).size());
    }
    private static AppSettings exactMode(){
        AppSettings settings=new AppSettings();
        settings.duplicateMode="content";
        return settings;
    }
    @Test public void reportedDecemberScreenshotsGroupCopiesBeforeDownload(){
        String artist="נחמן פילמר";
        String[][] cases={
            {"סט שירי קרליבך","סט שירי קרליבך - הלהיטים הגדולים"},
            {"סט שמחה פורצת גבולות 16","סט שמחה פורצת גבולות 16 - מוזיקה חסידית שמחה ומקפיצה"},
            {"סט ווקאלי חסידי - תשפ״ו","סט ווקאלי חסידי - תשפ״ו"},
            {"סט ווקאלי 2026 - הלהיטים הגדולים","סט ווקאלי 2026 - הלהיטים הגדולים"},
            {"סט שירי דדי גראוכר","סט שירי דדי גראוכר"},
            {"א אידישע מיקס 2","א אידישע מיקס 2 - קברים"},
            {"סט חזנות - מוסף ראש השנה","סט חזנות - מוסף ראש השנה - מיטב יצירות החזנות לימים נוראים"}
        };
        int index=0;
        for(String[] pair:cases){
            Song first=song("a"+index,"bot",artist,pair[0],4065000);
            Song second=song("b"+index,"nigun",artist,pair[1],4066000);
            first.size=155700000;second.size=102500000;
            assertTrue(pair[0]+" / "+pair[1],CatalogDuplicateMatch.compatible(first,CatalogAnalysis.profile(first),second,CatalogAnalysis.profile(second)));
            assertEquals(pair[0],1,UpdateQueue.alternativeIds(Arrays.asList(first,second),new AppSettings()).size());
            Song different=song("different"+index,"news","אמן אחר",pair[0],4065000);
            assertFalse(CatalogDuplicateMatch.compatible(first,CatalogAnalysis.profile(first),different,CatalogAnalysis.profile(different)));
            index++;
        }
        Song first=song("short1","bot","אברהם כהן","תפילה",0);
        Song second=song("short2","news","אברהם כהן","תפילה",0);
        assertEquals(1,UpdateQueue.alternativeIds(Arrays.asList(first,second),new AppSettings()).size());
        Song other=song("differentNumber","news",artist,"סט שמחה פורצת גבולות 15",4065000);
        Song same=song("sameNumber","bot",artist,"סט שמחה פורצת גבולות 16",4065000);
        assertFalse(CatalogDuplicateMatch.compatible(same,CatalogAnalysis.profile(same),other,CatalogAnalysis.profile(other)));
    }
}
