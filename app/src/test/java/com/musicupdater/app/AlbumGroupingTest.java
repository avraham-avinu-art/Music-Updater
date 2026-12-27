package com.musicupdater.app;

import org.junit.Test;
import java.util.List;
import static org.junit.Assert.*;

public final class AlbumGroupingTest {
    private final AlbumGrouping.Plan plan=new AlbumGrouping.Plan();
    private static Song folder(String name,int depth){
        Song s=new Song();s.source="drive";s.parentFolderName=name;s.parentFolderDepth=depth;
        s.parentFolderId="parent";s.multiTrackFolder=true;s.album="Embedded album";s.artist="Artist";return s;
    }
    private static List<Song> news(String title,String attributes){
        return SourceRepository.parseNews("<div class='post-outer' "+attributes+"><h3 class='post-title'>"+title+"</h3>"
                +"<a href='https://archive.org/download/test/first.mp3'>One</a>"
                +"<a href='https://archive.org/download/test/second.mp3'>Two</a>"
                +"<a href='https://archive.org/download/test/album.zip'>ZIP</a></div>","https://newsmusic.blogspot.com/");
    }
    @Test public void driveUsesExactFolderRegardlessOfArtistTags(){
        Song first=folder("האור שלי",1);
        assertEquals("האור שלי",plan.identify(first).name);
        assertEquals(plan.identify(first).key,plan.identify(folder("תיקייה ששמה השתנה",1)).key);
    }
    @Test public void rootFolderAndSingleFilesDoNotQualify(){
        assertFalse(plan.identify(folder("Album title",0)).present());
        Song child=folder("Album title",1);child.multiTrackFolder=false;
        assertFalse(plan.identify(child).present());
    }
    @Test public void monthsAndGenericCollectionsAreNotDedicatedAlbums(){
        for(String name:new String[]{"11-2026","2026-11","כסלו תשפ״ז","חשוון תשפ״ז","סיוון תשפ״ז","ניסן תשפ״ז","2026","אלול","סינגלים תשפ״ו","שירים","אוסף שירים","האוסף שלי","Music","אוספים","Collection"})
            assertFalse(name,plan.identify(folder(name,1)).present());
    }
    @Test public void noTagsOrTrackTitlesCanCreateFolders(){
        for(String source:new String[]{"news","bot","shmil","nigun"}){
            Song s=folder("Album",1);s.source=source;s.title="אלבום מלא";plan.include(s);
            assertFalse(plan.identify(s).present());
        }
    }
    @Test public void extractedReleaseRequiresIndependentCompleteInventory() throws Exception {
        List<Song> songs=news("יואלי דוידוביץ - עננים (אלבום EP)","");
        Song archive=Song.fromJson(songs.get(2).toJson());
        assertTrue(CompressedFile.is(archive));
        assertEquals(2,archive.releaseTracks);
        plan.include(archive);
        plan.include(songs.get(0));
        Song first=ArchiveTracks.trackSong(archive,"hash",0,2,"01.mp3");
        plan.include(first);
        assertFalse(plan.identify(first).present());
        assertFalse(plan.identify(songs.get(0)).present());
        plan.include(ArchiveTracks.trackSong(archive,"hash",1,2,"02.mp3"));
        assertEquals(archive.releaseTitle,plan.identify(first).name);
        assertFalse(plan.identify(archive).present());
        assertFalse(plan.identify(ArchiveTracks.trackSong(archive,"other",0,1,"01.mp3")).present());
        assertTrue(first.url.isEmpty());
        assertTrue(first.driveId.isEmpty());
    }

    @Test public void explicitReleaseNeedsAllTracksAndIgnoresZip() throws Exception {
        List<Song> songs=news("יואלי דוידוביץ - עננים (אלבום EP)","");
        assertEquals(3,songs.size());
        Song first=Song.fromJson(songs.get(0).toJson());
        assertEquals(2,first.releaseTracks);
        plan.include(first);plan.include(first);plan.include(songs.get(2));
        assertFalse(plan.identify(first).present());
        AppSettings preferences=new AppSettings();
        preferences.completeAlbums=true;
        assertFalse(plan.protectTrack(preferences,first));
        plan.include(songs.get(1));
        assertTrue(plan.protectTrack(preferences,first));
        assertFalse(plan.protectTrack(preferences,songs.get(2)));
        preferences.includeArchives=false;
        assertTrue(preferences.acceptsFile(first));
        assertFalse(preferences.acceptsFile(songs.get(2)));
        preferences.driveAlbums=false;
        assertFalse(plan.protectTrack(preferences,first));
        assertEquals("יואלי דוידוביץ - עננים (אלבום EP)",plan.identify(first).name);
        assertEquals(plan.identify(first).key,plan.identify(songs.get(1)).key);
        assertFalse(plan.identify(songs.get(2)).present());
        assertFalse(new AlbumGrouping.Plan().identify(first).present());
    }
    @Test public void incompleteOrUnmarkedPostsStayFlat(){
        for(List<Song> items:java.util.Arrays.asList(news("שירים ווקאליים",""),news("מתוך האלבום החדש",""),news("אלבום מלא","data-track-count='3'"))){
            items.forEach(plan::include);
            assertFalse(plan.identify(items.get(0)).present());
        }
    }
    @Test public void aSingleFileOnAnAlbumPageCannotDeclareAnAlbum(){
        String page="<article class='song' data-title='אלבום חדש'><button class='pp' data-pid='track1' data-title='First'></button><a href='/dl/first.mp3'>One</a>";
        List<Song> one=SourceRepository.parseNigun(page+"</article>","https://nigun.pages.dev/");
        assertEquals(1,one.size());assertEquals(0,one.get(0).releaseTracks);
        List<Song> entire=SourceRepository.parseNigun(page+"<a href='/dl/second.mp3'>Two</a></article>","https://nigun.pages.dev/");
        assertEquals(2,entire.size());entire.forEach(plan::include);
        assertEquals("אלבום חדש",plan.identify(entire.get(0)).name);
    }
    @Test public void publisherAlbumMetadataQualifies(){
        List<Song> items=news("פרסום","data-album='שם מהאתר' data-track-count='2'");
        items.forEach(plan::include);
        assertEquals("שם מהאתר",plan.identify(items.get(1)).name);
    }
    @Test public void namesAreBoundedAndCannotEscape(){
        String name=plan.identify(folder("אבג".repeat(100)+"/../CON",1)).name;
        assertTrue(name.getBytes(java.nio.charset.StandardCharsets.UTF_8).length<=165);
        assertTrue(AlbumGrouping.safePart(name,false));
        assertFalse(AlbumGrouping.safePart("../outside",false));
        assertFalse(AlbumGrouping.safePart("..",false));
    }
    @Test public void persistedLocationsAreScopedToDestinationAndFolderIdentity(){
        Song s=folder("Album name",1);
        String first=AlbumGrouping.stateKey("content://tree/a",plan.identify(s));
        assertNotEquals(first,AlbumGrouping.stateKey("content://tree/b",plan.identify(s)));
        s.parentFolderId="other";
        assertNotEquals(first,AlbumGrouping.stateKey("content://tree/a",plan.identify(s)));
    }
}
