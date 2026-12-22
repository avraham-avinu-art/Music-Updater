package com.musicupdater.app;

import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public final class SingleAlbumLabelTest {
    @Test public void singleCategoriesAreNotAlbums() throws Exception {
        for(String label:new String[]{"סינגל","סינגלים","סינגלים תשפג","סינגלים מצויינים","Single","Singles","Singles 2025"}) {
            Song song=new Song();song.album=label;
            assertEquals(label,"",song.toJson().getString("album"));
            assertEquals(label,"",Song.fromJson(new JSONObject().put("album",label)).album);
            assertEquals(label,"",new AudioMetadata.Value("Track","Artist",label,0).album);
            JSONObject source=new JSONObject().put("name","Track").put("singer","Artist")
                    .put("driveId","fixtureDriveFile01").put("album",label);
            assertEquals(label,"",SourceRepository.botSong(source).album);
        }
        assertEquals("Actual album",Song.albumLabel("Actual album"));
        assertEquals("Single Life",Song.albumLabel("Single Life"));
    }
    @Test public void compactAlbumLabelsRetainTheSameClassification() {
        assertEquals("",Song.albumLabel(null));
        assertEquals("",Song.albumLabel("  "));
        assertEquals("",Song.albumLabel("Singles 2025 2026"));
        assertEquals("Singles 2025 Live",Song.albumLabel(" Singles 2025 Live "));
        assertEquals("Single Life",Song.albumLabel(" Single Life "));
        assertEquals("!!!",Song.albumLabel("!!!"));
    }
    @Test public void singleCollectionsDoNotCreateAnAlbumFolder() {
        Song song=new Song();song.source="drive";song.artist="Artist";song.title="Track";
        song.parentFolderDepth=1;song.parentFolderId="folder1";song.parentFolderName="סינגלים תשפג";
        song.album="סינגלים";
        assertFalse(new AlbumGrouping.Plan().identify(song).present());
    }
}
