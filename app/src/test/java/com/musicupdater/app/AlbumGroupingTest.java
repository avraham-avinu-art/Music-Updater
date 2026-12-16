package com.musicupdater.app;

import org.junit.Test;
import static org.junit.Assert.*;

public final class AlbumGroupingTest {
    @Test public void actualAlbumFolderUsesArtistAlbumAndKeepsIdentityWhenLaterTagsChange() {
        Song song = song("Artist Name - Album Name", 1);
        AlbumGrouping.Group first = AlbumGrouping.identify(song, null);
        assertEquals("Artist Name - Album Name", first.name);
        assertTrue(first.present());
        song.parentFolderName = "Renamed source folder";
        AlbumGrouping.Group later = AlbumGrouping.identify(song, new AudioMetadata.Value("Other track", "Guest Artist", "Album Name", "Artist Name", 123000));
        assertEquals(first.key, later.key);
        assertEquals("Artist Name - Album Name", later.name);
    }

    @Test public void reversedFolderOrderCanBeResolvedByNativeTags() {
        Song song = song("Album Name - Artist Name", 1);
        assertEquals("Artist Name - Album Name", AlbumGrouping.identify(song,
                new AudioMetadata.Value("Track", "Artist Name", "Album Name", 120000)).name);
    }

    @Test public void aDashInsideTheExplicitAlbumTitleDoesNotBecomeAnArtist() {
        Song song = song("Summer - Deluxe Edition", 1);
        assertEquals("Daniel Moran - Summer - Deluxe Edition", AlbumGrouping.identify(song,
                new AudioMetadata.Value("Track", "Daniel Moran", "Summer - Deluxe Edition", 120000)).name);
    }

    @Test public void albumArtistKeepsFeaturedTracksAndCompilationsTogether() {
        Song song = song("Shared Album", 1);
        AlbumGrouping.Group a = AlbumGrouping.identify(song, new AudioMetadata.Value("Track one", "Singer One", "Shared Album", "Various Artists", 100000));
        AlbumGrouping.Group b = AlbumGrouping.identify(song, new AudioMetadata.Value("Track two", "Singer Two", "Shared Album", "Various Artists", 100000));
        assertEquals("Various Artists - Shared Album", a.name);
        assertEquals(a.key, b.key);
        assertEquals(a.name, b.name);
    }

    @Test public void untaggedSinglesStayFlatAndOtherSourcesUseTags() {
        Song root = song("My Music", 0);
        assertFalse(AlbumGrouping.identify(root, null).present());
        Song singles = song("סינגלים", 1);
        assertFalse(AlbumGrouping.identify(singles, null).present());
        Song other = song("Artist - Album", 1); other.source = "nigun";
        assertFalse(AlbumGrouping.identify(other, null).present());
        assertTrue(AlbumGrouping.identify(other, new AudioMetadata.Value("Track", "Artist", "Album Name", 1)).present());
    }

    @Test public void tagsGroupAlbumsInsideAGenericOrRootFolder() {
        Song song = song("סינגלים", 1);
        AudioMetadata.Value tags = new AudioMetadata.Value("Track", "Singer Name", "My Album", 100000);
        AlbumGrouping.Group a = AlbumGrouping.identify(song, tags);
        assertEquals("Singer Name - My Album", a.name);
        assertTrue(a.key.startsWith("drive-tags:"));
        song.parentFolderDepth = 0;
        assertTrue(AlbumGrouping.identify(song, tags).present());
    }

    @Test public void monthContainersAreNotAlbumsButExplicitNumericAlbumTagsAre() {
        for (String month : new String[]{"11-2026", "2026-11", "כסלו תשפ״ז", "חשוון תשפ״ז", "סיוון תשפ״ז", "ניסן תשפ״ז", "2026"})
            assertFalse(month, AlbumGrouping.identify(song(month, 1), null).present());
        assertTrue(AlbumGrouping.identify(song("2026", 1), new AudioMetadata.Value("Track", "Singer Name", "1989", 0)).present());
        assertTrue(AlbumGrouping.identify(song("2026", 1), new AudioMetadata.Value("Track", "Singer Name", "אלול", 0)).present());
    }

    @Test public void missingArtistIsExplicitInsteadOfInventedAndPathsAreBounded() {
        AlbumGrouping.Group unknown = AlbumGrouping.identify(song("My Album", 1), null);
        assertEquals("אמן לא ידוע - My Album", unknown.name);
        AlbumGrouping.Group unusual = AlbumGrouping.identify(song("albums", 0),
                new AudioMetadata.Value("Track", "אבג".repeat(100) + "/../CON", "דהו".repeat(100) + "\\evil", 0));
        assertTrue(unusual.name.contains(" - "));
        assertTrue(unusual.name.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 170);
        assertFalse(unusual.name.contains("/")); assertFalse(unusual.name.contains("\\"));
        assertTrue(AlbumGrouping.safePart(unusual.name, false));
        assertFalse(AlbumGrouping.safePart("../outside", false));
        assertFalse(AlbumGrouping.safePart("..", false));
    }

    @Test public void persistedLocationsAreScopedToDestinationAndFolderIdentity() {
        AlbumGrouping.Group album = AlbumGrouping.identify(song("Artist Name - Album Name", 1), null);
        String a = AlbumGrouping.stateKey("content://tree/a", album);
        assertEquals(a, AlbumGrouping.stateKey("content://tree/a", album));
        assertNotEquals(a, AlbumGrouping.stateKey("content://tree/b", album));
        Song other = song("Artist Name - Album Name", 1); other.parentFolderId = "different-folder";
        assertNotEquals(a, AlbumGrouping.stateKey("content://tree/a", AlbumGrouping.identify(other, null)));
    }

    private static Song song(String folder, int depth) {
        Song song = new Song(); song.source = "drive"; song.title = "Track01.mp3";
        song.driveSourceId = "drive:root-folder"; song.parentFolderId = "parent-folder";
        song.parentFolderName = folder; song.parentFolderDepth = depth;
        return song;
    }
}
