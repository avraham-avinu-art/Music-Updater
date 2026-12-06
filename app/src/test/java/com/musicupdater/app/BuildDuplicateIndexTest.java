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
}
