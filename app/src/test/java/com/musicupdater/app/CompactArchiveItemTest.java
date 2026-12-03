package com.musicupdater.app;
import org.junit.Test;
import static org.junit.Assert.*;
public final class CompactArchiveItemTest {
    @Test public void compactStorageRoundTripsAllSongValues() {
        Song song=new Song();song.source="news";song.id="qa";song.title="Example";
        song.artist="Example Artist";song.url="https://example.test/track.mp3";
        song.size=123456; song.sizeEstimate=120000;song.durationMs=123000;
        song.date=123456789; song.dateEnd=123456789;song.dateKind="publication";
        song.observedMd5="abcdef";song.fileInfoMethod="qa";
        org.json.JSONObject compact=CatalogAnalysis.archiveItem(song);
        assertFalse(compact.has("resourceKey"));assertFalse(compact.has("observedNew"));
        assertEquals(song.toJson().toString(),Song.fromJson(compact).toJson().toString());
        assertTrue(compact.toString().length()<song.toJson().toString().length());
    }
}
