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
    @Test public void serialFastPathRequiresDistinctNumbersAndNoEvidence(){
        Song a=song("a","news","","weekly-1001",0),b=song("b","news","","weekly-1002",0);
        a.size=b.size=0;
        assertTrue(CatalogDuplicateMatch.distinctSerials(a,b));
        b.title="weekly-01001";
        assertFalse(CatalogDuplicateMatch.distinctSerials(a,b));
        b.title="weekly-1002";
        a.durationMs=185000;
        assertFalse(CatalogDuplicateMatch.distinctSerials(a,b));
        a.durationMs=0;
        b.source="nigun";
        assertFalse(CatalogDuplicateMatch.distinctSerials(a,b));
        b.source=a.source;
        a.md5=b.md5="0123456789abcdef0123456789abcdef";
        assertFalse(CatalogDuplicateMatch.distinctSerials(a,b));
    }

    @Test public void sameRecordingAcrossSearchSizes(){
        List<Song> songs=new java.util.ArrayList<>();
        Song a=song("a","news","אברהם כהן","שירת המלך",120000);
        Song b=song("b","bot",a.artist,a.title,125000);
        songs.add(a);songs.add(b);
        for(int n=2;n<513;n++){
            Song other=song("file"+n,"drive","","archive"+n+".zip",0);
            other.mime="application/zip";songs.add(other);
            if(songs.size()>=511)assertEquals(1,UpdateQueue.alternativeIds(songs,new AppSettings()).size());
        }
    }
    @Test public void checksumAndDriveJoinAcrossExactGroups(){
        Song a=song("a","bot","a","one",120000), b=song("b","news","b","two",150000);
        Song c=song("c","nigun","c","three",180000);
        a.driveId=c.driveId="exampleDriveFileId";
        b.md5=c.md5="0123456789abcdef0123456789abcdef";
        List<RecordingGroups.Membership> rows=RecordingGroups.compile(Arrays.asList(c,b,a));
        assertEquals(rows.get(0).exact,rows.get(1).exact);
        assertEquals(rows.get(1).exact,rows.get(2).exact);
        assertEquals(rows.get(0).smart,rows.get(2).smart);
    }
    @Test public void normalizedCreditsOutrankUnrelatedCloserSet(){
        Song live=song("live","bot","נחמן פילמר","03. סט ווקאלי חסידי",5844000);
        Song archive=song("archive","bot",live.artist,"סט ווקאלי חסידי תשפ״ו",5839000);
        Song other=song("other","bot",live.artist,"סט להיטים קיץ 2021",5844755);
        assertTrue(CatalogDuplicateMatch.priority(live,archive)>CatalogDuplicateMatch.priority(live,other));
        bothPaths(archive,live,true);
    }
    @Test public void durationIsPositiveEvidenceNotAVeto(){
        Song a=song("a","news","אברהם כהן","שירת המלך",120000);
        Song b=song("b","nigun",a.artist,a.title,125000);
        b.size=7*1024*1024;
        bothPaths(a,b,true);
        b.durationMs=132000;
        bothPaths(a,b,true);
    }
    @Test public void completeMembershipIgnoresDurationAndRetainsExactAliases(){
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
        assertEquals(byId.get("a").smart,byId.get("c").smart);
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
            assertEquals("",PreparedDuplicates.group(copy,false));
            copy=Song.fromJson(first.toJson());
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
        for(String id:Arrays.asList("c","i"))assertNotEquals(id,byId.get("a").smart,byId.get(id).smart);
        for(String id:Arrays.asList("g","h"))assertNotEquals(id,byId.get("e").smart,byId.get(id).smart);
        assertEquals(4,UpdateQueue.alternativeIds(input,new AppSettings()).size());
        Map<String,List<Song>> groups=UpdateQueue.representativeGroups(input,new AppSettings());
        assertTrue(groups.entrySet().stream().anyMatch(entry->
                (entry.getKey().equals("a")&&entry.getValue().stream().anyMatch(s->s.id.equals("b")))
                ||(entry.getKey().equals("b")&&entry.getValue().stream().anyMatch(s->s.id.equals("a")))));
        AppSettings reversed=new AppSettings();java.util.Collections.reverse(reversed.sourceOrder);
        assertEquals(4,UpdateQueue.alternativeIds(input,reversed).size());
        assertTrue(CatalogDuplicateMatch.compatible(first,CatalogAnalysis.profile(first),longTake,CatalogAnalysis.profile(longTake)));
        assertTrue(CatalogDuplicateMatch.compatible(alternate,CatalogAnalysis.profile(alternate),missing,CatalogAnalysis.profile(missing)));
        AppSettings exact=new AppSettings();exact.duplicateMode="content";
        assertTrue(UpdateQueue.alternativeIds(input,exact).isEmpty());
        // A missing year is neutral even when size is only estimated.
        year.size=0;year.sizeEstimate=yearless.size;year.durationMs=6257600;
        assertTrue(CatalogDuplicateMatch.compatible(yearless,CatalogAnalysis.profile(yearless),year,CatalogAnalysis.profile(year)));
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
    private static void bothPaths(Song a,Song b,boolean expected){
        List<Song> pair=Arrays.asList(a,b);
        List<BuildDuplicateIndex.Membership> result=BuildDuplicateIndex.compile(pair);
        assertEquals(a.title+" / "+b.title,expected,result.get(0).smart==result.get(1).smart);
        assertEquals(expected?1:0,UpdateQueue.alternativeIds(pair,new AppSettings()).size());
        assertTrue(UpdateQueue.alternativeIds(pair,exactMode()).isEmpty());
    }
    @Test public void sameSourceScreenshotsAndHebrewLabels(){
        bothPaths(song("set1","bot","יונתן שטרן","סט ווקאלי 2026",0),song("set2","nigun","יונתן שטרן","סט ווקאלי 2026",0),true);
        Song a=song("a","bot","נחמן פילמר","נחמן פילמר - סט ווקאלי חסידי - תשפ״ו",5839000);
        Song b=song("b","bot",a.artist,a.title,5840000);
        bothPaths(a,b,true);
        b.title="03. הזמר נחמן פילמר | מגיש סינגל חדש [סט ווקאלי חסידי] ה׳תשפ''ו";
        b.size=9000000;b.durationMs+=7000;
        bothPaths(a,b,true);
        b.title="סט ווקאלי חסידי תשפה";
        bothPaths(a,b,false);
        a.artist=b.artist="שמעון טובול";
        a.title="שירים וחלומות";b.title="שירים וחלומות (קאבר)";
        bothPaths(a,b,true);
        a.artist=b.artist="יעקב שוואקי";
        a.title="אתה שומר 2022";b.title="01_אתה שומר (2022) תשפב";
        bothPaths(a,b,true);
        b.title="אתה שומר 2023";
        bothPaths(a,b,false);
        b.title="אתה שומר רמיקס";
        bothPaths(a,b,false);
    }
    @Test public void independentEvidenceForExtraCredit(){
        Song a=song("a","bot","חיים ישראל","יום שישי הגיע",0);
        Song b=song("b","bot","איציק אשל & חיים ישראל","יום שישי הגיע [720p]",0);
        b.size=0;b.sizeEstimate=a.size+100000;
        bothPaths(a,b,true);
        b.sizeEstimate=0;a.durationMs=201000;b.durationMs=209000;
        bothPaths(a,b,true);
        b.durationMs=0;a.date=1700000000000L;b.date=a.date+172800000;
        bothPaths(a,b,true);
        b.artist="משה לוי";
        bothPaths(a,b,false);
    }
    @Test public void spellingAndConjunctionWithinBot(){
        Song a=song("a","bot","ליפא שמעלצר","שניידער אין אדר",228000);
        Song b=song("b","bot",a.artist,"שניידער אין אדר!",234000);
        bothPaths(a,b,true);
        b.title="שנידער אין אדר";
        bothPaths(a,b,true);
        a.title="שירת הלילה";b.title="ושירת הלילה";
        bothPaths(a,b,true);
    }
    @Test public void distinctGuestsAndPreviewsRemainSeparate(){
        Song a=song("a","bot","יוסי פריד & שמילי רוטשילד","Never Too Late",180000);
        Song b=song("b","bot","יוסי פריד & מנדי טווערסקי",a.title,180000);
        bothPaths(a,b,false);
        a.artist=b.artist="משה דוד וייסמאנדל";
        a.title="בקול נעים";b.title="בקול נעים - תקציר האלבום";
        bothPaths(a,b,false);
    }
    @Test public void localEvidenceSharesCatalogHints(){
        Song a=song("a","bot","שמעון טובול","01. שירים וחלומות (קאבר)",169000);
        Song b=song("b","news",a.artist,"שירים וחלומות",175000);
        List<MusicIdentity.Profile> left=MusicIdentity.evidenceProfiles(a.title,a.artist,"","","","","");
        List<MusicIdentity.Profile> right=MusicIdentity.evidenceProfiles("","","",b.title,b.artist,"","");
        assertFalse(java.util.Collections.disjoint(MusicIdentity.evidenceTitleKeys(left),MusicIdentity.evidenceTitleKeys(right)));
        assertFalse(java.util.Collections.disjoint(MusicIdentity.evidenceArtistKeys(left),MusicIdentity.evidenceArtistKeys(right)));
        assertTrue(MusicIdentity.recordingEvidenceMatch(left,right,a.durationMs,b.durationMs,a,null,b.size));
    }
    @Test public void exactAliasWithBadCreditDoesNotBlockLiteralCopy(){
        Song a=song("a","bot","פיאמנטה","יש כאן",0);
        Song b=song("b","news","פיאמנדי","יש כאן",0);
        Song c=song("c","nigun",b.artist,b.title,0);
        a.driveId=b.driveId="sameDriveObject";
        List<Song> input=Arrays.asList(a,b,c);
        List<BuildDuplicateIndex.Membership> rows=BuildDuplicateIndex.compile(input);
        assertEquals(rows.get(0).smart,rows.get(2).smart);
        assertNotEquals(rows.get(0).exact,rows.get(2).exact);
        assertEquals(2,UpdateQueue.alternativeIds(input,new AppSettings()).size());
        a.driveId="";
        assertEquals(1,UpdateQueue.alternativeIds(input,new AppSettings()).size());
    }
    @Test public void screenshotsIncludeSameSourceRemixesAndSpellingVariants(){
        Song a=song("a","bot","יעקב שוואקי","דור צמא לאור - רימיקס",174000);
        Song b=song("b","bot",a.artist,a.title,174000);
        bothPaths(a,b,true);
        b.title="דור צמא לאור";
        bothPaths(a,b,false);
        a.artist=b.artist="ליפא שמעלצר";
        a.title="כדאנקקען דאנקען - חסידי";
        b.title=a.title.replace("דאנקען","דאנקן");
        bothPaths(a,b,true);
        a.artist="ארי היל & אביאל גראוכר";b.artist="ארי היל ואביאל גראוכר";
        a.title=b.title="רק ביחד";
        bothPaths(a,b,true);
    }
    @Test public void yearlessSetUsesClosestRecordingAcrossCompetingYears(){
        Song a=song("a","bot","נחמן פילמר","סט ווקאלי חסידי תשפה",5400000);
        Song b=song("b","bot",a.artist,"סט ווקאלי חסידי תשפו",5839000);
        Song c=song("c","bot",a.artist,"03. סט ווקאלי חסידי",5846000);
        c.size=9500000;
        List<Song> input=Arrays.asList(a,b,c);
        List<BuildDuplicateIndex.Membership> rows=BuildDuplicateIndex.compile(input);
        assertNotEquals(rows.get(0).smart,rows.get(1).smart);
        assertEquals(rows.get(1).smart,rows.get(2).smart);
        assertTrue(UpdateQueue.representativeGroups(input,new AppSettings()).get("b").stream().anyMatch(s->s.id.equals("c")));
    }
    @Test public void migrationReusesMatchersWithoutLeakingStateBetweenSongs(){
        MusicIdentity.beginMigration();
        try{
            sameSourceScreenshotsAndHebrewLabels();
            reportedDecemberScreenshotsGroupCopiesBeforeDownload();
            yearlessSetUsesClosestRecordingAcrossCompetingYears();
            independentEvidenceForExtraCredit();
            distinctGuestsAndPreviewsRemainSeparate();
            localEvidenceSharesCatalogHints();
        }finally{MusicIdentity.endMigration();}
    }
    @Test public void filenameExtensionsAreNotEditionNumbers(){
        Song a=song("a","shmil","נחמן פילמר","סט סוכות ווייב | נחמן פילמר.mp3",7211000);
        Song b=song("b","bot",a.artist,"סט סוכות ווייב",7211370);
        bothPaths(a,b,true);
        a.title="שמחה פורצת גבולות 14.mp3"; b.title="שמחה פורצת גבולות 14";
        bothPaths(a,b,true);
        b.title="שמחה פורצת גבולות 15";bothPaths(a,b,false);
        a.title="סט אלול תשפ''ה.mp3";b.title="סט אלול תשפ״ו";
        bothPaths(a,b,false);
    }
    @Test public void releaseMonthOrFiveSecondsSupportReorderedWordsIndependently(){
        Song a=song("a","bot","רולי דיקמן","מרים אותי תמיד",0);
        Song b=song("b","nigun",a.artist,"אתה מרים אותי תמיד",0);
        a.size=0;b.size=9000000;
        a.date=1561939200000L;b.date=a.date+31L*86400000;
        bothPaths(a,b,true);
        b.date=a.date+80L*86400000;
        a.durationMs=230000;b.durationMs=235000;
        bothPaths(a,b,true);
        a.title="אור בלב שמח";b.title="שמח אור בלב";
        bothPaths(a,b,true);
        b.title="אור בלב עצוב";bothPaths(a,b,false);
    }
    @Test public void creditsCanMoveAcrossTitleAndArtistFields(){
        Song a=song("a","bot","דודי קאליש","שושנת יעקב - דודי קאליש ומוטי פיקסלר",414452);
        Song b=song("b","nigun","מוטי פיקסלר & דודי קאליש","שושנת יעקב",414100);
        bothPaths(a,b,true);
        List<MusicIdentity.Profile> remote=MusicIdentity.evidenceProfiles(a.title,a.artist,"","","","","");
        List<MusicIdentity.Profile> local=MusicIdentity.evidenceProfiles("","","",b.title,b.artist,"","");
        assertTrue(MusicIdentity.recordingEvidenceMatch(remote,local,a.durationMs,b.durationMs,a,null,b.size));
        a.artist="שוקי סלומון";a.title="שלומי שבת ושוקי סלומון בסינגל חדש ''שיר הרפואה''";
        b.artist="שוקי סלומון & שלומי שבת";b.title="שיר הרפואה";
        bothPaths(a,b,true);
        a.artist="ישי לפידות";b.artist=a.artist;
        a.title="בקש עבדך (תעיתי כשה אובד)";b.title="בקש עבדך";bothPaths(a,b,true);
        a.title="בקש עבדך (פלייבק)";bothPaths(a,b,false);
        a.title="לא 100%";b.title="לא מאה אחוז";bothPaths(a,b,true);
    }
    @Test public void swappedFieldsAndEmbeddedPerformers(){
        Song a=song("a","bot","דודי קאליש","שושנת יעקב",414452);
        Song b=song("b","bot","שושנת יעקב","דודי קאליש",419452);
        bothPaths(a,b,true);
        b.artist=a.artist;
        b.title="שושנת יעקב דודי קאליש ומקהלת ידידים בניצוח מיוחד";
        bothPaths(a,b,true);
        b.title="ברכת יעקב דודי קאליש ומקהלת ידידים בניצוח מיוחד";
        bothPaths(a,b,false);
        a.artist="ברוך לוין";a.title="והערב נא";a.durationMs=407276;
        b.artist="בנצי קלצקין";b.title="ברוך לוין דודי קאליש ובנצי קלצקין ''והערב נא''";b.durationMs=326589;
        a.date=b.date=1561939200000L;
        bothPaths(a,b,false);
    }
    @Test public void offlineSingerModelAndAliasEvidence(){
        assertTrue(SingerCredits.inferred("מוטי","דויטש"));
        assertFalse(SingerCredits.inferred("שיר","חדש"));
        Song a=song("a","bot","דודי קאליש & שלום לעממער","ארשת",216000);
        Song b=song("b","shmil","דודי קאליש & שלום למר & מקהלת ידידים","ארשת",216081);
        bothPaths(a,b,true);
        b.title="ארשת - ווקאלי";bothPaths(a,b,false);
        a.artist="מוטי ויזל";a.title="דודי קאליש ומוטי ויזל ויוסי פריד - מים בוכים - חסידי אידיש";
        b.artist="מוטי ויזל יוסי פריד ודודי קאליש";b.title="מים בוכים";
        bothPaths(a,b,true);
        b.title="מים שקטים";bothPaths(a,b,false);
    }
    @Test public void corroborationRequiresCompleteCreditAndCloseDuration(){
        Song a=song("a","bot","מקהלת מלכות","הכל טוב",397394);
        Song b=song("b","bot","מקהלת מלכות","עקיבא גרומן ומקהלת מלכות - הכל טוב (1)",397394);
        Song c=song("c","news","עקיבא גרומן","הכל טוב",397060);
        bothPaths(a,c,false);
        assertTrue(CatalogDuplicateMatch.literalAlias(c,CatalogAnalysis.profile(c),a,Arrays.asList(a,b)));
        c.durationMs=405000;
        assertFalse(CatalogDuplicateMatch.literalAlias(c,CatalogAnalysis.profile(c),a,Arrays.asList(a,b)));
    }
    @Test public void alternateHebrewLatinAndPunctuatedArtistNames(){
        Song a=song("a","bot","יעקב שוואקי","ברכת הבית",0);
        Song b=song("b","nigun","Yaakov Shwekey",a.title,0);
        a.date=b.date=0;a.size=b.size=0;
        bothPaths(a,b,true);
        b.artist="אברהם פריד";bothPaths(a,b,false);
        a.artist="מרדכי בן דוד";b.artist="M.B.D.";bothPaths(a,b,true);
        b.title="ברכת הבית רמיקס";bothPaths(a,b,false);
        a.artist="מקהלת מלכות";b.artist="מלכות";b.title=a.title;
        a.durationMs=215000;b.durationMs=215200;bothPaths(a,b,true);
        a.artist="יעקב שוואקי";b.artist="Yaakov Shwekey";
        a.title="שיר מלכות";b.title="שיר אחר";bothPaths(a,b,false);
        assertFalse(SingerCredits.equivalent("שוואקי","יעקב שוואקי"));
        assertTrue(SingerCredits.equivalent("Avrohom Fried","אַבְרָהָם פריעד"));
    }
    @Test public void personalNameDoesNotTurnStudioAudioIntoLivePerformance(){
        Song full=song("full","bot","אריה לייב הורוויץ","אילו פינו",331558);
        Song shortName=song("short","news","אריה הורוויץ","אילו פינו",331550);
        assertFalse(CatalogAnalysis.profile(full).versions.contains("live"));
        bothPaths(full,shortName,true);
        shortName.title="אילו פינו - לייב";
        bothPaths(full,shortName,true);
        shortName.durationMs=360000;
        bothPaths(full,shortName,false);
        Song swapped=song("m","bot","ווקאלי","אריה לייב הורוויץ - אילו פינו",316000);
        Song vocal=song("v","nigun",full.artist,"אילו פינו - ווקאלי",316755);
        bothPaths(swapped,vocal,true);
        bothPaths(full,vocal,false);
    }
    @Test public void creditSeparatorsAndSupportedRomanization(){
        assertEquals(2,CatalogDuplicateMatch.names("זמר ראשון בהשתתפות זמר שני").size());
        assertEquals(2,CatalogDuplicateMatch.names("First Singer featuring Second Singer").size());
        assertTrue(MusicIdentity.nearRomanization("דניאל רוזנברג","Daniel Rosenberg"));
        assertFalse(MusicIdentity.nearRomanization("דניאל רוזנברג","Daniel Goldberg"));
        Song a=song("a","bot","דניאל רוזנברג","שערי תקווה",240000);
        Song b=song("b","nigun","Daniel Rosenberg",a.title,241000);
        bothPaths(a,b,true);
    }
    @Test public void alternateSpellingsCopiesAndDistinctMixes(){
        Song a=song("a","bot","יעקב שוואקי","ברכת הבית - עותק 2.mp3",210000);
        Song b=song("b","nigun","Jacob Shwekey","ברכת הבית",210100);
        bothPaths(a,b,true);
        a.title="ברכת הבית_copy (3).flac";bothPaths(a,b,true);
        a.title="ברכת הבית 2.mp3";bothPaths(a,b,false);
        a.title="ברכת הבית RMX";bothPaths(a,b,false);
        a.title="ברכת הבית - מינוס וואן";bothPaths(a,b,false);
        a.title="ברכת הבית (Unplugged)";bothPaths(a,b,false);
        assertTrue(MusicIdentity.nearTitleWords(Arrays.asList("העולמ","שלנוו"),Arrays.asList("העולמ","שלנווו")));
        assertFalse(MusicIdentity.nearTitleWords(Arrays.asList("השירה","טוב"),Arrays.asList("השירה","שוב")));
    }
    @Test public void spellingCorrectionDoesNotStrandAnAdditionalChoirCredit(){
        Song a=song("a","bot","אהרלה סאמעט & מוטי גולדמן","ניגון באיאן",289672);
        Song b=song("b","news","מוטי גולדמן & אהרלה סמט","ניגון בויאן",289430);
        Song c=song("c","nigun","מוטי גולדמן & אהרלע סאמעט & מקהלת נרננה",b.title,289667);
        bothPaths(a,c,true);
        List<BuildDuplicateIndex.Membership> m=BuildDuplicateIndex.compile(Arrays.asList(a,b,c));
        assertEquals(m.get(0).smart,m.get(1).smart);
        assertEquals(m.get(0).smart,m.get(2).smart);
    }
    @Test public void bilingualTitlesAndEventCaptions(){
        Song a=song("a","nigun","מרדכי שפירא","אש (Fire)",144000);
        Song b=song("b","nigun","מרדכי שפירא","Fire",144200);
        bothPaths(a,b,true);
        a.title="חננו - Chaneinu";b.title="חננו";
        bothPaths(a,b,true);
        a.title="על הסלע הך";b.title="על הסלע הך מתוך מופע צמאה.136";
        bothPaths(a,b,true);
        b.title="על הסלע הך - רמיקס";
        bothPaths(a,b,false);
    }
    @Test public void unseenLabelsUseCreditsInsteadOfSongDictionaries(){
        Song a=song("x","bot","יעקב שוואקי & בני פרידמן","Beyond the Horizon",236415);
        Song b=song("y","news","בני פרידמן & יעקב שוואקי","מעבר לאופק",236120);
        bothPaths(a,b,true);
        bothPaths(b,a,true);
        b.artist="יעקב שוואקי";
        bothPaths(a,b,false);
        a.artist=b.artist;
        a.title="אור בשמיים (Light Above)";
        b.title="Light Above";
        bothPaths(a,b,true);
        b.title="אור בשמיים";
        bothPaths(a,b,true);
        a.title="אור בשמיים מתוך מופע האביב.782";
        bothPaths(a,b,true);
        a.title="אור בשמיים 2";
        bothPaths(a,b,false);
        a.artist="יעקב שווא";a.title="קי - שערי הלב";
        b.artist="יעקב שוואקי";b.title="שערי הלב";
        bothPaths(a,b,true);
    }
    @Test public void generalCatalogLanguageRules(){
        Song a=song("x","bot","יעקב שוואקי & בני פרידמן","מחרוזת פורים",248000);
        Song b=song("y","news","בני פרידמן & יעקב שוואקי & מרדכי שפירא","Purim Medley",251000);
        bothPaths(a,b,true);
        b.title="Sukkot Medley";
        bothPaths(a,b,false);
        a.artist=b.artist="יעקב שוואקי";
        a.title="רק 50%";b.title="רק חמישים אחוזים";
        bothPaths(a,b,true);
        b.title="רק שישים אחוזים";
        bothPaths(a,b,false);
        a.title="עולם וועלט";b.title="עולם";b.durationMs=a.durationMs;
        bothPaths(a,b,true);
    }
    @Test public void corroborateIndependentSignalsAndIgnoreSourceLabels(){
        Song a=song("x","bot","אורי כהן","07 - אורי כהן - מחר בהיר [media.example.org]",190000);
        Song b=song("y","bot","אורי כהן","08 - אורי כהן - רוח צפונית [media.example.org]",190000);
        a.date=b.date=1700000000000L;
        bothPaths(a,b,false);
        b.artist="אורי כהן & דני לוי";
        b.title="מחר בהיר - ווקאלי";b.durationMs=257000;
        b.date+=10L*86400000;b.size=60000000;
        bothPaths(a,b,true);
        bothPaths(b,a,true);
        b.date+=86400000;
        bothPaths(a,b,false);
        b.durationMs=199999;
        bothPaths(a,b,true);
        b.durationMs=200000;
        bothPaths(a,b,false);
        b.date=a.date;b.dateKind=Song.ARCHIVE_ARRIVAL;
        bothPaths(a,b,false);
        b.dateKind="unknown";a.title="מחר בהיר - רמיקס";
        bothPaths(a,b,false);
    }
    @Test public void localTagsAndFilesShareCorroboration(){
        Song a=song("a","nigun","אורי כהן","מחר בהיר - ווקאלי",187000);
        List<MusicIdentity.Profile> left=MusicIdentity.evidenceProfiles(a.title,a.artist,"","","","","");
        List<MusicIdentity.Profile> right=MusicIdentity.evidenceProfiles("","","","03 אורי כהן מחר בהיר","אורי כהן","","");
        assertFalse(java.util.Collections.disjoint(MusicIdentity.evidenceTitleKeys(left),MusicIdentity.evidenceTitleKeys(right)));
        assertFalse(java.util.Collections.disjoint(MusicIdentity.evidenceArtistKeys(left),MusicIdentity.evidenceArtistKeys(right)));
        assertTrue(MusicIdentity.recordingEvidenceMatch(left,right,a.durationMs,195900,a,null,50000000));
    }
    @Test public void unrelatedCreditsNeedAudioEvenOnTheSameDate(){
        Song a=song("x","bot","First Performer","Saved Local Recording 2e40",16500);
        Song b=song("y","bot","Other Label",a.title,16500);
        a.date=b.date=1700000000000L;
        bothPaths(a,b,false);
    }

    @Test public void rotatingFileUrlsPreserveOnlyRecordingEvidence() throws Exception {
        Song prior=song("1","bot","ישראל כהן","קרוב ללב",211000);
        Song fresh=song("1","bot",prior.artist,prior.title,0);
        fresh.url="https://example.org/new.mp3";
        fresh.size=0;
        BuildHistoricalArchive.mergeVerifiedLive(prior,fresh);
        Song restored=Song.fromJson(CatalogAnalysis.archiveItem(fresh));
        assertEquals(0,restored.size);
        assertEquals(0,restored.durationMs);
        assertEquals(211000,restored.matchingDuration());
        restored.durationMs=275000;
        assertEquals(275000,restored.matchingDuration());
        for(Song other:Arrays.asList(song("2","bot",prior.artist,prior.title,0),
                song("1","news",prior.artist,prior.title,0),song("1","bot","אמן אחר",prior.title,0),
                song("1","bot",prior.artist,"כותרת אחרת",0))){
            other.retainRecordingHint(prior);
            assertEquals(0,other.matchingDuration());
        }
    }

    @Test public void archiveMonthSupportsSimilarAudioWithoutPretendingToKnowTheDay(){
        Song month=song("1","bot","ישראל כהן","דרך חדשה",200000);
        Song exact=song("2","news",month.artist,month.title,202000);
        month.dateKind="archive-month";month.date=1700000000000L;month.dateEnd=month.date+29L*86400000;
        exact.dateKind="publication";exact.date=month.dateEnd;
        assertTrue(CatalogDuplicateMatch.recentRelease(month,exact,true));
        assertTrue(CatalogDuplicateMatch.recentRelease(exact,month,true));
        assertFalse(CatalogDuplicateMatch.recentRelease(month,exact,false));
        exact.date=month.date;
        assertFalse(CatalogDuplicateMatch.recentRelease(month,exact,false));
        exact.date=month.dateEnd+1;
        assertFalse(CatalogDuplicateMatch.recentRelease(month,exact,true));
    }

    @Test public void providerMeasurementsOverrideOnlyTheBoundFile() throws Exception {
        Song old=song("7","bot","זמר","מחרוזת",150000);
        old.botIdentity="0123456789abcdef0123456789abcdef";
        old.recordEvidence("durationMs",old.durationMs,"external-audio-reviewed-recording-text",1);
        org.json.JSONObject fact=new org.json.JSONObject().put("size",old.size).put("time",2)
            .put("identity",old.botIdentity).put("rate",48000).put("channels",2)
            .put("samples",1152).put("frames",10000).put("duration",240000);
        assertFalse(BuildHistoricalArchive.applyBotMeasurement(old,fact.put("identity","other")));
        fact.put("identity",old.botIdentity);
        assertFalse(BuildHistoricalArchive.applyBotMeasurement(old,fact.put("size",old.size+1)));
        assertEquals(150000,old.durationMs);
        assertTrue(BuildHistoricalArchive.applyBotMeasurement(old,fact.put("size",old.size)));
        assertEquals(240000,old.durationMs);
        assertEquals(48000,old.sampleRateHz);
        old.durationMs=239980;old.recordEvidence("durationMs",old.durationMs,"full-decoded-audio",3);
        BuildHistoricalArchive.applyBotMeasurement(old,fact);
        assertEquals(239980,old.durationMs);
    }
    @Test public void videoCopyAndExtraCredits() {
        Song a=song("a","news","מקהלת דוגמה","ברכת הדרך | קליפ אנימציה קסום לילדים ולכל המשפחה",173000);
        Song b=song("b","news",a.artist,"אורות העיר | שיר שמח לילדים | קליפ אנימציה קסום",173000);
        bothPaths(a,b,false);
        b.title="ברכת הדרך | קליפ חדש לילדים";
        bothPaths(a,b,true);
        a.title="70"; b.title="70 (שבעים)";
        bothPaths(a,b,true);
        a.title="אור הבוקר"; b.title="אור הבוקר - מקורי";
        b.artist="זמר אורח | מקהלת דוגמה";
        bothPaths(a,b,true);
    }
    @Test public void sharedSeriesIsNotTheSongTitle() {
        Song first=song("a","nigun","מקהלת מלכות, בנצי קלצקין, פנחס ביכלר","רחם - קוֹלַעוֹילֶם",433077);
        Song second=song("b","bot","בנצי קלצקין","מקהלת מלכות בנצי קלצקין בשירת המונים ''רחם''",433000);
        Song other=song("c","bot","מקהלת מלכות, פנחס ביכלר, הרשי סגל","ממלכת כהנים - קולעוילם",433726);
        bothPaths(first,second,true);
        bothPaths(first,other,false);
        bothPaths(other,second,false);
    }
    @Test public void sameDayBackingTrackIsAnAlternativeOnly() {
        Song a=song("a","news","זמר לדוגמה","שערי שמים",209090);
        Song b=song("b","news",a.artist,"שערי שמים - פלייבק",209920);
        a.date=b.date=1700000000000L;
        bothPaths(a,b,true);
        b.title="שערי שמים - רמיקס";
        bothPaths(a,b,false);
        b.title="שערי שמים - פלייבק";
        b.date=0;
        bothPaths(a,b,false);
    }
    @Test public void independentCaptionsAndGuestCredits() {
        Song a=song("a","bot","מקהלת מעיינות, זמר אורח","אבני דרך",241000);
        Song b=song("b","news","זמר אורח","מקהלת מעיינות זמר אורח בשירת המונים 'אבני דרך'",241100);
        bothPaths(a,b,true);
        bothPaths(b,a,true);
        a.title="שביל העמק | סינגל חדש לכל המשפחה";
        b.title="גשמי ברכה | סינגל חדש לכל המשפחה";
        b.artist=a.artist;
        a.date=b.date=1700000000000L;
        bothPaths(a,b,false);
        b.title="שביל העמק | official music video";
        bothPaths(a,b,true);
        a.title="שביל העמק";
        b.title="שביל העמק - שרים עם מעיינות 1";
        bothPaths(a,b,true);
    }
    @Test public void partsStayDistinctEvenWithAnIdenticalLineup() {
        Song a=song("a","news","מקהלת גבעה, זמר ראשון, זמר שני","חלק א",171000);
        Song b=song("b","bot",a.artist,"חלק ב",171000);
        a.date=b.date=1700000000000L;
        bothPaths(a,b,false);
        bothPaths(b,a,false);
    }
    @Test public void olderUploadCanUseLongerRefrain() {
        Song a=song("a","bot","זמר לדוגמה","פעמונים",211954);
        Song b=song("b","bot",a.artist,"פעמונים מצלצלים",214644);
        a.date=1746694800000L;b.date=1387101600000L;
        a.size=3477168;b.size=3434370;
        bothPaths(a,b,true);
        bothPaths(b,a,true);
        b.title="פעמונים רמיקס";
        bothPaths(a,b,false);
    }
    @Test public void sectionsAreNotSharedTitleEvidence(){
        bothPaths(song("a","bot","זמר ראשון & להקת הבית","מחרוזת חג 2024 חלק א' - אור",154000),
                song("b","news","זמר אחר & להקת הבית","מחרוזת חג 2024 חלק ב' - שחר",155000),false);
        bothPaths(song("a","bot","מקהלה לדוגמה","מעיין נובע Example Music (320 kbps)",154000),
                song("b","news","מקהלה לדוגמה","יום בהיר Example Music (320 kbps)",154000),false);
    }
    @Test public void crossFieldCreditWithSupportingTime(){
        Song a=song("a","news","דני כוכב & יוסי כוכב","שביל הזהב",181100);
        Song b=song("b","shmil","שביל הזהב","דני כוכב, יוסף כוכב",181600);
        a.date=1700000000000L;b.date=a.date+86400000;
        bothPaths(a,b,true);
    }
    @Test public void linksRequireCurrentFilesAndEveryGroupMember() throws Exception {
        Song a=song("a","news","דני כוכב","שביל הזהב",181100);
        Song b=song("b","shmil","דני כוכב","שביל הזהב",181600);
        Song c=song("c","bot","דני כוכב","שביל הזהב",181700);
        var entries=new java.util.ArrayList<BuildDuplicateIndex.Membership>();
        var refs=new org.json.JSONArray();
        for(Song s:Arrays.asList(a,b,c)){
            entries.add(new BuildDuplicateIndex.Membership(s,entries.size()+1,entries.size()+1));
            refs.put(new org.json.JSONArray(Arrays.asList(s.source,s.id,s.url,s.revision,s.size,s.artist,s.title,s.botIdentity)));
        }
        var file=java.nio.file.Files.createTempFile("links",".json");
        try{
            var pairs=new org.json.JSONArray();
            for(int i=0;i<2;i++)pairs.put(new org.json.JSONArray().put(refs.get(i)).put(refs.get(i+1)));
            java.nio.file.Files.write(file,pairs.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            b.url+="?changed";
            BuildDuplicateIndex.acousticLinks(entries,file);
            assertNotEquals(entries.get(0).smart,entries.get(1).smart);
            b.url=refs.getJSONArray(1).getString(2);
            BuildDuplicateIndex.acousticLinks(entries,file);
            assertEquals(entries.get(0).smart,entries.get(1).smart);
            assertNotEquals(entries.get(0).smart,entries.get(2).smart);
            assertNotEquals(entries.get(0).exact,entries.get(1).exact);
        }finally{java.nio.file.Files.deleteIfExists(file);}
    }
    @Test public void programmeTypeAloneDoesNotIdentifyLongRecordings(){
        Song a=song("a","news","יוסי כהן","סט שרים לאבא",6500100);
        Song b=song("b","bot","יוסי כהן","סט אלול",6500000);
        a.date=b.date=1700000000000L;
        bothPaths(a,b,false);
    }
    @Test public void rankedMembershipStableAcrossPermutations(){
        Song plain=song("p","news","מאיר נבון","מחרוזת הבוקר",245000);
        Song close=song("c","bot","מאיר נבון & מקהלת זריחה","מחרוזת הבוקר",245100);
        Song longSet=song("l","nigun","מאיר נבון & מקהלת אופק","מחרוזת הבוקר",414200);
        plain.date=1700000000000L;close.date=plain.date+86400000L;
        longSet.date=plain.date-200L*86400000;
        longSet.size=9102300;
        List<Song> list=Arrays.asList(plain,close,longSet);
        for(int i=0;i<18;i++){
            java.util.Collections.shuffle(list,new java.util.Random(i));
            Map<String,Integer> groups=new HashMap<>();
            for(BuildDuplicateIndex.Membership row:BuildDuplicateIndex.compile(list))groups.put(row.song.id,row.smart);
            assertEquals(groups.get("p"),groups.get("c"));
            assertNotEquals(groups.get("p"),groups.get("l"));
            assertEquals(1,UpdateQueue.alternativeIds(list,new AppSettings()).size());
        }
    }
    @Test public void partialCreditsAndPromotionalLabelWorkForLocalTags(){
        Song a=song("n","news","דני כוכב & יוסף שמיר","03 סינגל בכורה בביצוע אורות העיר",216200);
        Song b=song("b","bot","דני כוכב","אורות העיר",219000);
        b.size=9500119;
        bothPaths(a,b,true);
        List<MusicIdentity.Profile> x=MusicIdentity.evidenceProfiles(a.title,a.artist,"","","","","");
        List<MusicIdentity.Profile> y=MusicIdentity.evidenceProfiles("","","",b.title,b.artist,"","");
        assertTrue(MusicIdentity.recordingEvidenceMatch(x,y,a.durationMs,b.durationMs,a,null,b.size));
        b.title="אורות הצפון";
        bothPaths(a,b,false);
    }
    @Test public void publicMembershipsCannotBeBridgedByFreshLabel(){
        Song a=song("a","news","יוסף כוכב","אור בשדות",189000);
        Song b=song("b","bot",a.artist,a.title,188600);
        Song c=song("c","drive",a.artist,a.title,189000);
        b.size=4311452;
        Map<String,String> ready=new HashMap<>();
        ready.put("a","1");ready.put("b","2");
        List<RecordingGroups.Membership> rows=RecordingGroups.compile(Arrays.asList(a,b,c),ready);
        assertNotEquals(rows.get(0).smart,rows.get(1).smart);
        assertEquals(rows.get(0).smart,rows.get(2).smart);
    }
    @Test public void precisionOfByteEvidence(){
        Song a=song("a","news","אורי נבון","דרך חדשה",218000);
        Song b=song("b","bot","אורי נבון","רוח אחרת",218000);
        int measured=CatalogDuplicateMatch.evidence(a,b);
        b.sizeEstimate=b.size;b.size=0;
        assertTrue(measured>CatalogDuplicateMatch.evidence(a,b));
        b.size=b.sizeEstimate;
        bothPaths(a,b,false);
    }
    @Test public void numberedCollectionIsNotARecording(){
        Song a=song("a","news","ישראל שמיר","אלבום החגים 7 - שירת הבוקר",199000);
        Song b=song("b","shmil","ישראל שמיר","שביל הזהב | אלבום החגים 7",199500);
        a.date=b.date=1700000000000L;
        bothPaths(a,b,false);
        b.title="שירת הבוקר | אלבום החגים 7";
        bothPaths(a,b,true);
    }
    @Test public void futureRowsCannotReuseReservedOrDeletedGroups() throws Exception {
        try(java.sql.Connection db=java.sql.DriverManager.getConnection("jdbc:sqlite::memory:");
                java.sql.Statement sql=db.createStatement()){
            sql.execute(PreparedDuplicates.CREATE);
            sql.execute(PreparedDuplicates.CREATE_COUNTER);
            sql.execute("INSERT INTO "+PreparedDuplicates.TABLE+" VALUES('news','a','x',14,8,1)");
            sql.execute("INSERT INTO "+PreparedDuplicates.COUNTER+" VALUES(1,2)");
            try(java.sql.ResultSet value=sql.executeQuery(PreparedDuplicates.NEXT_NUMBER)){
                assertTrue(value.next());assertEquals(15,value.getInt(1));
            }
            sql.execute("UPDATE "+PreparedDuplicates.COUNTER+" SET next=20");
            sql.execute("DELETE FROM "+PreparedDuplicates.TABLE);
            try(java.sql.ResultSet value=sql.executeQuery(PreparedDuplicates.NEXT_NUMBER)){
                assertTrue(value.next());assertEquals(20,value.getInt(1));
            }
        }
    }
    @Test public void expandedRecordingEvidence(){
        Song a=song("a","bot","זרילי ווערצבערגער","מלך",229831);
        Song b=song("b","news","זרילי ורצברגר","מלך",229760);
        b.size=9340010;
        bothPaths(a,b,true);
        a.artist="מעכי רוזנברג";b.artist="מעכי ראזענבערג";
        a.title=b.title="זה קלי";b.durationMs=a.durationMs+10000;
        bothPaths(a,b,true);
        a.artist="מנחם דוד ברגר";b.artist="מנחם דוד באעירגעער";
        a.title="ניגון 2";b.title="ניגון 2.0";
        bothPaths(a,b,true);
        b.title="ניגון 3";
        bothPaths(a,b,false);
        b.artist=a.artist;
        a.title="ברכת השם";b.title="ברכת ה׳";
        bothPaths(a,b,true);
        a.title="דרך";b.title="פלא";b.durationMs=a.durationMs;
        bothPaths(a,b,false);
        a.title="אורות הבוקר";b.title="אורות הבוקר מילים נוספות";
        a.date=b.date=1700000000000L;
        bothPaths(a,b,true);
        b.title="אורות הבוקר רמיקס";
        bothPaths(a,b,false);
        b.title=a.title;b.durationMs=a.durationMs+60000;
        bothPaths(a,b,true);
        a.date=b.date=0;
        a.title="כוכב קטן";b.title="Kokhav Katan";
        a.artist="נועם ארבל";b.artist="Noam Arbel";b.durationMs=a.durationMs;
        bothPaths(a,b,true);
        a.artist=b.artist="יוסף שמיר";
        a.title="המנגינה חוזרת";b.title="המנגינה חורזת";
        a.date=b.date=1700000000000L;
        bothPaths(a,b,true);
        assertTrue(MusicIdentity.lightTitleChanges("מנגנת הלב","מאניגונת הלעב"));
        assertFalse(MusicIdentity.lightTitleChanges("מנגנת הלב","מאניגונת האלעב"));
        assertFalse(MusicIdentity.lightTitleChanges("ברכת הלב","ברכת הדב"));
    }
    @Test public void positiveReviewKeepsMirrorsAndExplicitSplits() throws Exception {
        Song a=song("a","bot","אהרן רזאל","עולו",258821);
        Song b=song("b","news",a.artist,a.title,258821);
        Song c=song("c","nigun",a.artist,a.title,259560);
        java.nio.file.Path file=java.nio.file.Files.createTempFile("review",".json");
        try{
            String first="{\"files\":[[\"bot\",\"a\",2097152]]}";
            String second="{\"files\":[[\"news\",\"b\",2097152]]}";
            for(boolean split:new boolean[]{false,true}){
                String data="[{\"recordings\":["+first+(split?","+second:"")+"]}]";
                java.nio.file.Files.write(file,data.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                List<BuildDuplicateIndex.Membership> rows=BuildDuplicateIndex.compile(Arrays.asList(a,b,c));
                BuildDuplicateIndex.reviewed(rows,file);
                assertEquals(!split,rows.get(0).smart==rows.get(1).smart);
                assertEquals(!split,rows.get(0).smart==rows.get(2).smart);
                assertNotEquals(rows.get(0).exact,rows.get(1).exact);
            }
        }finally{java.nio.file.Files.deleteIfExists(file);}
    }
}
