package com.musicupdater.app;
import org.junit.Test;
import static org.junit.Assert.*;

public class CatalogAnalysisTest {
    private Song sample(String source,String title,String artist) {
        Song s=new Song();s.source=source;s.id=source+"-test";s.title=title;s.artist=artist;
        s.url="https://example.org/file.mp3";return s;
    }
    @Test public void preparedProfilesRetainSourceNamesAndMatchingRules() throws Exception {
        Song a=sample("nigun","Singer Name - Lovely Melody","Singer Name");
        Song b=sample("news","Lovely Melody","Singer Name");
        MusicIdentity.Profile raw=MusicIdentity.profile(a.title,a.artist,a.album,a.identityFilename());
        CatalogAnalysis.prepare(a);CatalogAnalysis.prepare(b);
        Song saved=Song.fromJson(a.toJson());
        assertEquals(a.title,saved.title);assertEquals(a.artist,saved.artist);
        assertNotNull(CatalogAnalysis.cached(saved));
        assertEquals(raw.normalizedTitle,CatalogAnalysis.profile(saved).normalizedTitle);
        assertEquals(raw.indexKeys,CatalogAnalysis.profile(saved).indexKeys);
        assertEquals(MusicIdentity.compare(raw,MusicIdentity.profile(b.title,b.artist,b.album,b.identityFilename())).decision,
                MusicIdentity.compare(CatalogAnalysis.profile(saved),CatalogAnalysis.profile(b)).decision);
        assertFalse(a.catalogAnalysis.optString("group").isEmpty());
        assertEquals(a.catalogAnalysis.optString("group"),b.catalogAnalysis.optString("group"));
        saved.title="Changed recording";assertNull(CatalogAnalysis.cached(saved));
    }
    @Test public void versionsAndEstimatesNeverBecomeExactIdentityOrExactBytes() {
        Song live=sample("bot","Lovely Melody (live)","Singer Name");
        assertEquals("",CatalogAnalysis.prepare(live).optString("group"));
        assertEquals(8388608L,CatalogAnalysis.estimate("8 MB"));
        assertEquals(0L,CatalogAnalysis.estimate("unknown 8 MB"));
        live.sizeEstimate=CatalogAnalysis.estimate("8 MB");
        Song restored=Song.fromJson(live.toJson());
        assertEquals(0L,restored.size);assertEquals(0L,restored.sizeLowerBound);assertEquals(8388608L,restored.sizeEstimate);
    }
}
